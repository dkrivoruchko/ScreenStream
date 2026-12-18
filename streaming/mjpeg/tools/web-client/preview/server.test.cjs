const assert = require('node:assert/strict');
const { on, once } = require('node:events');
const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const { test: nodeTest } = require('node:test');
const WebSocket = require('ws');
const { buildHtml } = require('../build.cjs');
const { createPreviewDevice } = require('./device.cjs');
const { createPreviewServer } = require('./server.cjs');

const test = (name, body) => nodeTest(name, { timeout: 10000 }, body);
const scenarios = [
    // Preset, access prompt, capture notice, live capture.
    ['normal', null, null, true],
    ['pin', 'pin_required', null, true],
    ['blocked', 'blocked', null, true],
    ['starting', null, null, false],
    ['permission_required', null, 'permission_required', false],
    ['paused', null, 'paused', false],
    ['stopped', null, 'stopped', false],
    ['failed', null, 'failed', false]
];

function fixture(name) {
    return fs.readFileSync(path.join(__dirname, 'fixtures', name + '.jpg'));
}
const logo = fixture('logo');
const portrait = Array.from({ length: 8 }, (_, index) => fixture('portrait-' + index));
const landscape = Array.from({ length: 8 }, (_, index) => fixture('landscape-' + index));

async function startPreviewServer(t, host) {
    const preview = createPreviewServer({ host, port: 0, watch: false });
    const clients = new Set();
    t.after(async () => {
        for (const close of clients) close();
        await preview.close();
    });
    const { url } = await preview.listen();
    return { ...preview, url, clients };
}

async function requestPreview(preview, route, options = {}) {
    const response = await fetch(preview.url + route, {
        redirect: 'manual', signal: AbortSignal.timeout(3000), ...options,
        headers: { Origin: preview.url, ...options.headers }
    });
    return { status: response.status, headers: response.headers, body: Buffer.from(await response.bytes()) };
}

async function previewApi(preview, endpoint, update) {
    const options = update && {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(update)
    };
    const { status, body } = await requestPreview(preview, '/__preview/api/' + endpoint, options);
    assert.equal(status, 200, body.toString());
    return JSON.parse(body.toString());
}

function selectScenario(preview, id) { return previewApi(preview, 'scenario', { id }); }

function submitPin(preview, pin) {
    return requestPreview(preview, '/pin', {
        method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: 'pin=' + encodeURIComponent(pin)
    });
}

function readAccessCookie(response) {
    const cookie = response.headers.get('set-cookie');
    assert.match(cookie || '', /^screenstream_access=[^;]+; Path=\/; HttpOnly; SameSite=Lax$/);
    return cookie.split(';')[0];
}

function connectStateClient(preview, cookie) {
    const socket = new WebSocket(preview.url.replace('http:', 'ws:') + '/ws', {
        origin: preview.url, headers: cookie ? { Cookie: cookie } : {}
    });
    const close = () => socket.terminate();
    preview.clients.add(close);
    const messages = on(socket, 'message', { close: ['close'] });
    const closed = new Promise(resolve => socket.once('close', code => {
        preview.clients.delete(close);
        resolve(code);
    }));
    let previous;
    async function next() {
        const { done, value } = await messages.next();
        assert.ok(!done, 'WebSocket ended before the expected snapshot');
        const [data, isBinary] = value;
        assert.equal(isBinary, false, 'Expected a text snapshot');
        previous = JSON.parse(data.toString());
        return previous;
    }
    async function transition(expected) {
        const before = previous;
        while (true) {
            const snapshot = await next();
            if (Object.entries(expected).every(([key, value]) => snapshot[key] === value)) return snapshot;
            // An unchanged keepalive can already be in flight.
            assert.deepEqual(snapshot, before, 'Unexpected state before ' + JSON.stringify(expected));
        }
    }
    return { socket, next, transition, closed, close };
}

async function readStateSnapshot(preview, cookie) {
    const client = connectStateClient(preview, cookie);
    try { return await client.next(); }
    finally { client.close(); }
}

async function readJpeg(preview, cookie) {
    const { status, headers, body } = await requestPreview(preview, '/jpeg', { headers: cookie ? { Cookie: cookie } : {} });
    assert.equal(status, 200);
    assert.equal(headers.get('content-type'), 'image/jpeg');
    assert.equal(Number(headers.get('content-length')), body.length);
    return body;
}

