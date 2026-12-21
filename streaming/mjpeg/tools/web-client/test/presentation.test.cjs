const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const { loadViewer, loadTimedViewer, createWebSnapshot } = require('./viewer-test-support.cjs');
const locale = require('../src/locales/en.json');
const words = locale.messages;
const template = fs.readFileSync(path.join(__dirname, '../src/index.html'), 'utf8');
const ids = Array.from(template.matchAll(/\bid="([^"]+)"/g), match => match[1]);

function element() {
    const classes = new Set(), attributes = new Map();
    return Object.assign(new EventTarget(), {
        style: {}, hidden: false, offsetHeight: 30, clientWidth: 640, clientHeight: 480,
        classList: {
            add: name => classes.add(name), remove: name => classes.delete(name), contains: name => classes.has(name),
            toggle: (name, enabled) => enabled ? classes.add(name) : classes.delete(name)
        },
        setAttribute: (key, value) => attributes.set(key, value),
        getAttribute: key => attributes.get(key),
        removeAttribute(key) { if (key === 'style') this.style = {}; else attributes.delete(key); },
        appendChild(child) { child.parentNode = this; },
        contains(node) {
            for (let current = node; current; current = current.parentNode) if (current === this) return true;
            return false;
        },
        querySelectorAll: () => []
    });
}

function createPage(t, { webkit = false } = {}) {
    const elements = new Map(ids.map(id => [id, element()]));
    const requests = [], notices = [], actions = [];
    const byId = id => elements.get(id);
    byId('placeholder').appendChild(byId('status-panel'));
    byId('recovery').appendChild(byId('recovery-retry'));
    byId('controls').appendChild(byId('more'));
    for (const id of ['menu', 'control-tooltip', 'controls', 'caption', 'recovery']) byId(id).hidden = true;
    byId('controls').querySelectorAll = () => [byId('more')];
    let image;
    const document = Object.assign(new EventTarget(), {
        documentElement: new EventTarget(), querySelectorAll: () => [], elementFromPoint: () => image
    });
    for (const node of elements.values()) node.focus = () => { document.activeElement = node; };
    if (webkit) {
        byId('shell').webkitRequestFullscreen = () => {};
        document.webkitExitFullscreen = () => {};
    } else {
        byId('shell').requestFullscreen = () => {
            const request = Promise.withResolvers();
            requests.push(request);
            return request.promise;
        };
        document.exitFullscreen = () => Promise.resolve();
    }
    const { createPresentation } = loadTimedViewer(t, 'presentation', {
        document, byId, text: (node, value) => { node.textContent = value; },
        locale, words, createPictureInPicture: () => ({ start() {}, setImage() {}, stop() {} })
    });
    const presentation = createPresentation({
        bounds: () => ({ top: 0, left: 0, bottom: 480, right: 640, width: 640, height: 480 }),
        watch() {}, keepFocusVisible() {}
    }, {
        retry: () => actions.push('retry'), switchMethod: () => actions.push('switch'),
        selectMethod: value => actions.push(value), notice: key => notices.push(key)
    });
    presentation.start();
    t.after(() => presentation.pause());

    function replaceFrame() {
        image = element();
        presentation.setFrame(image, 640, 480);
        return image;
    }
    const point = { identifier: 1, clientX: 100, clientY: 100 };
    function touch(type, target, timeStamp, touches) {
        const event = new Event(type, { cancelable: true });
        Object.defineProperties(event, {
            target: { value: target }, timeStamp: { value: timeStamp },
            touches: { value: touches }, changedTouches: { value: [point] }
        });
        // A detached image no longer reaches the document's capture listener.
        if (target === image) document.dispatchEvent(event);
        if (type !== 'touchstart') target.dispatchEvent(event);
        return event.defaultPrevented;
    }
    function start() { touch('touchstart', image, 10, [point]); }
    function end(duration = 40, target = image) { return touch('touchend', target, 10 + duration, []); }
    return {
        presentation, byId, document, replaceFrame, start, end, requests, notices, actions,
        fullscreen: () => byId('fullscreen').dispatchEvent(new Event('click')),
        tap() { start(); return end(); },
        pinch: () => touch('touchstart', image, 20, [point, { ...point, identifier: 2 }]),
        move: () => touch('touchmove', image, 20, [{ ...point, clientX: 111 }]),
        hidden: id => byId(id).classList.contains('autohidden')
    };
}

