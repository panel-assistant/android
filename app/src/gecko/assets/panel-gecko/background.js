// Registers each dashboard surface's page-world document-start scripts, as one ordered array, on the
// app's request. A surface's new set is registered before its previous one is withdrawn, so no document
// starts between the two without scripts. Requests run one at a time, in the order they came: a
// registration still pending when its surface is withdrawn would otherwise outlive the surface and run
// in every later document.
"use strict";
var sets = {}, withdrawn = {}, queue = Promise.resolve();
function connect() {
  var port = browser.runtime.connectNative("background");
  port.onMessage.addListener(function (msg) {
    // A request that fails, as one answering a port that has since gone does, must not stop the ones after it.
    queue = queue.then(function () { return handle(port, msg); }).catch(function () {});
  });
  port.onDisconnect.addListener(function () { setTimeout(connect, 250); });
}
async function handle(port, msg) {
  var previous = sets[msg.surface];
  try {
    if (msg.op === "register") {
      // A surface withdrawn before its registration was handled never registers again.
      if (withdrawn[msg.surface]) return;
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
      withdrawn[msg.surface] = true;
      delete sets[msg.surface];
      if (previous) await previous.unregister();
      port.postMessage({ op: "withdrawn", surface: msg.surface });
    }
  } catch (error) {
    port.postMessage({ op: "failed", surface: msg.surface, set: msg.set, error: String(error) });
  }
}
connect();
