/* Dashboard notification surface. Loaded only for an enabled, admitted HA document. */
(function () {
  'use strict';
  if (window.top !== window) return;
  if (window.__panelNotifications) window.__panelNotifications.teardown();

  var RETENTION_MS = 5 * 60 * 1000;
  var STRIP_HEIGHT = 48;
  var strings = window.__panelNotificationStrings || {};
  function label(key, fallback) { return typeof strings[key] === 'string' && strings[key] ? strings[key] : fallback; }
  var item = null, expiresAt = 0, expiryTimer = null, stopped = false;
  var main = null, root = null, surface = null, shellStyle = null, shadow = null;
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
      surface && surface.isConnected && shellStyle && shellStyle.isConnected &&
      main.parentNode === root.shadowRoot && surface.parentNode === root.shadowRoot;
  }

  function reserve() {
    if (!attached()) return;
    var detailHeight = expanded ? Math.min(240, Math.max(120, window.innerHeight - 192)) : 0;
    var height = STRIP_HEIGHT + detailHeight;
    shellStyle.textContent =
      'home-assistant-main[data-panel-notifications-main="1"]{' +
      'position:fixed!important;top:' + height + 'px!important;right:0!important;bottom:0!important;left:0!important;' +
      'height:auto!important;width:auto!important;contain:layout;}' +
      'panel-assistant-notification-surface{' +
      'position:fixed;top:0;right:0;left:0;height:' + height + 'px;display:block;' +
      'z-index:5;font-family:var(--paper-font-body1_-_font-family,Roboto,Arial,sans-serif);}' ;
    shadow.querySelector('.details').style.height = detailHeight + 'px';
  }

  function text(id, value) { shadow.getElementById(id).textContent = value; }

  function render() {
    if (!attached()) return;
    var button = shadow.getElementById('notification-toggle');
    var details = shadow.getElementById('notification-details');
    button.disabled = !item;
    button.setAttribute('aria-expanded', expanded ? 'true' : 'false');
    button.setAttribute('aria-label', item ? (item.title || label('reminder', 'Notification')) : label('empty', 'No notifications'));
    text('notification-label', item ? (item.title || label('reminder', 'Notification')) : label('empty', 'No notifications'));
    shadow.getElementById('notification-dot').hidden = !item;
    text('notification-title', item && item.title ? item.title : label('reminder', 'Notification'));
    text('notification-message', item ? item.message : label('expired', 'The notification has expired or was cleared.'));
    shadow.getElementById('notification-dismiss').disabled = !item;
    details.hidden = !expanded;
    reserve();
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
    if (main && main.getAttribute('data-panel-notifications-main') === '1') main.removeAttribute('data-panel-notifications-main');
    if (surface) surface.remove();
    if (shellStyle) shellStyle.remove();
    main = root = surface = shellStyle = shadow = null;
  }

  function mount() {
    if (stopped) return false;
    var candidate = document.querySelector('home-assistant');
    var candidateMain = candidate && candidate.shadowRoot && candidate.shadowRoot.querySelector('home-assistant-main');
    if (!candidateMain || !candidateMain.isConnected) return false;
    if (attached() && candidateMain === main) return true;
    unmount();
    root = candidate; main = candidateMain;
    shellStyle = document.createElement('style');
    shellStyle.setAttribute('data-panel-notifications-style', '1');
    surface = document.createElement('panel-assistant-notification-surface');
    surface.setAttribute('aria-label', label('surface', 'Panel notifications'));
    shadow = surface.attachShadow({mode: 'open'});
    shadow.innerHTML = '<style>' +
      ':host{box-sizing:border-box;color:var(--primary-text-color,#212121);background:var(--primary-background-color,#fafafa);}' +
      '*{box-sizing:border-box}button{font:inherit;touch-action:manipulation;-webkit-tap-highlight-color:transparent;cursor:pointer;}' +
      'button:focus-visible{outline:3px solid var(--primary-color,#03a9f4);outline-offset:-3px;}' +
      '[hidden]{display:none!important}.strip{height:48px;display:flex;align-items:center;justify-content:flex-end;padding:0 12px;border-bottom:1px solid var(--divider-color,#ddd);}' +
      '#notification-toggle{height:48px;min-width:48px;max-width:100%;display:flex;gap:8px;align-items:center;justify-content:center;border:0;background:transparent;color:inherit;padding:0 10px;font-size:14px;}' +
      '#notification-toggle:disabled{color:var(--secondary-text-color,#727272);cursor:default;}' +
      '#notification-dot{width:8px;height:8px;flex-shrink:0;border-radius:50%;background:var(--primary-color,#03a9f4);}' +
      '#notification-label{display:block;max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}' +
      '.details{display:flex;flex-direction:column;padding:16px;gap:12px;border-bottom:1px solid var(--divider-color,#ddd);background:var(--card-background-color,#fff);}' +
      '.content{flex:1;min-height:0;overflow:auto;overscroll-behavior:contain;}' +
      'h2{font:600 24px/1.25 Roboto,Arial,sans-serif;margin:0 0 10px;word-break:break-word;overflow-wrap:anywhere;}' +
      'p{font:400 20px/1.4 Roboto,Arial,sans-serif;margin:0;white-space:pre-wrap;word-break:break-word;overflow-wrap:anywhere;}' +
      '.actions{display:flex;gap:10px;flex-shrink:0;justify-content:flex-end;}' +
      '.actions button{min-height:48px;min-width:88px;border:1px solid var(--divider-color,#ddd);border-radius:8px;background:transparent;color:var(--primary-text-color,#212121);padding:10px 16px;font-size:16px;}' +
      '.actions #notification-dismiss{color:var(--primary-color,#007da8);}.actions button:disabled{opacity:.5;cursor:default;}' +
      '@media(prefers-reduced-motion:reduce){*{scroll-behavior:auto!important}}' +
      '@media(forced-colors:active){#notification-dot{background:Highlight;forced-color-adjust:none}}' +
      '</style><div class="strip"><button type="button" id="notification-toggle" aria-controls="notification-details" aria-expanded="false"><span id="notification-dot" aria-hidden="true" hidden></span><span id="notification-label">No notifications</span></button></div>' +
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
    main.setAttribute('data-panel-notifications-main', '1');
    root.shadowRoot.appendChild(shellStyle); root.shadowRoot.appendChild(surface);
    reserve(); render();
    rootObserver = new MutationObserver(function () {
      if (!attached()) { unmount(); waitForMount(); }
    });
    rootObserver.observe(root.shadowRoot, {childList: true});
    var bounds = main.getBoundingClientRect(), stripBounds = surface.getBoundingClientRect();
    if (bounds.top < stripBounds.bottom - 1 || bounds.height < 100) { unmount(); return false; }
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
  function onResize() { if (attached()) reserve(); }
  function teardown() {
    if (stopped) return;
    stopped = true; stopWaiting();
    if (expiryTimer !== null) window.clearTimeout(expiryTimer);
    expiryTimer = null; item = null; expiresAt = 0;
    if (bodyObserver) bodyObserver.disconnect();
    bodyObserver = null; unmount();
    document.removeEventListener('visibilitychange', onVisible);
    window.removeEventListener('resize', onResize);
    document.removeEventListener('DOMContentLoaded', start);
  }
  window.__panelNotifications = {show: show, clear: clear, teardown: teardown};
  document.addEventListener('visibilitychange', onVisible);
  window.addEventListener('resize', onResize);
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