test('Recovery moves from the empty page to the image and returns focus when resolved', t => {
    const { presentation, byId, document, replaceFrame, actions } = createPage(t);
    presentation.configure(createWebSnapshot().display);
    const failure = { key: 'mediaFailed', retry: true, alternate: true, failed: true, logo: false, access: false };
    const view = { connection: 'connected', image: 'mediaFailed', method: 'mjpeg', methodEnabled: true };
    presentation.render({ ...view, status: { ...failure, empty: true } });
    const panel = byId('status-panel'), retry = byId('recovery-retry'), alternate = byId('recovery-alternate');
    assert.equal(panel.parentNode, byId('placeholder'));
    assert.equal(panel.hidden, false);
    assert.equal(byId('state-message').textContent, words.mediaFailed);
    assert.equal(byId('recovery').hidden, false);
    assert.equal(retry.hidden, false);
    assert.equal(alternate.hidden, false);
    assert.equal(alternate.textContent, words.useJpeg);
    retry.dispatchEvent(new Event('click'));
    alternate.dispatchEvent(new Event('click'));
    assert.deepEqual(actions, ['retry', 'switch']);

    replaceFrame();
    presentation.render({ ...view, method: 'jpeg', width: 640, height: 480, status: { ...failure, empty: false } });
    assert.equal(panel.parentNode, byId('shell'));
    assert.equal(panel.classList.contains('status-overlay'), true);
    assert.equal(alternate.textContent, words.useMjpeg);
    retry.focus();
    presentation.render({ ...view, image: 'viewing', width: 640, height: 480,
        status: { key: '', retry: false, alternate: false, failed: false, logo: false, access: false, empty: false } });
    assert.equal(panel.hidden, true);
    assert.equal(byId('recovery').hidden, true);
    assert.equal(document.activeElement, byId('more'));
});

test('More reflects the chosen method and retained frame, then closes on denial until readmission', t => {
    const { presentation, byId, document, replaceFrame, actions } = createPage(t);
    const { display } = createWebSnapshot();
    presentation.configure(display);
    replaceFrame();
    const status = { key: 'stopped', retry: false, alternate: false, failed: false, logo: false, access: false, empty: false };
    presentation.render({ connection: 'connected', image: 'viewing', notice: 'stopped', width: 640, height: 480,
        method: 'jpeg', methodEnabled: true, status });
    const more = byId('more'), menu = byId('menu');
    more.dispatchEvent(new Event('click'));
    assert.equal(menu.hidden, false);
    assert.equal(more.getAttribute('aria-expanded'), 'true');
    assert.equal(document.activeElement, byId('method-jpeg'));
    assert.equal(byId('method-jpeg').getAttribute('aria-pressed'), 'true');
    assert.equal(byId('method-mjpeg').getAttribute('aria-pressed'), 'false');
    assert.equal(byId('info-connection').textContent, words.connected);
    assert.equal(byId('info-image').textContent, words.viewing);
    assert.equal(byId('info-size').textContent, '640 × 480');
    assert.equal(byId('info-notice').textContent, words.stopped);
    byId('method-mjpeg').dispatchEvent(new Event('click'));
    assert.deepEqual(actions, ['mjpeg']);

    presentation.revokeFrame();
    presentation.accessDenied();
    presentation.render({ connection: 'pin_required', image: 'unknownSize', method: 'jpeg', methodEnabled: false,
        status: { ...status, key: '', access: true } });
    assert.equal(menu.hidden, true);
    assert.equal(more.getAttribute('aria-expanded'), 'false');
    assert.equal(byId('controls').hidden, true);
    assert.equal(byId('caption').hidden, true);
    assert.equal(byId('status-panel').hidden, true);
    assert.equal(byId('method-jpeg').disabled, true);
    assert.equal(byId('info-notice').hidden, true);
    assert.equal(byId('info-size').textContent, words.unknownSize);
    presentation.configure(structuredClone(display), true);
    assert.equal(byId('controls').hidden, false);
    assert.equal(byId('caption').hidden, false);
    assert.equal(byId('shell').classList.contains('access-screen'), false);
});

test('A hidden caption keeps the tab title and an empty name restores the app title', t => {
    const { presentation, byId, document } = createPage(t), { display } = createWebSnapshot();
    const title = '雪 & <TV>';
    presentation.configure({ ...display, title, titleEnabled: false });
    assert.equal(document.title, title);
    assert.equal(byId('caption').hidden, true);
    assert.equal(byId('caption-text').textContent, title);
    presentation.configure({ ...display, title: '' });
    assert.equal(document.title, 'ScreenStream');
    assert.equal(byId('caption').hidden, false);
});

test('The tab keeps the stream name during reconnect and clears it on either access denial', t => {
    const { presentation, document } = createPage(t);
    const { createApplication } = loadViewer('application');
    const app = createApplication({
        presentation, connection: { retry() {} }, access: { render() {} }, media: { apply() {} },
        clock: { now: () => Date.now(), setTimeout, clearTimeout }
    });
    app.start();
    const stream = createWebSnapshot({ access: 'authorized' });
    app.snapshot(stream);
    assert.equal(document.title, stream.display.title);
    app.connectionState('reconnecting');
    assert.equal(document.title, stream.display.title);
    app.snapshot(stream);
    assert.equal(document.title, stream.display.title);

    for (const denial of [{ access: 'pin_required' }, { access: 'blocked', retryAfterMs: 5000 }]) {
        app.snapshot(denial);
        assert.equal(document.title, words.app, denial.access);
        const next = createWebSnapshot({ access: 'authorized' });
        next.display.title = 'Stream after ' + denial.access;
        app.snapshot(next);
        assert.equal(document.title, next.display.title);
    }
});

