const assert = require('node:assert/strict');
const { test } = require('node:test');
const { loadTimedViewer, createWebSnapshot } = require('./viewer-test-support.cjs');

function connectViewer(t, integrated = false) {
    const sockets = [], requests = [], states = [], snapshots = [], pins = [];
    const models = [], media = [], frames = [], menuClosures = [];
    const document = { hidden: false };
    class FakeWebSocket {
        static OPEN = 1;
        constructor(url) { this.url = url; this.readyState = 0; this.closes = 0; sockets.push(this); }
        close() { this.closes += 1; this.readyState = 3; }
        message(value) { this.data(JSON.stringify(value)); }
        data(value) { this.readyState = FakeWebSocket.OPEN; this.onmessage({ data: value }); }
    }
    class FakeXmlHttpRequest {
        constructor() { this.headers = {}; requests.push(this); }
        open(method, url, async) { Object.assign(this, { method, url, async }); }
        setRequestHeader(key, value) { this.headers[key] = value; }
        send(body) { this.body = body; }
        abort() { this.aborted = true; }
        getResponseHeader(name) { return name.toLowerCase() === 'retry-after' ? this.retryAfter ?? null : null; }
        load(status, retryAfter) { Object.assign(this, { status, retryAfter }); this.onload(); }
    }
    const context = loadTimedViewer(t, integrated ? ['connection', 'application'] : 'connection', {
        window: { WebSocket: FakeWebSocket }, WebSocket: FakeWebSocket, XMLHttpRequest: FakeXmlHttpRequest,
        location: { protocol: 'http:', host: '[::1]:8765' }, document
    });
    let app;
    const client = context.createConnection({
        state: value => { states.push(value); if (app) app.connectionState(value); },
        snapshot: value => { snapshots.push(value); if (app) app.snapshot(value); },
        pin: value => { pins.push(value); if (app) app.pinResult(value); }
    });
    if (integrated) app = context.createApplication({
        connection: client,
        clock: { now: () => Date.now(), setTimeout, clearTimeout },
        media: { apply: (value, refresh) => media.push({ value, refresh }), pause() {}, resume() {} },
        access: { render() {}, resume() {} },
        presentation: {
            render: value => models.push(value), configure() {}, revokeFrame: () => frames.push(null),
            setFrame: image => frames.push(image), accessDenied() {}, closeMenu: focus => menuClosures.push(focus),
            pause() {}, resume() {}, activity() {}
        }
    });
    t.after(() => client.pause());
    return { client, app, sockets, requests, states, snapshots, pins, models, media, frames, menuClosures, document, context,
        socket: () => sockets.at(-1), request: () => requests.at(-1) };
}

test('The page protocol selects ws or wss and a missing API stops reconnects', t => {
    const viewer = connectViewer(t);
    viewer.client.retry();
    assert.equal(viewer.socket().url, 'ws://[::1]:8765/ws');
    viewer.socket().readyState = 1;
    assert.equal(viewer.client.healthy(), false);
    viewer.context.location.protocol = 'https:';
    viewer.client.retry();
    assert.equal(viewer.socket().url, 'wss://[::1]:8765/ws');
    assert.equal(viewer.sockets[0].closes, 1);
    viewer.context.window.WebSocket = undefined;
    viewer.client.retry();
    assert.equal(viewer.states.at(-1), 'unsupported');
    viewer.context.window.WebSocket = viewer.context.WebSocket;
    t.mock.timers.tick(10001);
    assert.equal(viewer.sockets.length, 2);
});

test('A socket construction error follows reconnect backoff', t => {
    const viewer = connectViewer(t);
    const WebSocket = viewer.context.WebSocket;
    viewer.context.window.WebSocket = viewer.context.WebSocket = class {
        constructor() { throw new Error('Socket unavailable'); }
    };
    viewer.client.retry();
    assert.equal(viewer.states.at(-1), 'reconnecting');
    assert.equal(viewer.sockets.length, 0);
    viewer.context.window.WebSocket = viewer.context.WebSocket = WebSocket;
    t.mock.timers.tick(0);
    assert.equal(viewer.sockets.length, 1);
    viewer.socket().message(createWebSnapshot());
    assert.equal(viewer.client.healthy(), true);
});

