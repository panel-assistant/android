// Registers each dashboard surface's page-world document-start scripts, as one ordered array, on the
// app's request. A surface's new set is registered before its previous one is withdrawn, so no document
// starts between the two without scripts.
"use strict";
var sets = {};
function connect() {
  var port = browser.runtime.connectNative("background");
  port.onMessage.addListener(async function (msg) {
    var previous = sets[msg.surface];
    try {
      if (msg.op === "register") {
        sets[msg.surface] = msg.codes.length === 0 ? null : await browser.contentScripts.register({
          matches: msg.matches,
          js: msg.codes.map(function (code) { return { code: code }; }),
          runAt: "document_start",
          allFrames: true,
          world: "MAIN",
        });
        if (previous) await previous.unregister();
        port.postMessage({ op: "registered", surface: msg.surface, set: msg.set });
      } else if (msg.op === "unregister") {
        delete sets[msg.surface];
        if (previous) await previous.unregister();
      }
    } catch (error) {
      port.postMessage({ op: "failed", surface: msg.surface, set: msg.set, error: String(error) });
    }
  });
  port.onDisconnect.addListener(function () { setTimeout(connect, 250); });
}
connect();
