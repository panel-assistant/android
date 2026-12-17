// Page world, first of a dashboard surface's document-start set. Gives the page the message objects the
// system WebView would give it, an evaluator, and the owner's microphone mute as the set was registered.
// Every message carries this set's id, so the app can tell a document started under an older set.
(function () {
  "use strict";
  var SET = __SET__, LISTENERS = __LISTENERS__, MUTED = __MUTED__, ORIGINS = __ORIGINS__;
  (window.__panelGeckoSetsSeen = window.__panelGeckoSetsSeen || []).push(SET);
  if (window.__panelGeckoSet !== undefined) return;
  Object.defineProperty(window, "__panelGeckoSet", { value: SET });
  var origin = location.origin;
  if (ORIGINS.indexOf(origin) < 0) return;
  var queue = [], bridge = null, handlers = {};

  function send(message) {
    var line = JSON.stringify(message);
    if (bridge) bridge.postMessage(line); else queue.push(line);
  }

  Object.keys(LISTENERS).forEach(function (name) {
    if (LISTENERS[name].indexOf(origin) < 0) return;
    var listeners = [];
    var object = {
      postMessage: function (message) { send({ s: SET, n: name, m: String(message) }); },
      addEventListener: function (type, listener) {
        if (type === "message" && listeners.indexOf(listener) < 0) listeners.push(listener);
      },
      removeEventListener: function (type, listener) {
        var at = listeners.indexOf(listener);
        if (type === "message" && at >= 0) listeners.splice(at, 1);
      },
      onmessage: null,
    };
    handlers[name] = function (data) {
      var event = { data: data };
      if (typeof object.onmessage === "function") object.onmessage(event);
      listeners.slice().forEach(function (listener) { listener(event); });
    };
    Object.defineProperty(window, name, { value: object });
  });

  if (MUTED !== null) {
    Object.defineProperty(window, "__panelMicrophoneState", { value: { muted: function () { return MUTED; } } });
  }

  function receive(event) {
    var reply;
    try { reply = JSON.parse(event.data); } catch (error) { return; }
    if (typeof reply.n === "string") {
      if (handlers[reply.n]) handlers[reply.n](reply.r);
    } else if (typeof reply.e === "number") {
      var result = "null";
      try {
        var json = JSON.stringify((0, eval)(reply.src));
        if (json !== undefined) result = json;
      } catch (error) {}
      send({ s: SET, x: reply.e, r: result });
    }
  }

  (function attach() {
    var found = window.__panelGeckoBridge;
    if (!found) { setTimeout(attach, 0); return; }
    bridge = found;
    bridge.onmessage = receive;
    queue.splice(0).forEach(function (line) { bridge.postMessage(line); });
  })();
  send({ s: SET, h: 1 });
})();
