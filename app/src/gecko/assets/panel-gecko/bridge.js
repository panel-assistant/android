// Isolated world, every frame: gives the page world one object, __panelGeckoBridge, whose postMessage
// reaches the app over this document's own native port. The port's sender tells the app the frame's
// address and whether it is the top-level frame; the app's replies come back to the page's onmessage.
"use strict";
(function () {
  var port = browser.runtime.connectNative("page");
  var page = window.wrappedJSObject;
  page.__panelGeckoBridge = cloneInto({
    postMessage: function (message) { port.postMessage({ m: String(message) }); },
  }, window, { cloneFunctions: true });
  port.onMessage.addListener(function (msg) {
    if (!msg || typeof msg.reply !== "string") return;
    var bridge = page.__panelGeckoBridge;
    if (bridge && typeof bridge.onmessage === "function") bridge.onmessage(cloneInto({ data: msg.reply }, window));
  });
})();
