const assert = require('node:assert/strict');
const { test } = require('node:test');
const { loadViewer } = require('./viewer-test-support.cjs');

function createPanel() {
    const elements = new Map(), documentListeners = new Map(), windowListeners = new Map();
    let pageFocused = true;
    const submissions = [];
    let retries = 0;
    const document = {
        hidden: false,
        hasFocus: () => pageFocused,
        addEventListener: (name, callback) => documentListeners.set(name, callback)
    };
    function createElement(id, parent = null) {
        const classes = new Set(), listeners = new Map();
        const node = {
            parent, style: {}, attributes: {}, focusCalls: 0,
            classList: { add: name => classes.add(name), remove: name => classes.delete(name), contains: name => classes.has(name) },
            setAttribute(name, value) { this.attributes[name] = value; },
            addEventListener: (name, callback) => listeners.set(name, callback),
            emit: (name, event) => listeners.get(name)?.(event),
            setSelectionRange(start, end) { this.selectionStart = start; this.selectionEnd = end; },
            contains(other) {
                for (let current = other; current; current = current.parent) if (current === this) return true;
                return false;
            },
            focus() {
                this.focusCalls += 1;
                if (this.disabled) return;
                for (let current = this; current; current = current.parent) if (current.hidden) return;
                document.activeElement = this;
                documentListeners.get('focusin')?.({ target: this });
            }
        };
        let hidden = false;
        Object.defineProperty(node, 'hidden', {
            get: () => hidden,
            set(value) {
                hidden = value;
                // Hiding the focused entry removes its descendants from the focus chain.
                if (value && node.contains(document.activeElement)) document.activeElement = document.body;
            }
        });
        elements.set(id, node);
        return node;
    }
    document.body = createElement('body');
    document.activeElement = document.body;
    const panel = createElement('pin-panel', document.body);
    panel.hidden = true;
    const form = createElement('pin-form', panel);
    const entry = createElement('pin-entry', form);
    const input = createElement('pin', entry), unlock = createElement('unlock', entry);
    input.select = () => input.setSelectionRange(0, input.value.length);
    const fieldError = createElement('pin-error', entry);
    for (const id of ['pin-title', 'pin-message', 'pin-block-copy', 'pin-countdown', 'pin-logo', 'pin-retry', 'pin-countdown-value']) {
        createElement(id, panel);
    }
    const elsewhere = createElement('elsewhere', document.body), message = elements.get('pin-message');
    const announcements = [];
    const words = {
        pinTitle: 'Enter PIN', pinBlockedTitle: 'PIN entry temporarily blocked', pinBlockedAnnouncementSecond: 'Wait 1 second.',
        pinSending: 'Sending PIN', pinNetwork: 'Connection failed', pinInvalid: 'Enter six digits', pinWrong: 'Incorrect PIN'
    };
    const { createAccessPanel } = loadViewer('access', {
        document,
        window: { addEventListener: (name, callback) => windowListeners.set(name, callback) },
        byId: id => elements.get(id),
        text: (node, value) => { node.textContent = value; if (node === message) announcements.push(value); },
        words, locale: { dir: 'rtl' }, secondsText: (key, seconds) => `${key}: ${seconds}`
    });
    const access = createAccessPanel({
        bounds: () => ({ left: 0, top: 0, width: 800, height: 600 }),
        keepFocusVisible() {}, watch() {}
    }, { submit: value => submissions.push(value), retry: () => { retries += 1; } });
    access.start();
    function render(result = null) { access.render({ visible: true, mode: 'pin_required', seconds: 0, result }); }
    function paste(value) {
        let prevented = false;
        input.emit('paste', { preventDefault() { prevented = true; }, clipboardData: { getData: () => value } });
        assert.equal(prevented, true);
    }
    function submit() {
        let prevented = false;
        form.emit('submit', { preventDefault() { prevented = true; } });
        assert.equal(prevented, true);
    }
    return {
        document, entry, input, unlock, elsewhere, message, fieldError, words, submissions, announcements, render, paste, submit,
        countdown: elements.get('pin-countdown-value'), retryButton: elements.get('pin-retry'), retries: () => retries,
        block: seconds => access.render({ visible: true, mode: 'blocked', seconds, result: null }),
        hide: () => access.render({ visible: false, mode: null, seconds: 0, result: null }),
        resume: access.resume,
        event: name => documentListeners.get(name)({ target: document.body }),
        blur: () => { pageFocused = false; windowListeners.get('blur')(); },
        setPageFocused: focused => { pageFocused = focused; }
    };
}

for (const [control, fallback] of [['input', 'body'], ['unlock', 'body'], ['input', null]]) {
    test('Block expiry focuses the PIN input once after hiding ' + control + ' with fallback ' + fallback, () => {
        const panel = createPanel();
        panel.render();
        panel[control].focus();
        const focusCalls = panel.input.focusCalls;
        panel.block(1);
        assert.equal(panel.entry.hidden, true);
        assert.equal(panel.document.activeElement, panel.document.body);
        assert.equal(panel.message.textContent, panel.words.pinBlockedAnnouncementSecond);
        if (!fallback) panel.document.activeElement = null;
        const announcements = panel.announcements.length;
        panel.render();
        panel.render();
        assert.equal(panel.document.activeElement, panel.input);
        assert.equal(panel.input.focusCalls, focusCalls + 1);
        assert.equal(panel.input.disabled, false);
        assert.equal(panel.entry.hidden, false);
        assert.deepEqual(panel.announcements.slice(announcements), [panel.words.pinTitle]);
        assert.equal(panel.message.hidden, false);
        assert.equal(panel.message.classList.contains('sr-only'), true);
    });
}

