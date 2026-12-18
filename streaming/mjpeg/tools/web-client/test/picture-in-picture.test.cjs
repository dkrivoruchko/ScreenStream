const assert = require('node:assert/strict');
const { test } = require('node:test');
const { loadTimedViewer, createWebSnapshot } = require('./viewer-test-support.cjs');

function createEventTarget(properties = {}) {
    const listeners = new Map();
    return {
        ...properties,
        addEventListener: (name, callback) => listeners.set(name, callback),
        emit: (name, value = {}) => listeners.get(name)?.(value)
    };
}

function createPlayer(t, { withApplication = false, enabled = true } = {}) {
    const canvases = [], plays = [], entries = [], exits = [], notices = [], dismissals = [];
    const pip = createEventTarget();
    const video = createEventTarget({
        srcObject: null, HAVE_CURRENT_DATA: 2, readyState: 2, pauses: 0,
        pause() { this.pauses += 1; },
        play() { const operation = Promise.withResolvers(); plays.push(operation); return operation.promise; },
        requestPictureInPicture() { const operation = Promise.withResolvers(); entries.push(operation); return operation.promise; }
    });
    class FakeCanvas {
        constructor() {
            this.paints = 0;
            this.lastPaint = null;
            this.track = { stops: 0, stop() { this.stops += 1; } };
            this.stream = { getTracks: () => [this.track] };
            canvases.push(this);
        }
        getContext() {
            return { drawImage: image => {
                if (this.drawError) throw this.drawError;
                this.paints += 1;
                this.lastPaint = image;
            } };
        }
        captureStream() { return this.stream; }
    }
    const document = {
        pictureInPictureEnabled: enabled, pictureInPictureElement: null,
        createElement(name) { assert.equal(name, 'canvas'); return new FakeCanvas(); },
        exitPictureInPicture() { const operation = Promise.withResolvers(); exits.push(operation); return operation.promise; }
    };
    const scripts = withApplication ? ['application', 'picture-in-picture'] : 'picture-in-picture';
    const { createApplication, createPictureInPicture } = loadTimedViewer(t, scripts, {
        document, window: { HTMLCanvasElement: FakeCanvas }, HTMLCanvasElement: FakeCanvas
    });
    const owner = createPictureInPicture(pip, video, {
        notice: value => notices.push(value), dismissNotice: key => dismissals.push(key)
    });
    owner.start();
    if (!withApplication) owner.setImage({ naturalWidth: 640, naturalHeight: 360 });
    t.after(() => owner.stop());
    return { createApplication, owner, pip, video, document, canvases, plays, entries, exits, notices, dismissals,
        click: () => pip.emit('click'),
        metadata: () => video.onloadedmetadata(),
        replaceImage: () => owner.setImage({ naturalWidth: 360, naturalHeight: 640 }) };
}

function assertReleased(player, canvas, pauses = 1) {
    assert.equal(canvas.track.stops, 1);
    assert.equal(player.video.srcObject, null);
    assert.equal(player.video.onloadedmetadata, null);
    assert.equal(player.video.pauses, pauses);
}

async function prepareNativeEntry(player) {
    player.click();
    player.metadata();
    const play = player.plays.at(-1);
    play.resolve();
    await play.promise;
    return player.entries.at(-1);
}

async function activate(player, entry) {
    const pipWindow = {};
    player.document.pictureInPictureElement = player.video;
    entry.resolve(pipWindow);
    await entry.promise;
    return pipWindow;
}

async function requireGesture(player) {
    const entry = await prepareNativeEntry(player);
    entry.reject(Object.assign(new Error('Activation required'), { name: 'NotAllowedError' }));
    await assert.rejects(entry.promise, { name: 'NotAllowedError' });
    assert.deepEqual(player.notices, ['pipReady']);
    assert.equal(player.pip.disabled, false);
    return player.canvases[0];
}

