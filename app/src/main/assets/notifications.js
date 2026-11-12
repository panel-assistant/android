/* Dashboard notification surface. Loaded only for an enabled, admitted HA document. */
(function () {
  'use strict';
  if (window.top !== window) return;
  if (window.__panelNotifications) window.__panelNotifications.teardown();

  var RETENTION_MS = 5 * 60 * 1000;
  var strings = window.__panelNotificationStrings || {};
  function label(key, fallback) { return typeof strings[key] === 'string' && strings[key] ? strings[key] : fallback; }
  var item = null, expiresAt = 0, expiryTimer = null, stopped = false;
  var main = null, root = null, surface = null, shadow = null, menu = null, menuResize = null, menuObserver = null;
  var expanded = false, ready = false, rootObserver = null, bodyObserver = null;
  var waitObserver = null, waitTimer = null;

  function report(value) {
    if (ready === value) return;
    ready = value;
    if (window.haPaneldV2 && typeof window.haPaneldV2.postMessage === 'function') {
      window.haPaneldV2.postMessage(JSON.stringify({
        type: 'notificationRendererReady', payload: { ready: value, version: 1 }
      }));
    }
  }

  function attached() {
    return !stopped && main && main.isConnected && root && root.isConnected &&
      surface && surface.isConnected &&
      main.parentNode === root.shadowRoot && surface.parentNode === root.shadowRoot;
  }

  function menuHost(node) {
    // HA's menu host remains connected in kiosk mode but renders no button.
    if (!node) return null;
    if (node.localName === 'ha-menu-button') return node;
    var trees = node.shadowRoot ? [node.shadowRoot.children, node.children] : [node.children];
    for (var t = 0; t < trees.length; t++) {
      var children = trees[t];
      if (children) for (var i = 0; i < children.length; i++) {
        var found = menuHost(children[i]);
        if (found) return found;
      }
    }
    return null;
  }

  function positionIndicator() {
    if (!attached()) return;
    var candidate = item ? menuHost(main) : null;
    if (!item && menuObserver) { menuObserver.disconnect(); menuObserver = null; }
    if (item && !menuObserver && main.shadowRoot) {
      menuObserver = new MutationObserver(positionIndicator);
      menuObserver.observe(main.shadowRoot, {childList: true, subtree: true});
    }
    if (candidate !== menu) {
      if (menuResize) menuResize.disconnect();
      menu = candidate;
      if (menu) {
        if (menuObserver) menuObserver.disconnect();
        menuObserver = new MutationObserver(positionIndicator);
        // Keep watching the header's shadow ancestors while it renders empty or is replaced.
        var ancestor = menu;
        while (ancestor && ancestor !== root) {
          if (ancestor.shadowRoot) menuObserver.observe(ancestor.shadowRoot, {childList: true, subtree: true});
          var tree = ancestor.getRootNode();
          ancestor = tree && tree.host;
        }
      }
      if (menu && window.ResizeObserver) {
        menuResize = new ResizeObserver(positionIndicator);
        menuResize.observe(menu);
      }
    }
    var button = shadow.getElementById('notification-toggle');
    var control = menu && menu.shadowRoot && menu.shadowRoot.querySelector('ha-icon-button');
    var bounds = control && control.getBoundingClientRect();
    if (bounds && (!bounds.width || !bounds.height || getComputedStyle(control).visibility === 'hidden')) bounds = null;
    button.style.top = bounds ? Math.max(0, bounds.top) + 'px' : 'auto';
    button.style.right = bounds ? Math.max(0, window.innerWidth - bounds.right) + 'px' : '12px';
    button.style.bottom = bounds ? 'auto' : '12px';
  }

  function text(id, value) { shadow.getElementById(id).textContent = value; }

  function render() {
    if (!attached()) return;
    var button = shadow.getElementById('notification-toggle');
    var details = shadow.getElementById('notification-details');
    button.hidden = !item;
    button.disabled = !item;
    button.setAttribute('aria-expanded', expanded ? 'true' : 'false');
    button.setAttribute('aria-label', item ? (item.title || label('reminder', 'Notification')) : label('empty', 'No notifications'));
    text('notification-title', item && item.title ? item.title : label('reminder', 'Notification'));
    text('notification-message', item ? item.message : label('expired', 'The notification has expired or was cleared.'));
    shadow.getElementById('notification-dismiss').disabled = !item;
    details.hidden = !expanded;
    positionIndicator();
  }

  function expireIfDue() {
    if (item && Date.now() >= expiresAt) {
      item = null; expiresAt = 0;
      if (expiryTimer !== null) window.clearTimeout(expiryTimer);
      expiryTimer = null;
      render();
    }
  }

  function clear(id) {
    if (!item || item.id !== id) return false;
    item = null; expiresAt = 0;
    if (expiryTimer !== null) window.clearTimeout(expiryTimer);
    expiryTimer = null;
    render();
    return true;
  }

  function show(value) {
    expireIfDue();
    if (!attached() || !ready || !value || typeof value !== 'object' ||
        typeof value.id !== 'string' || !value.id || value.id.length > 128 ||
        typeof value.message !== 'string' || !value.message || value.message.length > 4096 ||
        (value.title !== undefined && (typeof value.title !== 'string' || value.title.length > 256))) return false;
    if (expanded && item && item.id !== value.id) return false;
    item = {id: value.id, title: value.title || '', message: value.message};
    expiresAt = Date.now() + RETENTION_MS;
    if (expiryTimer !== null) window.clearTimeout(expiryTimer);
    expiryTimer = window.setTimeout(expireIfDue, RETENTION_MS);
    render();
    return true;
  }

  function unmount() {
    report(false);
    if (rootObserver) rootObserver.disconnect();
    rootObserver = null;
    if (surface) surface.remove();
    if (menuResize) menuResize.disconnect();
    if (menuObserver) menuObserver.disconnect();
    menuObserver = menuResize = menu = null;
    main = root = surface = shadow = null;
  }

  function mount() {
    if (stopped) return false;
    var candidate = document.querySelector('home-assistant');
    var candidateMain = candidate && candidate.shadowRoot && candidate.shadowRoot.querySelector('home-assistant-main');
    if (!candidateMain || !candidateMain.isConnected) return false;
    if (attached() && candidateMain === main) return true;
    unmount();
    root = candidate; main = candidateMain;
    surface = document.createElement('panel-assistant-notification-surface');
    surface.setAttribute('aria-label', label('surface', 'Panel notifications'));
    shadow = surface.attachShadow({mode: 'open'});
    shadow.innerHTML = '<style>' +
      ':host{position:fixed;inset:0;z-index:5;pointer-events:none;color:var(--primary-text-color,#212121);font-family:var(--paper-font-body1_-_font-family,Roboto,Arial,sans-serif);}' +
      '*{box-sizing:border-box}button{font:inherit;touch-action:manipulation;-webkit-tap-highlight-color:transparent;cursor:pointer;}' +
      'button:focus-visible{outline:3px solid var(--primary-color,#03a9f4);outline-offset:2px;}' +
      '[hidden]{display:none!important}#notification-toggle{position:fixed;pointer-events:auto;width:24px;height:24px;padding:4px;border:0;border-radius:50%;background:transparent;}' +
      '#notification-dot{display:block;width:16px;height:16px;border:2px solid var(--app-header-background-color,var(--primary-background-color,#fafafa));border-radius:50%;background:var(--warning-color,#ffca28);}' +
      '.details{position:absolute;pointer-events:auto;top:12px;right:12px;left:12px;max-width:560px;max-height:calc(100% - 24px);margin:0 auto;display:flex;flex-direction:column;padding:16px;gap:12px;border:1px solid var(--divider-color,#ddd);border-radius:12px;box-shadow:0 4px 20px #0005;background:var(--card-background-color,#fff);}' +
      '.content{flex:1;min-height:0;overflow:auto;overscroll-behavior:contain;}' +
      'h2{font:600 24px/1.25 Roboto,Arial,sans-serif;margin:0 0 10px;word-break:break-word;overflow-wrap:anywhere;}' +
      'p{font:400 20px/1.4 Roboto,Arial,sans-serif;margin:0;white-space:pre-wrap;word-break:break-word;overflow-wrap:anywhere;}' +
      '.actions{display:flex;gap:10px;flex-shrink:0;justify-content:flex-end;}' +
      '.actions button{min-height:48px;min-width:88px;border:1px solid var(--divider-color,#ddd);border-radius:8px;background:transparent;color:var(--primary-text-color,#212121);padding:10px 16px;font-size:16px;}' +
      '.actions #notification-dismiss{color:var(--primary-color,#007da8);}.actions button:disabled{opacity:.5;cursor:default;}' +
      '@media(prefers-reduced-motion:reduce){*{scroll-behavior:auto!important}}' +
      '@media(forced-colors:active){#notification-dot{background:Highlight;forced-color-adjust:none}}' +
      '</style><button type="button" id="notification-toggle" aria-controls="notification-details" aria-expanded="false" hidden><span id="notification-dot" aria-hidden="true"></span></button>' +
      '<section class="details" id="notification-details" aria-labelledby="notification-title" hidden><div class="content"><h2 id="notification-title"></h2><p id="notification-message"></p></div><div class="actions"><button type="button" id="notification-close">Close</button><button type="button" id="notification-dismiss">Dismiss</button></div></section>';
    text('notification-close', label('close', 'Close'));
    text('notification-dismiss', label('dismiss', 'Dismiss'));
    shadow.getElementById('notification-toggle').addEventListener('click', function () {
      expireIfDue();
      if (!item) return;
      expanded = !expanded; render();
      if (expanded) shadow.getElementById('notification-close').focus();
    });
    shadow.getElementById('notification-close').addEventListener('click', function () {
      expanded = false; render(); shadow.getElementById('notification-toggle').focus();
    });
    shadow.getElementById('notification-dismiss').addEventListener('click', function () {
      if (item) clear(item.id);
      expanded = false; render();
    });
    surface.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && expanded) { event.preventDefault(); expanded = false; render(); shadow.getElementById('notification-toggle').focus(); }
    });
    root.shadowRoot.appendChild(surface);
    render();
    rootObserver = new MutationObserver(function () {
      if (!attached()) { unmount(); waitForMount(); }
    });
    rootObserver.observe(root.shadowRoot, {childList: true});
    report(true);
    return true;
  }

  function stopWaiting() {
    if (waitObserver) waitObserver.disconnect();
    waitObserver = null;
    if (waitTimer !== null) window.clearTimeout(waitTimer);
    waitTimer = null;
  }

  function observeMountCandidates() {
    if (!waitObserver) return;
    waitObserver.observe(document.documentElement, {childList: true, subtree: true});
    var app = document.querySelector('home-assistant');
    if (app && app.shadowRoot) waitObserver.observe(app.shadowRoot, {childList: true});
  }

  function attemptMount() {
    // A rejected layout removes its own nodes; do not observe those mutations as another attempt.
    if (waitObserver) waitObserver.disconnect();
    if (mount()) { stopWaiting(); return; }
    observeMountCandidates();
  }

  function waitForMount() {
    stopWaiting();
    if (mount()) return;
    waitObserver = new MutationObserver(attemptMount);
    observeMountCandidates();
    waitTimer = window.setTimeout(function () { stopWaiting(); report(false); }, 15000);
    if (window.customElements && window.customElements.whenDefined) {
      window.customElements.whenDefined('home-assistant').then(function () {
        if (!stopped && !attached() && waitObserver) attemptMount();
      });
    }
  }

  function onVisible() { if (!document.hidden) expireIfDue(); }
  function onResize() { if (attached()) positionIndicator(); }
  function onLocationChanged() { window.requestAnimationFrame(onResize); }
  function teardown() {
    if (stopped) return;
    stopped = true; stopWaiting();
    if (expiryTimer !== null) window.clearTimeout(expiryTimer);
    expiryTimer = null; item = null; expiresAt = 0;
    if (bodyObserver) bodyObserver.disconnect();
    bodyObserver = null; unmount();
    document.removeEventListener('visibilitychange', onVisible);
    window.removeEventListener('resize', onResize);
    window.removeEventListener('location-changed', onLocationChanged);
    document.removeEventListener('DOMContentLoaded', start);
  }
  window.__panelNotifications = {show: show, clear: clear, teardown: teardown};
  document.addEventListener('visibilitychange', onVisible);
  window.addEventListener('resize', onResize);
  window.addEventListener('location-changed', onLocationChanged);
  function start() {
    if (stopped) return;
    if (document.body) {
      bodyObserver = new MutationObserver(function () { if (!attached() && !stopped) waitForMount(); });
      bodyObserver.observe(document.body, {childList: true});
    }
    waitForMount();
  }
  if (document.documentElement && document.body) start();
  else document.addEventListener('DOMContentLoaded', start, {once: true});
})();
