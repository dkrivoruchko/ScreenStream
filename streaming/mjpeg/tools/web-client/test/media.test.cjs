const assert = require('node:assert/strict');
const { test } = require('node:test');
const { loadTimedViewer } = require('./viewer-test-support.cjs');

function createStage(t) {
    const images = [], frames = [], states = [];
    class FakeImage {
        constructor() {
            this.naturalWidth = this.naturalHeight = this.decodes = 0;
            this.complete = false;
            this.style = {};
            this.attributes = {};
            this.decoding = Promise.withResolvers();
            images.push(this);
        }
        setAttribute(key, value) { this.attributes[key] = value; }
        removeAttribute(key) { delete this.attributes[key]; if (key === 'src') this.src = ''; }
        decode() { this.decodes += 1; return this.decoding.promise; }
        async finishDecode() {
            this.decoding.resolve();
            await this.decoding.promise;
        }
        async displayJpeg() {
            this.load();
            await this.finishDecode();
        }
        load(width = 640, height = 360, complete = true) {
            Object.assign(this, { naturalWidth: width, naturalHeight: height, complete });
            this.onload();
        }
    }
    const stage = {
        children: [],
        appendChild(image) { this.children.push(image); image.parentNode = this; },
        removeChild(image) {
            const index = this.children.indexOf(image);
            assert.notEqual(index, -1, 'Image is not a child of the stage');
            this.children.splice(index, 1);
            image.parentNode = null;
        }
    };
    const { createMedia } = loadTimedViewer(t, 'media', { Image: FakeImage });
    const player = createMedia(stage, 'Screen image', {
        image: (image, width, height) => frames.push({ image, width, height }), state: value => states.push(value)
    });
    t.after(() => player.pause());
    return { pause: player.pause, resume: player.resume, images, frames, stage,
        image: () => images.at(-1), frame: () => frames.at(-1), state: () => states.at(-1),
        apply: (value = {}, refresh = false) => player.apply({ eligible: true, imageKind: 'live', method: 'mjpeg', ...value }, refresh) };
}

function assertCandidate(image) {
    assert.equal(image.style.visibility, 'hidden');
    assert.equal(image.alt, '');
    assert.equal(image.attributes['aria-hidden'], 'true');
}

function assertDisplayed(image) {
    assert.equal(image.style.visibility, 'visible');
    assert.equal(image.alt, 'Screen image');
    assert.equal(Object.hasOwn(image.attributes, 'aria-hidden'), false);
}

test('MJPEG keeps its first usable frame until a replacement succeeds', t => {
    const media = createStage(t);
    media.apply();
    const first = media.image();
    assert.match(first.src, /^\/mjpeg\?requestSequence=\d+$/);
    assertCandidate(first);
    first.load(0, 360);
    first.load(640, 0);
    assert.equal(media.frames.length, 0);
    assertCandidate(first);
    first.load(640, 360, false);
    assert.equal(media.frame().image, first);
    assertDisplayed(first);
    assert.equal(media.state(), 'viewing');
    const lateError = first.onerror;
    media.apply({}, true);
    const failed = media.image();
    assert.equal(media.stage.children.length, 2);
    failed.onerror();
    assert.equal(media.frame().image, first);
    assert.equal(first.parentNode, media.stage);
    assert.equal(failed.src, '');
    assert.equal(media.state(), 'retrying');
    t.mock.timers.tick(0);
    const replacement = media.image();
    assertCandidate(replacement);
    replacement.load(360, 640);
    assert.equal(media.frame().image, replacement);
    assertDisplayed(replacement);
    assert.equal(media.frame().width, 360);
    assert.equal(media.frame().height, 640);
    assert.equal(first.src, '');
    assert.equal(first.parentNode, null);
    assert.equal(media.stage.children.length, 1);
    const attempts = media.images.length;
    lateError();
    t.mock.timers.tick(0);
    assert.equal(media.frame().image, replacement);
    assert.equal(media.state(), 'viewing');
    assert.equal(media.images.length, attempts);
});