test('The visual countdown changes format without repeating the block announcement', () => {
    const panel = createPanel();
    panel.render();
    panel.input.value = '012345';
    panel.block(60);
    assert.equal(panel.input.value, '');
    assert.equal(panel.countdown.textContent, '1:00');
    assert.equal(panel.countdown.dir, 'ltr');
    const count = panel.announcements.length;
    assert.equal(panel.message.textContent, 'pinBlockedAnnouncementSeconds: 60');
    panel.block(59);
    assert.equal(panel.countdown.textContent, 'countdownSeconds: 59');
    assert.equal(panel.countdown.dir, 'rtl');
    assert.equal(panel.announcements.length, count);
    assert.equal(panel.document.activeElement, panel.document.body);
});

function hidePage(panel) {
    panel.document.hidden = true;
    panel.event('visibilitychange');
}

for (const [reason, beforeBlock, duringBlock, atExpiry] of [
    ['Focus starts outside the form', panel => panel.elsewhere.focus()],
    ['A reply arrives while hidden', hidePage],
    ['A reply arrives after blur', panel => panel.blur()],
    ['Focus moves elsewhere', null, panel => panel.elsewhere.focus()],
    ['The form closes', null, panel => { panel.hide(); panel.block(1); }],
    ['Mouse down', null, panel => panel.event('mousedown')],
    ['Touch start', null, panel => panel.event('touchstart')],
    ['The page becomes hidden', null, hidePage],
    ['The window loses focus', null, panel => panel.blur()],
    ['The page resumes', null, panel => panel.resume()],
    ['Expiry while hidden', null, null, panel => { panel.document.hidden = true; }],
    ['Expiry without focus', null, null, panel => panel.setPageFocused(false)]
]) test(reason + ' prevents deferred PIN focus', () => {
    const panel = createPanel();
    panel.render();
    beforeBlock?.(panel);
    panel.block(2);
    duringBlock?.(panel);
    // Focus may fall back to body before entry becomes available again.
    panel.document.activeElement = panel.document.body;
    panel.document.hidden = false;
    panel.setPageFocused(true);
    panel.block(1);
    atExpiry?.(panel);
    panel.render();
    panel.document.hidden = false;
    panel.setPageFocused(true);
    panel.render();
    assert.equal(panel.input.focusCalls, 1);
    assert.equal(panel.document.activeElement, panel.document.body);
    assert.equal(panel.message.textContent, panel.words.pinTitle);
});

test('Digit filtering preserves the selection and limits a replacement to the space available', () => {
    const panel = createPanel(), { input } = panel;
    panel.render();
    input.value = '0a12b3456';
    input.setSelectionRange(5, 8);
    input.emit('input');
    assert.equal(input.value, '012345');
    assert.deepEqual([input.selectionStart, input.selectionEnd], [3, 6]);
    input.setSelectionRange(2, 4);
    panel.paste('9a876');
    assert.equal(input.value, '019845');
    assert.deepEqual([input.selectionStart, input.selectionEnd], [4, 4]);
});

for (const [error, draft, selectionStart] of [['pinInvalid', '01234', 5], ['pinWrong', '987654', 0]]) {
    test('Editing clears ' + error + ' and a repeated response preserves the edit', () => {
        const panel = createPanel(), { input, fieldError } = panel;
        const result = { key: error };
        panel.render();
        input.value = draft;
        input.setSelectionRange(draft.length, draft.length);
        panel.unlock.focus();
        panel.render(result);
        assert.equal(fieldError.textContent, panel.words[error]);
        assert.equal(fieldError.hidden, false);
        assert.equal(input.attributes['aria-invalid'], 'true');
        assert.equal(panel.document.activeElement, input);
        assert.deepEqual([input.selectionStart, input.selectionEnd], [selectionStart, draft.length]);
        if (error === 'pinWrong') {
            panel.paste('٠۱२৩４a56');
            assert.deepEqual([input.selectionStart, input.selectionEnd], [6, 6]);
        } else {
            input.value += '5';
            input.emit('input');
        }
        panel.render(result);
        assert.equal(input.value, '012345');
        assert.equal(fieldError.textContent, '');
        assert.equal(fieldError.hidden, true);
        assert.equal(input.attributes['aria-invalid'], 'false');
    });
}

test('Only a ready PIN form submits and the draft is locked while sending', () => {
    const panel = createPanel();
    panel.render();
    panel.input.value = '012345';
    panel.submit();
    panel.render({ key: 'pinSending' });
    panel.input.select();
    panel.paste('987654');
    assert.equal(panel.input.value, '012345');
    assert.equal(panel.unlock.disabled, true);
    panel.submit();
    panel.block(1);
    panel.submit();
    panel.render();
    panel.hide();
    panel.submit();
    assert.deepEqual(panel.submissions, ['012345']);
});

test('Clearing a network error returns focus from Retry to the draft', () => {
    const panel = createPanel();
    panel.render({ key: 'pinNetwork' });
    assert.equal(panel.retryButton.hidden, false);
    panel.retryButton.focus();
    panel.retryButton.emit('click');
    assert.equal(panel.retries(), 1);
    panel.render();
    assert.equal(panel.retryButton.hidden, true);
    assert.equal(panel.document.activeElement, panel.input);
});
