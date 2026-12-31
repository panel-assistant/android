// The browser launches and monitors setup; all physical instructions and Save live on the panel.
(function () {
  "use strict";
  if (!document.getElementById("proximity-learning-mount")) return;
  var cardRoot = document.getElementById("cfg-groups");
  if (!cardRoot) return;
  var active = false, busy = false, last = null, cardSizeInvalid = false;
  var ownedSession = null, currentSession = null, heartbeatTimer = null;

  var t = window.HaI18n.t;
  function label(key, fallback, values) { return t("configure.proximity.setup." + key, fallback, values); }
  function node(tag, cls, text) {
    var n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text != null) n.textContent = text;
    return n;
  }
  var card = node("section", "card prox-learning");
  card.id = "cfg-proximity-learning";
  card.setAttribute("data-layout-key", "configure-presence-wake");
  var heading = node("h2", "", t("configure.proximity.title", "Presence & wake"));
  var state = node("p", "prox-learning-state", label("waiting", "Waiting for sensor status…"));
  var detail = node("p", "note", label("local", "Optional setup runs on the panel. Touching the screen works the same either way."));
  var evidence = node("p", "muted prox-learning-evidence", "");
  var actions = node("div", "prox-learning-actions");
  var start = node("button", "pbtn", label("start", "Set up proximity on panel"));
  var cancel = node("button", "pbtn", label("cancel", "Cancel setup"));
  var reset = node("button", "pbtn", label("reset", "Restore profile defaults"));
  [start, cancel, reset].forEach(function (button) { button.type = "button"; actions.appendChild(button); });
  start.disabled = reset.disabled = true;
  cancel.hidden = true;
  var result = node("p", "note", "");
  result.setAttribute("role", "status"); result.setAttribute("aria-live", "polite"); result.setAttribute("aria-atomic", "true");
  [heading, state, detail, evidence, actions, result].forEach(function (child) { card.appendChild(child); });
  function placeCard() {
    var after = cardRoot.querySelector('[data-config-group="Auto-sleep"]') ||
      cardRoot.querySelector('[data-config-group="Behaviour"]');
    if (after) cardRoot.insertBefore(card, after.nextSibling);
    else cardRoot.appendChild(card);
  }
  placeCard();
  // Every reading comes through here; only a changed line is written, so only a change is announced.
  function say(line, text) { if (line.textContent !== text) line.textContent = text; }

  function stopHeartbeat() {
    clearTimeout(heartbeatTimer); heartbeatTimer = null; ownedSession = null;
  }
  function render(d) {
    var phase = d.phase || d.learning || "calibration_required";
    active = d.sessionActive === true || !!(d.session && d.session.active) || phase === "calibrating";
    currentSession = d.sessionId || (d.session && d.session.id) || null;
    var stage = d.stage || (d.session && d.session.stage);
    if (ownedSession) {
      if (stage === "saved" || stage === "cancelled" || (currentSession && currentSession !== ownedSession)) stopHeartbeat();
      else if (!active) { clearTimeout(heartbeatTimer); heartbeatTimer = null; }
      else if (!heartbeatTimer && currentSession === ownedSession) scheduleHeartbeat();
    }
    // The sensor reads well, but the saved calibration could not be read.
    var unreadable = d.present !== false && phase === "source_unavailable" && d.health === "healthy";
    var available = d.present !== false && phase !== "source_unavailable";
    var phases = {
      ready: ["ready", "Proximity is ready"],
      calibration_required: ["required", "Proximity is not set up on this panel. Setup is optional."],
      learning: ["learning", "Learning from everyday touches; setup is optional"],
      calibrating: ["calibrating", "Setup is running on the panel"],
      source_unavailable: ["unavailable", "The proximity sensor is not giving usable readings"]
    };
    var status = phases[available ? phase : "source_unavailable"] || phases.calibration_required;
    var stateText = unreadable ? label("unreadable", "The saved proximity calibration could not be read") : label(status[0], status[1]);
    if (available && phase === "ready" && typeof d.presenceSupported === "boolean" && typeof d.waveSupported === "boolean") {
      stateText = d.presenceSupported
        ? (d.waveSupported ? label("ready_both", "Presence and wave are ready") : label("ready_presence", "Presence is ready; wave is unavailable"))
        : (d.waveSupported ? label("ready_wave", "Wave is ready; presence is unavailable") : label("unavailable", phases.source_unavailable[1]));
    }
    say(state, stateText);
    var mode = d.signalMode || d.mode;
    detail.textContent = active
      ? label("follow", "Follow the instructions on the panel. Keep the browser tab open until setup finishes; you can leave it in the background.")
      : label("local", "Optional setup runs on the panel. Touching the screen works the same either way.");
    if (mode === "binary") detail.textContent += " " + label("binary", "This sensor reports near or clear only. Its detection distance cannot be adjusted.");
    if (!available) detail.textContent = unreadable ? label("unreadable_detail", "The saved calibration has not been changed. Restart the panel to read it again.") : label("no_source", "This panel's sensor cannot detect you or a wave until readings return. Move a hand near the sensor and away again. If nothing changes, restart the panel.");
    var stages = {
      intro: ["intro", "Ready to begin on the panel"], clear: ["clear", "Measuring the clear observation"],
      near: ["near", "Measuring the near observation"], return_clear: ["return_clear", "Checking the return to clear"],
      wave_baseline: ["wave_baseline", "Checking the starting position for hand waves"],
      wave_capture: ["wave_capture", "Measuring a deliberate hand wave"],
      waves: ["waves", "Validating waves: {seen}/{required}"], review: ["review", "Ready for review and Save on the panel"],
      saved: ["saved", "Calibration saved"], cancelled: ["cancelled", "Setup cancelled. Existing calibration is unchanged."],
      timed_out: ["timed_out", "Setup timed out. Existing calibration is unchanged."], failed: ["failed", "Setup stopped because the proximity sensor's readings stopped or could not be used. Your saved calibration was not changed. Start setup again."],
      save_failed: ["save_failed", "The new calibration could not be saved, so nothing was changed. Run setup again to repeat the measurements."], no_reading: ["no_reading", "Setup stopped because the proximity sensor sent no reading for 30 seconds. Nothing was changed. Check that nothing covers the sensor, such as a case or film over the edge of the screen, then start setup again."], browser_lost: ["browser_lost", "Setup stopped because the panel lost contact with the page that started it. Your saved calibration was not changed. Start setup again and keep this page open until it finishes."], not_shown: ["not_shown", "Setup stopped because its screen was not showing on the panel. Your saved calibration was not changed. Check that the panel's screen is on, then start setup again and stay on the setup screen until it finishes."]
    };
    // A session the panel ended says why in endCode; a Cancel the owner pressed has none.
    var progress = stages[!active && d.endCode] || stages[stage];
    say(evidence, active && stage === "intro" && d.health === "source_unavailable"
      ? label("waiting", "Waiting for sensor status…")
      : progress ? label("stage." + progress[0], progress[1], {
      seen: d.acceptedGestures == null ? 0 : d.acceptedGestures,
      required: d.requiredGestures == null ? 3 : d.requiredGestures
    }) : "");
    start.hidden = active;
    start.disabled = busy || d.present === false || (!available && d.canCalibrate !== true) || d.canCalibrate === false || (d.canCalibrate == null && d.canTeach === false);
    cancel.hidden = !active;
    cancel.disabled = busy || !currentSession;
    reset.disabled = busy || active || !available || d.profileDefaultAvailable !== true;
  }
  function changed() {
    if (window.configCardSizeSourceReady) window.configCardSizeSourceReady("proximity");
    if (cardSizeInvalid && window.configCardSizeGeometryChanged) window.configCardSizeGeometryChanged();
    cardSizeInvalid = false;
  }
  function show(d) {
    last = d;
    if (d) {
      render(d); changed();
      // Live only once the first reading is written, so opening the page announces nothing.
      [state, evidence].forEach(function (line) { line.setAttribute("role", "status"); });
      return;
    }
    say(state, label("status_unavailable", "The proximity status cannot be read right now. It normally returns by itself. If it does not, check that the panel is on, then reload this page."));
    start.disabled = reset.disabled = true;
    cardSizeInvalid = true;
    if (window.configCardSizeGeometryInvalid) window.configCardSizeGeometryInvalid();
  }
  // One read after an action, so its effect shows without waiting for the next family value. A failed one says
  // nothing: the subscription reports an outage, and an unchanged status is not sent again.
  function refresh() {
    function kept() { if (last) render(last); }
    window.PaneldTransport.request("proximity").then(function (r) {
      if (r.outcome === "applied" && r.result) show(r.result); else kept();
    }, kept);
  }
  async function request(action, sessionId) {
    var body = { action: action };
    if (sessionId) body.sessionId = sessionId;
    var timeout = null;
    try {
      // A heartbeat that has not answered in 5 s is given up, so the next one is not held behind it; its deadline
      // lets the panel drop it too.
      var sent = window.PaneldTransport.request("proximity.calibration", body, action === "heartbeat" ? { deadline_ms: 5000 } : undefined);
      var reply = await (action === "heartbeat" ? Promise.race([sent, new Promise(function (_, reject) {
        timeout = setTimeout(function () { reject(new Error("timeout")); }, 5000);
      })]) : sent);
      var result = reply.result;
      if (reply.outcome !== "applied") {
        if (result && result.error === "proximity_source_required") throw Object.assign(new Error(label("no_source", "This panel's sensor cannot detect you or a wave until readings return. Move a hand near the sensor and away again. If nothing changes, restart the panel.")), { sentence: true });
        // A refused action answers with the proximity status itself, whose message is ordinary status text.
        var error = new Error(typeof result === "string" ? result.trim() : (result && result.error) || "");
        error.refused = reply.outcome === "refused" && !!(result && result.phase);
        throw error;
      }
      return result;
    } finally { clearTimeout(timeout); }
  }
  function scheduleHeartbeat() {
    clearTimeout(heartbeatTimer);
    if (!ownedSession || !active) return;
    heartbeatTimer = setTimeout(async function () {
      var id = ownedSession;
      try {
        var data = await request("heartbeat", id);
        if (ownedSession !== id) return;
        last = data; render(data);
      } catch (_) {
        // Do not acquire ownership from status polling or restart an expired session.
      }
      heartbeatTimer = null; scheduleHeartbeat();
    }, 5000);
  }
  async function post(action) {
    if (busy) return;
    busy = true;
    start.disabled = cancel.disabled = reset.disabled = true;
    result.textContent = label("working", "Working…");
    try {
      var data = await request(action, active ? currentSession : null);
      if (action === "start" && data.sessionId && (data.phase === "calibrating" || data.sessionActive === true)) {
        ownedSession = data.sessionId;
      }
      busy = false; last = data; render(data); changed();
      result.textContent = "";
    } catch (error) {
      if (error.refused) {
        // A refused Cancel had nothing left to cancel; the card shows how that setup ended.
        result.textContent = action === "start" ? label("start_refused", "Setup did not start. If setup is already open on the panel, finish or cancel it there. Otherwise check that the panel's screen turns on, then try again.") : action === "reset" ? label("reset_refused", "The profile defaults were not restored, and the current calibration is still in use. If setup is running on the panel, let it finish, then try again.") : "";
      } else if (error.sentence) {
        result.textContent = error.message;
      } else {
        result.textContent = label("unconfirmed", "The panel did not confirm this action, so it may not have taken effect. Check the status on this card, then try again if needed.");
        if (error.message) {
          var raw = node("span", "", error.message);
          raw.setAttribute("lang", "en");
          result.append(" ", raw);
        }
      }
    } finally { busy = false; refresh(); }
  }
  start.addEventListener("click", function () { if (!active) post("start"); });
  cancel.addEventListener("click", function () { if (active && currentSession) post("cancel"); });
  reset.addEventListener("click", function () {
    if (active || !window.confirm(label("confirm_reset", "Replace the saved calibration with this sensor profile’s defaults?"))) return;
    post("reset");
  });
  window.PaneldTransport.subscribe("proximity", show);
})();
