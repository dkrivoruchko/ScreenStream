const assert = require('node:assert/strict');
const { test } = require('node:test');
const { loadViewer } = require('./viewer-test-support.cjs');

function viewport(visualViewport) {
    const shell = {
        style: {}, clientWidth: 400, clientHeight: 600,
        getBoundingClientRect: () => ({ left: 10, top: 20 })
    };
    const { createViewportLayout } = loadViewer('viewport', {
        byId: id => id === 'shell' ? shell : {},
        document: { documentElement: { clientHeight: 600 } },
        window: {
            innerWidth: 400, innerHeight: 500, visualViewport,
            getComputedStyle: () => ({ left: '12px', top: '22px', right: '16px', bottom: '30px' })
        }
    });
    return { ...createViewportLayout().bounds() };
}

test('The visible area intersects the shifted viewport and safe insets', () => {
    const visual = { scale: 1, offsetLeft: 30, offsetTop: 50, width: 380, height: 300 };
    assert.deepEqual(viewport(visual), { left: 20, top: 34, right: 384, bottom: 326, width: 364, height: 292 });
    assert.deepEqual(viewport({ ...visual, scale: 2 }), { left: 12, top: 22, right: 384, bottom: 570, width: 372, height: 548 });
    assert.deepEqual(viewport(), { left: 12, top: 22, right: 384, bottom: 476, width: 372, height: 454 });
});

test('An empty intersection never creates negative dimensions', () => {
    const bounds = viewport({ scale: 1, offsetLeft: 0, offsetTop: 0, width: 10, height: 10 });
    assert.deepEqual(bounds, { left: 12, top: 22, right: 12, bottom: 22, width: 0, height: 0 });
});

test('Viewport watchers receive current bounds at startup, on registration and once per change', () => {
    const visual = Object.assign(new EventTarget(), { scale: 1, offsetLeft: 0, offsetTop: 0, width: 400, height: 500 });
    const window = Object.assign(new EventTarget(), { visualViewport: visual, getComputedStyle: () => ({}) });
    const document = Object.assign(new EventTarget(), { documentElement: { clientHeight: 600 } });
    const shell = { style: {}, clientWidth: 400, clientHeight: 600, getBoundingClientRect: () => ({ left: 0, top: 0 }) };
    const { createViewportLayout } = loadViewer('viewport', { byId: id => id === 'shell' ? shell : {}, document, window });
    const layout = createViewportLayout(), early = [], late = [];
    layout.watch(bounds => early.push(bounds.height));
    assert.deepEqual(early, []);
    layout.start();
    layout.start();
    assert.deepEqual(early.splice(0), [492]);
    visual.height = 480;
    layout.watch(bounds => late.push(bounds.height));
    assert.deepEqual(late.splice(0), [472]);
    for (const [target, type] of [[visual, 'resize'], [visual, 'scroll'], [window, 'resize'], [window, 'pageshow'],
        [window, 'orientationchange'], [window, 'scroll'], [document, 'fullscreenchange'], [document, 'webkitfullscreenchange']]) {
        visual.height -= 10;
        target.dispatchEvent(new Event(type));
        assert.deepEqual(early.splice(0), [visual.height - 8], type);
        assert.deepEqual(late.splice(0), [visual.height - 8], type);
    }
});

test('Relayout scrolls only enough to bring the focused field into its panel', () => {
    const field = { getBoundingClientRect: () => ({ top: 130, bottom: 170 }) };
    const { createViewportLayout } = loadViewer('viewport', { byId() {}, document: { activeElement: field } });
    const layout = createViewportLayout();
    const panel = {
        contains: node => node === field, clientTop: 2, clientHeight: 100, scrollTop: 20,
        getBoundingClientRect: () => ({ top: 100 })
    };
    layout.keepFocusVisible(panel);
    assert.equal(panel.scrollTop, 20);
    panel.clientHeight = 50;
    layout.keepFocusVisible(panel);
    assert.equal(panel.scrollTop, 38);
    field.getBoundingClientRect = () => ({ top: 90, bottom: 130 });
    layout.keepFocusVisible(panel);
    assert.equal(panel.scrollTop, 26);
});
