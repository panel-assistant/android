// Configure view, filter, card-size memory and viewport anchoring.
(function (cfg) {
  "use strict";

  var configCardRoot = document.getElementById("cfg-groups");
  cfg.configCardExpected = { core: true, radio: true, brightness: true };
  var configCardReady = Object.create(null), configCardMemoryReady = false;
  if (configCardRoot && configCardRoot.getAttribute("data-card-size-proximity") === "1") cfg.configCardExpected.proximity = true;
  function configCardSourceReady(source) {
    if (configCardReady[source]) return;
    configCardReady[source] = true;
    var complete = Object.keys(cfg.configCardExpected).every(function (key) { return configCardReady[key]; });
    if (!complete) return;
    configCardMemoryReady = true;
    if (window.CardSizeMemory) window.CardSizeMemory.settle("cfg-groups", 1200);
  }
  function configCardGeometryChanged() {
    if (configCardMemoryReady && window.CardSizeMemory) window.CardSizeMemory.settle("cfg-groups", 1200);
  }
  function configCardGeometryInvalid() {
    if (window.CardSizeMemory) window.CardSizeMemory.invalidate("cfg-groups");
  }
  window.configCardSizeSourceReady = configCardSourceReady;
  window.configCardSizeGeometryChanged = configCardGeometryChanged;
  window.configCardSizeGeometryInvalid = configCardGeometryInvalid;

  // The sidebar owns browser storage for its opaque-origin pages.
  var configViewRelay = document.body && document.body.hasAttribute("data-ui-relay");
  var configViewEdited = false, configViewReadPending = false;
  var CONFIG_VIEW_MESSAGE = "panel-assistant-config-view";
  function applyConfigView(stored) {
    if (!stored || typeof stored !== "object" || Array.isArray(stored)) return;
    cfg.advanced = stored.advanced === true;
    cfg.descriptions = stored.descriptions !== false;
    cfg.revealedGroups = Object.create(null);
    if (Array.isArray(stored.revealed)) stored.revealed.forEach(function (group) {
      if (typeof group === "string") cfg.revealedGroups[group] = true;
    });
    cfg.filterText = typeof stored.filter === "string" ? stored.filter.slice(0, 512) : "";
    var filter = document.getElementById("cfg-filter");
    if (filter) filter.value = cfg.filterText;
  }
  function readConfigView() {
    if (configViewRelay) {
      configViewReadPending = true;
      window.parent.postMessage({ type: CONFIG_VIEW_MESSAGE, read: true }, location.origin);
      return;
    }
    try {
      applyConfigView(JSON.parse(window.localStorage.getItem(cfg.CONFIG_VIEW_STORAGE_KEY) || "null"));
    } catch (_) {}
  }
  function writeConfigView() {
    configViewEdited = true;
    var value = { advanced: cfg.advanced, descriptions: cfg.descriptions,
      revealed: Object.keys(cfg.revealedGroups), filter: cfg.filterText };
    if (configViewRelay) {
      window.parent.postMessage({ type: CONFIG_VIEW_MESSAGE, value: value }, location.origin);
      return;
    }
    try {
      window.localStorage.setItem(cfg.CONFIG_VIEW_STORAGE_KEY, JSON.stringify(value));
    } catch (_) {}
  }
  if (configViewRelay) window.addEventListener("message", function (event) {
    if (!configViewReadPending || event.source !== window.parent || event.origin !== location.origin ||
        !event.data || event.data.type !== CONFIG_VIEW_MESSAGE) return;
    configViewReadPending = false;
    if (configViewEdited) return;
    applyConfigView(event.data.value);
    syncConfigViewUi();
    cfg.render();
    if (!cfg.filterText) configCardGeometryChanged();
  });
  // Input arrives before the filter's debounce writes; a delayed read must not erase typed text.
  if (configViewRelay) document.addEventListener("input", function (event) {
    if (event.target && event.target.id === "cfg-filter") configViewEdited = true;
  });
  // The view is part of the card-height memory's layout context, so each combination keeps its own
  // remembered heights.
  function syncConfigViewUi() {
    var root = document.getElementById("cfg-groups");
    if (root) {
      root.classList.toggle("cfg-nosum", !cfg.descriptions);
      root.setAttribute("data-card-size-context", (cfg.advanced ? "advanced" : "basic") + (cfg.descriptions ? "" : ".labels"));
    }
    var basic = document.getElementById("tier-basic"), adv = document.getElementById("tier-adv");
    if (basic && basic.type === "radio") basic.checked = !cfg.advanced;
    if (adv && adv.type === "radio") adv.checked = cfg.advanced;
    var desc = document.getElementById("cfg-desc");
    if (desc) desc.checked = cfg.descriptions;
  }
  function configViewChanged() {
    writeConfigView();
    syncConfigViewUi();
    cfg.closeHelp();
    cfg.render();
    if (!cfg.filterText) configCardGeometryChanged();
  }
  // Only an explicit ADVANCED tier hides a row from Basic, so missing metadata never makes a setting
  // unreachable.
  function advancedField(f) { return f.tier === "ADVANCED"; }
  function fieldMatchesFilter(f, terms) {
    var haystack = (f.key + " " + f.label + " " + (f.summary || "") + " " + cfg.helpPlainText(f.help)).toLowerCase();
    return terms.every(function (term) { return haystack.indexOf(term) >= 0; });
  }
  function filterTerms() {
    return cfg.filterText.toLowerCase().split(/\s+/).filter(Boolean);
  }
  // Rows that are not settings of their own, by the setting whose row they are drawn under.
  var HASH_ROW_FIELDS = { "ha-oauth": "ha_url", zigbee_join: "zigbee_router" };
  // A deep link to a setting the current view or filter hides brings that setting back first. The stored view can
  // arrive during the jump (the sidebar's relay), so this applies until the jump has settled.
  function revealHashTarget() {
    if (!location.hash || location.hash.indexOf("#cfg-") !== 0 || (cfg.hashJumpUntil !== 0 && Date.now() > cfg.hashJumpUntil)) return;
    var key = location.hash.slice(5);
    key = HASH_ROW_FIELDS[key] || key;
    var field = cfg.schema.find(function (f) { return f.key === key; });
    if (!field || !field.available) return;
    cfg.linkedKey = key;
    if (!fieldMatchesFilter(field, filterTerms())) {
      cfg.filterText = "";
      var filter = document.getElementById("cfg-filter");
      if (filter) filter.value = "";
    }
    if (advancedField(field) && !cfg.advanced) cfg.revealedGroups[cfg.presentationGroup(field)] = true;
  }

  // A link followed on this page. The browser's own jump goes to the top of the window, or nowhere while the view
  // hides the row, so jump as a fresh page would.
  function jumpToHash() {
    if (!cfg.schema.length || location.hash.indexOf("#cfg-") !== 0) return;
    cfg.hashJumpUntil = 0;
    cfg.render();
  }
  if (window.addEventListener) window.addEventListener("hashchange", jumpToHash);
  // A link to the hash already in the address fires no hashchange.
  if (document.addEventListener) document.addEventListener("click", function (event) {
    var link = event.target.closest && event.target.closest("a[href]");
    if (link && !event.defaultPrevented && link.hash && link.href === location.href) setTimeout(jumpToHash, 0);
  });

  var hashSettledTimer = null;
  function focusHash(settled) {
    if (cfg.hashJumpUntil < 0 || !location.hash) return;
    var target = document.getElementById(location.hash.slice(1));
    if (!target) return;
    var firstJump = !cfg.hashJumpUntil;
    if (firstJump) {
      cfg.hashJumpUntil = Date.now() + 10000; // long enough for a slow panel's replies, each of which redraws
      target.classList.add("flash");
    } else if (Date.now() > cfg.hashJumpUntil) {
      cfg.hashJumpUntil = -1;
      return;
    }
    // A jump computed on content-visibility placeholders lands short once the cards above render
    // (WebKit has no scroll anchoring to hide it). Scroll on exact layout, and repeat after each
    // render in the settle window until the user moves, since a render drops the exact layout; the
    // bounded release then keeps the target where the jump put it.
    var root = document.getElementById("cfg-groups");
    root.classList.add("config-viewport-anchored");
    // Centred, unless it is too tall for that to keep its top below the header.
    var margin = parseFloat(window.getComputedStyle(target).scrollMarginTop) || 0;
    target.scrollIntoView({ block: target.offsetHeight + margin > window.innerHeight ? "start" : "center" });
    // Start the visible highlight's lifetime after the cold layout above it has
    // been resolved. That synchronous work can otherwise consume most of it.
    if (firstJump) setTimeout(function () { target.classList.remove("flash"); }, 1800);
    scheduleConfigExactLayoutRelease(root, configViewportAnchor(target));
    // The card columns settle after a redraw (card-column-alignment.js), and WebKit can then move the target's card
    // to another column without scrolling. Look once more, unless the page has been scrolled since. A single column
    // has nowhere to move it, and there a second look would put off the exact layout's release.
    var jumpedTo = window.pageYOffset;
    clearTimeout(hashSettledTimer);
    if (settled !== true && !configSingleColumnRegime(target)) {
      hashSettledTimer = setTimeout(function () { if (window.pageYOffset === jumpedTo) focusHash(true); }, 250);
    }
  }

  // The single-column placeholder regime is defined exactly once, by info.css's container query on
  // `.cards`, which publishes `--single-column` on every card it covers. Reading that flag keeps this
  // in step with the CSS by construction. It replaces `matchMedia("(max-width: 857px)")`, which
  // restated a viewport threshold the CSS derived from a padding that same query changed — so the two
  // disagreed across 834-857px — and which could not see a scrollbar's width or the width of the Panel
  // Assistant sidebar iframe these pages now render inside.
  function configSingleColumnRegime(node) {
    if (!window.getComputedStyle) return true;
    return window.getComputedStyle(node).getPropertyValue("--single-column").trim() === "1";
  }

  function configViewportAnchor(node) {
    if (!node || !node.isConnected || typeof node.getBoundingClientRect !== "function") return null;
    if (!configSingleColumnRegime(node)) return null;
    var rect = node.getBoundingClientRect();
    var viewportHeight = window.innerHeight || document.documentElement.clientHeight || 0;
    if (!isFinite(rect.top) || !isFinite(rect.bottom) || rect.height <= 0 || viewportHeight <= 0 ||
        rect.bottom <= 0 || rect.top >= viewportHeight) return null;
    return { node: node, top: rect.top };
  }

  function restoreConfigViewportAnchor(anchor) {
    if (!anchor || !anchor.node.isConnected || !window.scrollTo) return;
    // The browser may already have applied some native scroll anchoring while cards above this one
    // were reconciled. Compensate from the CURRENT scroll position so both mechanisms converge on
    // the same viewport coordinate instead of resetting scrollY to its stale pre-render value. A
    // scroll can itself change which one-column cards content-visibility considers onscreen, so
    // force and settle that layout synchronously before paint rather than correcting it later.
    for (var attempt = 0; attempt < 8; attempt += 1) {
      var top = anchor.node.getBoundingClientRect().top;
      var delta = top - anchor.top;
      if (!isFinite(delta) || Math.abs(delta) <= 0.5) return;
      var beforeY = window.pageYOffset || 0;
      window.scrollTo(window.pageXOffset || 0, beforeY + delta);
      if ((window.pageYOffset || 0) === beforeY) return;
    }
  }

  var configExactLayoutReleaseTimer = null;
  var configExactLayoutRoot = null;
  var configExactLayoutCompensationCancelled = false;
  function scheduleConfigExactLayoutRelease(root, anchor) {
    if (configExactLayoutReleaseTimer) clearTimeout(configExactLayoutReleaseTimer);
    configExactLayoutReleaseTimer = null;
    configExactLayoutRoot = anchor ? root : null;
    configExactLayoutCompensationCancelled = false;
    if (!anchor) return;
    configExactLayoutReleaseTimer = setTimeout(function () {
      configExactLayoutReleaseTimer = null;
      configExactLayoutRoot = null;
      if (!root.isConnected || !root.classList.contains("config-viewport-anchored")) return;
      root.classList.remove("config-viewport-anchored");
      if (!configExactLayoutCompensationCancelled) restoreConfigViewportAnchor(anchor);
      configExactLayoutCompensationCancelled = false;
    }, 1400);
  }

  function cancelConfigExactLayoutCompensation() {
    // Keep exact layout until the bounded release, but never let its final scroll correction compete
    // with navigation the user has started since the render.
    if (configExactLayoutReleaseTimer) configExactLayoutCompensationCancelled = true;
    // A target that never appeared leaves its jump waiting; the user's own move ends that too.
    if (cfg.hashJumpUntil >= 0 && cfg.schema.length) cfg.hashJumpUntil = -1;
  }
  if (document.addEventListener) {
    ["pointerdown", "touchstart", "wheel", "keydown"].forEach(function (type) {
      document.addEventListener(type, cancelConfigExactLayoutCompensation, true);
    });
  }
  if (window.addEventListener) {
    window.addEventListener("pagehide", function () {
      if (configExactLayoutReleaseTimer) clearTimeout(configExactLayoutReleaseTimer);
      configExactLayoutReleaseTimer = null;
      configExactLayoutCompensationCancelled = true;
      var root = configExactLayoutRoot || document.getElementById("cfg-groups");
      configExactLayoutRoot = null;
      if (root) root.classList.remove("config-viewport-anchored");
    });
  }

  function advancedRevealButton(group, revealed, count) {
    var button = cfg.el("button", {
      class: "cfg-more", type: "button", "aria-expanded": revealed ? "true" : "false",
      text: revealed ? cfg.i18nText("configure.advanced.hide", "Hide advanced settings")
        : count === 1 ? cfg.i18nText("configure.advanced.show_one", "Show 1 advanced setting")
        : cfg.i18nText("configure.advanced.show", "Show {count} advanced settings", { count: count })
    });
    button.addEventListener("click", function () {
      if (cfg.revealedGroups[group]) delete cfg.revealedGroups[group]; else cfg.revealedGroups[group] = true;
      configViewChanged();
    });
    return button;
  }

  window.cfgTab = function (adv) {
    cfg.advanced = !!adv;
    configViewChanged();
  };

  cfg.configCardSourceReady = configCardSourceReady;
  cfg.configCardGeometryChanged = configCardGeometryChanged;
  cfg.configCardGeometryInvalid = configCardGeometryInvalid;
  cfg.readConfigView = readConfigView;
  cfg.writeConfigView = writeConfigView;
  cfg.configViewChanged = configViewChanged;
  cfg.syncConfigViewUi = syncConfigViewUi;
  cfg.advancedField = advancedField;
  cfg.fieldMatchesFilter = fieldMatchesFilter;
  cfg.filterTerms = filterTerms;
  cfg.revealHashTarget = revealHashTarget;
  cfg.jumpToHash = jumpToHash;
  cfg.focusHash = focusHash;
  cfg.configViewportAnchor = configViewportAnchor;
  cfg.restoreConfigViewportAnchor = restoreConfigViewportAnchor;
  cfg.scheduleConfigExactLayoutRelease = scheduleConfigExactLayoutRelease;
  cfg.advancedRevealButton = advancedRevealButton;
})(window.ConfigurePage);