test('Unsupported PiP stays hidden and allocates no canvas for an image', t => {
    const player = createPlayer(t, { enabled: false });
    assert.equal(player.pip.hidden, true);
    player.click();
    assert.equal(player.canvases.length, 0);
    assert.equal(player.video.srcObject, null);
});

for (const method of ['play', 'requestPictureInPicture']) test('A synchronous ' + method + ' exception releases PiP', async t => {
    const player = createPlayer(t);
    player.video[method] = () => { throw new Error(method); };
    player.click();
    player.metadata();
    if (method !== 'play') {
        player.plays[0].resolve();
        await player.plays[0].promise;
    }
    assertReleased(player, player.canvases[0]);
    assert.equal(player.pip.disabled, false);
    assert.deepEqual(player.notices, ['pipError']);
    t.mock.timers.tick(10000);
    assertReleased(player, player.canvases[0]);
    assert.deepEqual(player.notices, ['pipError']);
});

for (const trigger of ['toggle', 'draw error']) test('Active PiP exits once on ' + trigger + ' and blocks re-entry until settled', async t => {
    const player = createPlayer(t);
    const pipWindow = await activate(player, await prepareNativeEntry(player));
    const canvas = player.canvases[0];
    if (trigger === 'toggle') player.click();
    else {
        canvas.drawError = new Error('Cannot paint');
        t.mock.timers.tick(100);
    }
    assertReleased(player, canvas);
    assert.deepEqual(player.notices, trigger === 'toggle' ? [] : ['pipError']);
    assert.equal(player.pip.disabled, true);
    player.click();
    assert.equal(player.exits.length, 1);
    assert.equal(player.canvases.length, 1);
    player.document.pictureInPictureElement = null;
    player.video.emit('leavepictureinpicture', { pictureInPictureWindow: pipWindow });
    assert.equal(player.pip.disabled, true);
    player.exits[0].resolve();
    await player.exits[0].promise;
    assert.equal(player.pip.disabled, false);
    assertReleased(player, canvas);
    player.click();
    assert.equal(player.video.srcObject, player.canvases[1].stream);
});

test('Only the active PiP window can release its stream', async t => {
    const player = createPlayer(t), { video, document, canvases } = player;
    const first = await activate(player, await prepareNativeEntry(player));
    const canvas = canvases[0], paints = canvas.paints;
    t.mock.timers.tick(10001);
    assert.ok(canvas.paints > paints);
    assert.equal(video.srcObject, canvas.stream);
    assert.equal(canvas.track.stops, 0);

    document.pictureInPictureElement = null;
    const leave = pictureInPictureWindow => video.emit('leavepictureinpicture', { pictureInPictureWindow });
    leave(first);
    leave(first);
    assertReleased(player, canvas);
    const stoppedAt = canvas.paints;
    const second = await activate(player, await prepareNativeEntry(player));
    document.pictureInPictureElement = null;
    leave(first);
    t.mock.timers.tick(100);
    assert.equal(canvas.paints, stoppedAt);
    assert.equal(video.srcObject, canvases[1].stream);
    assert.equal(canvases[1].track.stops, 0);
    leave(second);
    assertReleased(player, canvases[1], 2);
    assert.deepEqual(player.notices, []);
    assert.equal(player.exits.length, 0);
});

