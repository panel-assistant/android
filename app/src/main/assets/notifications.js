/* Transient arrival presentation; Home Assistant owns the pending notification list. */
(function () {
  'use strict';
  if (window.top !== window) return;
  if (window.__panelNotifications) window.__panelNotifications.teardown();

  var levels = {passive: 0, active: 1, 'time-sensitive': 2, critical: 3};
  var durations = {active: 5000, 'time-sensitive': 10000, critical: 20000};
  var strings = window.__panelNotificationStrings || {};
  var root = null, main = null, surface = null, shadow = null, connection = null;
  var records = Object.create(null), pending = new Map(), seen = new Set();
  var presentation = null, collapseTimer = null, pendingTimer = null;
  var unsubscribe = null, rootObserver = null, bodyObserver = null, waitTimer = null, waitPoll = null;
  var stopped = false, ready = false, snapshotReceived = false, generation = 0;
  function label(key, fallback) { return typeof strings[key] === 'string' && strings[key] ? strings[key] : fallback; }
  function attached() { return !stopped && main && main.isConnected && root && root.isConnected && surface && surface.isConnected && main.parentNode === root.shadowRoot; }
  function report(value) {
    if (ready === value) return;
    ready = value;
    if (window.haPaneldV2 && typeof window.haPaneldV2.postMessage === 'function') {
      window.haPaneldV2.postMessage(JSON.stringify({type: 'notificationRendererReady', payload: {ready: value, version: 2}}));
    }
  }
  function collapse() {
    if (collapseTimer !== null) window.clearTimeout(collapseTimer);
    collapseTimer = null;
    presentation = null;
    if (shadow) shadow.getElementById('notification-arrival').hidden = true;
  }
  function clearTransient() {
    collapse();
    pending.forEach(function (intent) { intent.resolve(false); }); pending.clear();
    if (pendingTimer !== null) window.clearTimeout(pendingTimer);
    pendingTimer = null;
  }
  function render() {
    if (!attached() || !presentation) return;
    var record = records[presentation.id];
    if (!record) { collapse(); return; }
    var card = shadow.getElementById('notification-arrival');
    card.setAttribute('data-prominence', presentation.prominence);
    card.setAttribute('role', presentation.prominence === 'critical' ? 'alert' : 'status');
    shadow.getElementById('notification-title').textContent = typeof record.title === 'string' ? record.title.slice(0, 1024) : label('reminder', 'Notification');
    shadow.getElementById('notification-message').textContent = typeof record.message === 'string' ? record.message.slice(0, 16384) : '';
    shadow.getElementById('notification-dismiss').disabled = presentation.dismissing;
    card.hidden = false;
  }
  function present(intent) {
    if (!attached() || !ready || !records[intent.id]) return;
    var remaining = intent.receivedAt + durations[intent.prominence] - performance.now();
    if (remaining <= 0 || (presentation && levels[presentation.prominence] > levels[intent.prominence])) return;
    collapse();
    presentation = {id: intent.id, prominence: intent.prominence, dismissing: false};
    render();
    collapseTimer = window.setTimeout(collapse, remaining);
  }
  function flushPending() {
    if (pendingTimer !== null) window.clearTimeout(pendingTimer);
    pendingTimer = null;
    var now = performance.now(), next = Infinity;
    pending.forEach(function (intent, id) {
      if (now >= intent.waitUntil || !intent.admit()) { pending.delete(id); intent.resolve(false); }
      else if (records[id]) {
        pending.delete(id); remember(id);
        if (intent.prominence !== 'passive') present(intent);
        intent.resolve(true);
      }
      else next = Math.min(next, intent.waitUntil);
    });
    if (next !== Infinity) pendingTimer = window.setTimeout(flushPending, Math.max(1, next - now));
  }
  function update(event) {
    if (!attached() || !event || !event.notifications || typeof event.notifications !== 'object') return;
    if (event.type === 'current') {
      // A reconnect snapshot is reconciliation, never a new arrival or permission to replay.
      if (snapshotReceived) clearTransient();
      records = Object.create(null); snapshotReceived = true;
    } else if (event.type !== 'added' && event.type !== 'updated' && event.type !== 'removed') return;
    Object.keys(event.notifications).forEach(function (id) {
      if (event.type === 'removed') {
        delete records[id];
        if (pending.has(id)) { pending.get(id).resolve(false); pending.delete(id); }
        if (presentation && presentation.id === id) collapse();
      } else {
        var record = event.notifications[id];
        if (record && typeof record === 'object') records[id] = record;
      }
    });
    if (snapshotReceived) report(true);
    render(); flushPending();
  }
  function remember(id) {
    seen.add(id);
    while (seen.size > 64) seen.delete(seen.values().next().value);
  }
  function show(value, admit) {
    if (!attached() || !ready || !value || typeof value.id !== 'string' || !value.id || value.id.length > 128) return Promise.resolve(false);
    var prominence = value.prominence === undefined ? 'passive' : value.prominence;
    if (!Object.prototype.hasOwnProperty.call(levels, prominence)) return Promise.resolve(false);
    admit = typeof admit === 'function' ? admit : function () { return true; };
    if (!admit()) return Promise.resolve(false);
    if (seen.has(value.id)) return Promise.resolve(true);
    var now = performance.now();
    var intent = {id: value.id, prominence: prominence, receivedAt: now, waitUntil: now + 2000, admit: admit};
    if (records[value.id]) {
      remember(value.id);
      if (prominence !== 'passive') present(intent);
      return Promise.resolve(true);
    }
    // The native queue was created before delivery, but its subscription callback can follow
    // the arrival command. Retain bounded metadata under the original execution/deadline guard.
    return new Promise(function (resolve) {
      intent.resolve = resolve;
      if (pending.has(value.id)) pending.get(value.id).resolve(false);
      if (pending.size >= 8) {
        var oldest = pending.keys().next().value;
        pending.get(oldest).resolve(false); pending.delete(oldest);
      }
      pending.set(value.id, intent); flushPending();
    });
  }
  function dismiss() {
    if (!presentation || presentation.dismissing || !attached()) return;
    var owned = presentation, ownedGeneration = generation;
    owned.dismissing = true; render();
    // The subscription removal, not this promise, owns disappearance. A stale completion
    // must not affect a newer arrival or a replacement HA document.
    Promise.resolve().then(function () {
      if (!attached() || generation !== ownedGeneration || presentation !== owned) return;
      return root.hass.callService('persistent_notification', 'dismiss', {notification_id: owned.id});
    }).catch(function () {
      if (generation === ownedGeneration && presentation === owned) { owned.dismissing = false; render(); }
    });
  }
  function disconnected() { report(false); clearTransient(); records = Object.create(null); snapshotReceived = false; }
  function unmount() {
    generation++; report(false); clearTransient();
    if (rootObserver) rootObserver.disconnect();
    rootObserver = null;
    if (connection) connection.removeEventListener('disconnected', disconnected);
    if (unsubscribe) unsubscribe();
    unsubscribe = null;
    if (surface) surface.remove();
    root = main = surface = shadow = connection = null;
    records = Object.create(null); snapshotReceived = false;
  }
  function mount() {
    if (stopped) return false;
    var candidate = document.querySelector('home-assistant');
    var candidateMain = candidate && candidate.shadowRoot && candidate.shadowRoot.querySelector('home-assistant-main');
    var hass = candidate && candidate.hass;
    if (!candidateMain || !candidateMain.isConnected || !hass || !hass.connection || !hass.connected || typeof hass.connection.subscribeMessage !== 'function') return false;
    if (attached() && main === candidateMain && connection === hass.connection) return true;
    unmount(); root = candidate; main = candidateMain; connection = hass.connection;
    surface = document.createElement('panel-assistant-notification-surface');
    shadow = surface.attachShadow({mode: 'open'});
    shadow.innerHTML = '<style>' +
      ':host{position:fixed;inset:0;z-index:5;pointer-events:none;color:var(--primary-text-color,#212121);font-family:var(--paper-font-body1_-_font-family,Roboto,Arial,sans-serif)}' +
      '*{box-sizing:border-box}[hidden]{display:none!important}' +
      '#notification-arrival{position:absolute;pointer-events:auto;bottom:12px;right:12px;left:12px;margin:0 auto;max-width:440px;max-height:calc(100% - 24px);display:flex;flex-direction:column;gap:8px;padding:12px;border:1px solid var(--divider-color,#ddd);border-radius:12px;box-shadow:0 4px 16px #0004;background:var(--card-background-color,#fff)}' +
      '#notification-arrival[data-prominence="time-sensitive"]{top:12px;bottom:auto;max-width:560px;border-top:5px solid var(--warning-color,#ffca28)}' +
      '#notification-arrival[data-prominence="critical"]{top:12px;bottom:auto;max-width:560px;padding:20px;border:3px solid var(--error-color,#db4437)}' +
      '.content{min-height:0;overflow:auto;overscroll-behavior:contain}h2{font:600 18px/1.25 Roboto,Arial,sans-serif;margin:0 0 6px;overflow-wrap:anywhere}' +
      'p{font:400 16px/1.4 Roboto,Arial,sans-serif;margin:0;white-space:pre-wrap;overflow-wrap:anywhere;display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}' +
      '[data-prominence="critical"] h2{font-size:28px}[data-prominence="critical"] p{font-size:22px;-webkit-line-clamp:8}' +
      '.actions{display:flex;gap:6px;flex-shrink:0;flex-wrap:wrap;justify-content:flex-end}button{font:inherit;min-height:48px;min-width:48px;padding:8px 12px;border:1px solid var(--divider-color,#ddd);border-radius:8px;background:transparent;color:inherit;touch-action:manipulation;cursor:pointer}' +
      'button:focus-visible{outline:3px solid var(--primary-color,#03a9f4);outline-offset:2px}button:disabled{opacity:.5;cursor:default}' +
      '</style><section id="notification-arrival" hidden><div class="content"><h2 id="notification-title"></h2><p id="notification-message"></p></div><div class="actions"><button type="button" id="notification-view"></button><button type="button" id="notification-close"></button><button type="button" id="notification-dismiss"></button></div></section>';
    shadow.getElementById('notification-view').textContent = label('view', 'View notifications');
    shadow.getElementById('notification-close').textContent = label('close', 'Close');
    shadow.getElementById('notification-dismiss').textContent = label('dismiss', 'Dismiss');
    shadow.getElementById('notification-close').addEventListener('click', collapse);
    shadow.getElementById('notification-dismiss').addEventListener('click', dismiss);
    shadow.getElementById('notification-view').addEventListener('click', function () {
      collapse();
      main.dispatchEvent(new CustomEvent('hass-show-notifications', {bubbles: true, composed: true}));
    });
    surface.addEventListener('keydown', function (event) { if (event.key === 'Escape') { event.preventDefault(); collapse(); } });
    root.shadowRoot.appendChild(surface);
    rootObserver = new MutationObserver(function () { if (!attached()) { unmount(); waitForMount(); } });
    rootObserver.observe(root.shadowRoot, {childList: true});
    connection.addEventListener('disconnected', disconnected);
    var ownedConnection = connection, ownedGeneration = generation;
    try {
      Promise.resolve(connection.subscribeMessage(function (event) {
        if (generation === ownedGeneration && attached()) update(event);
      }, {type: 'persistent_notification/subscribe'})).then(function (remove) {
        if (stopped || generation !== ownedGeneration || connection !== ownedConnection) remove();
        else unsubscribe = remove;
      }).catch(function () { if (generation === ownedGeneration) disconnected(); });
    } catch (_) { disconnected(); }
    return true;
  }
  function stopWaiting() {
    if (waitTimer !== null) window.clearTimeout(waitTimer);
    if (waitPoll !== null) window.clearInterval(waitPoll);
    waitTimer = waitPoll = null;
  }
  function waitForMount() {
    stopWaiting();
    if (mount()) return;
    waitPoll = window.setInterval(function () { if (mount()) stopWaiting(); }, 100);
    waitTimer = window.setTimeout(function () { stopWaiting(); report(false); }, 15000);
  }
  function teardown() {
    if (stopped) return;
    stopped = true; stopWaiting();
    if (bodyObserver) bodyObserver.disconnect();
    bodyObserver = null; unmount(); seen.clear();
    document.removeEventListener('DOMContentLoaded', start);
  }
  window.__panelNotifications = {show: show, teardown: teardown};
  function start() {
    if (stopped) return;
    bodyObserver = new MutationObserver(function () { if (!attached() && !stopped) waitForMount(); });
    bodyObserver.observe(document.body, {childList: true});
    waitForMount();
  }
  if (document.documentElement && document.body) start();
  else document.addEventListener('DOMContentLoaded', start, {once: true});
})();