test('Snapshots preserve supported states, extensions and display text', t => {
    const viewer = connectViewer(t);
    const accepted = [
        createWebSnapshot(), createWebSnapshot({ access: 'authorized', extra: 'future' }),
        createWebSnapshot({ imageKind: 'none' }), createWebSnapshot({ imageKind: 'logo' }),
        ...['permission_required', 'stopped', 'paused', 'failed'].map(notice => createWebSnapshot({ imageKind: 'retained', notice }))
    ];
    const appearance = createWebSnapshot();
    appearance.display.background = 'not a color';
    appearance.display.titleLayout = { position: 'bottom', presentation: 'bar', autoHide: false, extra: true };
    accepted.push(appearance);
    for (const value of accepted) {
        viewer.client.retry();
        const before = viewer.snapshots.length;
        viewer.socket().message(value);
        assert.equal(viewer.snapshots.length, before + 1);
        assert.deepEqual(structuredClone(viewer.snapshots.at(-1)), value);
        assert.equal(viewer.client.healthy(), true);
    }
    for (const value of [{ access: 'pin_required', extra: true }, { access: 'blocked' }, { access: 'blocked', retryAfterMs: 'bad' }]) {
        viewer.client.retry();
        const before = viewer.snapshots.length;
        viewer.socket().message(value);
        assert.deepEqual(structuredClone(viewer.snapshots.slice(before)), [value]);
        assert.equal(viewer.socket().closes, 1);
    }
});

test('An invalid state reconnects without publishing a partial snapshot', t => {
    const viewer = connectViewer(t);
    const invalid = new Map([['syntax', '{'], ['null', 'null'], ['array', '[]'], ['number', '42']]);
    for (const [field, replacement] of [
        ['access', undefined], ['access', 'future'], ['hasImage', 'true'], ['hasImage', false],
        ['imageKind', 'none'], ['imageKind', 'future'], ['notice', undefined], ['notice', 'future'],
        ['display', undefined], ['display.title', null], ['display.background', 1], ['display.titleEnabled', 1],
        ['display.titleLayout', undefined], ['display.controlsLayout.position', 'left'],
        ['display.titleLayout.presentation', 'future'], ['display.controlsLayout.autoHide', 'true']
    ]) {
        const snapshot = createWebSnapshot();
        const parts = field.split('.'), key = parts.pop();
        const target = parts.reduce((parent, name) => parent[name], snapshot);
        target[key] = replacement;
        invalid.set(field + '=' + replacement, JSON.stringify(snapshot));
    }
    for (const [reason, data] of invalid) {
        viewer.client.retry();
        const socket = viewer.socket();
        const lateClose = socket.onclose;
        const attempts = viewer.sockets.length;
        socket.data(data);
        lateClose();
        assert.equal(viewer.snapshots.length, 0, reason);
        assert.equal(socket.closes, 1, reason);
        assert.equal(viewer.states.at(-1), 'reconnecting', reason);
        t.mock.timers.tick(0);
        assert.equal(viewer.sockets.length, attempts + 1, reason);
    }
    viewer.socket().message(createWebSnapshot());
    assert.equal(viewer.client.healthy(), true);
});

test('An accepted snapshot resets the capped reconnect delay', t => {
    const viewer = connectViewer(t);
    viewer.client.retry();
    t.mock.timers.tick(9999);
    assert.equal(viewer.sockets.length, 1);
    t.mock.timers.tick(1);
    t.mock.timers.tick(0);
    assert.equal(viewer.sockets.length, 2);
    for (const delayMs of [1000, 2000, 4000, 5000, 5000]) {
        const count = viewer.sockets.length;
        viewer.socket().onerror();
        t.mock.timers.tick(delayMs - 1);
        assert.equal(viewer.sockets.length, count);
        t.mock.timers.tick(1);
        assert.equal(viewer.sockets.length, count + 1);
    }
    viewer.socket().message(createWebSnapshot());
    const count = viewer.sockets.length;
    viewer.socket().onclose();
    t.mock.timers.tick(0);
    assert.equal(viewer.sockets.length, count + 1);
});