test('PiP displays the previous frame until a rotated retained frame replaces it', async t => {
    const player = createPlayer(t, { withApplication: true });
    let mediaRequest;
    const app = player.createApplication({
        clock: { now: () => Date.now(), setTimeout, clearTimeout },
        connection: { retry() {} },
        media: { apply: request => { mediaRequest = request; } },
        access: { render() {} },
        presentation: { configure() {}, render() {}, setFrame: player.owner.setImage, revokeFrame: () => player.owner.setImage(null) }
    });
    const live = { naturalWidth: 640, naturalHeight: 360 };
    const retained = { naturalWidth: 360, naturalHeight: 640 };
    app.start();
    app.snapshot(createWebSnapshot());
    app.frame(live, 640, 360);
    await activate(player, await prepareNativeEntry(player));
    const canvas = player.canvases[0];
    app.snapshot(createWebSnapshot({ imageKind: 'retained', notice: 'stopped' }));
    assert.equal(mediaRequest.eligible, true);
    assert.equal(mediaRequest.imageKind, 'retained');
    const paints = canvas.paints;
    t.mock.timers.tick(100);
    assert.ok(canvas.paints > paints);
    assert.equal(canvas.lastPaint, live);

    app.frame(retained, 360, 640);
    t.mock.timers.tick(100);
    assert.equal(canvas.lastPaint, retained);
    assert.deepEqual([canvas.width, canvas.height], [360, 640]);
    assert.equal(player.video.srcObject, canvas.stream);
    assert.equal(player.entries.length, 1);
    assert.equal(player.exits.length, 0);
    app.snapshot(createWebSnapshot({ imageKind: 'logo', notice: 'stopped' }));
    assertReleased(player, canvas);
    assert.equal(player.exits.length, 1);
    player.document.pictureInPictureElement = null;
    player.exits[0].resolve();
    await player.exits[0].promise;
});

test('The second gesture reuses a prepared stream when the frame is ready', async t => {
    const player = createPlayer(t), canvas = await requireGesture(player);
    t.mock.timers.tick(29999);
    player.video.readyState = 1;
    player.click();
    assert.equal(player.entries.length, 1);
    assert.deepEqual(player.dismissals, []);
    player.video.readyState = 2;
    player.click();
    assert.equal(player.entries.length, 2);
    assert.deepEqual(player.dismissals, ['pipReady']);
    assert.equal(player.canvases.length, 1);
    assert.equal(player.plays.length, 1);
    assert.equal(player.pip.disabled, true);
    t.mock.timers.tick(2);
    assert.equal(player.video.srcObject, canvas.stream);
    const pipWindow = await activate(player, player.entries[1]);
    assert.equal(player.exits.length, 0);
    const paints = canvas.paints;
    t.mock.timers.tick(30000);
    assert.ok(canvas.paints > paints);
    assert.equal(canvas.track.stops, 0);
    assert.equal(player.video.srcObject, canvas.stream);
    assert.equal(player.pip.disabled, false);
    assert.deepEqual(player.notices, ['pipReady']);
    player.document.pictureInPictureElement = null;
    player.video.emit('leavepictureinpicture', { pictureInPictureWindow: pipWindow });
    assertReleased(player, canvas);
});

test('A stalled PiP retry expires ten seconds after the second gesture', async t => {
    const player = createPlayer(t), canvas = await requireGesture(player);
    t.mock.timers.tick(1000);
    player.click();
    t.mock.timers.tick(9999);
    assert.equal(player.video.srcObject, canvas.stream);
    t.mock.timers.tick(1);
    assertReleased(player, canvas);
    assert.deepEqual(player.notices, ['pipReady', 'pipError']);
    assert.equal(player.pip.disabled, true);
    player.entries[1].reject(new Error('Late retry'));
    await assert.rejects(player.entries[1].promise);
    assert.equal(player.pip.disabled, false);
    assert.deepEqual(player.notices, ['pipReady', 'pipError']);
});

test('Unused readiness releases the prepared stream after 30 seconds', async t => {
    const player = createPlayer(t), canvas = await requireGesture(player);
    t.mock.timers.tick(29999);
    assert.equal(player.video.srcObject, canvas.stream);
    t.mock.timers.tick(1);
    assertReleased(player, canvas);
    const paints = canvas.paints;
    t.mock.timers.tick(30000);
    assert.equal(canvas.paints, paints);
    assert.deepEqual(player.notices, ['pipReady']);
    player.click();
    assert.equal(player.video.srcObject, player.canvases[1].stream);
});

