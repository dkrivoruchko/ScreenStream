const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function loadViewer(scripts, globals = {}) {
    const context = vm.createContext(globals);
    for (const name of [scripts].flat()) {
        const filename = path.join(__dirname, '../src', name + '.js');
        const source = fs.readFileSync(filename, 'utf8');
        new vm.Script('"use strict";\n' + source, { filename }).runInContext(context);
    }
    return context;
}

function loadTimedViewer(t, scripts, globals = {}) {
    // Zero means no snapshot or visibility change yet. Expose the mocked clock to the VM.
    t.mock.timers.enable({ apis: ['Date', 'setTimeout'], now: 1700000000000 });
    return loadViewer(scripts, { Date, setTimeout, clearTimeout, ...globals });
}

function createWebSnapshot(overrides = {}) {
    const imageKind = overrides.imageKind ?? 'live';
    return {
        access: 'open', notice: null, imageKind, hasImage: imageKind !== 'none',
        display: {
            title: 'Test device', titleEnabled: true, background: '#101418',
            titleLayout: { position: 'top', presentation: 'overlay', autoHide: true },
            controlsLayout: { position: 'bottom', presentation: 'overlay', autoHide: true }
        },
        ...overrides
    };
}

module.exports = { loadViewer, loadTimedViewer, createWebSnapshot };