// A data event can contain part of a header, multiple frames, or a split delimiter.
async function* multipartImages(chunks) {
    const opening = Buffer.from('--screenstream-jpeg\r\n');
    const delimiter = Buffer.from('\r\n--screenstream-jpeg\r\n');
    let pending = Buffer.alloc(0), first = true;
    for await (const [chunk] of chunks) {
        pending = Buffer.concat([pending, chunk]);
        if (first) {
            if (pending.length < opening.length) continue;
            assert.deepEqual(pending.subarray(0, opening.length), opening);
            pending = pending.subarray(opening.length);
            first = false;
        }
        while (pending.length) {
            const end = pending.indexOf('\r\n\r\n');
            if (end < 0) break;
            const header = pending.toString('ascii', 0, end);
            const match = /^Content-Type: image\/jpeg\r\nContent-Length: ([0-9]+)$/.exec(header);
            assert.ok(match, 'Unexpected MJPEG part header');
            const start = end + 4, boundary = start + Number(match[1]);
            const next = boundary + delimiter.length;
            if (pending.length < next) break;
            assert.deepEqual(pending.subarray(boundary, next), delimiter);
            yield pending.subarray(start, boundary);
            pending = pending.subarray(next);
        }
    }
}

async function openMediaStream(preview, cookie) {
    const request = http.get(preview.url + '/mjpeg', { headers: cookie ? { Cookie: cookie } : {} });
    const close = () => request.destroy();
    preview.clients.add(close);
    const [response] = await once(request, 'response');
    const closed = new Promise(resolve => response.once('close', () => {
        preview.clients.delete(close);
        resolve();
    }));
    const images = multipartImages(on(response, 'data', { close: ['close'] }));
    assert.equal(response.statusCode, 200);
    assert.equal(response.headers['content-type'], 'multipart/x-mixed-replace; boundary=screenstream-jpeg');
    assert.equal(response.headers['content-length'], undefined);
    async function next() {
        const part = await images.next();
        assert.ok(!part.done, 'MJPEG ended before a complete frame arrived');
        return part.value;
    }
    return { next, closed, close, response };
}

async function expectLive(stream) {
    let first;
    while (true) {
        const image = await stream.next();
        if (image.equals(logo) && !first) continue;
        assert.ok(portrait.some(frame => frame.equals(image)), 'Expected a live portrait frame');
        if (first && !image.equals(first)) return;
        first = image;
    }
}

async function expectLogo(stream) {
    while (true) {
        const image = await stream.next();
        if (image.equals(logo)) return;
        assert.ok(portrait.some(frame => frame.equals(image)), 'Unexpected image before the logo');
    }
}

test('Expanded IPv6 loopback advertises a usable same-origin preview URL', async t => {
    const preview = await startPreviewServer(t, '0:0:0:0:0:0:0:1');
    assert.equal(preview.url, 'http://[::1]:' + preview.server.address().port);
    assert.equal((await requestPreview(preview, '/')).status, 200);
    assert.equal((await requestPreview(preview, '/viewer')).status, 200);
    await previewApi(preview, 'appearance', { title: 'IPv6 preview' });
    assert.equal((await readStateSnapshot(preview)).display.title, 'IPv6 preview');
});

test('The panel links to the shared viewer and appearance changes are atomic', async t => {
    const preview = await startPreviewServer(t);
    const panel = await requestPreview(preview, '/');
    assert.equal(panel.status, 200);
    assert.match(panel.body.toString(), /href="\/viewer"/);
    const catalog = await previewApi(preview, 'catalog');
    assert.deepEqual(catalog.scenarios.map(item => item.id), scenarios.map(([id]) => id));

    const initial = await previewApi(preview, 'state');
    const invalid = await requestPreview(preview, '/__preview/api/appearance', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ title: 'Partial change', background: '#12345' })
    });
    assert.equal(invalid.status, 400);
    assert.deepEqual((await previewApi(preview, 'state')).appearance, initial.appearance);
    const appearance = { ...initial.appearance, background: '#a1B2c3', title: 'Custom preview title' };
    await previewApi(preview, 'appearance', appearance);
    assert.deepEqual((await readStateSnapshot(preview)).display, appearance);
    await selectScenario(preview, 'pin');
    const viewer = await requestPreview(preview, '/viewer');
    assert.equal(viewer.status, 200);
    assert.equal(viewer.headers.get('cache-control'), 'no-store');
    assert.equal(viewer.headers.get('x-content-type-options'), 'nosniff');
    assert.ok(viewer.body.toString() === buildHtml(), 'The viewer differs from the shared in-memory build');
    const client = connectStateClient(preview);
    assert.deepEqual(await client.next(), { access: 'pin_required' });
    assert.equal(await client.closed, 1000);
});