test('Bar text follows the configured background and its fallback', t => {
    const { presentation, byId } = createPage(t), { display } = createWebSnapshot();
    const shell = byId('shell');
    presentation.configure({ ...display, background: '#FFFFFF' });
    assert.equal(shell.style.backgroundColor, '#FFFFFF');
    assert.equal(shell.classList.contains('dark-bar-text'), true);
    presentation.configure({ ...display, background: 'invalid' });
    assert.equal(shell.style.backgroundColor, '#101418');
    assert.equal(shell.classList.contains('dark-bar-text'), false);
});

test('Only visible bars reserve space when title and controls share an edge', t => {
    const { presentation, byId } = createPage(t), { display } = createWebSnapshot();
    const controlsLayout = { position: 'top', presentation: 'bar', autoHide: false };
    const titleLayout = { ...display.titleLayout, presentation: 'bar' };
    presentation.configure({ ...display, controlsLayout });
    assert.equal(byId('controls').style.top, '0px');
    assert.equal(byId('caption').style.top, '30px');
    assert.equal(byId('viewport').style.top, '30px');
    presentation.configure({ ...display, controlsLayout, titleLayout });
    assert.equal(byId('viewport').style.top, '60px');
    presentation.configure({ ...display, controlsLayout, titleLayout, titleEnabled: false });
    assert.equal(byId('viewport').style.top, '30px');
    assert.equal(byId('controls').hidden, false);
});

test('Taps toggle the overlay and unchanged settings preserve its idle deadline', t => {
    const page = createPage(t), { display } = createWebSnapshot();
    display.titleLayout.presentation = 'bar';
    page.presentation.configure(display);
    page.replaceFrame();
    assert.equal(page.tap(), true);
    page.byId('more').dispatchEvent(new Event('blur'));
    assert.equal(page.hidden('controls'), true);
    assert.equal(page.hidden('caption'), false);
    assert.equal(page.tap(), true);
    t.mock.timers.tick(3999);
    page.presentation.configure(structuredClone(display));
    assert.equal(page.hidden('controls'), false);
    t.mock.timers.tick(1);
    assert.equal(page.hidden('controls'), true);
    assert.equal(page.hidden('caption'), false);
});

test('A tap ending on the previous JPEG toggles both overlays once', t => {
    const page = createPage(t);
    page.presentation.configure(createWebSnapshot().display);
    const first = page.replaceFrame();
    page.start();
    page.replaceFrame();
    assert.equal(page.end(40, first), true);
    assert.equal(page.hidden('caption'), true);
    assert.equal(page.hidden('controls'), true);
    assert.equal(page.end(40, first), false);
    assert.equal(page.hidden('controls'), true);
    assert.equal(page.tap(), true);
    assert.equal(page.hidden('controls'), false);
});

test('A hold beyond 350 ms consumes the release but leaves controls visible', t => {
    const page = createPage(t);
    page.presentation.configure(createWebSnapshot().display);
    page.replaceFrame();
    page.start();
    assert.equal(page.end(350), true);
    assert.equal(page.hidden('controls'), true);
    for (const duration of [351, 800]) {
        page.start();
        assert.equal(page.end(duration), true);
        assert.equal(page.hidden('controls'), false);
    }
});

for (const [action, interrupt] of [
    ['A context menu', page => page.document.dispatchEvent(new Event('contextmenu'))],
    ['Scrolling', page => { page.byId('viewport').scrollTop = 8; }],
    ['A second finger', page => page.pinch()],
    ['Moving beyond the tap radius', page => page.move()]
]) test(action + ' cancels the image tap', t => {
    const page = createPage(t);
    page.presentation.configure(createWebSnapshot().display);
    page.replaceFrame();
    page.start();
    interrupt(page);
    assert.equal(page.end(), false);
    assert.equal(page.hidden('controls'), false);
});

test('Only the current fullscreen rejection reports an error', async t => {
    const page = createPage(t);
    page.fullscreen();
    page.fullscreen();
    const [stale, current] = page.requests;
    stale.reject(new Error('Replaced'));
    await assert.rejects(stale.promise);
    assert.deepEqual(page.notices, []);
    page.document.dispatchEvent(new Event('fullscreenerror'));
    current.reject(new Error('Failed'));
    await assert.rejects(current.promise);
    assert.deepEqual(page.notices, ['fullscreenError']);
    page.fullscreen();
    page.presentation.pause();
    const paused = page.requests.at(-1);
    paused.reject(new Error('Paused'));
    await assert.rejects(paused.promise);
    assert.deepEqual(page.notices, ['fullscreenError']);
});

test('The WebKit event reports one failure for a void request', t => {
    const page = createPage(t, { webkit: true });
    page.fullscreen();
    page.document.dispatchEvent(new Event('webkitfullscreenerror'));
    page.document.dispatchEvent(new Event('fullscreenerror'));
    assert.deepEqual(page.notices, ['fullscreenError']);
});