test('A hidden socket that lost liveness reconnects on visibility return', t => {
    const viewer = connectViewer(t, true);
    viewer.app.start();
    viewer.socket().message(createWebSnapshot());
    t.mock.timers.tick(4999);
    assert.equal(viewer.client.healthy(), true);
    viewer.socket().message(createWebSnapshot());
    t.mock.timers.tick(4999);
    assert.equal(viewer.sockets.length, 1);
    t.mock.timers.tick(1);
    t.mock.timers.tick(0);
    assert.equal(viewer.sockets.length, 2);
    assert.equal(viewer.client.healthy(), false);
    viewer.socket().message(createWebSnapshot());
    viewer.document.hidden = true;
    viewer.app.visibility(true);
    t.mock.timers.tick(5000);
    assert.equal(viewer.sockets.length, 2);
    assert.equal(viewer.client.healthy(), false);
    viewer.document.hidden = false;
    viewer.app.visibility(false);
    assert.equal(viewer.sockets.length, 3);
});

for (const elapsed of [1000, 5000]) test('A clock rollback cannot mask a stale socket after ' + elapsed + ' ms hidden', t => {
    const viewer = connectViewer(t, true);
    viewer.app.start();
    viewer.socket().message(createWebSnapshot());
    viewer.document.hidden = true;
    viewer.app.visibility(true);
    // Adjust wall time independently of timer progress. At 5 s the apparent age is only 3 s.
    viewer.context.Date = { now: () => Date.now() - 2000 };
    t.mock.timers.tick(elapsed);
    assert.equal(viewer.sockets.length, 1);
    assert.equal(viewer.client.healthy(), false);
    viewer.document.hidden = false;
    viewer.app.visibility(false);
    assert.equal(viewer.sockets.length, 2);
    viewer.socket().message(createWebSnapshot());
    assert.equal(viewer.client.healthy(), true);
});

test('A delayed watchdog cannot keep an old snapshot healthy and a new snapshot restores health', t => {
    const viewer = connectViewer(t);
    viewer.client.retry();
    viewer.socket().message(createWebSnapshot());
    viewer.context.Date = { now: () => Date.now() + 5000 };
    assert.equal(viewer.client.healthy(), false);
    viewer.socket().message(createWebSnapshot());
    assert.equal(viewer.client.healthy(), true);
    assert.equal(viewer.sockets.length, 1);
});

test('Hidden or paused pages suspend scheduled admission checks', t => {
    const viewer = connectViewer(t);
    for (const [value, delayMs] of [
        [{ access: 'pin_required' }, 5000], [{ access: 'blocked', retryAfterMs: 1200 }, 1200],
        [{ access: 'blocked', retryAfterMs: 0 }, 100], [{ access: 'blocked', retryAfterMs: 9000 }, 5000],
        [{ access: 'blocked', retryAfterMs: 'bad' }, 5000]
    ]) {
        viewer.client.retry();
        viewer.socket().message(value);
        const count = viewer.sockets.length;
        t.mock.timers.tick(delayMs - 1);
        assert.equal(viewer.sockets.length, count);
        t.mock.timers.tick(1);
        assert.equal(viewer.sockets.length, count + 1);
    }
    viewer.socket().message({ access: 'pin_required' });
    viewer.document.hidden = true;
    const count = viewer.sockets.length;
    t.mock.timers.tick(5000);
    t.mock.timers.tick(5000);
    assert.equal(viewer.sockets.length, count);
    viewer.document.hidden = false;
    viewer.client.retry();
    assert.equal(viewer.sockets.length, count + 1);
    viewer.socket().message({ access: 'pin_required' });
    viewer.client.pause();
    t.mock.timers.tick(10000);
    assert.equal(viewer.sockets.length, count + 1);
});