test('Every scenario pair preserves settings and selects the destination capture state', () => {
    const device = createPreviewDevice();
    const appearance = { ...device.state().appearance, title: 'Preset order', background: '#234567' };
    const options = { postStopImage: 'last', imageAvailable: true };
    device.updateAppearance(appearance);
    device.updateOptions(options);
    device.setOrientation('landscape');
    for (const [previous] of scenarios) for (const [id, prompt, notice, live] of scenarios) {
        const transition = previous + ' -> ' + id;
        device.selectScenario(previous);
        device.selectScenario(id);
        const state = device.state();
        assert.equal(state.delivery.access, prompt ? 'protected' : 'open', transition);
        assert.equal(state.delivery.blockedRemainingMs > 0, prompt === 'blocked', transition);
        assert.equal(state.delivery.orientation, 'landscape', transition);
        assert.deepEqual(state.appearance, appearance, transition);
        assert.deepEqual(state.options, options, transition);
        assert.deepEqual(device.viewerSnapshot(), {
            access: prompt ? 'authorized' : 'open', notice, hasImage: true, imageKind: live ? 'live' : 'retained', display: appearance
        }, transition);
        const jpeg = device.selectedJpeg();
        if (live) assert.ok(landscape.some(frame => frame.equals(jpeg)), transition);
        else assert.deepEqual(jpeg, landscape[0], transition);
    }
});

test('A temporary PIN block leaves the current preview session active', async t => {
    const preview = await startPreviewServer(t);
    const configured = await selectScenario(preview, 'pin');
    const correct = configured.delivery.credentials.pin;
    const first = await submitPin(preview, correct);
    assert.equal(first.status, 204);
    const cookie = readAccessCookie(first);
    const second = await submitPin(preview, correct);
    assert.equal(second.status, 204);
    assert.equal(readAccessCookie(second), cookie);
    const client = connectStateClient(preview, cookie);
    const initial = await client.next();
    assert.equal(initial.access, 'authorized');
    const stream = await openMediaStream(preview, cookie);
    const firstFrame = await stream.next();
    assert.ok(portrait.some(frame => frame.equals(firstFrame)));
    const wrong = correct === '000000' ? '111111' : '000000';
    for (let attempt = 1; attempt <= 5; attempt += 1) {
        const response = await submitPin(preview, wrong);
        assert.equal(response.status, attempt < 5 ? 403 : 429);
        if (attempt === 5) {
            const remaining = Number(response.headers.get('retry-after'));
            assert.ok(remaining > 0 && remaining <= 20);
        }
    }
    assert.equal((await submitPin(preview, correct)).status, 429);
    assert.equal((await readStateSnapshot(preview)).access, 'blocked');
    assert.equal((await readStateSnapshot(preview, cookie)).access, 'authorized');
    const jpeg = await readJpeg(preview, cookie);
    assert.ok(portrait.some(frame => frame.equals(jpeg)));

    const title = 'Still viewing during a PIN block';
    await previewApi(preview, 'appearance', { title });
    while (true) {
        const snapshot = await client.next();
        if (snapshot.display.title === title) {
            assert.equal(snapshot.access, 'authorized');
            break;
        }
        assert.deepEqual(snapshot, initial, 'Expected only unchanged keepalives before the title update');
    }
    await previewApi(preview, 'action', { id: 'orientation', orientation: 'landscape' });
    while (true) {
        const image = await stream.next();
        if (landscape.some(frame => frame.equals(image))) break;
        assert.ok(portrait.some(frame => frame.equals(image)), 'Unexpected frame before rotation');
    }
});

test('A blocked PIN expires without extending the wait on another submission', t => {
    let now = 0;
    t.mock.method(performance, 'now', () => now);
    const device = createPreviewDevice();
    device.selectScenario('blocked');
    const pin = device.state().delivery.credentials.pin;
    now = 19999;
    assert.deepEqual(device.verifyPin(pin), { status: 429, retryAfterMs: 1 });
    now = 20000;
    assert.equal(device.verifyPin(pin).status, 204);
});

