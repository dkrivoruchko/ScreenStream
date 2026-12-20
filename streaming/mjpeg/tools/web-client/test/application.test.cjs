const assert = require('node:assert/strict');
const { test } = require('node:test');
const { loadTimedViewer, createWebSnapshot } = require('./viewer-test-support.cjs');

function startViewer(t, { healthy = true, synchronousMedia = false } = {}) {
    const { createApplication } = loadTimedViewer(t, 'application');
    const views = [], panels = [], mediaRequests = [], frames = [], submissions = [];
    const connection = {
        retry: t.mock.fn(() => app.connectionState('connecting')),
        pause: t.mock.fn(), submitPin: pin => submissions.push(pin), healthy: () => healthy
    };
    const access = { render: panel => panels.push(panel), resume: t.mock.fn() };
    const presentation = {
        render: view => views.push(view), configure: t.mock.fn(), revokeFrame: t.mock.fn(() => frames.push(null)),
        setFrame: image => frames.push(image), accessDenied: t.mock.fn(), closeMenu: t.mock.fn(),
        pause: t.mock.fn(), resume: t.mock.fn(), activity() {}
    };
    const media = {
        apply(request, refresh) {
            mediaRequests.push({ ...request, refresh });
            if (synchronousMedia) {
                app.mediaState(request.eligible ? 'viewing' : 'idle');
                if (request.eligible) app.frame({}, 640, 360);
                else app.frame(null, 0, 0);
            }
        },
        pause: t.mock.fn(), resume: t.mock.fn()
    };
    const app = createApplication({
        clock: { now: () => Date.now(), setTimeout, clearTimeout }, connection, media, access, presentation
    });
    app.start();
    return {
        app, connection, media, access, presentation, views, panels, mediaRequests, frames, submissions,
        get view() { return views.at(-1); },
        get pin() { return panels.at(-1); },
        get request() { return mediaRequests.at(-1); }
    };
}

test('Successful PIN submission alone does not admit frames', t => {
    const viewer = startViewer(t), { app } = viewer;
    assert.equal(viewer.view.connection, 'connecting');
    assert.equal(viewer.mediaRequests.length, 0);
    app.snapshot({ access: 'pin_required' });
    app.submitPin('012345');
    app.pinResult('pinSending');
    app.submitPin('012345');
    assert.deepEqual(viewer.submissions, ['012345']);
    app.pinResult('success');
    app.frame({}, 640, 360);
    assert.equal(viewer.pin.visible, false);
    assert.equal(viewer.request.eligible, false);
    assert.deepEqual(viewer.frames, [null]);
    app.snapshot(createWebSnapshot({ access: 'authorized' }));
    assert.equal(viewer.request.eligible, true);
});

for (const [retryAfterMs, seconds] of [[1500, 2], [undefined, 1]]) {
    const block = retryAfterMs === undefined ? 'A block without retryAfterMs' : 'A block of ' + retryAfterMs + ' ms';
    test(block + ' reopens the form without admitting frames', t => {
        const viewer = startViewer(t), { app } = viewer;
        app.snapshot({ access: 'blocked', retryAfterMs });
        app.submitPin('012345');
        assert.deepEqual(viewer.submissions, []);
        for (let remaining = seconds; remaining > 0; remaining--) {
            assert.equal(viewer.pin.seconds, remaining);
            t.mock.timers.tick(1000);
        }
        app.frame({}, 640, 360);
        assert.equal(viewer.pin.mode, 'pin_required');
        assert.equal(viewer.request.eligible, false);
        assert.deepEqual(viewer.frames, [null]);
    });
}

test('Reconnect preserves the frame and refreshes JPEG on the first snapshot only', t => {
    const viewer = startViewer(t), { app } = viewer;
    const snapshot = createWebSnapshot(), frame = {};
    app.snapshot(snapshot);
    app.selectMethod('jpeg');
    app.frame(frame, 640, 360);
    app.mediaState('viewing');
    app.connectionState('reconnecting');
    assert.equal(viewer.view.status.empty, false);
    assert.equal(viewer.view.status.key, 'reconnecting');
    app.snapshot(snapshot);
    app.snapshot(snapshot);
    assert.deepEqual(viewer.mediaRequests.slice(-2).map(request => [request.method, request.refresh]),
        [['jpeg', true], ['jpeg', false]]);
    assert.deepEqual(viewer.frames, [frame]);
});