test('Live JPEG starts one request 30 ms after decoding', async t => {
    const media = createStage(t);
    media.apply({ method: 'jpeg' });
    const first = media.image();
    assert.match(first.src, /^\/jpeg\?requestSequence=\d+$/);
    assertCandidate(first);
    first.load(640, 360, false);
    assert.equal(first.decodes, 0);
    first.load();
    first.onload();
    assert.equal(first.decodes, 1);
    assert.equal(media.images.length, 1);
    assert.equal(media.frames.length, 0);
    t.mock.timers.tick(1000);
    assert.equal(media.images.length, 1);
    assert.equal(media.frames.length, 0);
    assertCandidate(first);
    await first.finishDecode();
    assert.equal(media.frame().image, first);
    assertDisplayed(first);
    media.resume();
    assert.equal(media.images.length, 1);
    assert.equal(media.stage.children.length, 1);
    t.mock.timers.tick(29);
    assert.equal(media.images.length, 1);
    t.mock.timers.tick(1);
    assert.equal(media.images.length, 2);
    assert.equal(media.stage.children.length, 2);
    const second = media.image();
    assertCandidate(second);
    assert.match(second.src, /^\/jpeg\?requestSequence=\d+$/);
    assert.notEqual(second.src, first.src);
    second.load();
    assert.equal(media.frame().image, first);
    await second.finishDecode();
    assert.equal(media.frame().image, second);
    assertDisplayed(second);
    assert.equal(first.src, '');
    assert.deepEqual(media.stage.children, [second]);
});

for (const [action, change, method, keepsFrame] of [
    ['Pause', media => { media.pause(); media.resume(); }, 'jpeg', false],
    ['Revocation', media => { media.apply({ eligible: false }); media.apply({ method: 'jpeg' }); }, 'jpeg', false],
    ['Method switch', media => media.apply(), 'mjpeg', true],
    ['Refresh', media => media.apply({ method: 'jpeg' }, true), 'jpeg', true]
]) test(action + ' cancels pending JPEG polling', async t => {
    const media = createStage(t);
    media.apply({ method: 'jpeg' });
    const displayed = media.image();
    await displayed.displayJpeg();
    t.mock.timers.tick(15);
    change(media);
    const replacement = media.image();
    assert.equal(media.images.length, 2);
    assert.ok(replacement.src.startsWith('/' + method + '?'));
    assert.equal(media.frame().image, keepsFrame ? displayed : null);
    t.mock.timers.tick(45);
    assert.equal(media.image(), replacement);
    assert.equal(media.images.length, 2);
    assert.notEqual(replacement.src, '');
});

test('A late JPEG decode after refresh cannot schedule another poll', async t => {
    const media = createStage(t);
    media.apply({ method: 'jpeg' });
    const stale = media.image();
    stale.load();
    media.apply({ method: 'jpeg' }, true);
    const replacement = media.image();
    await stale.finishDecode();
    t.mock.timers.tick(30);
    assert.equal(media.images.length, 2);
    assert.equal(media.frames.length, 0);
    await replacement.displayJpeg();
    assert.equal(media.frame().image, replacement);
    t.mock.timers.tick(30);
    assert.equal(media.images.length, 3);
});

for (const outcome of ['success', 'failure']) test('Late JPEG ' + outcome + ' cannot replace a newer MJPEG frame', async t => {
    const media = createStage(t);
    media.apply({ method: 'jpeg' });
    const stale = media.image(), lateLoad = stale.onload, lateError = stale.onerror;
    stale.load();
    media.apply();
    const current = media.image();
    current.load(360, 640);
    if (outcome === 'success') await stale.finishDecode();
    else {
        stale.decoding.reject(new Error('Late decode'));
        await assert.rejects(stale.decoding.promise);
    }
    lateLoad();
    lateError();
    t.mock.timers.tick(30);
    assert.equal(media.state(), 'viewing');
    assert.equal(media.frame().image, current);
    assert.equal(media.frames.length, 1);
    assert.equal(media.images.length, 2);
    assert.equal(stale.src, '');
    assert.equal(stale.parentNode, null);
});