test('Reset and protected scenario changes end previous preview sessions', async t => {
    const preview = await startPreviewServer(t);
    const configured = await selectScenario(preview, 'pin');
    const token = configured.delivery.credentials.token;
    for (const supplied of ['', 'invalid']) {
        const denied = await requestPreview(preview, '/viewer?token=' + supplied);
        assert.equal(denied.status, 303);
        assert.equal(denied.headers.get('location'), '/viewer');
        assert.equal(denied.headers.get('set-cookie'), null);
        assert.equal(denied.headers.get('referrer-policy'), 'no-referrer');
    }
    const exchanged = await requestPreview(preview, '/viewer?token=' + encodeURIComponent(token));
    assert.equal(exchanged.status, 303);
    assert.equal(exchanged.headers.get('location'), '/viewer');
    const cookie = readAccessCookie(exchanged);
    assert.equal(readAccessCookie(await submitPin(preview, configured.delivery.credentials.pin)), cookie);
    assert.equal((await requestPreview(preview, '/jpeg?token=' + encodeURIComponent(token))).status, 200);
    assert.equal((await readStateSnapshot(preview, cookie)).access, 'authorized');
    await previewApi(preview, 'action', { id: 'fail-image-requests', enabled: true });
    for (const route of ['/jpeg', '/mjpeg']) {
        assert.equal((await requestPreview(preview, route)).status, 403, 'Authorization must precede media fault injection');
        assert.equal((await requestPreview(preview, route, { headers: { Cookie: cookie } })).status, 503);
    }
    assert.equal((await readStateSnapshot(preview, cookie)).hasImage, true);
    await previewApi(preview, 'reset', {});
    const rotated = await selectScenario(preview, 'pin');
    assert.equal((await requestPreview(preview, '/jpeg', { headers: { Cookie: cookie } })).status, 403);
    assert.deepEqual(await readStateSnapshot(preview, cookie), { access: 'pin_required' });
    assert.equal((await requestPreview(preview, '/viewer?token=' + encodeURIComponent(token))).headers.get('set-cookie'), null);
    const currentCookie = readAccessCookie(await submitPin(preview, rotated.delivery.credentials.pin));
    const admitted = connectStateClient(preview, currentCookie);
    assert.equal((await admitted.next()).access, 'authorized');
    const stream = await openMediaStream(preview, currentCookie);
    await stream.next();
    await selectScenario(preview, 'blocked');
    await Promise.all([admitted.closed, stream.closed]);
    assert.equal((await requestPreview(preview, '/jpeg', { headers: { Cookie: currentCookie } })).status, 403);
    const denied = connectStateClient(preview, currentCookie);
    const block = await denied.next();
    assert.equal(block.access, 'blocked');
    assert.ok(block.retryAfterMs > 0);
    assert.equal(await denied.closed, 1000);
    const capture = await selectScenario(preview, 'permission_required');
    assert.equal(capture.delivery.access, 'open');
    assert.equal(capture.delivery.blockedRemainingMs, 0);
    const resumed = connectStateClient(preview);
    const pending = await resumed.next();
    assert.equal(pending.access, 'open');
    assert.equal(pending.notice, 'permission_required');
    assert.equal(pending.imageKind, 'logo');
    await selectScenario(preview, 'normal');
    await resumed.transition({ access: 'open', notice: null, imageKind: 'live' });
    await readJpeg(preview);
});

test('MJPEG starts with the admitted frame before following the current selection', async t => {
    const preview = await startPreviewServer(t);
    let now = 0;
    t.mock.method(performance, 'now', () => now);
    // The server's request handler admits frame 0 before this listener advances to frame 1.
    preview.server.once('request', () => { now = 250; });
    const stream = await openMediaStream(preview);
    assert.ok((await stream.next()).equals(portrait[0]), 'Expected the frame selected at admission');
    assert.ok((await stream.next()).equals(portrait[1]), 'Expected the next live frame');
});

