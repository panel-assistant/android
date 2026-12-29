// Keeps a keyboard or screen-reader user's place when a page redraws. A control that is rebuilt, removed, hidden
// or disabled while it has focus drops focus to the top of the page. This puts it back on the same control, on
// its rebuilt twin, or on the nearest control left in the same row, then card. A control that is only busy is
// waited for. Pages redraw as they like and need no code of their own; one that moves focus itself wins.
var KeepFocus = (function (global, panel) {
  'use strict';
  const CONTROLS = 'a[href],button,input,select,textarea,summary,[tabindex]';
  const LAYERS = 'dialog,[role=dialog],[popover]';

  // Returns the function that stops it, for a root that leaves its page.
  function attach(root) {
    if (!global.MutationObserver || !global.AbortController) return () => {}; // an old browser: pages work as before
    const doc = root.ownerDocument || root;
    let held = null;      // the control last focused, and the way to it from the root
    let keyboard = false; // the last input was a key, not a pointer
    let moved = false;    // focus was put back since the key now down was pressed

    const focused = () => (root.activeElement === doc.body ? null : root.activeElement);
    const shown = node => root.contains(node) && node.getClientRects().length > 0 && global.getComputedStyle(node).visibility === 'visible';
    const usable = node => shown(node) && !node.matches(':disabled') && !node.closest('[inert]');
    // What names a node across a redraw: its list key, or its first data attribute (later ones tend to hold state).
    const keyOf = node => {
      if (node.rowKey !== undefined) return 'row ' + node.rowKey;
      const data = Array.from(node.attributes).find(a => a.name.startsWith('data-'));
      return [data ? data.name + '=' + data.value : '', node.getAttribute('name') || '', node.type === 'radio' ? node.value : ''].join(' ').trim();
    };
    const labelOf = node => node.getAttribute('aria-label') || (node.matches('input,select,textarea') ? '' : node.textContent);

    function remember(el) {
      const path = [];
      for (let node = el; node && node !== root; node = node.parentNode) {
        path.unshift({ node, tag: node.tagName, id: node.id, key: keyOf(node), look: node.className, label: node === el ? labelOf(el) : '',
          at: Array.prototype.indexOf.call(node.parentNode.children, node) });
      }
      const layer = el.closest(LAYERS);
      // Focus that entered a dialog goes back to where it came from when the dialog closes.
      const from = !layer || !held ? null : layer.contains(held.el) ? held.from : held;
      held = { el, path, layer, from, lost: false };
    }

    function find(parent, step) {
      if (root.contains(step.node)) return step.node;
      const named = step.id && root.getElementById(step.id);
      if (named) return named;
      const place = parent.children[step.at];
      const alike = [place].concat(Array.from(parent.children)).filter(node => node && node.tagName === step.tag);
      const styled = new Set(alike.filter(node => node.className === step.look));
      return step.key && alike.find(node => keyOf(node) === step.key)
        || step.label && alike.find(node => labelOf(node) === step.label)
        || (styled.size === 1 ? Array.from(styled)[0] : null)
        || (place && place.tagName === step.tag ? place : null);
    }

    // The first usable control at or after mark inside box, else the last one before it. For a Tab press, back says
    // which way it goes, and it goes round at either end.
    function near(box, mark, back) {
      const all = Array.from(box.querySelectorAll(CONTROLS)).filter(node => node.tabIndex >= 0 && usable(node));
      const after = all.filter(node => mark && (node === mark || mark.compareDocumentPosition(node) & 4));
      const before = all.filter(node => after.indexOf(node) < 0);
      return back ? before.pop() || after.pop() : after[0] || (back === false ? before[0] : before.pop());
    }

    function focus(node, options) {
      const was = held.el;
      let caret = null;
      try { if (typeof was.selectionStart === 'number' && was.value === node.value) caret = [was.selectionStart, was.selectionEnd, was.selectionDirection || 'none']; } catch (_) { /* not a text field */ }
      moved = true;
      node.focus(options);
      if (root.activeElement !== node) return;
      if (held.el !== node) remember(node); // focus events wait while the window is in the background
      if (caret && node !== was) try { node.setSelectionRange(caret[0], caret[1], caret[2]); } catch (_) { /* not a text field */ }
    }

    // The nodes now standing where the held control's ancestors, and last the control itself, stood.
    function resolve() {
      const found = [root], leaf = held.path[held.path.length - 1];
      if (leaf.key && !root.contains(leaf.node)) {
        // A control with its own key is found by it wherever its row has moved to, never by place.
        const kept = held.path.filter(step => root.contains(step.node)).pop();
        const named = Array.from((kept ? kept.node : root).querySelectorAll(leaf.tag)).filter(node => keyOf(node) === leaf.key && labelOf(node) === leaf.label);
        if (named.length === 1) {
          for (let node = named[0]; node !== root; node = node.parentNode) found.splice(1, 0, node);
          return found;
        }
      }
      for (const step of held.path) {
        const node = find(found[found.length - 1], step);
        if (!node) break;
        found.push(node);
      }
      return found;
    }

    function settle(records) {
      if (!held || focused()) return;
      if (doc.activeElement && doc.activeElement !== doc.body) { held = null; return; } // focus left this root
      if (!held.lost) {
        const taken = (records || []).some(record => Array.prototype.some.call(record.removedNodes, node => node.contains(held.el)));
        if (!taken && usable(held.el)) return;
        held.lost = true;
      }
      if (!doc.hasFocus()) return; // focusing now would pull the person out of another frame or window
      if (held.from && !shown(held.layer)) { held = held.from; held.lost = true; settle(); return; }
      const found = resolve(), path = held.path;
      const twin = found.length > path.length ? found[found.length - 1] : null;
      if (twin && usable(twin)) { focus(twin, { preventScroll: true }); return; }
      if (twin && shown(twin) && twin.matches(':disabled')) return; // busy: its return is a mutation
      if (!keyboard) return;
      for (let depth = Math.min(found.length, path.length) - 1; depth >= 0; depth--) {
        const node = near(found[depth], found[depth + 1] || found[depth].children[path[depth].at]);
        if (node) { focus(node); return; }
      }
    }

    const ended = new global.AbortController(), until = { signal: ended.signal }, first = { capture: true, signal: ended.signal };
    root.addEventListener('focusin', event => remember(event.target), until);
    root.addEventListener('focusout', () => {
      // Asked now: a control that was busy only for a moment is usable again before the timer runs.
      if (held && !usable(held.el)) held.lost = true;
      global.setTimeout(() => {
        settle();
        if (held && !held.lost && !focused()) held = null; // the person left it
      }, 0);
    }, until);
    global.addEventListener('focus', () => settle(), until);
    doc.addEventListener('pointerdown', event => {
      keyboard = false;
      if (held && !held.el.contains(event.composedPath()[0])) held = null;
    }, first);
    doc.addEventListener('keydown', event => {
      keyboard = true;
      if (!event.repeat) moved = false;
      // A held key must not press the control that focus has just been moved to, and a held Enter presses a button
      // once: one that keeps focus may have become its own confirmation.
      const again = event.key === 'Enter' ? moved || event.composedPath()[0].tagName === 'BUTTON' : event.key === ' ' && moved;
      if (event.repeat && again) { event.preventDefault(); event.stopPropagation(); return; }
      if (event.key !== 'Tab' || event.defaultPrevented || !held || !held.lost || focused()) return;
      // Still waiting for a busy control: carry on from its place, not from the top.
      // What is behind a modal dialog cannot take focus.
      const modal = held.layer && held.layer.matches('dialog,[aria-modal=true]') ? held.layer : root;
      const found = resolve(), node = near(modal, found[found.length - 1], event.shiftKey);
      if (node) { event.preventDefault(); focus(node); }
    }, first);
    const redraws = new global.MutationObserver(settle);
    redraws.observe(root, { subtree: true, childList: true, attributes: true, attributeFilter: ['disabled', 'hidden'] });
    return () => { ended.abort(); redraws.disconnect(); held = null; };
  }

  // For a page that reloads itself: the control matching selector has focus again once the new page has drawn it.
  const AFTER = 'ha-paneld.keep-focus';
  function afterReload(selector) {
    try { global.sessionStorage.setItem(AFTER, selector); } catch (_) { /* no storage in the sidebar's frame */ }
  }
  function resume(doc) {
    let selector = null;
    try { selector = global.sessionStorage.getItem(AFTER); global.sessionStorage.removeItem(AFTER); } catch (_) { return; }
    if (!selector) return;
    const drawn = new global.MutationObserver(() => {
      const node = doc.activeElement === doc.body ? doc.querySelector(selector) : null;
      if (node) node.focus();
      if (node || doc.activeElement !== doc.body) drawn.disconnect();
    });
    drawn.observe(doc, { subtree: true, childList: true });
  }

  if (panel) { attach(global.document); resume(global.document); }
  return { attach, afterReload };
})(window, true);
