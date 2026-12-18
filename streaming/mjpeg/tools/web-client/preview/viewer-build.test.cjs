const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const { test } = require('node:test');
const { inputPaths } = require('../build.cjs');
const { createViewerBuild } = require('./viewer-build.cjs');

function watchViewer(t, { failWatchStartup = false, initialScript = '' } = {}) {
    t.mock.timers.enable({ apis: ['setTimeout', 'setInterval'] });
    const read = fs.readFileSync;
    const script = inputPaths.find(file => path.basename(file) === 'strings.js');
    const logo = inputPaths.find(file => path.basename(file) === 'screenstream-logo.jpg');
    const files = { script: initialScript, logo: 0, reads: 0 };
    const watchers = new Map();
    t.mock.method(fs, 'readFileSync', (file, ...args) => {
        if (inputPaths.includes(file)) files.reads++;
        const contents = read(file, ...args);
        if (file === script) return contents + files.script;
        if (file === logo) return Buffer.concat([contents, Buffer.from([files.logo])]);
        return contents;
    });
    t.mock.method(fs, 'watch', (directory, changed) => {
        if (failWatchStartup && watchers.size) throw new Error('Watch unavailable');
        const watcher = new EventEmitter();
        watcher.on('change', changed);
        watcher.close = () => { watcher.closed = true; };
        watchers.set(directory, watcher);
        return watcher;
    });
    const build = createViewerBuild({ watch: true, log() {} });
    t.after(() => build.close());
    return { build, files, watchers, script, logo, watcher: file => watchers.get(path.dirname(file)) };
}

test('Startup catches edits made before the first watch and coalesces logo changes', t => {
    const { build, files, watcher, script, logo } = watchViewer(t);
    const initial = build.html;
    files.script = '\n// startup edit';
    build.start();
    t.mock.timers.tick(99);
    assert.equal(build.html, initial);
    t.mock.timers.tick(1);
    assert.equal(build.state().watchMode, 'native');
    assert.match(build.html, /startup edit/);
    const beforeLogo = build.html;
    files.logo = 1;
    watcher(logo).emit('change', 'change', path.basename(logo));
    t.mock.timers.tick(99);
    files.logo = 2;
    watcher(logo).emit('change', 'rename', null);
    t.mock.timers.tick(99);
    assert.equal(build.html, beforeLogo);
    t.mock.timers.tick(1);
    assert.notEqual(build.html, beforeLogo);
    assert.equal(build.state().revision, 3);
    watcher(script).emit('change', 'change', path.basename(script));
    t.mock.timers.tick(100);
    assert.equal(build.state().revision, 3);
});

test('A failed initial build stays unavailable until a valid edit', t => {
    const { build, files, watcher, script } = watchViewer(t, { initialScript: '\nfunction (' });
    build.start();
    t.mock.timers.tick(100);
    assert.equal(build.html, null);
    assert.equal(build.state().revision, 0);
    assert.ok(build.state().error);
    files.script = '\n// first valid edit';
    watcher(script).emit('change', 'change', path.basename(script));
    t.mock.timers.tick(100);
    assert.match(build.html, /first valid edit/);
    assert.equal(build.state().revision, 1);
    assert.equal(build.state().error, null);
});

for (const failWatchStartup of [true, false]) test('A watch ' + (failWatchStartup ? 'startup' : 'runtime') +
    ' error falls back to polling and keeps the last good page', t => {
    const { build, files, watchers, watcher, script } = watchViewer(t, { failWatchStartup });
    build.start();
    t.mock.timers.tick(100);
    const lastGood = build.html;
    if (!failWatchStartup) watcher(script).emit('error', Object.assign(new Error('Watch failed'), { code: 'EMFILE' }));
    assert.equal(build.state().watchMode, 'polling');
    assert.match(build.state().watchWarning, failWatchStartup ? /Watch unavailable/ : /EMFILE/);
    assert.ok([...watchers.values()].every(item => item.closed));
    files.script = '\nfunction (';
    t.mock.timers.tick(failWatchStartup ? 900 : 1000);
    assert.equal(build.state().error, null);
    t.mock.timers.tick(100);
    assert.ok(build.state().error);
    assert.equal(build.html, lastGood);
    assert.equal(build.state().revision, 1);

    files.script = '\n// recovered';
    t.mock.timers.tick(900);
    t.mock.timers.tick(100);
    assert.match(build.html, /recovered/);
    assert.equal(build.state().error, null);
    assert.equal(build.state().revision, 2);
});

test('Close cancels pending builds and stops polling inputs', t => {
    const { build, files } = watchViewer(t, { failWatchStartup: true });
    build.start();
    t.mock.timers.tick(100);
    files.script = '\n// edit before close';
    t.mock.timers.tick(900);
    build.close();
    const reads = files.reads, html = build.html;
    t.mock.timers.tick(5000);
    assert.equal(files.reads, reads);
    assert.equal(build.html, html);
});