test('A static MJPEG part includes its full delimiter before the next repeat', async t => {
    const preview = await startPreviewServer(t);
    const initial = await readJpeg(preview);
    assert.ok(portrait.some(frame => frame.equals(initial)));
    await previewApi(preview, 'action', { id: 'orientation', orientation: 'landscape' });
    const rotated = await readJpeg(preview);
    assert.ok(landscape.some(frame => frame.equals(rotated)));
    await selectScenario(preview, 'stopped');
    await previewApi(preview, 'options', { postStopImage: 'last' });
    assert.deepEqual(await readJpeg(preview), landscape[0]);

    // The server schedules writes with timers but checks its deadline with performance.now().
    t.mock.timers.enable({ apis: ['setTimeout'] });
    let now = 0, response;
    t.mock.method(performance, 'now', () => now);
    preview.server.once('request', (_, outgoing) => { response = outgoing; });
    const stream = await openMediaStream(preview);
    t.mock.timers.tick(0);
    assert.deepEqual(await stream.next(), landscape[0]);
    if (response.writableNeedDrain) await once(response, 'drain');
    // Observe the writer directly so pending reads cannot hide an early repeat.
    const write = t.mock.method(response, 'write');
    now = 999;
    t.mock.timers.tick(999);
    assert.equal(write.mock.callCount(), 0);
    now = 1000;
    t.mock.timers.tick(1);
    assert.ok(write.mock.callCount() > 0);
    assert.deepEqual(await stream.next(), landscape[0]);
});

test('An unchanged state is repeated every two seconds', async t => {
    t.mock.timers.enable({ apis: ['setInterval'] });
    const preview = await startPreviewServer(t);
    let socket;
    preview.server.once('upgrade', (_, connection) => { socket = connection; });
    const client = connectStateClient(preview);
    const initial = await client.next();
    const write = t.mock.method(socket, 'write');
    for (let repeat = 0; repeat < 2; repeat++) {
        write.mock.resetCalls();
        t.mock.timers.tick(1999);
        assert.equal(write.mock.callCount(), 0);
        t.mock.timers.tick(1);
        assert.ok(write.mock.callCount() > 0);
        assert.deepEqual(await client.next(), initial);
    }
});

test('Capture and image availability change on the same state and media connections', async t => {
    const preview = await startPreviewServer(t);
    const configured = await previewApi(preview, 'state');
    const client = connectStateClient(preview);
    const initial = await client.next();
    assert.equal(initial.access, 'open');
    const stream = await openMediaStream(preview);
    await expectLive(stream);

    for (const notice of ['paused', 'stopped']) {
        await selectScenario(preview, notice);
        await client.transition({ notice, imageKind: 'logo', hasImage: true });
        await expectLogo(stream);
        await selectScenario(preview, 'normal');
        await client.transition({ notice: null, imageKind: 'live' });
        await expectLive(stream);
    }

    await previewApi(preview, 'options', { imageAvailable: false });
    await client.transition({ notice: null, imageKind: 'logo', hasImage: true });
    assert.deepEqual(await readJpeg(preview), logo);
    await expectLogo(stream);
    await previewApi(preview, 'options', { imageAvailable: true });
    await client.transition({ notice: null, imageKind: 'live' });
    await expectLive(stream);
    const current = await previewApi(preview, 'state');
    assert.equal(current.delivery.credentials.token, configured.delivery.credentials.token);
    assert.equal(current.connection.clients, 1);
    assert.equal(current.media.activeRequests, 1);
    assert.equal(client.socket.readyState, WebSocket.OPEN);
});

test('Media faults stop MJPEG but leave state live until reset', async t => {
    const preview = await startPreviewServer(t);
    await previewApi(preview, 'appearance', { title: 'Custom title' });
    await previewApi(preview, 'action', { id: 'orientation', orientation: 'landscape' });
    const configured = await previewApi(preview, 'options', { postStopImage: 'last' });
    const client = connectStateClient(preview);
    const initial = await client.next();
    const stream = await openMediaStream(preview);
    await stream.next();
    const fail = () => previewApi(preview, 'action', { id: 'fail-image-requests', enabled: true });
    await fail();
    await stream.closed;
    assert.deepEqual(await readStateSnapshot(preview), initial);
    for (const route of ['/jpeg', '/mjpeg']) {
        const failure = await requestPreview(preview, route);
        assert.equal(failure.status, 503);
        assert.equal(failure.headers.get('retry-after'), '1');
    }
    const selected = await selectScenario(preview, 'paused');
    await client.transition({ notice: 'paused', imageKind: 'retained' });
    assert.equal(selected.media.failRequests, false);
    assert.deepEqual(selected.appearance, configured.appearance);
    assert.deepEqual(selected.options, configured.options);
    assert.equal(selected.delivery.orientation, 'landscape');
    assert.deepEqual(await readJpeg(preview), landscape[0]);
    const retained = await openMediaStream(preview);
    assert.deepEqual(await retained.next(), landscape[0]);
    assert.equal(retained.response.destroyed, false);
    await fail();
    await retained.closed;
    const reset = await previewApi(preview, 'reset', {});
    assert.equal(reset.media.failRequests, false);
    await client.closed;
    await readJpeg(preview);
    const restored = await openMediaStream(preview);
    await expectLive(restored);
});