test('Only one complete ASCII PIN is sent and leading zeros survive', t => {
    const viewer = connectViewer(t);
    viewer.client.retry();
    viewer.socket().message({ access: 'pin_required' });
    for (const invalid of ['', '12345', '1234567', '１２３４５６', '12345a']) {
        const before = viewer.pins.length;
        viewer.client.submitPin(invalid);
        assert.deepEqual(viewer.pins.slice(before), ['pinInvalid']);
        assert.equal(viewer.requests.length, 0);
    }
    viewer.client.submitPin('012345');
    const request = viewer.request();
    assert.equal(request.method, 'POST');
    assert.equal(request.url, '/pin');
    assert.equal(request.async, true);
    assert.equal(request.headers['Content-Type'], 'application/x-www-form-urlencoded');
    assert.equal(request.body, 'pin=012345');
    assert.equal(request.timeout, 10000);
    assert.equal(viewer.pins.at(-1), 'pinSending');
    viewer.client.submitPin('654321');
    assert.equal(viewer.requests.length, 1);
    request.load(403);
    assert.equal(viewer.pins.at(-1), 'pinWrong');
});

test('Server errors, network errors and timeouts each reopen PIN submission', t => {
    const viewer = connectViewer(t);
    viewer.client.retry();
    for (const [status, event] of [[500, 'onload'], [0, 'onerror'], [0, 'ontimeout']]) {
        viewer.socket().message({ access: 'pin_required' });
        const attempts = viewer.sockets.length;
        const before = viewer.pins.length;
        viewer.client.submitPin('012345');
        viewer.request().status = status;
        viewer.request()[event]();
        assert.deepEqual(viewer.pins.slice(before), ['pinSending', 'pinNetwork'], event);
        t.mock.timers.tick(4999);
        assert.equal(viewer.sockets.length, attempts, event);
        t.mock.timers.tick(1);
        assert.equal(viewer.sockets.length, attempts + 1, event);
    }
});

test('Retry-After sets the block duration with a one-second fallback', t => {
    const viewer = connectViewer(t);
    for (const [header, milliseconds] of [['12', 12000], [undefined, 1000], ['bad', 1000], ['0', 1000], ['-2', 1000]]) {
        viewer.client.submitPin('012345');
        const before = viewer.snapshots.length;
        viewer.request().load(429, header);
        assert.deepEqual(structuredClone(viewer.snapshots.slice(before)), [{ access: 'blocked', retryAfterMs: milliseconds }]);
    }
});

test('Late socket and request events cannot replace the current PIN result', t => {
    const viewer = connectViewer(t);
    viewer.client.retry();
    const socket = viewer.socket(), oldMessage = socket.onmessage, oldError = socket.onerror;
    viewer.client.submitPin('012345');
    const request = viewer.request(), lateLoad = request.onload, lateError = request.onerror;
    oldMessage({ data: JSON.stringify({ access: 'blocked', retryAfterMs: 9000 }) });
    oldError();
    assert.equal(viewer.snapshots.length, 0);
    assert.equal(viewer.states.at(-1), 'connecting');
    assert.equal(socket.closes, 1);
    viewer.client.pause();
    assert.equal(request.aborted, true);
    request.status = 204;
    lateLoad();
    lateError();
    t.mock.timers.tick(20000);
    assert.equal(viewer.sockets.length, 1);
    assert.equal(viewer.pins.at(-1), 'pinSending');
    viewer.client.retry();
    viewer.client.submitPin('012345');
    assert.equal(viewer.requests.length, 2);
    lateLoad();
    assert.equal(viewer.pins.at(-1), 'pinSending');
    viewer.request().load(403);
    assert.equal(viewer.pins.at(-1), 'pinWrong');
});

