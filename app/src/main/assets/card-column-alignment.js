// Keep the first card in each CSS-masonry column on one top edge. Safari can retain a stale
// fragment origin after asynchronous card hydration, so the correction re-runs whenever the
// container's own cards change: a card added or removed, a card shown, hidden or resized, or the
// container's width. Only the container and its direct children are observed, never their subtree,
// so churn inside a card costs nothing unless it changes that card's size. One animation frame plus
// one delayed pass covers WebKit's late fragmentation. Every `.cards` container on the page is
// attached when this script loads; attach() also returns the scheduler for callers that already
// know a layout changed.
var CardColumnAlignment = (function (global, panel) {
  "use strict";
  if (panel && global.CardColumnAlignment) return global.CardColumnAlignment;
  var byId = Object.create(null);
  var byRoot = typeof global.WeakMap === "function" ? new global.WeakMap() : null;
  var nextFrame = global.requestAnimationFrame || function (callback) {
    return global.setTimeout(callback, 0);
  };

  function isCard(node) {
    return !!(node && node.classList && typeof node.classList.contains === "function" &&
      node.classList.contains("card"));
  }

  // WebKit never makes a wall shorter than the tallest card it has held. When that card shrinks, as
  // cards measured in a zero-width frame do, the rest pile up in too few columns. Cards kept in order
  // always fit within an even share plus (n - 1) / n of the tallest card, so a taller wall is stale
  // and is laid out again. Its height is held meanwhile, or a page scrolled to the end would jump.
  // WebKit also balances some walls poorly from the start; one that did not improve is left alone until
  // its cards or its height change.
  function rebalance(root, cards) {
    if (!global.getComputedStyle) return;
    var wall = global.getComputedStyle(root);
    var gap = parseFloat(wall.columnGap) || 0;
    var count = Math.floor((root.clientWidth + gap) / (parseFloat(wall.columnWidth) + gap));
    if (!(count > 1)) return;
    var margin = parseFloat(global.getComputedStyle(cards[0]).marginBottom) || 0;
    var total = 0, tallest = 0;
    cards.forEach(function (card) {
      if (!card.offsetHeight) return;
      total += card.offsetHeight + margin;
      tallest = Math.max(tallest, card.offsetHeight + margin);
    });
    var height = root.offsetHeight;
    if (height <= (total + (count - 1) * tallest) / count + 1) return;
    var cardSizes = [count, total, tallest].join();
    if (root._laidOut === cardSizes + "," + height) return;
    root.style.minHeight = height + "px";
    root.style.columns = "auto";
    void root.offsetHeight;
    root.style.columns = "";
    root.style.minHeight = "";
    root._laidOut = cardSizes + "," + root.offsetHeight;
  }

  function normalize(root) {
    var cards = Array.prototype.filter.call(root.children, function (node) {
      return isCard(node) && node.style.display !== "none";
    });
    cards.forEach(function (card) {
      card.style.position = "";
      card.style.top = "";
    });
    if (cards.length < 2) return;
    rebalance(root, cards);

    var columns = {};
    cards.forEach(function (card) {
      var rect = card.getBoundingClientRect();
      // A card hidden by a class or an ancestor has no box; it must not pose as a column at the origin.
      if (!(rect.width > 0 || rect.height > 0)) return;
      var key = String(Math.round(rect.left));
      if (!columns[key]) columns[key] = { top: rect.top, cards: [] };
      columns[key].top = Math.min(columns[key].top, rect.top);
      columns[key].cards.push(card);
    });
    var keys = Object.keys(columns);
    if (keys.length < 2) return;

    var targetTop = Math.min.apply(null, keys.map(function (key) {
      return columns[key].top;
    }));
    keys.forEach(function (key) {
      var delta = columns[key].top - targetTop;
      if (delta <= 0.5) return;
      columns[key].cards.forEach(function (card) {
        card.style.position = "relative";
        card.style.top = (-delta) + "px";
      });
    });
  }

  // Re-run on the container's own changes. Position and top are inline styles that move a card
  // without resizing it, so the correction never re-triggers these observers.
  function observe(root, schedule) {
    var resize = typeof global.ResizeObserver === "function"
      ? new global.ResizeObserver(function () { schedule(); })
      : null;
    if (resize) {
      resize.observe(root);
      Array.prototype.forEach.call(root.children, function (node) {
        if (isCard(node)) resize.observe(node);
      });
    }
    if (typeof global.MutationObserver !== "function") return;
    new global.MutationObserver(function (records) {
      records.forEach(function (record) {
        if (!resize) return;
        Array.prototype.forEach.call(record.addedNodes, function (node) {
          if (isCard(node)) resize.observe(node);
        });
        Array.prototype.forEach.call(record.removedNodes, function (node) {
          if (isCard(node)) resize.unobserve(node);
        });
      });
      schedule();
    }).observe(root, { childList: true });
  }

  function attach(rootOrId) {
    var id = typeof rootOrId === "string" ? rootOrId : null;
    if (id !== null && byId[id]) return byId[id];
    var root = id !== null
      ? global.document && global.document.getElementById(id)
      : rootOrId;
    if (!root || !root.children) return null;
    if (byRoot && byRoot.has(root)) {
      if (id !== null) byId[id] = byRoot.get(root);
      return byRoot.get(root);
    }

    var settleTimer = null;
    var framePending = false;
    function schedule() {
      if (settleTimer !== null) {
        global.clearTimeout(settleTimer);
        settleTimer = null;
      }
      if (framePending) return;
      framePending = true;
      nextFrame(function () {
        framePending = false;
        normalize(root);
        settleTimer = global.setTimeout(function () {
          settleTimer = null;
          normalize(root);
        }, 120);
      });
    }

    if (id !== null) byId[id] = schedule;
    if (byRoot) byRoot.set(root, schedule);
    observe(root, schedule);
    if (panel && global.addEventListener) global.addEventListener("resize", schedule);
    if (panel && global.visualViewport && global.visualViewport.addEventListener) {
      global.visualViewport.addEventListener("resize", schedule);
    }
    var fonts = global.document && global.document.fonts;
    if (fonts && fonts.ready && typeof fonts.ready.then === "function") {
      fonts.ready.then(schedule);
    }
    if (!panel) schedule();
    return schedule;
  }

  function attachAll() {
    var document = global.document;
    if (!document || typeof document.querySelectorAll !== "function") return;
    Array.prototype.forEach.call(document.querySelectorAll(".cards"), function (root) {
      var schedule = attach(root);
      if (schedule) schedule();
    });
  }

  // Sidebar walls are attached individually inside a shadow root.
  if (!panel) return { attach: attach, normalize: normalize };
  attachAll();
  if (global.document && global.document.readyState === "loading" &&
      typeof global.document.addEventListener === "function") {
    global.document.addEventListener("DOMContentLoaded", attachAll);
  }
  return { attach: attach };
})(window, true);