test('A rejected play releases the stream before native entry and permits retry', async t => {
    const player = createPlayer(t);
    player.click();
    player.metadata();
    const play = player.plays[0];
    play.reject(new Error('Playback failed'));
    await assert.rejects(play.promise, /Playback failed/);
    assert.deepEqual(player.notices, ['pipError']);
    assertReleased(player, player.canvases[0]);
    assert.equal(player.entries.length, 0);
    player.click();
    assert.equal(player.video.srcObject, player.canvases[1].stream);
});

test('An entry error releases the track and allows a fresh attempt', async t => {
    const player = createPlayer(t), entry = await prepareNativeEntry(player);
    entry.reject(new Error('Entry failed'));
    await assert.rejects(entry.promise);
    assert.deepEqual(player.notices, ['pipError']);
    assertReleased(player, player.canvases[0]);
    player.click();
    assert.equal(player.video.srcObject, player.canvases[1].stream);
});

for (const phase of ['metadata', 'play', 'entry']) test('The preparation deadline covers pending ' + phase, async t => {
    const player = createPlayer(t);
    player.click();
    const canvas = player.canvases[0], metadata = player.video.onloadedmetadata;
    t.mock.timers.tick(5000);
    if (phase !== 'metadata') player.metadata();
    if (phase === 'entry') {
        player.plays[0].resolve();
        await player.plays[0].promise;
    }
    t.mock.timers.tick(4999);
    assert.equal(player.video.srcObject, canvas.stream);
    t.mock.timers.tick(1);
    assertReleased(player, canvas);
    const paints = canvas.paints;
    if (phase === 'entry') {
        assert.equal(player.pip.disabled, true);
        player.entries[0].reject(new Error('Late entry'));
        await assert.rejects(player.entries[0].promise);
    } else if (phase === 'play') {
        player.plays[0].resolve();
        await player.plays[0].promise;
        assert.equal(player.entries.length, 0);
    } else {
        metadata();
        assert.equal(player.plays.length, 0);
    }
    t.mock.timers.tick(100);
    assert.equal(canvas.paints, paints);
    assert.equal(player.pip.disabled, false);
    assert.deepEqual(player.notices, ['pipError']);
});

for (const outcome of ['resolve', 'reject']) test('Revocation ignores a late play ' + outcome, async t => {
    const player = createPlayer(t);
    player.click();
    const canvas = player.canvases[0];
    player.metadata();
    player.owner.setImage(null);
    assertReleased(player, canvas);
    assert.equal(player.pip.disabled, true);
    const paints = canvas.paints;
    const play = player.plays[0];
    play[outcome]();
    await play.promise.catch(() => {});
    t.mock.timers.tick(30000);
    assert.equal(canvas.paints, paints);
    assert.equal(player.entries.length, 0);
    assert.deepEqual(player.notices, []);
    assertReleased(player, canvas);
    player.replaceImage();
    player.click();
    assert.equal(player.video.srcObject, player.canvases[1].stream);
});

test('A late successful entry exits before another attempt can start', async t => {
    const player = createPlayer(t), entry = await prepareNativeEntry(player);
    const canvas = player.canvases[0];
    player.owner.stop();
    assertReleased(player, canvas);
    player.replaceImage();
    player.click();
    assert.equal(player.canvases.length, 1);
    assert.equal(player.pip.disabled, true);
    await activate(player, entry);
    assert.equal(player.exits.length, 1);
    assertReleased(player, canvas);
    player.click();
    assert.equal(player.canvases.length, 1);
    assert.equal(player.pip.disabled, true);
    player.document.pictureInPictureElement = null;
    player.exits[0].resolve();
    await player.exits[0].promise;
    assert.equal(player.pip.disabled, false);
    player.click();
    assert.equal(player.video.srcObject, player.canvases[1].stream);
    assert.equal(player.entries.length, 1);
    assert.deepEqual(player.notices, []);
});
