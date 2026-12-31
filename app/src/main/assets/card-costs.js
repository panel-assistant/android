// How long each card on the shown dashboard view takes to redraw once. Evaluated in the page only when someone
// asks on the panel's own page, and leaves nothing behind.
//
// Each card is handed fresh state for every entity, as a change in Home Assistant hands it, and timed until its
// script has run and the page is laid out again. From Home Assistant 2027.1 built-in cards follow single entities
// and do not redraw for that, so there every card is also asked to draw itself, and what it holds, again.
// It takes the lower quartile of many rounds, because anything else the panel does meanwhile can only add time.
// Decoding and painting a camera picture is not in it.
// The panel calls this function with the number of its request, which comes back with the answer. A later request
// stops an earlier one that is still at work.
(async function (run) {
  // LIMIT_MS is under the panel's own wait (CardCosts.kt), so it does not work the dashboard for an answer nobody gets.
  var ROUNDS = 40, FEWEST = 8, BUDGET_MS = 10000, LIMIT_MS = 30000, SHOWN = 10, cards = [], channel;
  function answer(payload) { payload.run = run; window.haPaneldV2.postMessage(JSON.stringify({ type: 'cardCosts', payload: payload })); }
  // A card that throws keeps the time it took to do so, and does not stop the others.
  function hand(card, hass) { try { card.element.hass = hass; } catch (e) {} }
  function redraw(at) {
    if (at.requestUpdate) try { at.requestUpdate(); } catch (e) {}
    [at, at.shadowRoot].forEach(function (parent) { if (parent) Array.prototype.forEach.call(parent.children, redraw); });
  }
  window.haPaneldCardCosts = run;
  try {
    var root = document.querySelector('home-assistant');
    if (document.hidden || !root || !root.hass || !root.shadowRoot) return answer({ error: 'not_shown' });
    var live = !!(Object.getOwnPropertyDescriptor(root.hass, 'states') || {}).get;

    var found = [];
    (function walk(at) {
      at.querySelectorAll('*').forEach(function (el) {
        if (el.localName === 'hui-card' && el._element && el.config && el.getBoundingClientRect().width) found.push(el);
        if (el.shadowRoot) walk(el.shadowRoot);
      });
    })(root.shadowRoot);
    // A stack or a grid redraws the cards inside it, so only the cards that hold no other are compared.
    var holders = new Set();
    found.forEach(function (card) {
      for (var at = card.assignedSlot || card.parentElement || card.getRootNode().host; at; at = at.assignedSlot || at.parentElement || at.getRootNode().host) holders.add(at);
    });
    cards = found.filter(function (card) { return !holders.has(card); })
      .map(function (card) { return { config: card.config, element: card._element, times: [] }; });

    var settled, idle = [];
    channel = new MessageChannel();
    channel.port1.onmessage = function () { settled(); };
    // A message is delivered after every update the card queued has run.
    function settle() { return new Promise(function (resolve) { settled = resolve; channel.port2.postMessage(0); }); }
    // A new object for each card: one that was handed the same object already does not redraw.
    function fresh() {
      var states = {};
      for (var id in root.hass.states) states[id] = Object.assign({}, root.hass.states[id]);
      return Object.assign({}, root.hass, { states: states });
    }
    async function time(change) {
      await settle();
      document.body.offsetHeight;
      var from = performance.now();
      change();
      await settle();
      document.body.offsetHeight;
      return performance.now() - from;
    }
    var began = performance.now();
    // Figures from a view that has gone, or that nobody sees, are not the answer to the question.
    function check() {
      if (window.haPaneldCardCosts !== run || document.hidden || performance.now() - began > LIMIT_MS || cards.some(function (card) { return !card.element.isConnected; })) throw new Error('stopped');
    }
    for (var round = 0; round < ROUNDS && (round < FEWEST || performance.now() - began < BUDGET_MS); round++) {
      idle.push(await time(function () {}));
      for (var card of cards) {
        check();
        var hass = fresh();
        card.times.push(await time(function () { hand(card, hass); if (live) redraw(card.element); }));
      }
    }
    check();

    function quartile(times) { return times.sort(function (a, b) { return a - b; })[times.length >> 2]; }
    var own = quartile(idle);
    answer({ cards: cards.map(function (card) {
      var c = card.config, name = [c.title, c.name, c.primary, c.entity].find(function (value) { return typeof value === 'string' && value; });
      return { type: String(c.type).slice(0, 80), name: (name || '').slice(0, 80), ms: Math.round(Math.max(0, quartile(card.times) - own) * 10) / 10 };
    }).sort(function (a, b) { return b.ms - a.ms; }).slice(0, SHOWN) });
  } catch (e) {
    answer({ error: 'failed' });
  } finally {
    // Live states never differ from themselves, so a card keeping them would miss the next change: it gets today's.
    var last = root && root.hass && live ? Object.assign({}, root.hass) : root && root.hass;
    cards.forEach(function (card) { hand(card, last); });
    if (channel) channel.port1.close();
    if (window.haPaneldCardCosts === run) delete window.haPaneldCardCosts;
  }
})
