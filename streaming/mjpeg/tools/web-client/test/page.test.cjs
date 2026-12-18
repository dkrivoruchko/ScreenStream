const assert = require('node:assert/strict');
const { test } = require('node:test');
const { loadTimedViewer, createWebSnapshot } = require('./viewer-test-support.cjs');
const words = require('../src/locales/en.json').messages;

test('Page startup renders before connecting and forwards viewer intents and lifecycle events', t => {
    const window = new EventTarget(), document = new EventTarget();
    const calls = [], stage = {}, frame = {};
    let access, presentation, media, connection, view;
    const viewport = { start: () => calls.push('viewport') };
    loadTimedViewer(t, ['application', 'page'], {
        window, document, words, byId: id => id === 'image-stage' ? stage : null,
        createViewportLayout: () => viewport,
        createAccessPanel(layout, callbacks) {
            assert.equal(layout, viewport);
            access = callbacks;
            return { start: () => calls.push('access'), render() {}, resume() {} };
        },
        createPresentation(layout, callbacks) {
            assert.equal(layout, viewport);
            presentation = callbacks;
            return {
                start: () => calls.push('presentation'),
                render(value) { if (!view) calls.push('render'); view = value; },
                setFrame: (...args) => calls.push(args),
                configure() {}, revokeFrame() {}, accessDenied() {}, closeMenu() {},
                activity() {}, pause() {}, resume() {}
            };
        },
        createMedia(parent, alt, callbacks) {
            assert.equal(parent, stage);
            assert.equal(alt, words.streamImageAlt);
            media = callbacks;
            return { apply() {}, pause: () => calls.push('stop'), resume: () => calls.push('resume') };
        },
        createConnection(callbacks) {
            connection = callbacks;
            return {
                retry: () => calls.push('connect'), submitPin: pin => calls.push(pin),
                pause: () => calls.push('disconnect'), healthy: () => true
            };
        }
    });
    assert.deepEqual(calls.splice(0), ['access', 'presentation', 'viewport', 'render', 'connect']);
    connection.snapshot({ access: 'pin_required' });
    access.submit('012345');
    connection.pin('pinNetwork');
    assert.equal(view.pin.result.key, 'pinNetwork');
    access.retry();
    connection.state('connecting');
    assert.equal(view.connection, 'connecting');
    connection.snapshot(createWebSnapshot());
    media.image(frame, 640, 360);
    media.state('viewing');
    assert.equal(view.image, 'viewing');
    presentation.selectMethod('jpeg');
    assert.equal(view.method, 'jpeg');
    presentation.switchMethod();
    assert.equal(view.method, 'mjpeg');
    presentation.notice('pipReady');
    assert.equal(view.status.key, 'pipReady');
    presentation.dismissNotice('pipReady');
    assert.equal(view.status.key, '');
    const dismissed = view;
    t.mock.timers.tick(10000);
    assert.equal(view, dismissed, 'The dismissed prompt must cancel its expiry render');
    presentation.notice('pipReady');
    presentation.notice('fullscreenError');
    presentation.dismissNotice('pipReady');
    assert.equal(view.status.key, 'fullscreenError');
    t.mock.timers.tick(10000);
    assert.equal(view.status.key, '');
    presentation.retry();
    assert.deepEqual(calls.splice(0), ['012345', 'connect', [frame, 640, 360], 'connect']);

    document.hidden = true;
    document.dispatchEvent(new Event('visibilitychange'));
    assert.deepEqual(calls, []);
    document.hidden = false;
    document.dispatchEvent(new Event('visibilitychange'));
    assert.deepEqual(calls.splice(0), ['resume']);
    for (const [target, hide, show] of [[window, 'pagehide', 'pageshow'], [document, 'freeze', 'resume']]) {
        target.dispatchEvent(new Event(hide));
        assert.deepEqual(calls.splice(0), ['disconnect', 'stop']);
        target.dispatchEvent(new Event(show));
        assert.deepEqual(calls.splice(0), ['connect']);
    }
});
