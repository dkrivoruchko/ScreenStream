const assert = require('node:assert/strict');
const { test } = require('node:test');
const { createViewerTestContext, createWebSnapshot } = require('./viewer-test-support.cjs');

function element() {
    const node = new EventTarget(), classes = new Set();
    return Object.assign(node, {
        style: {}, hidden: false, offsetHeight: 30, clientWidth: 640, clientHeight: 480,
        classList: {
            add: name => classes.add(name), remove: name => classes.delete(name), contains: name => classes.has(name),
            toggle: (name, enabled) => enabled ? classes.add(name) : classes.delete(name)
        },
        contains: other => node === other, querySelectorAll: () => [], setAttribute() {}
    });
}

function createPresentationHarness(t) {
    const elements = new Map(), timers = new Set();
    const byId = id => {
        if (!elements.has(id)) elements.set(id, element());
        return elements.get(id);
    };
    byId('controls').querySelectorAll = () => [byId('more')];
    let image = null;
    const document = Object.assign(new EventTarget(), { querySelectorAll: () => [], elementFromPoint: () => image });
    const { createPresentation } = createViewerTestContext(t, 'presentation', {
        document, byId, text: (node, value) => { node.textContent = value; },
        words: {}, createPictureInPicture: () => ({ start() {}, setImage() {}, stop() {} }),
        setTimeout(callback, delay) {
            const timer = setTimeout(() => { timers.delete(timer); callback(); }, delay);
            timers.add(timer);
            return timer;
        },
        clearTimeout(timer) { timers.delete(timer); clearTimeout(timer); }
    });
    const presentation = createPresentation({
        bounds: () => ({ top: 0, left: 0, bottom: 480, right: 640, width: 640, height: 480 }),
        watch() {}, keepFocusVisible() {}
    }, { retry() {}, switchMethod() {} });
    presentation.start();
    t.after(() => presentation.pause());

    function frame() {
        image = element();
        presentation.setFrame(image, 640, 480);
        return image;
    }
    const point = { identifier: 1, clientX: 100, clientY: 100 };
    function touchEvent(type, target, timeStamp) {
        const event = new Event(type, { cancelable: true });
        Object.defineProperties(event, {
            target: { value: target }, timeStamp: { value: timeStamp },
            touches: { value: type === 'touchstart' ? [point] : [] }, changedTouches: { value: [point] }
        });
        return event;
    }
    function startTouch(target = image) { document.dispatchEvent(touchEvent('touchstart', target, 10)); }
    function endTouch(target = image, duration = 40) {
        const event = touchEvent('touchend', target, 10 + duration);
        if (target === image) document.dispatchEvent(event);
        target.dispatchEvent(event);
        return event.defaultPrevented;
    }
    function tap() { startTouch(); return endTouch(); }
    return { presentation, timers, frame, startTouch, endTouch, tap, byId, document,
        hidden: id => byId(id).classList.contains('autohidden') };
}

test('an image tap toggles only eligible overlays and restarts one four-second idle timer', t => {
    const h = createPresentationHarness(t), { display } = createWebSnapshot();
    h.presentation.configure({ ...display, titleLayout: { ...display.titleLayout, presentation: 'bar' } });
    h.frame();
    assert.equal(h.tap(), true);
    assert.equal(h.hidden('controls'), true);
    assert.equal(h.hidden('caption'), false);
    assert.equal(h.timers.size, 0);
    h.byId('more').dispatchEvent(new Event('blur'));
    assert.equal(h.hidden('controls'), true);

    assert.equal(h.tap(), true);
    assert.equal(h.hidden('controls'), false);
    assert.equal(h.timers.size, 1);
    t.mock.timers.tick(3999);
    assert.equal(h.hidden('controls'), false);
    t.mock.timers.tick(1);
    assert.equal(h.hidden('controls'), true);
    assert.equal(h.hidden('caption'), false);
    assert.equal(h.timers.size, 0);

    h.presentation.configure(display);
    h.byId('caption').classList.add('autohidden');
    assert.equal(h.tap(), true);
    assert.equal(h.hidden('caption'), true);
    assert.equal(h.hidden('controls'), true);
});

test('a tap settles once when JPEG replaces the starting image before release', t => {
    const h = createPresentationHarness(t);
    h.presentation.configure(createWebSnapshot().display);
    const firstFrame = h.frame();
    h.startTouch(firstFrame);
    h.frame();
    assert.equal(h.endTouch(firstFrame), true);
    assert.equal(h.hidden('caption'), true);
    assert.equal(h.hidden('controls'), true);
    assert.equal(h.timers.size, 0);

    assert.equal(h.endTouch(firstFrame), false);
    assert.equal(h.hidden('controls'), true);
    assert.equal(h.tap(), true);
    assert.equal(h.hidden('controls'), false);
    assert.equal(h.timers.size, 1);
});

test('a stationary hold suppresses a compatibility click without toggling visible overlays', t => {
    const h = createPresentationHarness(t);
    h.presentation.configure(createWebSnapshot().display);
    const image = h.frame();
    h.tap();
    assert.equal(h.hidden('controls'), true);

    h.startTouch();
    assert.equal(h.endTouch(image, 410), true);
    assert.equal(h.hidden('controls'), false);
    assert.equal(h.timers.size, 1);

    h.startTouch();
    assert.equal(h.endTouch(image, 800), true);
    assert.equal(h.hidden('controls'), false);

    h.startTouch();
    h.document.dispatchEvent(new Event('contextmenu'));
    assert.equal(h.endTouch(image, 800), false);
    assert.equal(h.hidden('controls'), false);
});
