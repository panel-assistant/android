/* Arrival presentation; Home Assistant owns the pending notification list. A card with
 * Companion-style actions is held, like a phone's notification shade, until it is dealt with. */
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
  // Held cards: bounded, keyed by the HA notification id, never outliving the HA record.
  var held = new Map(), MAX_HELD = 8;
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
  // Native bottom notices leave the held card's action band clear. Report a viewport fraction:
  // CSS pixels and the WebView's physical pixels need not have the same density.
  var actionObserver = null, reportedActionBounds = null;
  function reportActions() {
    var row = shadow && shadow.querySelector('.actions');
    var bounds = null;
    if (attached() && presentation && presentation.hold && row && window.innerHeight > 0) {
      var rect = row.getBoundingClientRect();
      bounds = {top: Math.max(0, Math.min(1, rect.top / window.innerHeight)), bottom: Math.max(0, Math.min(1, rect.bottom / window.innerHeight))};
    }
    var serialized = JSON.stringify(bounds);
    if (serialized === reportedActionBounds) return;
    reportedActionBounds = serialized;
    if (window.haPaneldV2 && typeof window.haPaneldV2.postMessage === 'function') {
      window.haPaneldV2.postMessage(JSON.stringify({type: 'notificationActions', payload: {bounds: bounds}}));
    }
  }
  function dropImage(owner) {
    if (!owner || !owner.image) return;
    var image = owner.image;
    owner.image = null;
    if (image.timer !== null) window.clearTimeout(image.timer);
    image.controller.abort();
    if (image.url) URL.revokeObjectURL(image.url);
    image.url = null;
    if (shadow && presentation === owner) {
      var img = shadow.getElementById('notification-image');
      img.hidden = true; img.removeAttribute('src');
    }
  }
  function hide() {
    if (collapseTimer !== null) window.clearTimeout(collapseTimer);
    collapseTimer = null;
    dropImage(presentation);
    presentation = null;
    reportActions();
    if (shadow) {
      var img = shadow.getElementById('notification-image');
      img.hidden = true; img.removeAttribute('src');
      shadow.getElementById('notification-arrival').hidden = true;
      shadow.getElementById('notification-buttons').replaceChildren();
    }
  }
  // Ends what is shown; a held card still pending takes its place.
  function collapse() { hide(); showHeld(); }
  function release(id) {
    var hold = held.get(id);
    if (!hold) return;
    held.delete(id);
    if (hold.timer !== null) window.clearTimeout(hold.timer);
    if (hold.settle !== null) window.clearTimeout(hold.settle);
    if (presentation && presentation.hold === hold) collapse();
  }
  function releaseAll() { Array.from(held.keys()).forEach(release); }
  function clearTransient() {
    hide();
    pending.forEach(function (intent) { intent.resolve(false); }); pending.clear();
    if (pendingTimer !== null) window.clearTimeout(pendingTimer);
    pendingTimer = null;
  }
  function render() {
    if (!attached() || !presentation) return;
    var record = records[presentation.id];
    if (!record) { if (presentation.hold) release(presentation.id); else collapse(); return; }
    // A replaced HA record is a new revision: its old buttons and image are not its own.
    if (record !== presentation.record) {
      if (presentation.hold) { release(presentation.id); return; }
      dropImage(presentation); presentation.record = record;
    }
    var card = shadow.getElementById('notification-arrival');
    card.setAttribute('data-prominence', presentation.prominence);
    card.setAttribute('role', presentation.prominence === 'critical' ? 'alert' : 'status');
    shadow.getElementById('notification-title').textContent = typeof record.title === 'string' ? record.title.slice(0, 1024) : label('reminder', 'Notification');
    shadow.getElementById('notification-message').textContent = typeof record.message === 'string' ? record.message.slice(0, 16384) : '';
    shadow.getElementById('notification-dismiss').disabled = presentation.dismissing;
    shadow.getElementById('notification-view').hidden = !!presentation.hold;
    shadow.getElementById('notification-close').hidden = !!presentation.hold;
    Array.prototype.forEach.call(shadow.getElementById('notification-buttons').children, function (button) {
      button.disabled = presentation.dismissing || presentation.hold.busy;
    });
    card.hidden = false;
    reportActions();
  }
  function paintActions(hold) {
    var row = shadow.getElementById('notification-buttons');
    row.replaceChildren();
    if (!hold) return;
    hold.actions.forEach(function (action) {
      var button = document.createElement('button');
      button.type = 'button'; button.className = 'notification-action';
      button.textContent = action.title;
      button.addEventListener('click', function () { tap(hold, action); });
      row.appendChild(button);
    });
  }
  // The newest held card whose HA record is still listed, unless something ranked higher is showing.
  // A held card returns when nothing ranked higher is showing. Only its own arrival may displace a
  // plain arrival of equal rank; an unrelated HA update never cuts one short.
  function showHeld(arriving) {
    if (!attached() || !ready) return;
    var next = null;
    held.forEach(function (hold) { if (records[hold.id] === hold.record && (!next || hold.order > next.order)) next = hold; });
    if (!next || (presentation && presentation.hold === next)) return;
    if (presentation && (presentation.hold ? presentation.hold.order > next.order
      : next !== arriving || levels[presentation.prominence] > levels[next.prominence])) return;
    hide();
    presentation = {id: next.id, prominence: next.prominence, dismissing: false, record: next.record, image: null, hold: next};
    paintActions(next);
    render();
    if (next.image) loadImage(presentation, next.image);
  }
  var holdOrder = 0;
  function hold(intent) {
    if (held.has(intent.id)) return;
    while (held.size >= MAX_HELD) release(held.keys().next().value);
    // The buttons belong to this exact HA record: any later revision under the same id releases them.
    var owned = {id: intent.id, record: records[intent.id], actions: intent.actions, image: intent.image, order: ++holdOrder, busy: false, timer: null, settle: null,
      // A card with buttons needs a surface: quiet delivery still shows the plain card.
      prominence: levels[intent.prominence] < levels.active ? 'active' : intent.prominence};
    held.set(intent.id, owned);
    if (intent.timeout) {
      var remaining = intent.receivedAt + intent.timeout * 1000 - performance.now();
      owned.timer = window.setTimeout(function () { owned.timer = null; release(owned.id); }, Math.max(0, remaining));
    }
    showHeld(owned);
  }
  function token() {
    var bytes = new Uint8Array(12);
    window.crypto.getRandomValues(bytes);
    return Array.prototype.map.call(bytes, function (b) { return ('0' + b.toString(16)).slice(-2); }).join('');
  }
  function post(hold, action) {
    if (!window.haPaneldV2 || typeof window.haPaneldV2.postMessage !== 'function') return false;
    var payload = {id: hold.id, tap: token()};
    if (action) { payload.action = action.action; if (action.uri) payload.uri = action.uri; }
    window.haPaneldV2.postMessage(JSON.stringify({type: 'notificationCallback', payload: payload}));
    return true;
  }
  // Panel Assistant fires the event and, unless the sender made it sticky, removes the HA record;
  // that removal, not this tap, retires the card. A sticky or refused tap re-arms the buttons.
  function tap(owned, action) {
    // A disabled button takes no second press while this one is in flight.
    if (!attached() || held.get(owned.id) !== owned || !post(owned, action)) return;
    owned.busy = true; render();
    owned.settle = window.setTimeout(function () {
      owned.settle = null; owned.busy = false;
      if (held.get(owned.id) === owned) render();
    }, 1500);
  }
  function arrive(intent) {
    if (intent.actions) hold(intent);
    else if (intent.prominence !== 'passive') present(intent);
  }
  function present(intent) {
    if (!attached() || !ready || !records[intent.id]) return;
    var duration = durations[intent.prominence];
    if (intent.timeout) duration = Math.min(duration, intent.timeout * 1000);
    var remaining = intent.receivedAt + duration - performance.now();
    if (remaining <= 0 || (presentation && levels[presentation.prominence] > levels[intent.prominence])) return;
    hide();
    presentation = {id: intent.id, prominence: intent.prominence, dismissing: false, record: records[intent.id], image: null, hold: null};
    render();
    collapseTimer = window.setTimeout(collapse, remaining);
    if (intent.image) loadImage(presentation, intent.image);
  }
  var IMAGE_MAX_BYTES = 2 * 1024 * 1024, IMAGE_MAX_SIDE = 1024, IMAGE_DEADLINE_MS = 10000;
  function sameHaPath(path) {
    return typeof path === 'string' && path.length > 1 && path.length <= 2048 && path.charAt(0) === '/' &&
      path.charAt(1) !== '/' && !/[\u0000-\u0020\u007f\\]/.test(path);
  }
  function haOrigin() {
    try { return new URL(root.hass.auth.data.hassUrl).origin; } catch (_) { return null; }
  }
  // Header dimensions of a PNG or baseline/progressive JPEG, read before anything decodes it.
  function imageSize(bytes) {
    var n = bytes.length;
    if (n >= 24 && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47 &&
        bytes[4] === 0x0d && bytes[5] === 0x0a && bytes[6] === 0x1a && bytes[7] === 0x0a &&
        bytes[12] === 0x49 && bytes[13] === 0x48 && bytes[14] === 0x44 && bytes[15] === 0x52) {
      return {type: 'image/png', width: ((bytes[16] << 24) | (bytes[17] << 16) | (bytes[18] << 8) | bytes[19]) >>> 0,
        height: ((bytes[20] << 24) | (bytes[21] << 16) | (bytes[22] << 8) | bytes[23]) >>> 0};
    }
    if (n < 4 || bytes[0] !== 0xff || bytes[1] !== 0xd8) return null;
    var i = 2;
    while (i + 3 < n) {
      if (bytes[i] !== 0xff) return null;
      var marker = bytes[i + 1];
      if (marker === 0xff) { i++; continue; }
      if (marker === 0xd8 || marker === 0x01 || (marker >= 0xd0 && marker <= 0xd7)) { i += 2; continue; }
      if (marker === 0xd9 || marker === 0xda) return null;
      var length = (bytes[i + 2] << 8) | bytes[i + 3];
      if (length < 2) return null;
      if (marker >= 0xc0 && marker <= 0xcf && marker !== 0xc4 && marker !== 0xc8 && marker !== 0xcc) {
        if (length < 7 || i + 8 >= n) return null;
        return {type: 'image/jpeg', height: (bytes[i + 5] << 8) | bytes[i + 6], width: (bytes[i + 7] << 8) | bytes[i + 8]};
      }
      i += 2 + length;
    }
    return null;
  }
  // One fetch through the HA document's own authenticated owner. Any failure leaves the text alone.
  function loadImage(owner, path) {
    var hass = root && root.hass, origin = haOrigin();
    if (!sameHaPath(path) || !hass || typeof hass.fetchWithAuth !== 'function' || !origin) return;
    var image = {controller: new AbortController(), timer: null, url: null};
    owner.image = image;
    var ownedGeneration = generation;
    function current() { return !stopped && generation === ownedGeneration && presentation === owner && owner.image === image && attached(); }
    image.timer = window.setTimeout(function () { image.timer = null; dropImage(owner); }, IMAGE_DEADLINE_MS);
    Promise.resolve().then(function () {
      return hass.fetchWithAuth(path, {signal: image.controller.signal, credentials: 'same-origin', cache: 'no-store'});
    }).then(function (response) {
      var finalOrigin = null;
      try { finalOrigin = new URL(response.url).origin; } catch (_) {}
      if (!response.ok || finalOrigin !== origin || !response.body) throw new Error('image refused');
      var reader = response.body.getReader(), chunks = [], total = 0;
      function pump() {
        return reader.read().then(function (step) {
          if (!current()) { reader.cancel(); return null; }
          if (step.done) return chunks;
          total += step.value.length;
          // Content-Length is advisory; the streamed count is the bound.
          if (total > IMAGE_MAX_BYTES) { reader.cancel(); throw new Error('image too large'); }
          chunks.push(step.value);
          return pump();
        });
      }
      return pump();
    }).then(function (chunks) {
      if (!chunks) return null;
      var bytes = new Uint8Array(chunks.reduce(function (sum, c) { return sum + c.length; }, 0)), at = 0;
      chunks.forEach(function (c) { bytes.set(c, at); at += c.length; });
      var size = imageSize(bytes);
      if (!size || !size.width || !size.height || size.width > IMAGE_MAX_SIDE || size.height > IMAGE_MAX_SIDE) throw new Error('image header refused');
      image.url = URL.createObjectURL(new Blob([bytes], {type: size.type}));
      var img = shadow.getElementById('notification-image');
      img.width = size.width; img.height = size.height;
      img.src = image.url;
      return img.decode().then(function () {
        if (!current()) return;
        if (image.timer !== null) window.clearTimeout(image.timer);
        image.timer = null;
        img.hidden = false;
      });
    }).catch(function () {
      if (owner.image === image) dropImage(owner);
    }).then(function () {
      // A completion that lost its owner keeps nothing alive.
      if (owner.image !== image && image.url) { URL.revokeObjectURL(image.url); image.url = null; }
    });
  }
  function flushPending() {
    if (pendingTimer !== null) window.clearTimeout(pendingTimer);
    pendingTimer = null;
    var now = performance.now(), next = Infinity;
    pending.forEach(function (intent, id) {
      if (now >= intent.waitUntil || !intent.admit()) { pending.delete(id); intent.resolve(false); }
      else if (records[id]) {
        pending.delete(id); remember(id);
        arrive(intent);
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
      // Held cards are not arrivals: those HA still lists come back, the rest go.
      if (snapshotReceived) clearTransient();
      records = Object.create(null); snapshotReceived = true;
      Object.keys(event.notifications).forEach(function (id) { records[id] = event.notifications[id]; });
      held.forEach(function (hold) {
        var record = records[hold.id];
        if (!record || record.message !== hold.record.message || record.title !== hold.record.title) release(hold.id);
        else hold.record = record;
      });
    } else if (event.type !== 'added' && event.type !== 'updated' && event.type !== 'removed') return;
    Object.keys(event.notifications).forEach(function (id) {
      if (event.type === 'removed') {
        delete records[id];
        if (pending.has(id)) { pending.get(id).resolve(false); pending.delete(id); }
        release(id);
        if (presentation && presentation.id === id) collapse();
      } else {
        var record = event.notifications[id];
        if (record && typeof record === 'object') {
          records[id] = record;
          // A replacement is a new revision, shown or hidden: its old buttons must never act for it.
          if (event.type !== 'current' && held.has(id) && held.get(id).record !== record) release(id);
        }
      }
    });
    if (snapshotReceived) report(true);
    render(); showHeld(); flushPending();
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
    if (value.image !== undefined && !sameHaPath(value.image)) return Promise.resolve(false);
    var actions = value.actions === undefined ? null : validActions(value.actions);
    if (actions === false) return Promise.resolve(false);
    var timeout = value.timeout;
    if (timeout !== undefined && (typeof timeout !== 'number' || Math.floor(timeout) !== timeout || timeout < 1 || timeout > 86400)) return Promise.resolve(false);
    var intent = {id: value.id, prominence: prominence, receivedAt: now, waitUntil: now + 2000, admit: admit, image: value.image,
      actions: actions, timeout: timeout};
    if (records[value.id]) {
      remember(value.id);
      arrive(intent);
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
  // Card buttons only reach Home Assistant through the app's bridge; without it the text alone is shown.
  function validActions(value) {
    if (!Array.isArray(value) || value.length < 1 || value.length > 3) return false;
    if (!window.haPaneldV2 || typeof window.haPaneldV2.postMessage !== 'function') return null;
    var ids = new Set(), out = [];
    for (var i = 0; i < value.length; i++) {
      var item = value[i];
      if (!item || typeof item.action !== 'string' || !item.action || item.action.length > 128 ||
          typeof item.title !== 'string' || !item.title || item.title.length > 96 || (item.action !== 'URI' && ids.has(item.action))) return false;
      if ((item.action === 'URI' || item.uri !== undefined) && !(item.action === 'URI' && sameHaPath(item.uri))) return false;
      ids.add(item.action);
      out.push(item.uri === undefined ? {action: item.action, title: item.title} : {action: item.action, title: item.title, uri: item.uri});
    }
    return out;
  }
  function dismiss() {
    if (!presentation || presentation.dismissing || !attached()) return;
    var owned = presentation, ownedGeneration = generation;
    owned.dismissing = true; render();
    if (owned.hold) {
      // As a swipe on a phone: Panel Assistant fires the cleared event and removes the record. If it
      // cannot (its record is gone), the HA record is still removed directly, without an event.
      if (post(owned.hold, null)) {
        // Whatever is shown meanwhile, and whether or not the card has gone, the press stands.
        var record = owned.record;
        window.setTimeout(function () {
          var now = records[owned.id];
          if (stopped || generation !== ownedGeneration || !now || now.message !== record.message || now.title !== record.title) return;
          Promise.resolve().then(function () {
            return root.hass.callService('persistent_notification', 'dismiss', {notification_id: owned.id});
          }).catch(function () {});
        }, 3000);
        return;
      }
    }
    nativeDismiss(owned, ownedGeneration);
  }
  function nativeDismiss(owned, ownedGeneration) {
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
    generation++; report(false); clearTransient(); releaseAll();
    if (actionObserver) actionObserver.disconnect();
    actionObserver = null;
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
      '.content{min-height:0;overflow:auto;overscroll-behavior:contain}#notification-image{display:block;max-width:100%;max-height:40vh;width:auto;height:auto;object-fit:contain;margin:0 auto 8px;border-radius:8px}h2{font:600 18px/1.25 Roboto,Arial,sans-serif;margin:0 0 6px;overflow-wrap:anywhere}' +
      'p{font:400 16px/1.4 Roboto,Arial,sans-serif;margin:0;white-space:pre-wrap;overflow-wrap:anywhere;display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}' +
      '[data-prominence="critical"] h2{font-size:28px}[data-prominence="critical"] p{font-size:22px;-webkit-line-clamp:8}' +
      '.actions{display:flex;gap:6px;flex-shrink:0;flex-wrap:wrap;justify-content:flex-end}#notification-buttons{display:contents}.notification-action{font-weight:600;max-width:100%;overflow-wrap:anywhere}button{font:inherit;min-height:48px;min-width:48px;padding:8px 12px;border:1px solid var(--divider-color,#ddd);border-radius:8px;background:transparent;color:inherit;touch-action:manipulation;cursor:pointer}' +
      'button:focus-visible{outline:3px solid var(--primary-color,#03a9f4);outline-offset:2px}button:disabled{opacity:.5;cursor:default}' +
      '</style><section id="notification-arrival" hidden><div class="content"><img id="notification-image" alt="" hidden><h2 id="notification-title"></h2><p id="notification-message"></p></div><div class="actions"><span id="notification-buttons"></span><button type="button" id="notification-view"></button><button type="button" id="notification-close"></button><button type="button" id="notification-dismiss"></button></div></section>';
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
    actionObserver = new ResizeObserver(reportActions);
    actionObserver.observe(shadow.getElementById('notification-arrival'));
    actionObserver.observe(shadow.querySelector('.actions'));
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
    window.removeEventListener('resize', reportActions);
  }
  window.__panelNotifications = {show: show, teardown: teardown};
  function start() {
    if (stopped) return;
    bodyObserver = new MutationObserver(function () { if (!attached() && !stopped) waitForMount(); });
    bodyObserver.observe(document.body, {childList: true});
    window.addEventListener('resize', reportActions);
    waitForMount();
  }
  if (document.documentElement && document.body) start();
  else document.addEventListener('DOMContentLoaded', start, {once: true});
})();
