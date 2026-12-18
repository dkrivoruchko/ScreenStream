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