test('Switching to live cancels the 500 ms retained JPEG wait', async t => {
    const media = createStage(t);
    media.apply({ method: 'jpeg', imageKind: 'retained' });
    const first = media.image();
    await first.displayJpeg();
    assert.equal(media.images.length, 1);
    t.mock.timers.tick(499);
    assert.equal(media.images.length, 1);
    t.mock.timers.tick(1);
    assert.equal(media.images.length, 2);
    const second = media.image();
    await second.displayJpeg();
    t.mock.timers.tick(100);
    media.apply({ method: 'jpeg', imageKind: 'live' });
    assert.equal(media.images.length, 3);
    t.mock.timers.tick(400);
    assert.equal(media.images.length, 3);
    assert.equal(media.frame().image, second);
    media.apply({ method: 'jpeg', imageKind: 'retained' });
    assert.equal(media.images.length, 3);
});

test('The first-frame deadline does not expire a displayed MJPEG', t => {
    const media = createStage(t);
    media.apply();
    t.mock.timers.tick(9999);
    assert.equal(media.images.length, 1);
    assert.equal(media.state(), 'starting');
    t.mock.timers.tick(1);
    t.mock.timers.tick(0);
    assert.equal(media.images.length, 2);
    assert.equal(media.images[0].src, '');
    const displayed = media.image();
    displayed.load();
    t.mock.timers.tick(12000);
    assert.equal(media.images.length, 2);
    assert.equal(media.frame().image, displayed);
    assert.equal(media.state(), 'viewing');
});

test('A stalled JPEG decode loses its attempt at the original deadline', async t => {
    const media = createStage(t);
    media.apply({ method: 'jpeg' });
    const stale = media.image();
    t.mock.timers.tick(9999);
    stale.load();
    assert.equal(media.images.length, 1);
    t.mock.timers.tick(1);
    t.mock.timers.tick(0);
    const current = media.image();
    assert.notEqual(current, stale);
    await stale.finishDecode();
    assert.equal(media.frames.length, 0);
    await current.displayJpeg();
    assert.equal(media.frame().image, current);
});

for (const keepFrame of [false, true]) test('Refresh restores exhausted retries ' +
    (keepFrame ? 'with a visible frame' : 'before the first frame'), t => {
    const media = createStage(t);
    media.apply();
    const first = media.image();
    if (keepFrame) {
        first.load();
        media.apply({}, true);
    }
    for (const delayMs of [0, 1000, 2000, 4000, 8000]) {
        media.image().onerror();
        const attempts = media.images.length;
        media.apply();
        if (delayMs) t.mock.timers.tick(delayMs - 1);
        assert.equal(media.images.length, attempts);
        t.mock.timers.tick(delayMs ? 1 : 0);
        assert.equal(media.images.length, attempts + 1);
    }
    media.image().onerror();
    const exhausted = media.images.length;
    media.apply({ imageKind: 'retained' });
    t.mock.timers.tick(10000);
    assert.equal(media.images.length, exhausted);
    assert.equal(media.state(), 'failed');
    media.apply({}, true);
    assert.equal(media.images.length, exhausted + 1);
    assert.equal(media.state(), keepFrame ? 'retrying' : 'starting');
    if (keepFrame) assert.equal(media.frame().image, first);
    media.image().onerror();
    t.mock.timers.tick(0);
    assert.equal(media.images.length, exhausted + 2);
    media.image().load();
    assert.equal(media.state(), 'viewing');
    media.apply();
    assert.equal(media.images.length, exhausted + 2);
    media.image().onerror();
    t.mock.timers.tick(0);
    assert.equal(media.images.length, exhausted + 3);
    media.apply({ eligible: false });
    media.apply();
    assert.equal(media.images.length, exhausted + 4);
});

test('A displayed image error preserves the pending replacement deadline', t => {
    const media = createStage(t);
    media.apply();
    const displayed = media.image();
    displayed.load();
    media.apply({}, true);
    const replacement = media.image();
    t.mock.timers.tick(9000);
    displayed.onerror();
    assert.equal(media.frame().image, null);
    assert.equal(media.state(), 'retrying');
    assert.equal(media.images.length, 2);
    assert.equal(replacement.parentNode, media.stage);
    t.mock.timers.tick(999);
    assert.equal(media.images.length, 2);
    t.mock.timers.tick(1);
    t.mock.timers.tick(0);
    assert.equal(media.images.length, 3);
    assert.equal(replacement.src, '');
    media.image().load();
    assert.equal(media.state(), 'viewing');
});