test('Readmission reapplies the same display and ignores denied snapshots', t => {
    const { app, presentation } = startViewer(t);
    const snapshot = createWebSnapshot({ access: 'authorized' });
    app.snapshot(snapshot);
    app.snapshot(structuredClone(snapshot));
    app.snapshot({ access: 'pin_required' });
    assert.equal(presentation.configure.mock.callCount(), 2);
    app.snapshot(structuredClone(snapshot));
    assert.deepEqual(presentation.configure.mock.calls.map(call => [...call.arguments]),
        [[snapshot.display, true], [snapshot.display, false], [snapshot.display, true]]);
});

test('The recovery action switches the stream method without reconnecting', t => {
    const viewer = startViewer(t), frame = {};
    viewer.app.snapshot(createWebSnapshot());
    viewer.app.frame(frame, 640, 360);
    for (const method of ['jpeg', 'mjpeg']) {
        viewer.app.mediaState('failed');
        viewer.app.switchMethod();
        assert.deepEqual(viewer.request, { eligible: true, imageKind: 'live', method, refresh: false });
        assert.deepEqual(viewer.frames, [frame]);
        assert.equal(viewer.connection.retry.mock.callCount(), 1);
    }
    assert.deepEqual(viewer.presentation.closeMenu.mock.calls.map(call => [...call.arguments]), [[true], [true]]);
});

test('Capture notices preserve a retained image', t => {
    const viewer = startViewer(t), { app } = viewer;
    app.snapshot(createWebSnapshot());
    const frame = {};
    app.frame(frame, 640, 360);
    for (const notice of ['stopped', 'permission_required', 'paused', 'failed']) {
        app.snapshot(createWebSnapshot({ imageKind: 'retained', notice }));
        assert.equal(viewer.request.eligible, true, notice);
        assert.equal(viewer.request.imageKind, 'retained');
        assert.equal(viewer.view.notice, notice);
    }
    assert.deepEqual(viewer.frames, [frame]);
});

for (const kind of ['logo', 'none', 'pin_required']) test(kind + ' revokes a displayed frame', t => {
    const viewer = startViewer(t), { app } = viewer;
    app.snapshot(createWebSnapshot());
    const frame = {};
    app.frame(frame, 640, 360);
    const denied = kind === 'pin_required';
    app.snapshot(denied ? { access: kind } : createWebSnapshot({ imageKind: kind }));
    assert.deepEqual(viewer.frames, [frame, null]);
    assert.equal(viewer.request.eligible, false);
    assert.equal(viewer.view.methodEnabled, false);
    assert.equal(viewer.view.status.logo, kind === 'logo');
    assert.equal(viewer.presentation.accessDenied.mock.callCount(), denied ? 1 : 0);
});

test('Pause releases resources once and resume waits for a fresh snapshot', t => {
    const viewer = startViewer(t), { app, media, connection, presentation, access } = viewer;
    app.snapshot(createWebSnapshot());
    app.selectMethod('jpeg');
    app.pause();
    app.pause();
    for (const action of [presentation.revokeFrame, connection.pause, media.pause, presentation.pause]) {
        assert.equal(action.mock.callCount(), 1);
    }
    const requests = viewer.mediaRequests.length;
    app.snapshot({ access: 'pin_required' });
    app.connectionState('unsupported');
    app.pinResult('pinWrong');
    app.frame({}, 640, 360);
    assert.equal(viewer.mediaRequests.length, requests);
    assert.equal(viewer.view.connection, 'connected');
    assert.equal(viewer.pin.result, null);
    app.resume();
    app.resume();
    assert.equal(connection.retry.mock.callCount(), 2);
    assert.equal(access.resume.mock.callCount(), 1);
    assert.equal(presentation.resume.mock.callCount(), 1);
    app.frame({}, 640, 360);
    assert.deepEqual(viewer.frames, [null]);
    app.snapshot(createWebSnapshot());
    assert.deepEqual(viewer.request, { eligible: true, imageKind: 'live', method: 'jpeg', refresh: true });
});

test('A repeated PIN prompt preserves field errors but clears a network error', t => {
    const viewer = startViewer(t), { app } = viewer;
    app.snapshot({ access: 'pin_required' });
    app.pinResult('pinWrong');
    const result = viewer.pin.result;
    app.snapshot({ access: 'pin_required' });
    assert.equal(viewer.pin.result, result);
    assert.equal(result.key, 'pinWrong');
    app.pinResult('pinNetwork');
    app.snapshot({ access: 'pin_required' });
    assert.equal(viewer.pin.result, null);
    app.pinResult('pinSending');
    app.pause();
    assert.equal(viewer.pin.result, null);
    app.submitPin('012345');
    assert.deepEqual(viewer.submissions, []);
});