test('The reset API restores defaults and disconnects current viewers', async t => {
    const preview = await startPreviewServer(t);
    const initial = await previewApi(preview, 'state');
    await previewApi(preview, 'appearance', { title: 'Before reset' });
    await previewApi(preview, 'action', { id: 'orientation', orientation: 'landscape' });
    await previewApi(preview, 'options', { postStopImage: 'last', imageAvailable: false });
    const selected = await selectScenario(preview, 'blocked');
    const cookie = readAccessCookie(await requestPreview(preview, '/viewer?token=' + selected.delivery.credentials.token));
    const client = connectStateClient(preview, cookie);
    assert.equal((await client.next()).access, 'authorized');
    const stream = await openMediaStream(preview, cookie);
    assert.deepEqual(await stream.next(), logo);
    const reset = await previewApi(preview, 'reset', {});
    await Promise.all([client.closed, stream.closed]);
    assert.deepEqual(reset.appearance, initial.appearance);
    assert.deepEqual(reset.options, { postStopImage: 'logo', imageAvailable: true });
    assert.equal(reset.scenario.id, 'normal');
    assert.equal(reset.delivery.access, 'open');
    assert.equal(reset.delivery.orientation, 'portrait');
    assert.equal(reset.delivery.blockedRemainingMs, 0);
});

test('All preview scenarios agree on state, JPEG and MJPEG for each inactive image policy', async t => {
    const preview = await startPreviewServer(t);
    for (const [id, prompt, notice, live] of scenarios) {
        const selected = await selectScenario(preview, id);
        let cookie;
        if (prompt) {
            assert.equal((await readStateSnapshot(preview)).access, prompt);
            cookie = readAccessCookie(await requestPreview(preview, '/viewer?token=' + selected.delivery.credentials.token));
        }
        for (const postStopImage of ['logo', 'last']) for (const imageAvailable of [false, true]) {
            const label = id + ' / ' + postStopImage + ' / available=' + imageAvailable;
            const imageKind = !imageAvailable ? 'logo' : live ? 'live' : postStopImage === 'last' ? 'retained' : 'logo';
            const current = await previewApi(preview, 'options', { postStopImage, imageAvailable });
            assert.equal(current.delivery.imageKind, imageKind, label);
            const snapshot = await readStateSnapshot(preview, cookie);
            assert.deepEqual(snapshot, {
                access: prompt ? 'authorized' : 'open', imageKind, hasImage: true, notice, display: current.appearance
            }, label);
            if (prompt) for (const route of ['/jpeg', '/mjpeg']) {
                assert.equal((await requestPreview(preview, route)).status, 403, label);
            }
            const jpeg = await readJpeg(preview, cookie);
            const stream = await openMediaStream(preview, cookie);
            const multipart = await stream.next();
            stream.close();
            if (imageKind === 'live') {
                assert.ok(portrait.some(frame => frame.equals(jpeg)), label);
                assert.ok(portrait.some(frame => frame.equals(multipart)), label);
            } else {
                assert.deepEqual(jpeg, imageKind === 'logo' ? logo : portrait[0], label);
                assert.deepEqual(multipart, jpeg, label);
            }
        }
    }
});

test('Closing during bind waits for the listener and prevents a new listen', async t => {
    const preview = createPreviewServer({ port: 0, watch: false });
    t.after(() => preview.close());
    const pending = preview.listen();
    const closed = preview.close();
    await Promise.all([assert.rejects(pending, /Preview server is closed/), closed]);
    assert.equal(preview.server.listening, false);
    await assert.rejects(preview.listen(), /Preview server is closed/);
});

test('Concurrent closes release the listener, active WebSocket and streaming response', async t => {
    const preview = await startPreviewServer(t);
    const client = connectStateClient(preview);
    assert.equal((await client.next()).access, 'open');
    const stream = await openMediaStream(preview);
    const image = await stream.next();
    assert.ok(portrait.some(frame => frame.equals(image)));
    assert.equal(client.socket.readyState, WebSocket.OPEN);
    assert.equal(stream.response.destroyed, false);
    await Promise.all([preview.close(), preview.close(), client.closed, stream.closed]);
    assert.equal(preview.server.listening, false);
    await assert.rejects(preview.listen(), /Preview server is closed/);
});