test('Rotation updates dimensions and size loss preserves the existing retry', t => {
    const media = createStage(t);
    media.apply();
    const displayed = media.image();
    displayed.load();
    displayed.naturalWidth = 360;
    displayed.naturalHeight = 640;
    t.mock.timers.tick(500);
    assert.equal(media.frame().width, 360);
    assert.equal(media.frame().height, 640);
    media.apply({}, true);
    media.image().onerror();
    t.mock.timers.tick(0);
    media.image().onerror();
    const attempts = media.images.length;
    displayed.naturalWidth = 0;
    t.mock.timers.tick(500);
    assert.equal(media.frame().image, null);
    assert.equal(media.state(), 'retrying');
    assert.equal(media.images.length, attempts);
    t.mock.timers.tick(499);
    assert.equal(media.images.length, attempts);
    t.mock.timers.tick(1);
    assert.equal(media.images.length, attempts + 1);
});

test('Failed decoding keeps the previous JPEG during retry', async t => {
    const media = createStage(t);
    media.apply({ method: 'jpeg' });
    const displayed = media.image();
    await displayed.displayJpeg();
    t.mock.timers.tick(30);
    const rejected = media.image();
    rejected.load();
    rejected.decoding.reject(new Error('decode rejected'));
    await assert.rejects(rejected.decoding.promise, /decode rejected/);
    assert.equal(media.frame().image, displayed);
    assert.equal(media.state(), 'retrying');
    t.mock.timers.tick(0);
    assert.equal(media.images.length, 3);
    assert.equal(media.stage.children.length, 2);
});

for (const action of ['pause', 'revoke']) test('Late decode cannot restore frames after ' + action, async t => {
    const media = createStage(t);
    media.apply({ method: 'jpeg' });
    const displayed = media.image();
    await displayed.displayJpeg();
    t.mock.timers.tick(30);
    const pending = media.image(), lateError = pending.onerror;
    pending.load();
    if (action === 'pause') media.pause();
    else media.apply({ eligible: false });
    assert.equal(media.frame().image, null);
    assert.equal(media.stage.children.length, 0);
    assert.equal(displayed.src, '');
    assert.equal(pending.src, '');
    const frames = media.frames.length;
    await pending.finishDecode();
    lateError();
    t.mock.timers.tick(20000);
    assert.equal(media.frames.length, frames);
    assert.equal(media.images.length, 2);
    if (action === 'revoke') {
        media.resume();
        assert.equal(media.stage.children.length, 0);
        media.apply();
        assert.equal(media.stage.children.length, 1);
    }
});

test('Visibility return retries an exhausted missing image once and preserves the pending decode', async t => {
    const media = createStage(t);
    media.apply({ method: 'jpeg' });
    for (const delay of [0, 1000, 2000, 4000, 8000]) {
        media.image().onerror();
        t.mock.timers.tick(delay);
    }
    media.image().onerror();
    assert.equal(media.state(), 'failed');
    const attempts = media.images.length;
    media.resume();
    const replacement = media.image();
    replacement.load();
    t.mock.timers.tick(9000);
    media.resume();
    assert.equal(media.images.length, attempts + 1);
    await replacement.finishDecode();
    assert.equal(media.frame().image, replacement);
    assert.equal(media.state(), 'viewing');
    t.mock.timers.tick(30);
    assert.equal(media.images.length, attempts + 2);
});

test('Resume restarts only missing eligible media', t => {
    const media = createStage(t);
    media.apply();
    const first = media.image();
    media.resume();
    assert.equal(media.images.length, 1);
    first.load();
    media.resume();
    assert.equal(media.images.length, 1);
    media.pause();
    media.resume();
    assert.equal(media.images.length, 2);
});
