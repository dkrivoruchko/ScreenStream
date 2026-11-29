function createPresentation(viewportLayout, callbacks) {
    const shell = byId('shell'), viewport = byId('viewport'), stage = byId('image-stage');
    const caption = byId('caption'), controls = byId('controls'), menu = byId('menu');
    const fullscreenButton = byId('fullscreen'), more = byId('more');
    const topBar = byId('top-bar'), bottomBar = byId('bottom-bar');
    const statusPanel = byId('status-panel'), stateMessage = byId('state-message'), placeholder = byId('placeholder');
    const recovery = byId('recovery'), retryButton = byId('recovery-retry'), alternateButton = byId('recovery-alternate');
    const stateLogo = byId('state-logo'), captionText = byId('caption-text'), tooltip = byId('control-tooltip');
    const infoConnection = byId('info-connection'), infoImage = byId('info-image'), infoSize = byId('info-size');
    const infoNotice = byId('info-notice'), infoNoticeLabel = byId('info-notice-label');
    const methodButtons = ['mjpeg', 'jpeg'].map(method => ({ method, button: byId('method-' + method) }));
    let tooltipButton = null, hoveredControl = null, touchUntil = 0;
    let display = null, mode = 'fit', image = null, width = 0, height = 0;
    let inactivity = null, interacting = false, menuOpen = false, imageTap = null, tapHidControls = false;
    let fullscreenAttempt = null;
    let selectedMethod = 'mjpeg', started = false, paused = false;
    const fullRequest = shell.requestFullscreen || shell.webkitRequestFullscreen;
    const fullExit = document.exitFullscreen || document.webkitExitFullscreen;
    fullscreenButton.hidden = !fullRequest || !fullExit;
    const pictureInPicture = createPictureInPicture(byId('pip'), byId('pip-video'), callbacks);
    function fullscreenElement() {
        return document.fullscreenElement || document.webkitFullscreenElement;
    }
    function showBlocks() {
        tapHidControls = false;
        const changed = caption.classList.contains('autohidden') || controls.classList.contains('autohidden');
        caption.classList.remove('autohidden'); controls.classList.remove('autohidden');
        if (changed) { shell.classList.remove('hud-hiding'); layout(); }
    }
    function hideTooltip() { tooltip.hidden = true; tooltipButton = null; }
    function positionTooltip() {
        if (!tooltipButton) return;
        const visible = viewportLayout.bounds();
        const bounds = tooltipButton.getBoundingClientRect(), origin = shell.getBoundingClientRect();
        const left = bounds.left - origin.left + (bounds.width - tooltip.offsetWidth) / 2;
        tooltip.style.left = Math.max(visible.left + 8, Math.min(visible.right - tooltip.offsetWidth - 8, left)) + 'px';
        const above = bounds.top - origin.top - tooltip.offsetHeight - 8;
        const top = above >= visible.top + 8 ? above : bounds.bottom - origin.top + 8;
        tooltip.style.top = Math.max(visible.top, Math.min(visible.bottom - tooltip.offsetHeight, top)) + 'px';
    }
    function showTooltip(button) {
        if (!button || button.disabled || button.hidden || menuOpen || Date.now() < touchUntil) return;
        const label = button.getAttribute('data-tooltip');
        if (!label) return;
        tooltipButton = button; text(tooltip, label); tooltip.hidden = false; positionTooltip();
    }
    function holdsFocus() {
        return !shell.classList.contains('pointer-input') &&
            (controls.contains(document.activeElement) || menu.contains(document.activeElement));
    }
    function autoHidingBlocks() {
        const blocks = [];
        if (!display) return blocks;
        if (!caption.hidden && display.titleLayout.presentation === 'overlay' && display.titleLayout.autoHide) blocks.push(caption);
        if (!controls.hidden && display.controlsLayout.presentation === 'overlay' && display.controlsLayout.autoHide) blocks.push(controls);
        return blocks;
    }
    function hideBlocks(blocks) {
        if (!blocks.length) return;
        blocks.forEach(block => block.classList.add('autohidden'));
        if (blocks.indexOf(controls) !== -1) hideTooltip();
        shell.classList.add('hud-hiding'); layout();
    }
    function clearInactivity() { clearTimeout(inactivity); inactivity = null; }
    function activity() {
        if (paused) return;
        showBlocks();
        clearInactivity();
        inactivity = setTimeout(() => {
            inactivity = null;
            if (interacting || menuOpen || hoveredControl || holdsFocus()) return;
            hideBlocks(autoHidingBlocks());
        }, 4000);
    }
    function canTapImage() {
        return image && !paused && !menuOpen && !holdsFocus() && !shell.classList.contains('access-screen');
    }
    function rejectImageTap() { if (imageTap) imageTap.valid = false; }
    function clearImageTap() {
        if (!imageTap) return;
        const target = imageTap.target;
        imageTap = null;
        target.removeEventListener('touchmove', moveTouch);
        target.removeEventListener('touchend', endTouch);
        target.removeEventListener('touchcancel', endTouch);
    }
    function startTouch(event) {
        const point = event.touches.length === 1 ? event.touches[0] : null;
        const candidate = point && point.touchType !== 'stylus' && event.target === image && canTapImage() && autoHidingBlocks().length;
        touchUntil = Date.now() + 1000;
        shell.classList.add('pointer-input'); hoveredControl = null; hideTooltip(); interacting = true;
        if (point) clearImageTap();
        else rejectImageTap();
        if (!candidate) { activity(); return; }
        imageTap = {
            target: image, id: point.identifier, x: point.clientX, y: point.clientY, time: event.timeStamp,
            scrollLeft: viewport.scrollLeft, scrollTop: viewport.scrollTop, valid: true
        };
        // JPEG polling can detach the starting image before the touch ends on it.
        image.addEventListener('touchmove', moveTouch, { passive: true });
        image.addEventListener('touchend', endTouch, { passive: false });
        image.addEventListener('touchcancel', endTouch);
    }
    function nearTapStart(tap, point) {
        return Math.hypot(point.clientX - tap.x, point.clientY - tap.y) <= 10;
    }
    function moveTouch(event) {
        if (!imageTap || !imageTap.valid) return;
        const point = event.touches[0];
        if (event.touches.length === 1 && point.identifier === imageTap.id && nearTapStart(imageTap, point)) return;
        rejectImageTap(); activity();
    }
    function endTouch(event) {
        touchUntil = Date.now() + 1000;
        interacting = event.touches.length > 0;
        const tap = imageTap;
        const point = tap && Array.prototype.find.call(event.changedTouches, touch => touch.identifier === tap.id);
        // Document capture removes the target listener before it can settle a connected image twice.
        if (point || !interacting) clearImageTap();
        else rejectImageTap();
        if (!point || !tap.valid || interacting || event.type !== 'touchend' || !event.cancelable || event.defaultPrevented ||
            !nearTapStart(tap, point) || !canTapImage() ||
            viewport.scrollLeft !== tap.scrollLeft || viewport.scrollTop !== tap.scrollTop ||
            document.elementFromPoint(point.clientX, point.clientY) !== image) { activity(); return; }
        const blocks = autoHidingBlocks();
        if (!blocks.length) { activity(); return; }
        // Even a stationary hold can generate a click at the release point after the overlays appear.
        event.preventDefault();
        if (!event.defaultPrevented || event.timeStamp - tap.time > 350) { activity(); return; }
        if (blocks.some(block => !block.classList.contains('autohidden'))) {
            // Hiding the controls can itself make a button lose focus or pointer hover.
            tapHidControls = blocks.indexOf(controls) !== -1;
            clearInactivity(); hideBlocks(blocks);
        } else activity();
    }
    function sizeImage() {
        viewport.classList.toggle('view-fit', mode === 'fit');
        viewport.classList.toggle('view-width', mode === 'width');
        // The stage owns only natural extent; CSS follows the final viewport after scrollbars.
        stage.style.width = image && mode === 'original' ? width + 'px' : '100%';
        stage.style.height = image && mode === 'original' ? height + 'px' : mode === 'width' ? 'auto' : '100%';
        if (!image || !width || !height) return;
        if (mode === 'fit') {
            // Fit removes scrollbars before measuring, so a previous mode cannot narrow it.
            const scale = Math.min(viewport.clientWidth / width, viewport.clientHeight / height);
            image.style.width = Math.max(1, width * scale) + 'px';
            image.style.height = Math.max(1, height * scale) + 'px';
            viewport.scrollLeft = viewport.scrollTop = 0;
        } else if (mode === 'original') {
            image.style.width = width + 'px'; image.style.height = height + 'px';
        } else {
            // Native width/auto-height layout resolves vertical overflow without a JS feedback loop.
            image.style.width = image.style.height = '';
        }
    }
    function layout(value) {
        const visible = value || viewportLayout.bounds();
        const bottom = shell.clientHeight - visible.bottom, center = visible.left + visible.width / 2;
        const blocks = display ? [{ node: controls, settings: display.controlsLayout }, { node: caption, settings: display.titleLayout }] : [];
        const reserved = { top: visible.top, bottom };
        // Measure after applying presentation and width; only bars reserve image space.
        blocks.forEach(block => {
            const node = block.node, settings = block.settings;
            if (node.hidden) return;
            node.classList.toggle('separate-bar', settings.presentation === 'bar');
            node.style.left = center + 'px';
            const inset = node === caption && settings.presentation !== 'bar' ? (visible.width <= 600 ? 16 : visible.width * .05) : 0;
            node.style.maxWidth = Math.max(0, visible.width - inset) + 'px';
            block.edge = settings.position === 'top' ? 'top' : 'bottom';
            block.height = node.offsetHeight;
            node.classList.toggle('at-top', block.edge === 'top');
            node.style[block.edge === 'top' ? 'bottom' : 'top'] = '';
            if (settings.presentation === 'bar') {
                node.style[block.edge] = reserved[block.edge] + 'px';
                reserved[block.edge] += block.height;
            }
        });
        const totals = { top: reserved.top, bottom: reserved.bottom };
        const occupied = { top: reserved.top, bottom: reserved.bottom };
        // Each group keeps controls outermost. Visible overlays pack inside the bars;
        // hidden overlays retain their full-stack position while fading out.
        blocks.forEach(block => {
            const node = block.node;
            if (node.hidden || block.settings.presentation === 'bar') return;
            const edge = block.edge, hidden = node.classList.contains('autohidden');
            node.style[edge] = (hidden ? totals[edge] : occupied[edge]) + 'px';
            totals[edge] += block.height;
            if (!hidden) occupied[edge] += block.height;
        });
        topBar.style.height = reserved.top + 'px'; bottomBar.style.height = reserved.bottom + 'px';
        viewport.style.top = reserved.top + 'px'; viewport.style.bottom = reserved.bottom + 'px';
        viewport.style.left = visible.left + 'px'; viewport.style.right = shell.clientWidth - visible.right + 'px';
        menu.style.left = center + 'px'; menu.style.marginLeft = '0';
        menu.style.transform = 'translateX(-50%)';
        menu.style.maxWidth = Math.max(0, visible.width - 16) + 'px';
        if (statusPanel.parentNode === shell) {
            let statusBottom = occupied.bottom + 8;
            let statusHeight = Math.max(0, shell.clientHeight - occupied.top - statusBottom - 8);
            if (statusHeight < (recovery.hidden ? 48 : 96)) {
                // Recovery stays scrollable above the HUD when the free strip is too short.
                statusBottom = bottom + 4;
                statusHeight = Math.max(0, visible.height - 8);
            }
            statusPanel.style.bottom = statusBottom + 'px'; statusPanel.style.left = center + 'px';
            statusPanel.style.maxWidth = Math.max(0, visible.width - 24) + 'px';
            statusPanel.style.maxHeight = statusHeight + 'px';
            viewportLayout.keepFocusVisible(statusPanel);
        }
        menu.style.top = menu.style.bottom = '';
        const edge = display && display.controlsLayout.position === 'top' ? 'top' : 'bottom';
        menu.style[edge] = totals[edge] + 4 + 'px';
        const menuSpace = shell.clientHeight - totals.top - totals.bottom - 12;
        if (menuSpace < 48) {
            // In a very short window the scrollable panel may cover the HUD, but stays reachable.
            menu.style.bottom = ''; menu.style.top = visible.top + 4 + 'px';
        }
        menu.style.maxHeight = Math.max(0, menuSpace < 48 ? visible.height - 8 : menuSpace) + 'px';
        viewportLayout.keepFocusVisible(menu);
        const stateTop = totals.top - reserved.top, stateBottom = totals.bottom - reserved.bottom;
        const stateHeight = Math.max(0, viewport.clientHeight - stateTop - stateBottom);
        placeholder.style.top = stateTop + stateHeight / 2 + 'px';
        placeholder.style.maxHeight = Math.max(0, stateHeight - 32) + 'px';
        stateLogo.style.width = Math.max(40, stateHeight - 264) + 'px';
        sizeImage(); positionTooltip();
    }
    function sameLayout(previous, next) {
        return previous.position === next.position && previous.presentation === next.presentation &&
            previous.autoHide === next.autoHide;
    }
    function sameDisplay(previous, next) {
        return !!previous && previous.background === next.background && previous.title === next.title &&
            previous.titleEnabled === next.titleEnabled &&
            sameLayout(previous.titleLayout, next.titleLayout) && sameLayout(previous.controlsLayout, next.controlsLayout);
    }
    function applyBackground() {
        const background = display && /^#[0-9a-fA-F]{6}$/.test(display.background) ? display.background : '#101418';
        shell.style.backgroundColor = shell.classList.contains('empty-screen') || shell.classList.contains('access-screen') ? '' : background;
        return background;
    }
    function setStatus(value) {
        const focused = recovery.contains(document.activeElement) ? document.activeElement : null;
        const parent = value.empty ? placeholder : shell;
        const moved = statusPanel.parentNode !== parent;
        const changed = moved || stateMessage.textContent !== value.message ||
            stateLogo.hidden !== !value.logo ||
            statusPanel.hidden !== (value.access || !value.message) ||
            retryButton.hidden === value.retry || alternateButton.hidden === value.alternate ||
            statusPanel.classList.contains('status-failed') !== value.failed;
        shell.classList.toggle('empty-screen', value.empty);
        applyBackground();
        placeholder.style.display = value.access ? 'none' : '';
        stateLogo.hidden = !value.logo;
        if (moved) {
            parent.appendChild(statusPanel);
            statusPanel.removeAttribute('style');
        }
        statusPanel.classList.toggle('status-overlay', !value.empty);
        statusPanel.classList.toggle('status-compact', !value.retry && !value.alternate);
        statusPanel.classList.toggle('status-failed', value.failed);
        if (stateMessage.textContent !== value.message) text(stateMessage, value.message);
        statusPanel.hidden = value.access || !value.message;
        retryButton.hidden = !value.retry;
        alternateButton.hidden = !value.alternate;
        recovery.hidden = !value.retry && !value.alternate;
        if (changed) layout();
        if (focused && !value.access) {
            if (!focused.hidden && !recovery.hidden && !statusPanel.hidden) {
                if (document.activeElement !== focused) focused.focus();
            } else {
                activity(); (controls.hidden ? viewport : more).focus();
            }
        }
    }
    function configure(value, force) {
        // Unchanged snapshots must not reset the viewer's inactivity timer.
        if (!force && sameDisplay(display, value)) return;
        rejectImageTap();
        display = value;
        shell.classList.remove('access-screen');
        const background = applyBackground();
        const channels = [1, 3, 5].map(offset => {
            const channel = parseInt(background.substr(offset, 2), 16) / 255;
            return channel <= .04045 ? channel / 12.92 : Math.pow((channel + .055) / 1.055, 2.4);
        });
        const luminance = .2126 * channels[0] + .7152 * channels[1] + .0722 * channels[2];
        // Choose whichever of black or white has stronger contrast against the shared background.
        shell.classList.toggle('dark-bar-text', (luminance + .05) / .05 > 1.05 / (luminance + .05));
        text(captionText, value.title);
        caption.title = value.title;
        document.title = value.title || words.app;
        caption.hidden = !value.titleEnabled;
        controls.hidden = false;
        activity(); layout();
    }
    function setFrame(value, w, h) {
        if (!value) rejectImageTap();
        image = value;
        width = w; height = h;
        pictureInPicture.setImage(value);
        placeholder.hidden = !!image;
        sizeImage();
    }
    function closeMenu(focus) {
        menuOpen = false; menu.hidden = true; more.setAttribute('aria-expanded', 'false');
        shell.classList.remove('menu-open');
        if (focus) more.focus();
        hideTooltip(); activity();
    }
    function toggleMenu() {
        rejectImageTap();
        hideTooltip();
        if (menuOpen) { closeMenu(true); return; }
        menuOpen = true; menu.hidden = false; more.setAttribute('aria-expanded', 'true');
        shell.classList.add('menu-open');
        activity(); layout();
        const method = byId('method-' + selectedMethod);
        (method.disabled ? menu : method).focus();
    }
    function render(value) {
        selectedMethod = value.method;
        text(alternateButton, value.method === 'mjpeg' ? words.useJpeg : words.useMjpeg);
        methodButtons.forEach(choice => {
            choice.button.setAttribute('aria-pressed', choice.method === value.method ? 'true' : 'false');
            choice.button.disabled = !value.methodEnabled;
        });
        text(infoConnection, words[value.connection] || value.connection);
        text(infoImage, words[value.image]);
        text(infoNotice, value.notice ? words[value.notice] : '');
        infoNoticeLabel.hidden = infoNotice.hidden = !value.notice;
        infoSize.dir = value.width && value.height ? 'ltr' : locale.dir;
        text(infoSize, value.width && value.height ? value.width + ' × ' + value.height : words.unknownSize);
        const status = value.status;
        setStatus({
            message: status.key ? words[status.key] || words.connecting : '',
            retry: status.retry, alternate: status.alternate, failed: status.failed,
            access: status.access, empty: status.empty, logo: status.logo
        });
    }
    function revokeFrame() { setFrame(null, 0, 0); }
    function start() {
        if (started) return;
        started = true;
        const labels = document.querySelectorAll('[data-word]');
        for (let i = 0; i < labels.length; i += 1) text(labels[i], words[labels[i].getAttribute('data-word')]);
        const controlLabels = document.querySelectorAll('[data-label]');
        for (let i = 0; i < controlLabels.length; i += 1) labelControl(controlLabels[i], words[controlLabels[i].getAttribute('data-label')]);
        const accessibleLabels = document.querySelectorAll('[data-a11y]');
        for (let i = 0; i < accessibleLabels.length; i += 1) accessibleLabels[i].setAttribute('aria-label', words[accessibleLabels[i].getAttribute('data-a11y')]);
        const directionalSurfaces = document.querySelectorAll('[data-locale-dir]');
        for (let i = 0; i < directionalSurfaces.length; i += 1) directionalSurfaces[i].dir = locale.dir;
        stateLogo.src = byId('pin-logo').src;
        retryButton.addEventListener('click', callbacks.retry);
        alternateButton.addEventListener('click', callbacks.switchMethod);
        methodButtons.forEach(choice => choice.button.addEventListener('click', () => callbacks.selectMethod(choice.method)));
        pictureInPicture.start();
        fullscreenButton.addEventListener('click', () => {
            const attempt = { fail: null };
            fullscreenAttempt = attempt;
            const failed = () => {
                if (fullscreenAttempt !== attempt) return;
                fullscreenAttempt = null;
                callbacks.notice('fullscreenError');
            };
            try {
                const result = fullscreenElement() ? fullExit.call(document) : fullRequest.call(shell);
                // Promise APIs also dispatch error events; only legacy void APIs need the event fallback.
                if (result && result.catch) result.catch(failed);
                else attempt.fail = failed;
            } catch (_) { failed(); }
        });
        ['fullscreenerror', 'webkitfullscreenerror'].forEach(name => {
            document.addEventListener(name, () => { if (fullscreenAttempt && fullscreenAttempt.fail) fullscreenAttempt.fail(); });
        });
        ['fullscreenchange', 'webkitfullscreenchange'].forEach(name => {
            document.addEventListener(name, () => {
                const active = !!fullscreenElement();
                fullscreenButton.setAttribute('aria-pressed', active ? 'true' : 'false');
                labelControl(fullscreenButton, active ? words.leaveFullscreen : words.fullscreen);
                if (tooltipButton === fullscreenButton) showTooltip(fullscreenButton);
            });
        });
        const modes = ['fit', 'original', 'width'];
        modes.forEach(value => byId('view-' + value).addEventListener('click', () => {
            mode = value;
            modes.forEach(name => byId('view-' + name).setAttribute('aria-pressed', name === mode ? 'true' : 'false'));
            viewport.scrollLeft = viewport.scrollTop = 0;
            sizeImage(); activity();
        }));
        more.addEventListener('click', toggleMenu);
        document.addEventListener('click', event => {
            if (menuOpen && !menu.contains(event.target) && !more.contains(event.target)) closeMenu(false);
        });
        document.addEventListener('keydown', event => {
            rejectImageTap();
            touchUntil = 0;
            shell.classList.remove('pointer-input');
            activity();
            if (event.key === 'Escape' || event.key === 'BrowserBack') {
                hideTooltip();
                if (menuOpen) { event.preventDefault(); closeMenu(true); }
                return;
            }
            if (controls.contains(document.activeElement)) showTooltip(document.activeElement);
        });
        document.addEventListener('mousemove', activity);
        document.addEventListener('touchstart', startTouch, { passive: true });
        document.addEventListener('touchmove', moveTouch, { passive: true });
        document.addEventListener('touchend', endTouch, { capture: true, passive: false });
        document.addEventListener('touchcancel', endTouch, true);
        document.addEventListener('dragstart', rejectImageTap);
        document.addEventListener('contextmenu', rejectImageTap);
        document.addEventListener('mousedown', () => { shell.classList.add('pointer-input'); hideTooltip(); interacting = true; activity(); });
        document.addEventListener('mouseup', () => { interacting = false; activity(); });
        const buttons = controls.querySelectorAll('button');
        for (let i = 0; i < buttons.length; i += 1) {
            const button = buttons[i];
            button.addEventListener('mouseenter', () => {
                if (Date.now() < touchUntil) return;
                hoveredControl = button; showTooltip(button); activity();
            });
            button.addEventListener('mouseleave', () => {
                hoveredControl = null; hideTooltip();
                if (!tapHidControls) activity();
            });
            button.addEventListener('focus', () => {
                activity();
                if (!shell.classList.contains('pointer-input')) showTooltip(button);
            });
            button.addEventListener('blur', () => {
                hideTooltip();
                if (!tapHidControls) activity();
            });
        }
        viewportLayout.watch(layout);
    }
    return { start, configure, setFrame, revokeFrame, render, closeMenu, activity,
        resume: () => { paused = false; activity(); },
        pause: () => {
            paused = true; clearImageTap(); clearInactivity(); fullscreenAttempt = null;
            interacting = false; hoveredControl = null; hideTooltip(); pictureInPicture.stop();
        },
        accessDenied: () => {
            rejectImageTap();
            hoveredControl = null;
            shell.classList.add('access-screen');
            shell.style.backgroundColor = '';
            closeMenu(false); controls.hidden = caption.hidden = true; pictureInPicture.stop(); layout();
        } };
}
