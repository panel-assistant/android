// Browser-local cosmetic cache for card footprints. It stores only stable opaque card keys and
// bounded CSS-pixel heights; card text, settings and probe values never enter storage. Remembered
// heights are temporary cold-shell hints, not layout authority, and are released after hydration.
// A page may name its current view in data-card-size-context (an opaque token such as "basic.labels");
// each view is remembered separately, under its own storage key and its own card cap.
var CardSizeMemory = (function (global, panel) {
  "use strict";
  const SCHEMA = 1;
  const MAX_AGE_MS = 30 * 24 * 60 * 60 * 1000;
  const MIN_HEIGHT = 48;
  const MAX_HEIGHT = 2400;
  const MAX_CARDS = 40;
  const TOKEN = /^[a-z0-9][a-z0-9._-]{0,31}$/;
  const KEY = /^[a-z0-9][a-z0-9._-]{0,63}$/;
  const instances = new WeakMap();

  const finiteNumber = value => typeof value === 'number' && Number.isFinite(value);
  const storageKey = (page, view) => 'ha-paneld.card-sizes.v1.' + page + (view ? '.' + view : '');
  const viewOf = root => { const view = root.getAttribute('data-card-size-context') || ''; return TOKEN.test(view) ? view : ''; };
  const safeStorage = () => { try { return global.localStorage || null; } catch (_) { return null; } };
  const rootCards = root => Array.prototype.filter.call(root.children, card => card.classList && card.classList.contains('card') && card.getAttribute('data-layout-key'));
  const visible = card => {
    if (card.hidden || card.style && card.style.display === 'none') return false;
    try { return !global.getComputedStyle || global.getComputedStyle(card).display !== 'none'; } catch (_) { return true; }
  };
  const box = element => element.getBoundingClientRect ? element.getBoundingClientRect() : {};

  function context(root) {
    const card = rootCards(root).find(candidate => visible(candidate) && box(candidate).width > 0);
    if (!card) return null;
    const rootWidth = box(root).width;
    const cardWidth = box(card).width;
    if (!finiteNumber(rootWidth) || !finiteNumber(cardWidth) || rootWidth <= 0 || cardWidth <= 0) return null;
    let font = 16;
    try { font = parseFloat(global.getComputedStyle(global.document.documentElement).fontSize) || 16; } catch (_) { /* default */ }
    return { view: viewOf(root), columns: Math.max(1, Math.round(rootWidth / cardWidth)), cardWidth: Math.round(cardWidth * 10) / 10,
      rootFont: Math.round(font * 10) / 10, dpr: Math.round((global.devicePixelRatio || 1) * 100) / 100 };
  }
  const sameContext = (a, b) => !!(a && b && (a.view || '') === (b.view || '') && a.columns === b.columns && Math.abs(a.cardWidth - b.cardWidth) <= 2
    && Math.abs(a.rootFont - b.rootFont) <= 0.1 && Math.abs(a.dpr - b.dpr) <= 0.01);

  function read(page, epoch, ctx) {
    const storage = safeStorage();
    if (!storage || !ctx) return null;
    try {
      const value = JSON.parse(storage.getItem(storageKey(page, ctx.view)) || 'null');
      const age = Date.now() - (value && value.savedAt);
      if (!value || value.schema !== SCHEMA || value.epoch !== epoch || !finiteNumber(value.savedAt) || age < 0 || age > MAX_AGE_MS
        || !sameContext(value.context, ctx) || !value.cards || typeof value.cards !== 'object') return null;
      const clean = Object.create(null);
      let count = 0;
      for (const key of Object.keys(value.cards)) {
        const height = value.cards[key];
        if (count >= MAX_CARDS || !KEY.test(key) || !finiteNumber(height) || height < MIN_HEIGHT || height > MAX_HEIGHT) continue;
        clean[key] = Math.round(height); count++;
      }
      return clean;
    } catch (_) { return null; }
  }
  function write(page, epoch, ctx, cards) {
    const storage = safeStorage();
    if (!storage || !ctx) return;
    try { storage.setItem(storageKey(page, ctx.view), JSON.stringify({ schema: SCHEMA, epoch, savedAt: Date.now(), context: ctx, cards })); } catch (_) { /* this view only */ }
  }

  // The root's memory, made once per root; null when the root does not name a valid page and epoch.
  function attach(rootOrId) {
    const root = panel ? global.document.getElementById(rootOrId) : rootOrId;
    if (!root) return null;
    if (instances.has(root)) return instances.get(root);
    const page = root.getAttribute('data-card-size-page') || '';
    const epoch = Number(root.getAttribute('data-card-size-epoch') || 0);
    if (!TOKEN.test(page) || !Number.isFinite(epoch) || epoch < 1) return null;
    let timer = null;
    let frame = null;
    let canWrite = false;
    // The layout context the applied hints were remembered for; null when no hint is held.
    let held = null;
    const release = () => {
      held = null;
      for (const card of rootCards(root)) {
        const hint = card.getAttribute('data-card-size-hint');
        if (!hint) continue;
        if (card.style && card.style.minHeight === hint + 'px') card.style.minHeight = panel && card._hwm ? card._hwm + 'px' : '';
        card.removeAttribute('data-card-size-hint');
      }
      if (panel && global.CardColumnAlignment && typeof global.CardColumnAlignment.attach === 'function') {
        const schedule = global.CardColumnAlignment.attach(rootOrId);
        if (schedule) schedule();
      }
    };
    const stop = () => {
      if (timer !== null) { global.clearTimeout(timer); timer = null; }
      if (frame !== null && global.cancelAnimationFrame) global.cancelAnimationFrame(frame);
      frame = null;
    };
    const restore = () => {
      if (canWrite) return false;
      const ctx = context(root);
      const remembered = read(page, epoch, ctx);
      if (!remembered) return false;
      let applied = false;
      for (const card of rootCards(root)) {
        const height = remembered[card.getAttribute('data-layout-key')];
        if (!height || !card.style) continue;
        card.style.minHeight = height + 'px';
        card.setAttribute('data-card-size-hint', String(height));
        applied = true;
      }
      if (applied) held = ctx;
      return applied;
    };
    const capture = immediate => {
      stop();
      release();
      const run = () => {
        frame = null;
        const ctx = context(root);
        if (!ctx) return;
        const sizes = Object.create(null);
        let count = 0;
        for (const card of rootCards(root)) {
          if (count >= MAX_CARDS || !visible(card)) continue;
          const key = card.getAttribute('data-layout-key');
          const height = box(card).height;
          if (!KEY.test(key) || !finiteNumber(height) || height < MIN_HEIGHT) continue;
          // A sidebar table can fill a whole page. Keep a screenful even for those tall cards.
          if (panel && height > MAX_HEIGHT) continue;
          sizes[key] = Math.round(Math.min(height, MAX_HEIGHT)); count++;
        }
        write(page, epoch, ctx, sizes);
      };
      if (immediate) run();
      else frame = (global.requestAnimationFrame || (callback => global.setTimeout(callback, 0)))(run);
    };
    const schedule = delay => { if (timer !== null) global.clearTimeout(timer); timer = global.setTimeout(() => { timer = null; capture(); }, Math.max(0, delay || 0)); };
    // The sidebar can resize vertically while waiting for data without changing its layout.
    const onResize = () => {
      if (canWrite) { release(); schedule(700); return; }
      if (held && (panel || !sameContext(held, context(root)))) { release(); sync(); }
    };
    const onPageHide = () => { if (canWrite) capture(true); else { release(); sync(); } };
    // The window listeners exist only while there is a hold or a capture to serve; they close over the root.
    let listening = false;
    const listen = on => {
      if (on === listening) return;
      listening = on;
      const method = on ? 'addEventListener' : 'removeEventListener';
      if (!global[method]) return;
      global[method]('resize', onResize);
      global[method]('pagehide', onPageHide);
    };
    const sync = () => listen(canWrite || held !== null);
    // Sidebar data arrives in one draw. Panel pages hydrate in stages, so keep their
    // hints through the settling delay and realign when capture releases them.
    const settle = delay => {
      canWrite = true;
      if (!panel) release();
      listen(true);
      schedule(delay);
    };
    const invalidate = () => {
      // Panel render passes can invalidate before hydration has finished.
      if (panel && !canWrite) return;
      stop();
      release();
      canWrite = false;
      listen(false);
    };
    const api = { settle, capture, release, restore: () => {
      const applied = restore();
      if (applied) listen(true);
      return applied;
    }, invalidate };
    instances.set(root, api);
    if (panel) {
      if (root.getAttribute('data-card-size-restore') === '1') api.restore();
      // Failed probes never enable writes. Only panel pages need a fallback release.
      timer = global.setTimeout(() => { timer = null; release(); sync(); }, 35000);
    }
    return api;
  }

  if (!panel) return { attach };
  function settle(id, delay) { const memory = attach(id); if (memory) memory.settle(delay); }
  function restore(id) { const memory = attach(id); return memory ? memory.restore() : false; }
  function invalidate(id) { const memory = attach(id); if (memory) memory.invalidate(); }
  Array.prototype.forEach.call(global.document.querySelectorAll('[data-card-size-page]'), root => attach(root.id));
  return { attach, settle, restore, invalidate };
})(window, true);