test('A block expires during pause without background renders', t => {
    const viewer = startViewer(t), { app } = viewer;
    app.snapshot({ access: 'blocked', retryAfterMs: 5000 });
    t.mock.timers.tick(1000);
    app.pause();
    const renders = viewer.panels.length;
    t.mock.timers.tick(4000);
    assert.equal(viewer.panels.length, renders);
    app.resume();
    assert.equal(viewer.pin.mode, 'pin_required');
    assert.equal(viewer.pin.seconds, 0);
    assert.equal(viewer.request.eligible, false);
});

for (const [hiddenMs, healthy, reconnect] of [[30000, true, false], [30001, true, true], [1, false, true]]) {
    test('Visibility return at ' + hiddenMs + ' ms ' + (reconnect ? 'reconnects' : 'resumes media'), t => {
        const viewer = startViewer(t, { healthy }), { app } = viewer;
        app.snapshot(createWebSnapshot());
        const frame = {};
        app.frame(frame, 640, 360);
        app.visibility(true);
        t.mock.timers.tick(hiddenMs);
        app.visibility(false);
        assert.equal(viewer.connection.retry.mock.callCount(), reconnect ? 2 : 1);
        assert.equal(viewer.media.resume.mock.callCount(), reconnect ? 0 : 1);
        assert.deepEqual(viewer.frames, [frame]);
    });
}

test('Visibility return resumes a suspended page', t => {
    const viewer = startViewer(t);
    viewer.app.pause();
    viewer.app.visibility(false);
    assert.equal(viewer.connection.retry.mock.callCount(), 2);
    assert.equal(viewer.presentation.resume.mock.callCount(), 1);
});

test('A transient error expires after ten seconds or when displaced by a primary message', t => {
    const viewer = startViewer(t), { app } = viewer;
    app.snapshot(createWebSnapshot());
    app.frame({}, 640, 360);
    app.mediaState('viewing');
    app.notice('fullscreenError');
    t.mock.timers.tick(9999);
    assert.equal(viewer.view.status.key, 'fullscreenError');
    t.mock.timers.tick(1);
    assert.equal(viewer.view.status.key, '');
    app.notice('pipError');
    app.snapshot(createWebSnapshot({ notice: 'stopped', imageKind: 'retained' }));
    assert.equal(viewer.view.status.key, 'stopped');
    app.snapshot(createWebSnapshot());
    assert.equal(viewer.view.status.key, '');
});

test('The primary status follows connection, capture and media availability', t => {
    const viewer = startViewer(t), { app } = viewer;
    app.connectionState('unsupported');
    assert.equal(viewer.view.status.key, 'unsupported');
    app.snapshot(createWebSnapshot());
    assert.equal(viewer.view.status.key, 'mediaStarting');
    app.snapshot(createWebSnapshot({ notice: 'stopped', imageKind: 'retained' }));
    app.mediaState('retrying');
    assert.equal(viewer.view.status.key, 'mediaRetrying');
    app.mediaState('viewing');
    assert.equal(viewer.view.status.key, 'stopped');
    app.mediaState('failed');
    assert.equal(viewer.view.status.key, 'mediaFailed');
    assert.equal(viewer.view.status.retry, true);
    assert.equal(viewer.view.status.alternate, true);
    app.notice('pipError');
    app.connectionState('reconnecting');
    assert.equal(viewer.view.status.key, 'reconnecting');
    app.snapshot({ access: 'pin_required' });
    assert.equal(viewer.view.status.access, true);
    assert.equal(viewer.view.status.key, '');
});

test('Synchronous media reports settle before rendering either view', t => {
    const viewer = startViewer(t, { synchronousMedia: true });
    const renders = viewer.views.length;
    viewer.app.snapshot(createWebSnapshot());
    assert.equal(viewer.view.image, 'viewing');
    assert.equal(viewer.view.width, 640);
    assert.equal(viewer.view.status.key, '');
    viewer.app.snapshot({ access: 'pin_required' });
    assert.equal(viewer.view.image, 'unknownSize');
    assert.equal(viewer.view.width, 0);
    assert.equal(viewer.view.status.access, true);
    assert.equal(viewer.views.length, renders + 2);
    assert.equal(viewer.panels.length, renders + 2);
});
