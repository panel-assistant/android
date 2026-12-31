/* Arrival presentation; Home Assistant owns the pending notification list. Nobody watches a wall
 * panel, so every arrival is a card held over the dashboard until it is closed, dismissed, dealt
 * with (a card with Companion-style actions) or its timeout ends. */
(function () {
  'use strict';
  if (window.top !== window) return;
  if (window.__panelNotifications) window.__panelNotifications.teardown();

  var levels = {passive: 0, active: 1, 'time-sensitive': 2, critical: 3};
  /* tokens:begin */
  // Generated from tools/tokens/tokens.json by tools/tokens/tokens.py; do not edit.
  var NOTICE = {dark: {surface: '#16181C', text: '#F3F5F7', secondary: '#C3CAD1', muted: '#A9B2BC', accent: '#4FC3F7'},
    light: {surface: '#F7F8FA', text: '#15181C', secondary: '#3D4650', muted: '#46505B', accent: '#01579B'}};
  var NOTICE_WARN = {dark: '#D2951F', light: '#A5741A'}, NOTICE_CRITICAL = '#e05a48';
  /* tokens:end */
  var root = null, main = null, surface = null, shadow = null, connection = null;
  var records = Object.create(null), pending = new Map(), seen = new Set();
  var presentation = null, pendingTimer = null;
  // Held cards: bounded, keyed by the HA notification id, never outliving the HA record.
  var held = new Map(), MAX_HELD = 8;
  // Held cards outlive the document: a theme change or reload rebuilds the dashboard, and a card nobody has closed
  // must still be there. Kept in this origin's storage, which a rebuilt WebView shares.
  var STORE = '__panelNotificationsHeld';
  function stored() {
    try { var list = JSON.parse(window.localStorage.getItem(STORE) || '[]'); return Array.isArray(list) ? list : []; } catch (e) { return []; }
  }
  function keep(list) {
    try { if (list.length) window.localStorage.setItem(STORE, JSON.stringify(list.slice(-MAX_HELD))); else window.localStorage.removeItem(STORE); } catch (e) {}
  }
  // A conversation stops a card's clock. A dashboard loaded anew goes by the time stored here: until `left` from now, or,
  // while the clock stands still, that long from when the card is back.
  function keepTime(owned, left) {
    var time = owned.deadline === null ? {deadlineWall: null, left: left} : {deadlineWall: Date.now() + left, left: null};
    keep(stored().map(function (entry) { return entry && entry.id === owned.id ? Object.assign({}, entry, time) : entry; }));
  }
  function forget(id) { keep(stored().filter(function (entry) { return entry && entry.id !== id; })); }
  var unsubscribe = null, rootObserver = null, bodyObserver = null, waitTimer = null, waitPoll = null;
  var stopped = false, ready = false, lit = false, snapshotReceived = false, generation = 0;
  // The panel hands its translated labels over once they are loaded, which can be after this page started.
  function label(key, fallback) { var strings = window.__panelNotificationStrings || {}; return typeof strings[key] === 'string' && strings[key] ? strings[key] : fallback; }
  function attached() { return !stopped && main && main.isConnected && root && root.isConnected && surface && surface.isConnected && main.parentNode === root.shadowRoot; }
  function report(value) {
    if (ready === value) return;
    ready = value; lit = false; // the app answers a ready page with the screen's state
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
    if (countTimer !== null) window.clearTimeout(countTimer);
    countTimer = null;
    stopTheme();
    dropImage(presentation);
    if (presentation && talking(presentation.hold)) hangUp();
    closeLive();
    presentation = null;
    stopRing();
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
  function release(id, preserveStored) {
    var hold = held.get(id);
    if (!hold || talking(hold)) return;
    held.delete(id);
    if (!preserveStored) forget(id);
    if (hold.timer !== null) window.clearTimeout(hold.timer);
    if (hold.settle !== null) window.clearTimeout(hold.settle);
    if (presentation && presentation.hold === hold) collapse();
  }
  function releaseAll() { held.forEach(function (_, id) { release(id, true); }); }
  function clear() { clearTransient(); releaseAll(); keep([]); }
  function clearTransient() {
    hide();
    pending.forEach(function (intent) { intent.resolve(false); }); pending.clear();
    if (pendingTimer !== null) window.clearTimeout(pendingTimer);
    pendingTimer = null;
  }
  // New text under an old id, on screen or behind another card: the picture and camera sent before are not its own.
  function revise(hold, record) { hold.record = record; hold.image = hold.camera = undefined; }
  // Home Assistant has replaced the notification, or taken it back. A conversation keeps its card until it ends, but
  // nothing on that card may act for what nobody has seen.
  function stale(hold) { return records[hold.id] !== hold.record; }
  // A replacement is a new revision, shown or hidden: old buttons must never act for it.
  // While Home Assistant is away there is no list to hold a card to: its first one settles that.
  function reconcile(hold) {
    if (!snapshotReceived || !stale(hold)) return;
    if (!records[hold.id] || hold.actions.length) release(hold.id);
    else if (!presentation || presentation.hold !== hold) revise(hold, records[hold.id]);
  }
  function render() {
    if (!attached() || !presentation) return;
    var record = talking(presentation.hold) ? presentation.record : records[presentation.id];
    if (!record) { release(presentation.id); return; }
    // A replaced HA record is a new revision: its old buttons and image are not its own. A plain
    // card shows the new text.
    if (record !== presentation.record) {
      if (presentation.hold.actions.length) { release(presentation.id); return; }
      dropImage(presentation); closeLive();
      presentation.record = record; revise(presentation.hold, record);
    }
    var card = shadow.getElementById('notification-arrival');
    paint(card, record);
    card.setAttribute('data-prominence', presentation.prominence);
    card.setAttribute('role', presentation.prominence === 'critical' ? 'alert' : 'status');
    shadow.getElementById('notification-title').textContent = typeof record.title === 'string' ? record.title.slice(0, 1024) : label('reminder', 'Notification');
    shadow.getElementById('notification-message').textContent = typeof record.message === 'string' ? record.message.slice(0, 16384) : '';
    var off = presentation.dismissing || stale(presentation.hold);
    shadow.getElementById('notification-dismiss').disabled = off;
    shadow.getElementById('notification-dismiss').hidden = presentation.hold.local;
    shadow.getElementById('notification-pill').parentNode.hidden = presentation.hold.local || !!presentation.hold.call; // Its title says it all
    shadow.getElementById('notification-close').hidden = !presentation.hold.local;
    Array.prototype.forEach.call(shadow.getElementById('notification-buttons').children, function (button) {
      button.disabled = off || presentation.hold.busy;
    });
    countdown();
    paintTalk();
    card.hidden = false;
    arrange();
    reportActions();
  }
  // A held card with a timeout shows the time it has left on its Dismiss button, to the second.
  var countTimer = null;
  function countdown() {
    if (countTimer !== null) window.clearTimeout(countTimer);
    countTimer = null;
    var count = shadow.getElementById('notification-count'), told = shadow.getElementById('notification-time-left'), owned = presentation && presentation.hold;
    if (!owned || owned.deadline === null) { count.hidden = true; count.textContent = told.textContent = told.hold = ''; return; }
    var left = Math.max(0, owned.deadline - performance.now()), s = Math.ceil(left / 1000);
    var h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60, pad = function (n) { return (n < 10 ? '0' : '') + n; };
    count.textContent = (h ? h + ':' + pad(m) : m) + ':' + pad(s % 60);
    count.hidden = false;
    // Dismiss is described by the time left when its card appeared, not by a figure that changes every second.
    if (told.hold !== owned) { told.hold = owned; told.textContent = count.textContent; }
    if (left > 0) countTimer = window.setTimeout(countdown, left - (s - 1) * 1000 + 20);
  }
  // The native Notice's language (Notice.kt): the card is inverted against the dashboard behind it, edged
  // in the backdrop's accent, or in the critical red for a critical card; severity is otherwise the pill's
  // word and dot, never a fill.
  function paint(card, record) {
    var dark = backdropDark(), surface = dark ? NOTICE.light : NOTICE.dark, other = dark ? NOTICE.dark : NOTICE.light;
    paintedDark = dark;
    if (themeTimer === null) themeTimer = window.setInterval(followTheme, 200);
    var prominence = presentation.prominence;
    var dot = prominence === 'critical' ? NOTICE_CRITICAL : prominence === 'time-sensitive' ? (dark ? NOTICE_WARN.light : NOTICE_WARN.dark) : surface.accent;
    var edge = prominence === 'critical' ? NOTICE_CRITICAL : other.accent;
    var host = surface === NOTICE.light ? 'light' : 'dark';
    var style = surface.surface + surface.text + surface.secondary + surface.accent + edge + dot + scale();
    if (card.getAttribute('data-paint') !== style) {
      card.setAttribute('data-paint', style);
      card.style.setProperty('--n-surface', surface.surface);
      card.style.setProperty('--n-text', surface.text);
      card.style.setProperty('--n-secondary', surface.secondary);
      card.style.setProperty('--n-muted', surface.muted);
      card.style.setProperty('--n-accent', surface.accent);
      card.style.setProperty('--n-edge', edge);
      card.style.setProperty('--n-dot', dot);
      card.style.setProperty('--n-pill', rgba(surface.accent, 0x24));
      card.style.setProperty('--n-quiet', rgba(surface.text, 0x3D));
      card.style.setProperty('--n-pressed', rgba(surface.text, 0x1F));
      card.style.setProperty('--n-off', rgba(surface.text, 0x14));
      // Over a picture the words are light on a dark shade in either theme.
      card.style.setProperty('--n-over', NOTICE.dark.surface);
      card.style.setProperty('--n-over-text', NOTICE.dark.text);
      card.style.setProperty('--n-over-accent', NOTICE.dark.accent);
      card.style.setProperty('--n-live', NOTICE_CRITICAL);
      card.style.setProperty('--n-still', NOTICE_WARN.dark);
      card.style.setProperty('--s', String(scale()));
    }
    card.setAttribute('data-card', host);
    shadow.getElementById('notification-pill').textContent = prominence === 'critical' ? label('critical', 'Critical')
      : prominence === 'time-sensitive' ? label('time_sensitive', 'Time-sensitive') : label('reminder', 'Notification');
    shadow.querySelector('#notification-close .lbl').textContent = label('close', 'Close');
    shadow.getElementById('notification-close').setAttribute('aria-label', label('close', 'Close'));
    shadow.querySelector('#notification-dismiss .lbl').textContent = label('dismiss', 'Dismiss');
    // The sender describes no picture, so its name only says that there is one.
    shadow.getElementById('notification-image').alt = shadow.getElementById('notification-still').alt = label('image', 'Picture');
    // These words are in the panel's language, which can differ from the dashboard's.
    ['#notification-pill', '#notification-image', '#notification-still', '#notification-close', '#notification-dismiss .lbl'].forEach(function (part) {
      shadow.querySelector(part).lang = label('lang', 'en');
    });
  }
  function backdropDark() {
    var themes = root && root.hass && root.hass.themes;
    if (themes && typeof themes.darkMode === 'boolean') return themes.darkMode;
    return !!(window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
  }
  // Notice sizes are for a 480-pixel shortest edge; CSS pixels already carry the display density, so the
  // native cap at the density is a cap at 1 here.
  function scale() { return Math.round(Math.min(Math.min(window.innerWidth, window.innerHeight) / 480, 1) * 1000) / 1000; }
  function rgba(hex, alpha) {
    var v = parseInt(hex.slice(1), 16);
    return 'rgba(' + ((v >> 16) & 255) + ',' + ((v >> 8) & 255) + ',' + (v & 255) + ',' + Math.round(alpha / 255 * 1000) / 1000 + ')';
  }
  // Notice.actions(): side by side while they fit. Labels that do not fit go two to a row, wrapping
  // inside their buttons, so a small panel keeps room for the message. A message that still does not
  // fit is held to the whole lines that do and ends in an ellipsis (the full text stays in Home
  // Assistant's list), so no line is ever cut through the middle.
  function arrange() {
    var card = shadow.getElementById('notification-arrival'), row = shadow.getElementById('notification-actions');
    var content = card.querySelector('.content'), message = shadow.getElementById('notification-message');
    row.classList.remove('stacked'); message.style.removeProperty('-webkit-line-clamp');
    card.removeAttribute('data-layout'); card.style.removeProperty('width'); card.style.removeProperty('top'); message.style.display = '';
    if (live && live.ratio) { arrangeLive(card, row, message); return; }
    if (row.scrollWidth > row.clientWidth + 1) row.classList.add('stacked');
    var over = content.scrollHeight - content.clientHeight;
    if (over <= 1) return;
    var line = parseFloat(window.getComputedStyle(message).lineHeight) || 1;
    message.style.setProperty('-webkit-line-clamp', String(Math.max(1, Math.floor((message.clientHeight - over) / line))));
  }
  // A camera shapes its card: the picture runs edge to edge with the text and buttons under it, or, where that would
  // shrink the picture by more than a seventh, over its lower part.
  function arrangeLive(card, row, message) {
    var s = scale(), box = shadow.getElementById('notification-live'), view = shadow.getElementById('notification-view');
    var words = card.querySelector('.words'), badge = shadow.getElementById('notification-badge'), ratio = live.ratio;
    card.setAttribute('data-live', String(live.playing));
    badge.textContent = live.playing ? label('live', 'Live') : label('not_live', 'Not live');
    badge.lang = label('lang', 'en');
    var width = window.innerWidth - 32 * s - 2 * card.clientLeft, height = window.innerHeight - 32 * s - 2 * card.clientTop;
    function set(layout, w, h) {
      card.setAttribute('data-layout', layout); card.style.width = w + 'px'; box.style.height = h + 'px';
      row.classList.remove('stacked');
      message.style.display = '';
      // Two rows of buttons over a picture leave the message no room.
      if (row.scrollWidth > row.clientWidth + 1) { row.classList.add('stacked'); if (layout === 'over') message.style.display = 'none'; }
      // The picture covers its box; what does not fit goes from the bottom, where a doorbell shows the ground.
      var across = Math.max(w, h * ratio), down = across / ratio;
      view.style.cssText = 'width:' + across + 'px;height:' + down + 'px;left:' + (w - across) / 2 + 'px;top:' + (h - down) * 0.2 + 'px';
    }
    // The words take the room they need at this width, and the picture gives up as much of its lowest part.
    function below(w) {
      set('below', w, w / ratio);
      if (words.offsetHeight + w / ratio > height + 1) set('below', w, Math.max(0, height - words.offsetHeight));
    }
    var full = Math.min(width, height * ratio);
    set('below', full, full / ratio);
    var under = Math.min(width, (height - words.offsetHeight) * ratio);
    if (under >= full * 0.85) below(under);
    else {
      // A picture too narrow for the buttons is widened, losing its lowest part.
      var wide = full < 400 * s ? Math.min(width, height) : full;
      set('over', wide, wide === full ? full / ratio : height);
      if (words.offsetHeight - 56 * s > box.offsetHeight * 0.6) below(wide);
    }
    if (card.getAttribute('data-layout') === 'over' && window.innerWidth >= window.innerHeight)
      card.style.top = Math.max(16 * s, (window.innerHeight - card.offsetHeight) / 2) + 'px';
  }
  // A held card can stay up for hours: it follows a theme switch or a resized window. Home Assistant
  // switches its own theme (a profile setting, or a dark/light schedule) without any event a page script
  // can hear, so while a card is shown the backdrop's mode is read every 200 ms and a change repaints.
  var themeTimer = null, paintedDark = null;
  function followTheme() {
    if (!attached() || !presentation) { stopTheme(); return; }
    if (backdropDark() !== paintedDark) render();
  }
  function stopTheme() {
    if (themeTimer !== null) window.clearInterval(themeTimer);
    themeTimer = null;
  }
  var relayoutTimer = null;
  function relayout() {
    if (relayoutTimer !== null) return;
    relayoutTimer = window.setTimeout(function () { relayoutTimer = null; if (attached() && presentation) render(); }, 100);
  }
  function paintActions(hold) {
    var row = shadow.getElementById('notification-buttons');
    row.replaceChildren();
    if (!hold) return;
    hold.actions.forEach(function (action) {
      var button = document.createElement('button');
      button.type = 'button'; button.className = row.children.length ? 'notification-action' : 'notification-action primary';
      button.appendChild(document.createElement('span')).textContent = action.title;
      button.addEventListener('click', function () { tap(hold, action); });
      row.appendChild(button);
    });
  }
  // The most prominent held card whose HA record is still listed, the newest among equals. One that
  // goes returns the next, so a card is never lost behind a later one.
  function outranks(a, b) { return levels[a.prominence] - levels[b.prominence] || a.order - b.order; }
  function showHeld() {
    if (!attached() || !ready) return;
    var next = null;
    held.forEach(function (hold) { if (!stale(hold) && (!next || outranks(hold, next) > 0)) next = hold; });
    if (!next || (presentation && (presentation.hold === next || outranks(presentation.hold, next) > 0))) return;
    if (presentation && talking(presentation.hold) && next.prominence !== 'critical') return;
    hide();
    if (!next.shown) {
      next.shown = true;
      // Recorded, so a rebuilt dashboard knows this card was seen.
      keep(stored().map(function (entry) { return entry && entry.id === next.id ? Object.assign({}, entry, {shown: true}) : entry; }));
    }
    presentation = {id: next.id, prominence: next.prominence, dismissing: false, record: next.record, image: null, path: next.image, hold: next, since: performance.now()};
    paintActions(next);
    render();
    if (next.camera) openLive();
    else if (next.image) loadImage(presentation, next.image);
  }
  // A card that leaves before it was ever on screen (its timeout ran out behind a more prominent one,
  // or later cards pushed it out) tells the app, so the miss is in the panel log.
  function unseen(id) {
    if (window.haPaneldV2 && typeof window.haPaneldV2.postMessage === 'function') {
      window.haPaneldV2.postMessage(JSON.stringify({type: 'notificationUnseen', payload: {id: id}}));
    }
  }
  function expire(owned) {
    if (!owned.shown) unseen(owned.id);
    release(owned.id);
  }
  var holdOrder = 0;
  function hold(intent) {
    if (held.has(intent.id)) return;
    // The buttons belong to this exact HA record: any later revision under the same id releases them.
    var owned = {id: intent.id, record: records[intent.id], actions: intent.actions || [], image: intent.image, camera: intent.camera, call: intent.call, note: null, order: ++holdOrder, busy: false, timer: null, settle: null, shown: !!intent.shown, local: !!intent.local,
      deadline: intent.restored ? (intent.deadlineWall ? performance.now() + (intent.deadlineWall - Date.now()) : null) : intent.timeout ? intent.receivedAt + intent.timeout * 1000 : null,
      // A quiet delivery is still a card: on a wall panel an arrival nobody sees is worth nothing.
      prominence: levels[intent.prominence] < levels.active ? 'active' : intent.prominence};
    held.set(intent.id, owned);
    // Of too many, the least important goes, the oldest among equals: it can be this one, but no card somebody is
    // talking on. A camera a gesture opened is nobody's alert, so it takes no alert's place.
    var alerts = Array.from(held.values()).filter(function (other) { return !other.local; });
    var spare = alerts.filter(function (other) { return !talking(other); }).sort(outranks);
    for (var extra = alerts.length - MAX_HELD; extra > 0; extra--) expire(spare.shift());
    if (!held.has(owned.id)) return;
    if (!owned.local) {
      keep(stored().filter(function (entry) { return entry && entry.id !== owned.id; }).concat([{id: owned.id, prominence: owned.prominence,
        actions: owned.actions, image: owned.image, camera: owned.camera, call: owned.call, deadlineWall: owned.deadline === null ? null : Date.now() + (owned.deadline - performance.now()),
        message: owned.record.message, title: owned.record.title, shown: owned.shown}]));
    }
    if (owned.deadline !== null) {
      var remaining = owned.deadline - performance.now();
      owned.timer = window.setTimeout(function () { owned.timer = null; expire(owned); }, Math.max(0, remaining));
    }
    showHeld();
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
    if (!attached() || held.get(owned.id) !== owned || stale(owned) || !post(owned, action)) return;
    owned.busy = true; render();
    owned.settle = window.setTimeout(function () {
      owned.settle = null; owned.busy = false;
      if (held.get(owned.id) === owned) render();
    }, 1500);
  }
  function arrive(intent) { hold(intent); }
  // Only for a camera a gesture opened: a notification leaves with Dismiss, its buttons or its timeout.
  function close() { if (presentation && presentation.hold.local) closeLocal(); }
  function closeLocal() { if (talk && talk.hold === held.get(LOCAL)) hangUp(); release(LOCAL); }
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
  // One fetch through the HA document's own authenticated owner, checked before anything decodes it.
  function fetchPicture(path, signal, maxSide, current) {
    var hass = root && root.hass, origin = haOrigin();
    if (!sameHaPath(path) || !hass || typeof hass.fetchWithAuth !== 'function' || !origin) return Promise.reject(new Error('image refused'));
    return Promise.resolve().then(function () {
      return hass.fetchWithAuth(path, {signal: signal, credentials: 'same-origin', cache: 'no-store'});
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
          chunks.push(step.value);
          // Content-Length is advisory; the streamed count is the bound. The header is already here.
          if (total > IMAGE_MAX_BYTES) { reader.cancel(); return chunks; }
          return pump();
        });
      }
      return pump();
    }).then(function (chunks) {
      if (!chunks) return null;
      var bytes = new Uint8Array(chunks.reduce(function (sum, c) { return sum + c.length; }, 0)), at = 0;
      chunks.forEach(function (c) { bytes.set(c, at); at += c.length; });
      var size = imageSize(bytes);
      if (!size || !size.width || !size.height) throw new Error('image header refused');
      if (bytes.length > IMAGE_MAX_BYTES || size.width > maxSide || size.height > maxSide) {
        throw Object.assign(new Error('image too large'), {ratio: size.width / size.height});
      }
      return {url: URL.createObjectURL(new Blob([bytes], {type: size.type})), width: size.width, height: size.height};
    });
  }
  // Any failure leaves the text alone.
  function loadImage(owner, path) {
    var image = {controller: new AbortController(), timer: null, url: null};
    owner.image = image;
    var ownedGeneration = generation;
    function current() { return !stopped && generation === ownedGeneration && presentation === owner && owner.image === image && attached(); }
    image.timer = window.setTimeout(function () { image.timer = null; dropImage(owner); }, IMAGE_DEADLINE_MS);
    fetchPicture(path, image.controller.signal, IMAGE_MAX_SIDE, current).then(function (picture) {
      if (!picture) return;
      image.url = picture.url;
      var img = shadow.getElementById('notification-image');
      img.width = picture.width; img.height = picture.height;
      img.src = image.url;
      return img.decode().then(function () {
        if (!current()) return;
        if (image.timer !== null) window.clearTimeout(image.timer);
        image.timer = null;
        img.hidden = false;
        arrange();
      });
    }).catch(function () {
      if (owner.image === image) dropImage(owner);
    }).then(function () {
      // A completion that lost its owner keeps nothing alive.
      if (owner.image !== image && image.url) { URL.revokeObjectURL(image.url); image.url = null; }
    });
  }
  // A card whose sender named a camera plays it in Home Assistant's own player: one stream at a time, only on a
  // visible page of a lit panel, ended with the card and after LIVE_MS at the latest. A still, refreshed, is shown
  // while the player connects, and again when it never starts or cannot keep up with the camera.
  var live = null, LIVE_MS = 120000, LIVE_START_MS = 30000, LIVE_CHECK_MS = 5000, LIVE_MIN_FRAMES = 10, STILL_MS = 3000, STILL_MAX_SIDE = 2560;
  function validCamera(id) { return typeof id === 'string' && /^camera\.[a-z0-9_]{1,248}$/.test(id); }
  function validCall(token) { return typeof token === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(token); }
  function tellLive(l, value) {
    if (l.told === value || !window.haPaneldV2 || typeof window.haPaneldV2.postMessage !== 'function') return;
    l.told = value;
    window.haPaneldV2.postMessage(JSON.stringify({type: 'notificationLive', payload: {live: value}}));
  }
  // A page loaded in the dark is not hidden until it has settled, so the app says whether the screen is lit.
  function screen(on) { lit = on === true; visibility(); }
  function visibility() {
    if (lit && !document.hidden) { openLive(); return; }
    if (talk) hangUp();
    if (live) { closeLive(); arrange(); }
  }
  function openLive() {
    if (live || !attached() || !presentation || !presentation.hold.camera || !lit || document.hidden) return;
    var l = live = {owner: presentation, camera: presentation.hold.camera, ratio: 0, url: null, player: null, playing: false, over: false, ended: false, told: false};
    if (l.owner.hold.local && l.owner.record.message) { l.owner.record.message = ''; render(); } // it may be back
    dropImage(l.owner); // the sender's picture stood in for a camera that gave none
    shadow.getElementById('notification-live').hidden = false;
    tellLive(l, true);
    endInTime(l);
    l.start = window.setTimeout(function () { if (!l.playing) settle(l); }, LIVE_START_MS);
    still(l);
    play(l);
    if (l.owner.hold.call) return; // Answer is on its card already
    if (takesSound[l.camera]) { l.takes = performance.now(); repaintTalk(); }
    else ask('talkQuery');
  }
  function endInTime(l) {
    window.clearTimeout(l.end);
    l.end = window.setTimeout(function () { l.ended = true; dropPlayer(l); arrange(); tellLive(l, false); settle(l); }, LIVE_MS);
  }
  // Talk, on a card whose camera takes sound. The app opens the microphone and carries the voices; this page asks, and
  // shows what the app says. The card, its picture and the lit screen last as long as the conversation, and the
  // conversation no longer than its card is on screen, because Hang up is on it.
  var talk = null, pressedAt = -Infinity, takesSound = Object.create(null), TALK_SETTLE_MS = 600, TALK_NOTE_MS = 3000;
  // A card for a call rings for as long as it is on screen and unanswered, and has Answer from the start.
  var ringTimer = null, ringing = false, RING_EVERY_MS = 3000, ANSWER_MS = 10000;
  var TALK_REFUSED = {muted: ['talk_muted', 'Microphone muted'], busy: ['talk_busy', 'Microphone in use'], hung_up: null, left: null, limit: null};
  function talking(hold) { return !!talk && !talk.ending && talk.hold === hold; }
  function ask(type, payload) {
    if (window.haPaneldV2 && typeof window.haPaneldV2.postMessage === 'function') window.haPaneldV2.postMessage(JSON.stringify({type: type, payload: payload}));
  }
  function ring() {
    if (talk) return;
    ringing = true;
    ask('callRing');
  }
  function silenceRing() {
    if (ringing) ask('callRingEnd');
    ringing = false;
  }
  function stopRing() {
    if (ringTimer !== null) window.clearInterval(ringTimer);
    ringTimer = null;
    silenceRing();
  }
  function appSays(event) {
    var said;
    try { said = JSON.parse(event.data); } catch (e) { return; }
    if (!said) return;
    if (said.type === 'talkState' && said.offered === true && live) tryCamera(live);
    else if (said.type === 'talkConnected' && talk && !talk.ending) { if (talk.hold.call) answered(talk); else { talk.connected = true; repaintTalk(); } }
    else if (said.type === 'talkEnded' && talk) talkEnded(said.reason);
  }
  // Only go2rtc knows whether a camera takes sound, and it says so by refusing an offer that only sends. Nothing is
  // connected or sent: its answer is all this asks for.
  function tryCamera(l) {
    if (l.trying || l.takes || typeof window.RTCPeerConnection !== 'function') return;
    var peer = new RTCPeerConnection(), remove = null, over = false;
    l.trying = function () { if (over) return; over = true; peer.close(); if (remove) Promise.resolve(remove()).catch(function () {}); };
    peer.addTransceiver('audio', {direction: 'sendonly'});
    peer.createOffer().then(function (offer) {
      if (over) return;
      return connection.subscribeMessage(function (event) {
        if (over || !event || (event.type !== 'answer' && event.type !== 'error')) return;
        l.trying();
        if (event.type !== 'answer') return;
        takesSound[l.camera] = true;
        if (live === l) { l.takes = performance.now(); repaintTalk(); }
      }, {type: 'camera/webrtc/offer', entity_id: l.camera, offer: offer.sdp});
    }).then(function (undo) { if (over && undo) Promise.resolve(undo()).catch(function () {}); else remove = undo; }).catch(l.trying);
  }
  function repaintTalk() { if (attached() && presentation) { paintTalk(); arrange(); reportActions(); } }
  function paintTalk() {
    var button = shadow.getElementById('notification-talk'), owned = presentation.hold, mine = !!talk && talk.hold === owned;
    button.hidden = !owned.call && !(live && live.takes);
    button.disabled = presentation.dismissing || !!talk && (!mine || talk.ending) || !!owned.note || !!owned.call && !mine && stale(owned);
    button.classList.toggle('hang', mine && talk.connected);
    button.classList.toggle('primary', !!owned.call && !mine);
    button.firstChild.textContent = owned.note ? owned.note : mine ? talk.connected ? label('hang_up', 'Hang up') : label('connecting', 'Connecting…')
      : owned.call ? label('answer', 'Answer') : label('talk', 'Talk');
    if (!owned.call) return;
    var decline = shadow.getElementById('notification-dismiss');
    decline.hidden = mine;
    decline.firstChild.textContent = label('decline', 'Decline');
    if (mine && talk.connected) {
      if (talk.caller) shadow.getElementById('notification-title').textContent = talk.caller;
      shadow.getElementById('notification-message').textContent = label('in_call', 'In a call');
    }
    if (presentation.dismissing) stopRing();
    else if (!mine && ringTimer === null && !stale(owned)) { ring(); ringTimer = window.setInterval(ring, RING_EVERY_MS); }
  }
  function pressTalk() {
    var owned = presentation && presentation.hold, since = owned && (owned.call ? presentation.since : live && live.takes);
    // A button that has just moved under a finger was not what it aimed for.
    if (!since || performance.now() - since < TALK_SETTLE_MS || presentation.dismissing) return;
    // Nor was the second tap of a double tap meant to hang up, or to talk again.
    if (performance.now() - pressedAt < TALK_SETTLE_MS || talk && !talking(owned)) return;
    pressedAt = performance.now();
    if (talk) { hangUp(); return; }
    if (live && live.ended) { closeLive(); openLive(); if (!live) return; }
    talk = {hold: owned, left: owned.deadline === null ? null : Math.max(0, owned.deadline - performance.now()), connected: false, ending: false, remove: null, caller: ''};
    if (owned.timer !== null) window.clearTimeout(owned.timer);
    owned.timer = owned.deadline = null;
    keepTime(owned, talk.left);
    if (live) window.clearTimeout(live.end);
    if (owned.call) {
      // Keep the original chime schedule in case the microphone cannot open.
      silenceRing();
      ask('callAnswer');
    } else ask('talkStart', {camera: live.camera});
    render();
  }
  // The app has opened the microphone, for nobody yet: Panel Assistant is told, and connects the caller. This
  // subscription is the call. Its end, from either side, hangs up, and hanging up ends it.
  function answered(mine) {
    var over = function () { if (talk === mine) hangUp(); };
    // The microphone is open: it does not wait for an answer that never comes.
    window.setTimeout(function () { if (!mine.connected) over(); }, ANSWER_MS);
    connection.subscribeMessage(function (event) {
      if (!event || talk !== mine) return;
      if (event.kind === 'end') over();
      else if (event.kind === 'talking' && typeof event.caller === 'string') { mine.caller = event.caller.slice(0, 1024); repaintTalk(); }
    },
      {type: 'panel_assistant/call/answer', call: mine.hold.call}, {resubscribe: false}).then(function (remove) {
      if (talk !== mine || mine.ending) { Promise.resolve(remove()).catch(function () {}); return; }
      mine.remove = remove; mine.connected = true; repaintTalk();
    }).catch(over);
  }
  // The app's word that it has ended ends it here, so an answer to this one can never be taken for the next.
  function hangUp() {
    if (!talk || talk.ending) return;
    talk.ending = true;
    if (talk.remove) Promise.resolve(talk.remove()).catch(function () {});
    ask('talkStop');
    if (presentation) paintTalk();
  }
  function talkEnded(reason) {
    var owned = talk.hold, left = talk.left, note = reason in TALK_REFUSED ? TALK_REFUSED[reason] : talk.connected ? ['talk_lost', 'Connection lost'] : ['talk_failed', 'Could not connect'];
    // The app closed the microphone itself: the caller is told.
    if (talk.remove && !talk.ending) Promise.resolve(talk.remove()).catch(function () {});
    var over = owned.call && talk.connected;
    talk = null;
    if (over) { release(owned.id); showHeld(); return; }
    if (held.get(owned.id) === owned && left !== null) {
      owned.deadline = performance.now() + left;
      keepTime(owned, left);
      owned.timer = window.setTimeout(function () { owned.timer = null; expire(owned); }, left);
    }
    if (note) {
      owned.note = label(note[0], note[1]);
      window.setTimeout(function () { owned.note = null; if (presentation && presentation.hold === owned) repaintTalk(); }, TALK_NOTE_MS);
    }
    if (held.get(owned.id) === owned) reconcile(owned);
    if (live && live.owner.hold === owned) { live.told = false; tellLive(live, true); endInTime(live); }
    render(); showHeld();
  }
  // A gesture shows a camera on the same card, with no notification behind it: it can only be closed, and it goes
  // when the camera's time is up. Home Assistant names it; until then, and for one it no longer has, its id does.
  var LOCAL = 'panel-assistant-gesture-camera';
  function camera(id) {
    if (!attached() || !ready || !validCamera(id)) return false;
    closeLocal();
    records[LOCAL] = {title: id.slice(7).replace(/_/g, ' '), message: ''};
    hold({id: LOCAL, prominence: 'active', camera: id, receivedAt: performance.now(), timeout: LIVE_MS / 1000, local: true});
    return true;
  }
  function closeLive() {
    var l = live;
    if (!l) return;
    // A call goes on without its caller's picture.
    if (talking(l.owner.hold) && !l.owner.hold.call) hangUp();
    if (l.trying) l.trying();
    live = null;
    [l.end, l.start, l.next, l.deadline].forEach(function (timer) { window.clearTimeout(timer); });
    dropPlayer(l);
    if (l.controller) l.controller.abort();
    if (l.url) URL.revokeObjectURL(l.url);
    if (shadow) {
      shadow.getElementById('notification-live').hidden = true;
      shadow.getElementById('notification-still').removeAttribute('src');
    }
    tellLive(l, false);
  }
  function dropPlayer(l) {
    window.clearInterval(l.watch);
    if (l.player) l.player.remove();
    l.player = l.media = null; l.playing = false;
  }
  // The player has had its time or is no use: the still that replaces it removes it.
  function settle(l) {
    if (live !== l) return;
    window.clearTimeout(l.start); window.clearInterval(l.watch);
    if (l.playing) { l.playing = false; arrange(); } // its last picture stays until the still is here, but is not live
    if (!l.over || l.ended) { l.over = true; still(l); }
  }
  // Home Assistant squeezes a still cut from a camera's video into exactly the size asked for. So the first asks for no
  // size, and the ones after it, or in place of one too large, for a size of the camera's own shape.
  var shapes = Object.create(null);
  function still(l) {
    window.clearTimeout(l.next); window.clearTimeout(l.deadline);
    if (l.controller) l.controller.abort();
    var controller = l.controller = new AbortController(), density = window.devicePixelRatio || 1, shape = shapes[l.camera];
    var width = window.innerWidth * density, height = window.innerHeight * density, across = Math.min(width, height * shape);
    function current() { return live === l && l.controller === controller && attached(); }
    l.deadline = window.setTimeout(function () { controller.abort(); done(null); }, IMAGE_DEADLINE_MS);
    function done(picture) {
      if (!current()) { if (picture) URL.revokeObjectURL(picture.url); return; }
      window.clearTimeout(l.deadline); l.controller = null;
      if (picture) {
        shadow.getElementById('notification-still').src = picture.url;
        if (l.url) URL.revokeObjectURL(l.url);
        l.url = picture.url;
      }
      if (l.over) dropPlayer(l);
      // Whoever talks at the door goes on talking without a picture, and the card asks for one again.
      var blind = l.over && !l.url;
      if (!blind || (talking(l.owner.hold) && !l.owner.hold.call)) {
        if (blind) l.ratio = 0;
        if (picture && !l.playing) l.ratio = picture.width / picture.height;
        arrange(); reportActions();
        if (!l.ended) l.next = window.setTimeout(function () { if (!l.playing) still(l); }, STILL_MS);
        return;
      }
      if (l.owner.hold.local) l.owner.record.message = label('no_camera', 'This camera is not available right now.');
      // Nothing of the camera can be shown: the sender's own picture, or the text alone.
      closeLive(); render();
      if (l.owner.path) loadImage(l.owner, l.owner.path);
    }
    fetchPicture('/api/camera_proxy/' + l.camera + (shape ? '?width=' + Math.round(across) + '&height=' + Math.round(across / shape) : ''),
      controller.signal, STILL_MAX_SIDE, current).then(function (picture) {
      if (!picture) return;
      if (!shape) shapes[l.camera] = picture.width / picture.height;
      // Decoded before it replaces the one on screen, so a refresh never blinks.
      var ready = new Image();
      ready.src = picture.url;
      return ready.decode().then(function () { done(picture); }, function () { URL.revokeObjectURL(picture.url); done(null); });
    }).catch(function (error) {
      if (shape || !error.ratio || !current()) { done(null); return; }
      shapes[l.camera] = error.ratio;
      still(l);
    });
  }
  function play(l) {
    // Asked for once rather than read from hass.states: the dashboard's entity filter can leave this camera out, and
    // reading it there would have the panel subscribe to it.
    Promise.resolve().then(function () { return root.hass.callApi('GET', 'states/' + l.camera); }).then(function (state) {
      if (live !== l || l.over) return;
      if (l.owner.hold.local && state && state.attributes && state.attributes.friendly_name) {
        l.owner.record.title = String(state.attributes.friendly_name); render();
      }
      if (!state || state.state === 'unavailable' || !window.customElements.get('ha-camera-stream')) { settle(l); return; }
      l.streams = Boolean(state.attributes && state.attributes.supported_features & 2);
      l.player = document.createElement('ha-camera-stream');
      l.player.muted = true; l.player.fitMode = 'cover'; l.player.hass = root.hass; l.player.stateObj = state;
      shadow.getElementById('notification-view').appendChild(l.player);
      l.watch = window.setInterval(function () { watch(l); }, 200);
    }).catch(function () { settle(l); });
  }
  // The player's visible video, or the image it plays a camera without a stream in.
  function shownMedia(node) {
    var all = node.shadowRoot ? node.shadowRoot.querySelectorAll('*') : [];
    for (var i = 0; i < all.length; i++) {
      if ((all[i].videoWidth || (all[i].localName === 'img' && all[i].naturalWidth)) && all[i].getClientRects().length) return all[i];
      var inner = all[i].shadowRoot && shownMedia(all[i]);
      if (inner) return inner;
    }
    return null;
  }
  function paintedFrames(media) {
    if (media.localName !== 'video') return Infinity;
    if (typeof media.mozPaintedFrames === 'number') return media.mozPaintedFrames;
    var quality = media.getVideoPlaybackQuality();
    return quality.totalVideoFrames - quality.droppedVideoFrames;
  }
  // A camera larger than the panel can decode often connects and then shows one frame a second, or none.
  function watch(l) {
    var media = l.player && shownMedia(l.player), now = performance.now(), painted = media ? paintedFrames(media) : 0;
    // The player repeats the camera's last snapshot as an image when its stream cannot play: that is not live.
    if (l.streams && media && media.localName !== 'video') { settle(l); return; }
    if (!l.playing) {
      if (!painted) return;
      l.playing = true; l.media = media; l.checked = now; l.painted = painted;
      l.ratio = (media.videoWidth || media.naturalWidth) / (media.videoHeight || media.naturalHeight);
      arrange(); reportActions();
    } else if (media !== l.media) {
      // The player moves to a faster stream, in a video that counts its frames from nought.
      l.media = media; l.checked = now; l.painted = painted;
    } else if (now - l.checked >= LIVE_CHECK_MS) {
      if (painted !== Infinity && painted - l.painted < LIVE_MIN_FRAMES) { settle(l); return; }
      l.checked = now; l.painted = painted;
    }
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
      // A card held by an earlier document comes back while HA still lists it unchanged and its timeout has not run out.
      stored().forEach(function (entry) {
        var record = entry && records[entry.id];
        var unchanged = record && record.message === entry.message && record.title === entry.title;
        if (!unchanged || (entry.deadlineWall && entry.deadlineWall <= Date.now())) {
          if (entry && !held.has(entry.id)) {
            // Its timeout ran out while no dashboard was there to show it.
            if (unchanged && !entry.shown) unseen(entry.id);
            forget(entry.id);
          }
          return;
        }
        if (held.has(entry.id) || !Object.prototype.hasOwnProperty.call(levels, entry.prominence)) return;
        remember(entry.id);
        hold({id: entry.id, prominence: entry.prominence, actions: Array.isArray(entry.actions) ? entry.actions : [], image: entry.image, camera: validCamera(entry.camera) ? entry.camera : undefined, call: validCall(entry.call) ? entry.call : undefined,
          deadlineWall: typeof entry.left === 'number' ? Date.now() + entry.left : entry.deadlineWall || null, shown: entry.shown === true, restored: true, receivedAt: performance.now()});
      });
    } else if (event.type !== 'added' && event.type !== 'updated' && event.type !== 'removed') return;
    Object.keys(event.notifications).forEach(function (id) {
      if (event.type === 'removed') {
        delete records[id];
        if (pending.has(id)) { pending.get(id).resolve(false); pending.delete(id); }
        release(id);
        if (presentation && presentation.id === id && !talking(presentation.hold)) collapse();
      } else {
        var record = event.notifications[id];
        if (record && typeof record === 'object') {
          records[id] = record;
          if (event.type !== 'current' && held.has(id)) reconcile(held.get(id));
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
    if (value.camera !== undefined && !validCamera(value.camera)) return Promise.resolve(false);
    if (value.call !== undefined && !validCall(value.call)) return Promise.resolve(false);
    var actions = value.actions === undefined ? null : validActions(value.actions);
    if (actions === false) return Promise.resolve(false);
    var timeout = value.timeout;
    if (timeout !== undefined && (typeof timeout !== 'number' || Math.floor(timeout) !== timeout || timeout < 1 || timeout > 86400)) return Promise.resolve(false);
    var intent = {id: value.id, prominence: prominence, receivedAt: now, waitUntil: now + 2000, admit: admit, image: value.image, camera: value.camera, call: value.call,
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
    if (!presentation || presentation.dismissing || stale(presentation.hold) || !attached()) return;
    var owned = presentation, ownedGeneration = generation;
    if (talking(owned.hold)) hangUp();
    owned.dismissing = true; render();
    if (owned.hold.actions.length) {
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
    var S = function (px) { return 'calc(' + px + 'px*var(--s,1))'; };
    shadow.innerHTML = '<style>' +
      ':host{position:fixed;inset:0;z-index:5;pointer-events:none;font-family:Roboto,"Noto Sans",Arial,sans-serif;-webkit-font-smoothing:antialiased}' +
      '*{box-sizing:border-box}[hidden]{display:none!important}' +
      '#notification-arrival{position:absolute;pointer-events:auto;top:' + S(16) + ';left:' + S(16) + ';right:' + S(16) + ';margin:0 auto;max-width:' + S(600) + ';max-height:calc(100% - ' + S(32) + ');display:flex;flex-direction:column;gap:' + S(18) + ';padding:' + S(24) + ' ' + S(28) + ';border:max(3px,' + S(4) + ') solid var(--n-edge);border-radius:' + S(24) + ';background:var(--n-surface);color:var(--n-text)}' +
      '.pill{align-self:flex-start;display:inline-flex;align-items:center;max-width:100%;gap:' + S(8) + ';padding:' + S(7) + ' ' + S(14) + ';border-radius:999px;background:var(--n-pill);font-weight:500;font-size:' + S(16) + ';line-height:1.25}' +
      '.pill span:last-child{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
      '.dot{flex:none;width:' + S(9) + ';height:' + S(9) + ';border-radius:50%;background:var(--n-dot)}' +
      '.content{min-height:0;overflow:auto;overscroll-behavior:contain;display:flex;flex-direction:column;gap:' + S(18) + '}' +
      '.lead{display:flex;align-items:center;gap:' + S(18) + '}' +
      '#notification-image{flex:none;width:' + S(130) + ';height:' + S(130) + ';object-fit:cover;border-radius:' + S(12) + '}' +
      'h2{font-weight:500;font-size:' + S(30) + ';line-height:1.2;margin:0;overflow-wrap:anywhere;display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}' +
      'p{font-weight:400;font-size:' + S(20) + ';line-height:1.4;color:var(--n-secondary);margin:0;white-space:pre-wrap;overflow-wrap:anywhere;display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:4;overflow:hidden;flex-shrink:0}' +
      '[data-prominence="critical"] p{-webkit-line-clamp:8}' +
      '.actions{display:flex;flex-shrink:0;gap:' + S(12) + ';white-space:nowrap}#notification-buttons{display:contents}' +
      '.actions.stacked{display:grid;grid-template-columns:1fr 1fr;white-space:normal}.actions.stacked button{width:100%;padding:' + S(8) + ' ' + S(14) + '}' +
      'button{flex:none;font-family:inherit;font-weight:400;font-size:' + S(17) + ';line-height:1.2;min-height:max(48px,' + S(48) + ');min-width:48px;padding:0 ' + S(18) + ';border:1px solid var(--n-quiet);border-radius:' + S(14) + ';background:transparent;color:var(--n-text);touch-action:manipulation;cursor:pointer;overflow-wrap:anywhere}' +
      'button:active{background:var(--n-pressed)}button.primary{font-weight:500;padding:0 ' + S(22) + ';border-color:transparent;background:var(--n-accent);color:var(--n-surface)}' +
      'button:focus-visible{outline:none;border-color:var(--n-accent);box-shadow:0 0 0 2px var(--n-accent)}button.primary:focus-visible{box-shadow:0 0 0 2px var(--n-surface),0 0 0 4px var(--n-text)}' +
      'button.hang,[data-layout="over"] button.hang{border-color:transparent;background:' + NOTICE_CRITICAL + ';color:#fff}' +
      'button:disabled{background:var(--n-off);border-color:transparent;color:var(--n-muted);cursor:default}' +
      '.count{margin-inline-start:' + S(8) + ';font-variant-numeric:tabular-nums;color:var(--n-secondary)}' +
      // The camera waits unseen behind the text card, laid out so that it may start, until there is a picture to show.
      '.words{display:contents}#notification-live{position:absolute;inset:0;z-index:-1;opacity:0;overflow:hidden;pointer-events:none}' +
      '#notification-view{position:absolute}#notification-still,ha-camera-stream{position:absolute;inset:0;width:100%;height:100%;--video-max-height:none}' +
      '[data-live="true"] #notification-still{visibility:hidden}' +
      '#notification-arrival[data-layout]{box-sizing:content-box;max-width:none;max-height:none;padding:0;gap:0;overflow:hidden}' +
      '[data-layout] #notification-live{position:relative;inset:auto;z-index:auto;opacity:1;flex:none;background:#000}' +
      '[data-layout] .pill,#notification-badge{position:absolute;z-index:1;top:' + S(12) + ';left:' + S(12) + ';max-width:55%;padding:' + S(6) + ' ' + S(12) + ';background:rgba(0,0,0,.62);color:#fff}' +
      '#notification-badge{left:auto;right:' + S(12) + ';display:inline-flex;align-items:center;gap:' + S(8) + ';border-radius:999px;font-weight:500;font-size:' + S(16) + ';line-height:1.25}' +
      '#notification-badge::before{content:"";width:' + S(9) + ';height:' + S(9) + ';border-radius:50%;background:var(--n-still)}[data-live="true"] #notification-badge::before{background:var(--n-live)}' +
      '[data-layout] .words{display:block}[data-layout] .content{gap:' + S(4) + ';padding:' + S(14) + ' ' + S(22) + ' 0;overflow:visible}' +
      '[data-layout] .actions{padding:' + S(14) + ' ' + S(22) + ' ' + S(18) + '}[data-layout] .actions.stacked{padding-inline:' + S(16) + '}' +
      '[data-layout] h2{font-size:' + S(26) + ';-webkit-line-clamp:2}[data-layout] p,[data-layout][data-prominence="critical"] p{font-size:' + S(18) + ';-webkit-line-clamp:1}' +
      // Labels end in an ellipsis like the words above them, so the longest still leave room for the picture.
      '[data-layout] .stacked #notification-buttons span{display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}' +
      '[data-layout="over"] .words{position:absolute;left:0;right:0;bottom:0;padding-top:' + S(56) + ';background:linear-gradient(transparent,rgba(0,0,0,.74) ' + S(56) + ')}' +
      '[data-layout="over"] h2,[data-layout="over"] p,[data-layout="over"] .count{color:var(--n-over-text)}' +
      '[data-layout="over"] button{background:rgba(255,255,255,.16);border-color:rgba(255,255,255,.35);color:var(--n-over-text)}[data-layout="over"] button.primary{background:var(--n-over-accent);color:var(--n-over)}' +
      '[data-layout="over"] button:disabled{opacity:.5}' +
      '</style><section id="notification-arrival" hidden><div id="notification-live" hidden><div id="notification-view"><img id="notification-still" alt=""></div><span id="notification-badge"></span></div><span class="pill"><span class="dot"></span><span id="notification-pill"></span></span>' +
      '<div class="words"><div class="content"><div class="lead"><img id="notification-image" alt="" hidden><h2 id="notification-title"></h2></div><p id="notification-message"></p></div>' +
      '<div class="actions" id="notification-actions"><span id="notification-buttons"></span>' +
      '<button type="button" id="notification-talk" hidden><span class="lbl"></span></button>' +
      '<button type="button" id="notification-close"><span class="lbl"></span></button>' +
      '<button type="button" id="notification-dismiss" aria-describedby="notification-time-left"><span class="lbl"></span><span class="count" id="notification-count" aria-hidden="true" hidden></span></button></div></div><span id="notification-time-left" hidden></span></section>';
    shadow.getElementById('notification-talk').addEventListener('click', pressTalk);
    shadow.getElementById('notification-close').addEventListener('click', close);
    shadow.getElementById('notification-dismiss').addEventListener('click', dismiss);
    surface.addEventListener('keydown', function (event) { if (event.key === 'Escape') { event.preventDefault(); close(); } });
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
    window.removeEventListener('resize', relayout);
    if (relayoutTimer !== null) window.clearTimeout(relayoutTimer);
    relayoutTimer = null;
    stopTheme();
    document.removeEventListener('DOMContentLoaded', start);
    window.removeEventListener('resize', reportActions);
    document.removeEventListener('visibilitychange', visibility);
    window.removeEventListener('pagehide', stopRing);
    window.removeEventListener('pageshow', repaintTalk);
    if (window.haPaneldV2 && window.haPaneldV2.removeEventListener) window.haPaneldV2.removeEventListener('message', appSays);
  }
  window.__panelNotifications = {show: show, camera: camera, clear: clear, screen: screen, teardown: teardown};
  function start() {
    if (stopped) return;
    window.addEventListener('resize', relayout);
    bodyObserver = new MutationObserver(function () { if (!attached() && !stopped) waitForMount(); });
    bodyObserver.observe(document.body, {childList: true});
    window.addEventListener('resize', reportActions);
    document.addEventListener('visibilitychange', visibility);
    window.addEventListener('pagehide', stopRing);
    window.addEventListener('pageshow', repaintTalk);
    if (window.haPaneldV2 && window.haPaneldV2.addEventListener) window.haPaneldV2.addEventListener('message', appSays);
    waitForMount();
  }
  if (document.documentElement && document.body) start();
  else document.addEventListener('DOMContentLoaded', start, {once: true});
})();