test('After PIN success only a new socket snapshot admits frames', t => {
    const viewer = connectViewer(t, true), image = {};
    viewer.app.start();
    viewer.socket().message({ access: 'pin_required' });
    viewer.app.submitPin('012345');
    viewer.request().load(403);
    assert.equal(viewer.models.at(-1).pin.result.key, 'pinWrong');
    const beforeProbe = viewer.sockets.length;
    t.mock.timers.tick(4999);
    assert.equal(viewer.sockets.length, beforeProbe);
    t.mock.timers.tick(1);
    assert.equal(viewer.sockets.length, beforeProbe + 1);
    viewer.socket().message({ access: 'pin_required' });
    assert.equal(viewer.models.at(-1).pin.result.key, 'pinWrong');
    viewer.app.submitPin('012345');
    const attempts = viewer.sockets.length;
    t.mock.timers.tick(5000);
    assert.equal(viewer.sockets.length, attempts);
    viewer.request().load(204);
    assert.equal(viewer.pins.at(-1), 'success');
    assert.equal(viewer.sockets.length, attempts + 1);
    assert.equal(viewer.states.at(-1), 'connecting');
    assert.equal(viewer.client.healthy(), false);
    assert.equal(viewer.media.at(-1).value.eligible, false);
    viewer.app.frame(image, 640, 360);
    assert.equal(viewer.frames.at(-1), null);
    viewer.socket().message(createWebSnapshot({ access: 'authorized' }));
    assert.equal(viewer.media.at(-1).value.eligible, true);
    viewer.app.frame(image, 640, 360);
    viewer.app.mediaState('viewing');
    viewer.socket().onclose();
    assert.equal(viewer.frames.at(-1), image);
    t.mock.timers.tick(0);
    viewer.socket().message(createWebSnapshot({ access: 'authorized' }));
    assert.equal(viewer.media.at(-1).refresh, true);
    viewer.socket().message(createWebSnapshot({ access: 'authorized' }));
    assert.equal(viewer.media.at(-1).refresh, false);
    viewer.socket().message({ access: 'pin_required' });
    assert.equal(viewer.frames.at(-1), null);
    assert.equal(viewer.media.at(-1).value.eligible, false);
});

test('Retry during a PIN request keeps it single-flight and a hidden completion waits for visibility', t => {
    const viewer = connectViewer(t, true), { app, document, sockets, requests, models } = viewer;
    app.start();
    viewer.socket().message({ access: 'pin_required' });
    app.submitPin('012345');
    app.retry();
    app.submitPin('012345');
    t.mock.timers.tick(5000);
    assert.equal(sockets.length, 1);
    assert.equal(requests.length, 1);
    assert.equal(requests[0].aborted, undefined);
    assert.equal(models.at(-1).pin.result.key, 'pinSending');
    document.hidden = true;
    app.visibility(true);
    requests[0].load(204);
    t.mock.timers.tick(5000);
    assert.equal(sockets.length, 1);
    assert.equal(models.at(-1).pin.visible, false);
    assert.equal(viewer.media.at(-1).value.eligible, false);
    document.hidden = false;
    app.visibility(false);
    assert.equal(sockets.length, 2);
    assert.equal(viewer.media.at(-1).value.eligible, false);
    viewer.socket().message(createWebSnapshot({ access: 'authorized' }));
    assert.equal(viewer.media.at(-1).value.eligible, true);
});

test('Manual Retry keeps the frame and refreshes an unchanged snapshot once', t => {
    const viewer = connectViewer(t, true), frame = {};
    viewer.app.start();
    const snapshot = createWebSnapshot();
    viewer.socket().message(snapshot);
    viewer.app.selectMethod('jpeg');
    viewer.app.frame(frame, 640, 360);
    const previous = viewer.socket(), before = viewer.media.length;
    viewer.app.retry();
    assert.deepEqual(viewer.menuClosures, [false]);
    assert.equal(previous.closes, 1);
    assert.equal(viewer.models.at(-1).connection, 'connecting');
    assert.equal(viewer.media.length, before);
    assert.equal(viewer.frames.at(-1), frame);
    viewer.socket().message(snapshot);
    viewer.socket().message(snapshot);
    assert.deepEqual(viewer.media.slice(before).map(({ value, refresh }) => [value.method, refresh]),
        [['jpeg', true], ['jpeg', false]]);
    assert.equal(viewer.frames.at(-1), frame);
});
