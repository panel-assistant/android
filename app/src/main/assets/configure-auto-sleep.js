// Configure auto-sleep prerequisite, status and activity replay.
(function (cfg) {
  "use strict";


  function autoSleepHuman(value) {
    var token = String(value == null ? "unknown" : value).toLowerCase();
    var labels = {
      unknown: cfg.i18nText("configure.auto_sleep.value.unknown", "Unknown"),
      disabled: cfg.i18nText("configure.auto_sleep.value.disabled", "Disabled"),
      authenticating: cfg.i18nText("configure.auto_sleep.value.authenticating", "Authenticating"),
      discovering: cfg.i18nText("configure.auto_sleep.value.discovering", "Discovering"),
      learning: cfg.i18nText("configure.auto_sleep.value.learning", "Learning"),
      connecting: cfg.i18nText("configure.auto_sleep.value.connecting", "Connecting"),
      synchronizing: cfg.i18nText("configure.auto_sleep.value.synchronizing", "Synchronizing"),
      live: cfg.i18nText("configure.auto_sleep.value.live", "Live"),
      no_area: cfg.i18nText("configure.auto_sleep.value.no_area", "No area"),
      no_credible_sources: cfg.i18nText("configure.auto_sleep.value.no_credible_sources", "No credible sources"),
      no_included_sources: cfg.i18nText("configure.auto_sleep.value.no_included_sources", "No included sources"),
      auth_failed: cfg.i18nText("configure.auto_sleep.value.auth_failed", "Authentication failed"),
      discovery_failed: cfg.i18nText("configure.auto_sleep.value.discovery_failed", "Discovery failed"),
      reconnecting: cfg.i18nText("configure.auto_sleep.value.reconnecting", "Reconnecting"),
      stopped: cfg.i18nText("configure.auto_sleep.value.stopped", "Stopped"),
      no_sources_configured: cfg.i18nText("configure.auto_sleep.value.no_sources_configured", "No sources configured"),
      all_sources_unavailable: cfg.i18nText("configure.auto_sleep.value.all_sources_unavailable", "All sources unavailable"),
      source_active: cfg.i18nText("configure.auto_sleep.value.source_active", "Source active"),
      partial_source_loss: cfg.i18nText("configure.auto_sleep.value.partial_source_loss", "Some sources unavailable"),
      source_activity_lease: cfg.i18nText("configure.auto_sleep.value.source_activity_lease", "Source activity lease"),
      touch_activity: cfg.i18nText("configure.auto_sleep.value.touch_activity", "Touch activity"),
      source_loss_wake: cfg.i18nText("configure.auto_sleep.value.source_loss_wake", "Woken on source loss"),
      proximity_activity: cfg.i18nText("configure.auto_sleep.value.proximity_activity", "Proximity activity"),
      lease_expired: cfg.i18nText("configure.auto_sleep.value.lease_expired", "Lease expired"),
      room_light_on: cfg.i18nText("configure.auto_sleep.value.room_light_on", "Room light on"),
      no_presence_device: cfg.i18nText("configure.auto_sleep.value.no_presence_device", "No usable sensor")
    };
    ["unavailable", "source_unavailable", "request_failed", "status_failed", "status_http"].forEach(function (name) {
      labels[name] = cfg.i18nText("configure.state.unavailable", "Unavailable");
    });
    return labels[token] || token.replace(/_/g, " ").replace(/^./, function (c) { return c.toUpperCase(); });
  }

  function autoSleepSummaryModel(status) {
    status = status || {};
    if (autoSleepUsesTouch()) {
      var seconds = Number(cfg.values.auto_sleep_touch_delay_seconds || 30);
      var touchLines = [
        cfg.i18nText("configure.auto_sleep.source_touch", "Touch inactivity"),
        cfg.i18nText("configure.auto_sleep.fixed_delay", "Screen off after {count} seconds without touch.", { count: seconds })
      ];
      return { lines: touchLines, accessible: touchLines.join(" · ") };
    }
    if (autoSleepUsesPanel()) {
      var localLines = [
        cfg.i18nText("configure.auto_sleep.source_panel", "This panel’s proximity sensor"),
        cfg.i18nText("configure.auto_sleep.phase", "Phase: {phase}", { phase: autoSleepHuman(status.phase || "unknown") }),
        cfg.i18nText("configure.auto_sleep.reason", "Reason: {reason}", { reason: autoSleepHuman(status.reason || "unknown") }),
        cfg.i18nText("configure.auto_sleep.panel_setup_help", "Uses calibrated presence at this panel. Set up proximity first; auto-sleep pauses if the sensor is unavailable.")
      ];
      return { lines: localLines, accessible: localLines.join(" · ") };
    }
    var areaName = status.area_name != null ? status.area_name : status.areaName;
    var area = String(areaName || "").trim() || cfg.i18nText("configure.auto_sleep.area_unknown", "not known");
    var leaseMs = status.learned_lease_ms != null ? status.learned_lease_ms : status.learnedLeaseMs;
    var lease = typeof leaseMs === "number" && isFinite(leaseMs)
      ? cfg.i18nText("configure.duration.minutes", "{count} min", { count: Math.round(leaseMs / 60000) })
      : cfg.i18nText("configure.auto_sleep.not_learned", "not learned");
    var count = status.source_count != null ? status.source_count : status.sourceCount;
    var suppressed = status.manual_suppression === true || status.manualSuppression === true;
    var phase = autoSleepHuman(status.phase);
    var reason = autoSleepHuman(status.reason);
    var sources = count == null ? 0 : count;
    var override = suppressed ? cfg.i18nText("configure.state.active", "active") : cfg.i18nText("configure.state.inactive", "inactive");
    return {
      lines: [
        cfg.i18nText("configure.auto_sleep.area", "Home Assistant Area: {area}", { area: area }),
        cfg.i18nText("configure.auto_sleep.phase", "Phase: {phase}", { phase: phase }),
        cfg.i18nText("configure.auto_sleep.reason", "Reason: {reason}", { reason: reason }),
        cfg.i18nText("configure.auto_sleep.delay_sources", "Delay: {delay} · Sources: {count}", { delay: lease, count: sources }),
        cfg.i18nText("configure.auto_sleep.manual_override", "Manual override: {state}", { state: override })
      ],
      accessible: cfg.i18nText("configure.auto_sleep.summary_accessible", "Home Assistant Area: {area} · Phase: {phase} · Reason: {reason} · Learned delay: {delay} · Sources: {count} · Manual screen override: {state}",
        { area: area, phase: phase, reason: reason, delay: lease, count: sources, state: override })
    };
  }

  function autoSleepLoadingSummaryModel() {
    var loading = cfg.i18nText("configure.loading", "Loading…");
    return { lines: [loading, "", "", "", ""], accessible: loading };
  }

  function setAutoSleepSummary(summary, announcement, model) {
    var lines = summary.querySelectorAll(".auto-sleep-summary-line");
    for (var index = 0; index < lines.length; index += 1) {
      var nextLine = model.lines[index] || "";
      if (lines[index].textContent !== nextLine) lines[index].textContent = nextLine;
    }
    if (summary.getAttribute("title") !== model.accessible) summary.setAttribute("title", model.accessible);
    if (announcement.textContent !== model.accessible) announcement.textContent = model.accessible;
  }

  function autoSleepSummaryNode() {
    return cfg.el("small", { id: "auto-sleep-summary", class: "auto-sleep-summary", "aria-hidden": "true" }, [
      cfg.el("span", { class: "auto-sleep-summary-line" }),
      cfg.el("span", { class: "auto-sleep-summary-line" }),
      cfg.el("span", { class: "auto-sleep-summary-line" }),
      cfg.el("span", { class: "auto-sleep-summary-line" }),
      cfg.el("span", { class: "auto-sleep-summary-line" })
    ]);
  }

  function autoSleepSummaryAnnouncementNode() {
    return cfg.el("span", {
      id: "auto-sleep-summary-announcement", class: "sr-only", role: "status", "aria-live": "polite", "aria-atomic": "true"
    });
  }

  // Automatic, Manual and Hybrid all use this panel's proximity sensor; Off uses touch inactivity.
  function autoSleepUsesPanel() { var m = cfg.values.presence_mode; return m === "automatic" || m === "manual" || m === "hybrid"; }
  function autoSleepUsesTouch() { return cfg.values.presence_mode === "off"; }
  // The touch source fetches no status: its summary comes from the setting itself, the moment it changes.
  function currentAutoSleepSummaryModel() {
    if (autoSleepUsesTouch()) return autoSleepSummaryModel();
    // Status still naming the Area this panel has left is not shown while it is read again.
    var leftArea = autoSleepAreaUnassigned() && !autoSleepAreaMatches(cfg.autoSleepStatus);
    if (!cfg.autoSleepStatus || leftArea) return autoSleepLoadingSummaryModel();
    // With chosen sensors and no Area, status keeps the old Area's name until a sensor next reports.
    var noArea = autoSleepAreaAnswer().eligible === true && !cfg.autoSleepAssignedAreaName;
    return autoSleepSummaryModel(noArea ? Object.assign({}, cfg.autoSleepStatus, { area_name: "" }) : cfg.autoSleepStatus);
  }
  function autoSleepUsesHa() { return !autoSleepUsesPanel() && !autoSleepUsesTouch(); }

  function autoSleepPrerequisiteText() {
    if (autoSleepUsesPanel()) return cfg.i18nText("configure.auto_sleep.panel_setup_help", "Uses calibrated presence at this panel. Set up proximity first; auto-sleep pauses if the sensor is unavailable.");
    if (autoSleepUsesTouch()) return cfg.i18nText("configure.auto_sleep.touch_help", "Uses touch activity on this panel. Home Assistant and presence sensors are not required.");
    var phase = String(cfg.autoSleepPrerequisite.phase || "unavailable").toLowerCase();
    var areaName = cfg.autoSleepPrerequisite.area_name != null ? cfg.autoSleepPrerequisite.area_name : cfg.autoSleepPrerequisite.areaName;
    if (phase === "checking") return cfg.i18nText("configure.auto_sleep.area_checking", "Checking this panel’s Home Assistant Area…");
    if (cfg.autoSleepPrerequisite.eligible === true && phase === "assigned") return cfg.i18nText("configure.auto_sleep.area", "Home Assistant Area: {area}", {
      area: String(areaName || "").trim() || cfg.i18nText("configure.auto_sleep.assigned", "Assigned")
    });
    if (phase === "unassigned" && cfg.values.auto_sleep === "true") return cfg.i18nText("configure.auto_sleep.no_area_touch_delay", "Auto-sleep is using the touch inactivity delay until this panel has a Home Assistant Area.");
    if (phase === "unassigned") return cfg.i18nText("configure.auto_sleep.assign_area_first", "Assign this panel to a Home Assistant Area before enabling Auto-sleep.");
    if (phase === "auth_failed") return cfg.i18nText("configure.auto_sleep.reconnect_first", "Home Assistant refused this panel’s sign-in. Select Reconnect under Configure → Home Assistant connection.");
    if (phase === "no_answer") return cfg.i18nText("configure.auto_sleep.area_check_no_answer", "This page could not get this panel’s Home Assistant Area. Reload this page to try again.");
    return cfg.i18nText("configure.auto_sleep.area_check_failed", "This panel does not know its Home Assistant Area yet. Check that it is connected under Configure → Home Assistant connection, and that Panel Assistant is running in Home Assistant.");
  }

  function autoSleepPrerequisiteNode() {
    return cfg.el("div", {
      id: "auto-sleep-prerequisite-status",
      class: "auto-sleep-prerequisite" + (cfg.autoSleepPrerequisite.eligible === true ? " eligible" : ""),
      role: "status", "aria-live": "polite", text: autoSleepPrerequisiteText()
    });
  }

  function updateAutoSleepPrerequisiteUi() {
    var status = document.getElementById("auto-sleep-prerequisite-status");
    if (status) {
      var next = autoSleepPrerequisiteText();
      if (status.textContent !== next) status.textContent = next;
      status.classList.toggle("eligible", cfg.autoSleepPrerequisite.eligible === true);
    }
    var toggle = document.querySelector("#cfg-auto_sleep [role=switch]");
    if (!toggle) return;
    var blocked = cfg.blockingPrerequisites({ key: "auto_sleep" }).length > 0;
    toggle.closest(".frow").classList.toggle("dependency-disabled", blocked);
    toggle.classList.toggle("blocked", blocked);
    toggle.setAttribute("aria-disabled", blocked ? "true" : "false");
    toggle.setAttribute("tabindex", "0");
  }

  // A check that fails says nothing about the Area, so the last answer still decides which Area is shown.
  function autoSleepAreaAnswer() { return cfg.autoSleepPrerequisite.answer || cfg.autoSleepPrerequisite; }

  function setAutoSleepPrerequisite(next) {
    var phase = String(next.phase || "").toLowerCase();
    if (phase !== "assigned" && phase !== "unassigned") next.answer = autoSleepAreaAnswer();
    cfg.autoSleepPrerequisite = next;
  }

  function loadAutoSleepPrerequisite() {
    if (!autoSleepUsesHa()) { updateAutoSleepPrerequisiteUi(); return; }
    if (!cfg.schema.some(function (field) { return field.key === "auto_sleep" && field.available; })) return;
    if (cfg.autoSleepPrerequisiteTimer) { clearTimeout(cfg.autoSleepPrerequisiteTimer); cfg.autoSleepPrerequisiteTimer = null; }
    // Focus/visibility refreshes are background validation. Keep a settled Area verdict visible
    // while they run; changing it to Checking… and straight back produces a conspicuous colour/text
    // flash without giving the user any useful new state.
    if (String(cfg.autoSleepPrerequisite.phase || "checking").toLowerCase() === "checking") {
      cfg.autoSleepPrerequisite = { eligible: false, phase: "checking", area_name: "" };
      updateAutoSleepPrerequisiteUi();
    }
    var request = ++cfg.autoSleepPrerequisiteRequest;
    window.PaneldTransport.request("auto_sleep.prerequisite")
      .then(function (reply) {
        if (reply.outcome !== "applied") throw new Error(reply.code || reply.outcome);
        return reply.result;
      })
      .then(function (body) {
        if (request !== cfg.autoSleepPrerequisiteRequest) return;
        setAutoSleepPrerequisite(body || { eligible: false, phase: "unavailable", area_name: "" });
        var phase = String(cfg.autoSleepPrerequisite.phase || "unavailable").toLowerCase();
        var nextAreaName = cfg.autoSleepPrerequisite.area_name != null ? cfg.autoSleepPrerequisite.area_name : cfg.autoSleepPrerequisite.areaName;
        nextAreaName = phase === "assigned" && cfg.autoSleepPrerequisite.eligible === true ? String(nextAreaName || "").trim() : "";
        var initialAreaMismatch = nextAreaName && !cfg.autoSleepAssignedAreaName && (
          // A failure shown without an Area name is not another Area's.
          cfg.autoSleepStatus && !autoSleepAreaMatchesName(cfg.autoSleepStatus, nextAreaName) &&
            !(cfg.autoSleepHistoryError && autoSleepAreaMatchesName(cfg.autoSleepStatus, "")) ||
          cfg.autoSleepHistory && !autoSleepAreaMatchesName(cfg.autoSleepHistory, nextAreaName)
        );
        // An error asking for an Area is answered once the check finds the panel has one.
        var areaAnswered = cfg.autoSleepPrerequisite.eligible === true && cfg.autoSleepHistoryError === autoSleepRequiresAreaText();
        // Chosen sensors keep the panel eligible when its Area goes, so the next name can be blank.
        var areaChanged = cfg.autoSleepPrerequisite.eligible === true && !!cfg.autoSleepAssignedAreaName &&
          nextAreaName !== cfg.autoSleepAssignedAreaName;
        if (initialAreaMismatch || areaChanged || areaAnswered) {
          cfg.autoSleepAssignedAreaName = nextAreaName;
          cfg.autoSleepAreaGeneration++;
          cfg.autoSleepSourceUpdating = Object.create(null);
          // The completed replay is still useful as a stable placeholder while the new Area is
          // discovered. Fence its requests, but keep its DOM beneath the busy overlay until the
          // replacement history is complete; clearing it here makes the whole card collapse and
          // expand through an empty state before every Area refresh.
          invalidateAutoSleepData();
          cfg.autoSleepHistoryWaiting = cfg.values.auto_sleep === "true";
          updateAutoSleepHistory();
          if (cfg.values.auto_sleep === "true") loadAutoSleepData();
        } else if (cfg.autoSleepPrerequisite.eligible === true) {
          cfg.autoSleepAssignedAreaName = nextAreaName;
          // Without current activity to show, whatever the reason, each Area check looks once more: nothing else would
          // notice that sensors have come live. The reason stays on screen until activity arrives.
          if (cfg.autoSleepHistoryError && !cfg.autoSleepHistoryCurrent && !autoSleepHistoryBusy()) {
            resetAutoSleepRetryDelays();
            loadAutoSleepData();
          }
        }
        if (phase === "unassigned" && (cfg.autoSleepAssignedAreaName ||
            cfg.autoSleepStatus && !autoSleepAreaMatches(cfg.autoSleepStatus) || cfg.autoSleepHistory)) {
          // The panel keeps Auto-sleep on without an Area and uses the touch delay: the switch stays as the panel
          // has it, and the old Area's activity gives way to the new status.
          cfg.autoSleepAreaGeneration++;
          cfg.autoSleepSourceUpdating = Object.create(null);
          cfg.autoSleepAssignedAreaName = "";
          invalidateAutoSleepData(true);
          updateAutoSleepHistory(true);
          loadAutoSleepData();
        }
      })
      .catch(function () {
        if (request !== cfg.autoSleepPrerequisiteRequest) return;
        setAutoSleepPrerequisite({ eligible: false, phase: "no_answer", area_name: "" });
      })
      .then(function () {
        if (request !== cfg.autoSleepPrerequisiteRequest) return;
        updateAutoSleepPrerequisiteUi();
        updateAutoSleepSummary();
      });
  }

  function scheduleAutoSleepPrerequisite() {
    if (cfg.autoSleepPrerequisiteTimer) clearTimeout(cfg.autoSleepPrerequisiteTimer);
    cfg.autoSleepPrerequisiteTimer = setTimeout(function () {
      cfg.autoSleepPrerequisiteTimer = null;
      loadAutoSleepPrerequisite();
    }, 150);
  }

  // Under <base href="/"> a bare fragment link would resolve against the base and leave this page, so the
  // link sets the fragment itself and cancels the navigation.
  function proximitySetupLink() {
    var link = cfg.el("a", { href: "#cfg-proximity-learning", class: "pbtn", text: cfg.i18nText("configure.auto_sleep.setup_proximity", "Set up proximity on panel") });
    link.addEventListener("click", function (ev) {
      ev.preventDefault();
      if (location.hash === "#cfg-proximity-learning") cfg.jumpToHash();
      else location.hash = "cfg-proximity-learning";
    });
    return link;
  }

  function autoSleepPanel() {
    if (autoSleepUsesTouch()) {
      var touchSummary = autoSleepSummaryNode();
      var touchAnnouncement = autoSleepSummaryAnnouncementNode();
      setAutoSleepSummary(touchSummary, touchAnnouncement, autoSleepSummaryModel());
      return cfg.el("div", { class: "autobright-panel", id: "auto-sleep-status" }, [touchSummary, touchAnnouncement]);
    }
    if (autoSleepUsesPanel()) {
      var localSummary = autoSleepSummaryNode();
      var localAnnouncement = autoSleepSummaryAnnouncementNode();
      setAutoSleepSummary(localSummary, localAnnouncement, autoSleepSummaryModel(cfg.autoSleepStatus));
      return cfg.el("div", { class: "autobright-panel", id: "auto-sleep-status" }, [
        cfg.el("strong", { role: "heading", "aria-level": "3", text: cfg.i18nText("configure.auto_sleep.source_panel", "This panel’s proximity sensor") }),
        localSummary, localAnnouncement,
        proximitySetupLink()
      ]);
    }
    if (!cfg.autoSleepStatus && !cfg.autoSleepLoading) {
      cfg.autoSleepHistoryWaiting = true;
    }
    var windows = cfg.el("div", { class: "seg auto-sleep-windows", role: "group", "aria-label": cfg.i18nText("configure.auto_sleep.history_period", "Activity history period") });
    [6, 24, 48].forEach(function (hours) {
      var button = cfg.el("button", { type: "button", text: hours + "h", "data-hours": hours, "aria-pressed": hours === cfg.autoSleepHistoryHours ? "true" : "false" });
      button.onclick = function () {
        if (autoSleepHistoryBusy() || hours === cfg.autoSleepHistoryHours) return;
        cfg.autoSleepHistoryHours = hours;
        if (autoSleepHistoryReady(cfg.autoSleepStatus)) loadAutoSleepHistory();
        else updateAutoSleepHistory();
      };
      windows.appendChild(button);
    });
    var chart = cfg.el("div", { id: "auto-sleep-chart", class: "auto-sleep-history", "aria-describedby": "auto-sleep-chart-description" }, [
      cfg.el("div", { class: "auto-sleep-chart-content" }),
      cfg.el("div", { class: "auto-sleep-loading-overlay", role: "status", "aria-live": "polite", text: cfg.i18nText("configure.auto_sleep.history_preparing", "Preparing activity history…") })
    ]);
    var summary = autoSleepSummaryNode();
    var announcement = autoSleepSummaryAnnouncementNode();
    setAutoSleepSummary(summary, announcement, currentAutoSleepSummaryModel());
    var panel = cfg.el("div", { class: "autobright-panel", id: "auto-sleep-status" }, [
      cfg.el("div", { class: "autobright-head auto-sleep-head" }, [
      cfg.el("div", {}, [
          cfg.el("strong", { role: "heading", "aria-level": "3", text: cfg.i18nText("configure.auto_sleep.activity", "Auto-sleep activity") })
        ]),
        cfg.el("div", { class: "autobright-actions" }, [windows])
      ]),
      summary,
      announcement,
      chart,
      cfg.el("div", { class: "autobright-legend auto-sleep-legend" }, [
        cfg.el("span", { class: "detected", text: cfg.i18nText("configure.auto_sleep.detected_awake", "Detected / Awake") }),
        cfg.el("span", { class: "clear", text: cfg.i18nText("configure.auto_sleep.clear_sleep", "Clear / Sleep") }),
        cfg.el("span", { class: "inhibited", text: cfg.i18nText("configure.state.unavailable", "Unavailable") })
      ]),
      cfg.el("div", { id: "auto-sleep-chart-description", class: "sr-only", text: cfg.i18nText("configure.auto_sleep.history_replaying", "Replaying activity history.") }),
      cfg.el("div", {
        id: "auto-sleep-history-message", class: "autobright-message", role: "status", "aria-live": "polite",
        text: autoSleepHistoryMessage()
      }),
      presenceSourcesNode()
    ]);
    drawAutoSleepChart(chart, true);
    return panel;
  }

  // Owner-chosen presence sensors. Any choice replaces the automatic Area guess; "Back to automatic"
  // clears it. The picker is one pop-up menu grouped by Home Assistant Area.
  function presenceSourcesNode() {
    var box = cfg.el("div", { id: "auto-sleep-chosen", class: "auto-sleep-chosen" });
    renderPresenceSources(box);
    if (!cfg.autoSleepPresenceSources && !cfg.autoSleepPresenceSourcesLoading) loadPresenceSources();
    return box;
  }

  function rerenderPresenceSources() {
    var box = document.getElementById("auto-sleep-chosen");
    if (box) renderPresenceSources(box);
  }

  function loadPresenceSources() {
    cfg.autoSleepPresenceSourcesLoading = true;
    window.PaneldTransport.request("auto_sleep.presence_sources").then(function (reply) {
      if (reply.outcome !== "applied") throw new Error(String(reply.code || reply.outcome));
      cfg.autoSleepPresenceSources = reply.result;
      cfg.autoSleepPresenceSourcesError = "";
    }).catch(function (error) {
      // The panel answers not_commandable when Panel Assistant gave it no list.
      cfg.autoSleepPresenceSourcesError = error && error.message === "not_commandable"
        ? cfg.i18nText("configure.auto_sleep.sensors_unavailable", "This panel could not get the sensor list from Panel Assistant. Check that Panel Assistant is running and up to date in Home Assistant, then reload this page.")
        : cfg.i18nText("configure.auto_sleep.lights_unavailable", "This page could not load this list from the panel. Reload this page to try again.");
    }).then(function () {
      cfg.autoSleepPresenceSourcesLoading = false;
      rerenderPresenceSources();
    });
  }

  function saveError(reply) {
    var error = new Error(String(reply.code || reply.outcome));
    error.outcome = reply.outcome;
    return error;
  }

  // A refused change was not made; after any other failure the panel may still have made it.
  function saveErrorText(error) {
    return error && error.outcome === "refused"
      ? cfg.i18nText("configure.auto_sleep.source_update_failed", "The panel did not accept this change, so nothing was changed. Reload this page, then try again.")
      : cfg.i18nText("configure.save.unconfirmed", "The panel did not confirm this change, so it may not be saved. Check that the panel is on and connected, then check this setting and change it again if needed.");
  }

  function savePresenceSources(ids) {
    if (cfg.autoSleepPresenceSourcesSaving) return;
    cfg.autoSleepPresenceSourcesSaving = true;
    cfg.autoSleepPresenceSourcesError = "";
    rerenderPresenceSources();
    window.PaneldTransport.request("auto_sleep.presence_sources.choose", { entity_ids: ids }).then(function (reply) {
      if (reply.outcome !== "applied") throw saveError(reply);
      cfg.autoSleepPresenceSourcesSaving = false;
      cfg.autoSleepPresenceSources = null;
      // Without an Area, whether any sensor is chosen is itself the answer, even if the check below fails.
      if (autoSleepAreaUnassigned() || autoSleepAreaAnswer().eligible === true && !cfg.autoSleepAssignedAreaName) {
        cfg.autoSleepPrerequisite.answer = { eligible: ids.length > 0, phase: ids.length ? "assigned" : "unassigned", area_name: "" };
      }
      // With neither an Area nor a sensor left, the old activity is nobody's.
      var nothingLeft = autoSleepAreaUnassigned();
      invalidateAutoSleepData(nothingLeft);
      if (nothingLeft) updateAutoSleepHistory(true);
      loadAutoSleepData();
      loadPresenceSources();
      // Chosen sensors need no Area, so the choice can change what the Area check answers.
      loadAutoSleepPrerequisite();
    }).catch(function (error) {
      cfg.autoSleepPresenceSourcesSaving = false;
      cfg.autoSleepPresenceSourcesError = saveErrorText(error);
      rerenderPresenceSources();
    });
  }

  // Room lights that count as presence: the Area's lights with a Count toggle each, or the lights the owner
  // chose, in the same list and pop-up menu as the presence sensors. A status line says why no light counts.
  function roomLightsNode() {
    var box = cfg.el("div", { id: "auto-sleep-lights", class: "auto-sleep-chosen" });
    renderRoomLights(box);
    if (!cfg.autoSleepRoomLights && !cfg.autoSleepRoomLightsLoading) loadRoomLights();
    return box;
  }

  // What a draw shows. A read, or a save, that changes none of it draws nothing, so the list, the pop-up menu
  // and keyboard focus stay as the owner has them. stream_live shows only through the status line.
  function roomLightsShown() {
    return JSON.stringify([cfg.autoSleepRoomLights, cfg.autoSleepRoomLightsError, !!cfg.autoSleepRoomLightsSaving],
      function (key, value) { return key === "stream_live" ? undefined : value; });
  }

  function rerenderRoomLights() {
    if (cfg.heldByPress && cfg.heldByPress(rerenderRoomLights)) return;
    var box = document.getElementById("auto-sleep-lights");
    if (!box) return;
    if (box.roomLightsShown !== roomLightsShown()) { renderRoomLights(box); return; }
    // The status line can change with the connection alone.
    var status = box.querySelector(".auto-sleep-lights-status");
    if (status) setRoomLightsStatus(status, cfg.autoSleepRoomLights);
  }

  function invalidateRoomLights() {
    cfg.autoSleepRoomLights = null;
    cfg.autoSleepRoomLightsError = "";
    // A list already on the page follows at once; a fresh one loads when it is drawn.
    if (document.getElementById("auto-sleep-lights")) loadRoomLights();
  }

  // One read at a time: a read asked for while one is in flight runs after it, and the newer answer wins.
  function loadRoomLights() {
    if (cfg.autoSleepRoomLightsLoading) { cfg.autoSleepRoomLightsReread = true; return; }
    cfg.autoSleepRoomLightsLoading = true;
    cfg.autoSleepRoomLightsReread = false;
    window.PaneldTransport.request("auto_sleep.light_sources").then(function (reply) {
      if (reply.outcome !== "applied") throw new Error(String(reply.code || reply.outcome));
      if (cfg.autoSleepRoomLightsReread) return;
      cfg.autoSleepRoomLights = reply.result;
      cfg.autoSleepRoomLightsError = "";
    }).catch(function () {
      if (cfg.autoSleepRoomLightsReread) return;
      cfg.autoSleepRoomLightsError = cfg.i18nText("configure.auto_sleep.lights_unavailable", "This page could not load this list from the panel. Reload this page to try again.");
    }).then(function () {
      cfg.autoSleepRoomLightsLoading = false;
      if (cfg.autoSleepRoomLightsReread) { loadRoomLights(); return; }
      rerenderRoomLights();
      scheduleRoomLightsRefresh();
    });
  }

  // A list still waiting for Panel Assistant or the light stream is read again on the page's readiness backoff
  // (1 s, +0.5 s a time, at most 5 s); a settled list owns no timer. A light Home Assistant itself reports
  // unavailable is settled: only the app saying its stream is not live yet keeps the list waiting.
  function roomLightsSettling(data) {
    return !!data && (data.phase === "pending" || (data.stream_live === false && Array.isArray(data.lights) &&
      data.lights.some(function (row) { return row.included; })));
  }

  function scheduleRoomLightsRefresh() {
    if (cfg.autoSleepRoomLightsTimer) clearTimeout(cfg.autoSleepRoomLightsTimer);
    cfg.autoSleepRoomLightsTimer = null;
    if (!roomLightsSettling(cfg.autoSleepRoomLights) || !document.getElementById("auto-sleep-lights")) {
      cfg.autoSleepRoomLightsDelayMs = 1000;
      return;
    }
    var delay = cfg.autoSleepRoomLightsDelayMs || 1000;
    cfg.autoSleepRoomLightsDelayMs = Math.min(5000, delay + 500);
    cfg.autoSleepRoomLightsTimer = setTimeout(function () {
      cfg.autoSleepRoomLightsTimer = null;
      if (document.getElementById("auto-sleep-lights")) loadRoomLights();
    }, delay);
  }

  function saveRoomLights(op, body) {
    if (cfg.autoSleepRoomLightsSaving) return;
    cfg.autoSleepRoomLightsSaving = true;
    cfg.autoSleepRoomLightsError = "";
    rerenderRoomLights();
    window.PaneldTransport.request(op, body).then(function (reply) {
      if (reply.outcome !== "applied") throw saveError(reply);
      cfg.autoSleepRoomLightsSaving = false;
      invalidateRoomLights();
    }).catch(function (error) {
      cfg.autoSleepRoomLightsSaving = false;
      cfg.autoSleepRoomLightsError = saveErrorText(error);
      rerenderRoomLights();
    });
  }

  function setRoomLightsStatus(node, data) {
    var text = roomLightsStatus(data);
    if (node.textContent !== text) node.textContent = text;
    node.hidden = !text;
  }

  function roomLightsStatus(data) {
    var lights = Array.isArray(data.lights) ? data.lights : [];
    var counted = lights.filter(function (row) { return row.included; });
    switch (data.phase) {
      case "pending": return cfg.i18nText("configure.auto_sleep.lights_pending", "Waiting for Panel Assistant to list this panel’s lights…");
      case "unsupported": return cfg.i18nText("configure.auto_sleep.lights_too_old", "Update Panel Assistant to count room lights.");
      case "no_area": return cfg.i18nText("configure.auto_sleep.lights_no_area", "This panel has no Area, so no light counts. Set its Area or choose lights.");
      case "no_lights": return data.mode === "chosen" || lights.length ? "" : cfg.i18nText("configure.auto_sleep.lights_none_in_area", "No lights found in this panel’s Area. Choose lights instead.");
      case "counting":
        if (counted.length && counted.every(function (row) { return row.state === "unavailable"; })) {
          // Until the panel's own connection is live every light reads unavailable, which says nothing about the lights.
          if (data.stream_live === false) return cfg.i18nText("configure.auto_sleep.lights_loading", "Loading lights…");
          return cfg.i18nText("configure.auto_sleep.lights_all_unavailable", "Home Assistant reports every counted light as unavailable, so lights do not keep the screen on for now. Check the lights in Home Assistant.");
        }
        return "";
      default: return "";
    }
  }

  function renderRoomLights(box) {
    box.roomLightsShown = roomLightsShown();
    box.textContent = "";
    var data = cfg.autoSleepRoomLights;
    box.appendChild(cfg.el("strong", { role: "heading", "aria-level": "3", text: cfg.i18nText("configure.auto_sleep.lights_heading", "Counted lights") }));
    if (cfg.autoSleepRoomLightsError) box.appendChild(cfg.el("div", { class: "autobright-message", role: "status", text: cfg.autoSleepRoomLightsError }));
    if (!data) {
      if (!cfg.autoSleepRoomLightsError) box.appendChild(cfg.el("div", { class: "autobright-message", role: "status", text: cfg.i18nText("configure.auto_sleep.lights_loading", "Loading lights…") }));
      return;
    }
    var busy = !!cfg.autoSleepRoomLightsSaving;
    var noArea = cfg.i18nText("configure.auto_sleep.sensors_no_area", "No area");
    var status = cfg.el("div", { class: "autobright-message auto-sleep-lights-status", role: "status" });
    setRoomLightsStatus(status, data);
    box.appendChild(status);
    var chosen = Array.isArray(data.chosen) ? data.chosen : [];
    var chosenIds = chosen.map(function (row) { return row.entity_id; });
    var list = cfg.el("ul", { class: "auto-sleep-chosen-list" });
    if (chosen.length) {
      box.appendChild(cfg.el("div", { class: "hint", text: cfg.i18nText("configure.auto_sleep.lights_chosen", "Only the lights you chose are counted.") }));
      chosen.forEach(function (row) {
        var detail = row.missing
          ? cfg.i18nText("configure.auto_sleep.sensors_missing", "Not found in Home Assistant")
          : (row.area_name || noArea);
        var remove = cfg.el("button", { type: "button", text: cfg.i18nText("configure.auto_sleep.sensors_remove", "Remove"),
          "aria-label": cfg.i18nText("configure.auto_sleep.sensors_remove_label", "Remove {name}", { name: row.name || row.entity_id }) });
        remove.disabled = busy;
        remove.onclick = function () {
          saveRoomLights("auto_sleep.light_sources.choose", { entity_ids: chosenIds.filter(function (id) { return id !== row.entity_id; }) });
        };
        list.appendChild(cfg.el("li", {}, [cfg.el("span", { text: (row.name || row.entity_id) + " · " + detail }), remove]));
      });
      box.appendChild(list);
    } else if (Array.isArray(data.lights) && data.lights.length) {
      if (data.lights.some(function (row) { return row.included; })) box.appendChild(cfg.el("div", { class: "hint", text: cfg.i18nText("configure.auto_sleep.lights_area", "The lights in this panel’s Area are counted.") }));
      data.lights.forEach(function (row) {
        var name = row.name || row.entity_id;
        var state = !row.included ? cfg.i18nText("configure.auto_sleep.lights_not_counted", "Not counted")
          : row.state === "on" ? cfg.i18nText("configure.auto_sleep.lights_state_on", "On")
          : row.state === "off" ? cfg.i18nText("configure.auto_sleep.lights_state_off", "Off")
          : cfg.i18nText("configure.state.unavailable", "Unavailable");
        var toggle = cfg.el("button", { type: "button", text: cfg.i18nText("configure.auto_sleep.lights_count", "Count"),
          "aria-pressed": row.included ? "true" : "false",
          "aria-label": cfg.i18nText("configure.auto_sleep.lights_count_label", "Count {name}", { name: name }) });
        toggle.disabled = busy;
        toggle.onclick = function () {
          saveRoomLights("auto_sleep.light_sources.include", { entity_id: row.entity_id, included: !row.included });
        };
        list.appendChild(cfg.el("li", {}, [cfg.el("span", { text: name + " · " + state }), toggle]));
      });
      box.appendChild(list);
    }
    var candidates = (Array.isArray(data.candidates) ? data.candidates : []).filter(function (row) {
      return chosenIds.indexOf(row.entity_id) < 0;
    });
    if (data.candidates_available) {
      var select = cfg.el("select", { "aria-label": cfg.i18nText("configure.auto_sleep.lights_add", "Choose a light") });
      select.appendChild(cfg.el("option", { value: "", text: cfg.i18nText("configure.auto_sleep.lights_add_placeholder", "Choose a light…") }));
      var groups = Object.create(null);
      var order = [];
      candidates.forEach(function (row) {
        var area = row.area_name || noArea;
        if (!groups[area]) { groups[area] = cfg.el("optgroup", { label: area }); order.push(area); }
        groups[area].appendChild(cfg.el("option", { value: row.entity_id, text: row.name || row.entity_id }));
      });
      order.forEach(function (area) { select.appendChild(groups[area]); });
      select.disabled = busy || !candidates.length || chosenIds.length >= 16;
      select.addEventListener("change", function () {
        if (select.value) saveRoomLights("auto_sleep.light_sources.choose", { entity_ids: chosenIds.concat([select.value]) });
      });
      box.appendChild(select);
    }
    if (chosen.length) {
      var area = cfg.el("button", { type: "button", text: cfg.i18nText("configure.auto_sleep.lights_area_button", "Back to the Area’s lights") });
      area.disabled = busy;
      area.onclick = function () { saveRoomLights("auto_sleep.light_sources.choose", { entity_ids: [] }); };
      box.appendChild(area);
    }
  }

  function renderPresenceSources(box) {
    box.textContent = "";
    var data = cfg.autoSleepPresenceSources;
    box.appendChild(cfg.el("strong", { role: "heading", "aria-level": "3", text: cfg.i18nText("configure.auto_sleep.sensors_heading", "Activity sensors") }));
    if (cfg.autoSleepPresenceSourcesError) box.appendChild(cfg.el("div", { class: "autobright-message", role: "status", text: cfg.autoSleepPresenceSourcesError }));
    if (!data) {
      if (!cfg.autoSleepPresenceSourcesError) box.appendChild(cfg.el("div", { class: "autobright-message", role: "status", text: cfg.i18nText("configure.auto_sleep.sensors_loading", "Loading Home Assistant sensors…") }));
      return;
    }
    var busy = !!cfg.autoSleepPresenceSourcesSaving;
    var chosen = Array.isArray(data.chosen) ? data.chosen : [];
    var chosenIds = chosen.map(function (row) { return row.entity_id; });
    var noArea = cfg.i18nText("configure.auto_sleep.sensors_no_area", "No area");
    if (!chosen.length) {
      box.appendChild(cfg.el("div", { class: "hint", text: cfg.i18nText("configure.auto_sleep.sensors_automatic", "Automatic: motion, occupancy and presence sensors in this panel’s Area.") }));
    } else {
      box.appendChild(cfg.el("div", { class: "hint", text: cfg.i18nText("configure.auto_sleep.sensors_chosen", "Only the sensors you chose are used.") }));
      var list = cfg.el("ul", { class: "auto-sleep-chosen-list" });
      chosen.forEach(function (row) {
        var detail = row.missing
          ? cfg.i18nText("configure.auto_sleep.sensors_missing", "Not found in Home Assistant")
          : (row.area_name || noArea);
        var remove = cfg.el("button", { type: "button", text: cfg.i18nText("configure.auto_sleep.sensors_remove", "Remove"),
          "aria-label": cfg.i18nText("configure.auto_sleep.sensors_remove_label", "Remove {name}", { name: row.name || row.entity_id }) });
        remove.disabled = busy;
        remove.onclick = function () {
          savePresenceSources(chosenIds.filter(function (id) { return id !== row.entity_id; }));
        };
        list.appendChild(cfg.el("li", {}, [cfg.el("span", { text: (row.name || row.entity_id) + " · " + detail }), remove]));
      });
      box.appendChild(list);
    }
    var candidates = (Array.isArray(data.candidates) ? data.candidates : []).filter(function (row) {
      return chosenIds.indexOf(row.entity_id) < 0;
    });
    var select = cfg.el("select", { "aria-label": cfg.i18nText("configure.auto_sleep.sensors_add", "Add a sensor") });
    select.appendChild(cfg.el("option", { value: "", text: cfg.i18nText("configure.auto_sleep.sensors_add_placeholder", "Add a sensor…") }));
    var groups = {};
    var order = [];
    candidates.forEach(function (row) {
      var area = row.area_name || noArea;
      if (!groups[area]) { groups[area] = cfg.el("optgroup", { label: area }); order.push(area); }
      groups[area].appendChild(cfg.el("option", { value: row.entity_id, text: row.name || row.entity_id }));
    });
    order.forEach(function (area) { select.appendChild(groups[area]); });
    select.disabled = busy || !candidates.length || chosenIds.length >= 16;
    select.addEventListener("change", function () {
      if (select.value) savePresenceSources(chosenIds.concat([select.value]));
    });
    box.appendChild(select);
    if (chosen.length) {
      var automatic = cfg.el("button", { type: "button", text: cfg.i18nText("configure.auto_sleep.sensors_automatic_button", "Back to automatic") });
      automatic.disabled = busy;
      automatic.onclick = function () { savePresenceSources([]); };
      box.appendChild(automatic);
    }
  }

  function updateAutoSleepSummary() {
    var summary = document.getElementById("auto-sleep-summary");
    var announcement = document.getElementById("auto-sleep-summary-announcement");
    if (!summary || !announcement) return;
    // Five fixed rows keep the chart origin stable while status values change. Loading occupies the
    // same geometry before the first response; later readiness refreshes retain the settled values.
    setAutoSleepSummary(summary, announcement, currentAutoSleepSummaryModel());
  }

  // A source that could not be switched says nothing about the activity itself, which has its own error.
  function autoSleepError() { return cfg.autoSleepSourceError || cfg.autoSleepHistoryError; }

  function autoSleepHistoryMessage() {
    if (autoSleepError()) return autoSleepError();
    return autoSleepHistoryBusy() && cfg.autoSleepHistory && cfg.autoSleepHistory.available !== false
      ? cfg.i18nText("configure.auto_sleep.history_refreshing", "Refreshing activity history…") : "";
  }

  function autoSleepHistoryBusy() {
    return cfg.autoSleepHistoryLoading || cfg.autoSleepHistoryWaiting || cfg.autoSleepLoading;
  }

  function autoSleepAreaMatchesName(value, expected) {
    var actual = value && (value.area_name != null ? value.area_name : value.areaName);
    return String(actual || "").trim().toLowerCase() === String(expected || "").trim().toLowerCase();
  }

  function autoSleepAreaUnassigned() {
    return autoSleepUsesHa() && String(autoSleepAreaAnswer().phase || "").toLowerCase() === "unassigned";
  }

  // The panel reports no Area until the sensors of a newly assigned Area, or newly chosen ones, are live.
  function autoSleepAwaitsSensors(status) {
    return autoSleepAreaAnswer().eligible === true && String(status && status.phase || "").toLowerCase() === "no_area";
  }

  function autoSleepLive(status) { return String(status && status.phase || "").toLowerCase() === "live"; }

  // Until the Area check answers, or when chosen sensors stand in for an Area, any result is accepted. Once it
  // says the panel has neither, only a status that names no Area and is not live is current.
  function autoSleepAreaMatches(value) {
    var expected = String(cfg.autoSleepAssignedAreaName || "").trim();
    if (autoSleepAreaUnassigned()) return !autoSleepLive(value) && autoSleepAreaMatchesName(value, "");
    return !expected || autoSleepAreaMatchesName(value, expected);
  }

  function autoSleepAreaTransitioning(value) {
    var actual = value && (value.area_name != null ? value.area_name : value.areaName);
    actual = String(actual || "").trim();
    // Status and the Area check can disagree until the panel has taken up a new Area or sensor choice. The sensors
    // may never go live, so this wait ends once the read delay has backed off fully, after about 20 seconds.
    if (autoSleepAwaitsSensors(value) || !actual && autoSleepAreaUnassigned() && autoSleepLive(value)) return cfg.autoSleepReadinessDelayMs < 5000;
    // A differently named Area is a stale-but-valid result while HA registry discovery catches up.
    // A blank Area is also how terminal failures are reported, so it must not imply endless retry.
    return !!actual && !autoSleepAreaMatches(value);
  }

  function autoSleepHistoryReady(status) {
    var phase = String(status && status.phase || "").toLowerCase();
    var count = status && (status.source_count != null ? status.source_count : status.sourceCount);
    var discovered = status && (status.discovered_source_count != null ? status.discovered_source_count : status.discoveredSourceCount);
    if (!status || status.enabled !== true) return false;
    // With every source suppressed the panel reports the touch delay, naming no Area and no source count. The chart
    // still loads, so one can be included again.
    if (phase === "no_included_sources" && autoSleepAreaMatchesName(status, "")) return true;
    return autoSleepAreaMatches(status) &&
      (phase === "live" && Number(count) > 0 || phase === "no_included_sources" && Number(discovered) > 0);
  }

  function autoSleepHistoryPreparing(status) {
    var phase = String(status && status.phase || "").toLowerCase();
    return ["authenticating", "discovering", "learning", "connecting", "synchronizing", "reconnecting"].indexOf(phase) >= 0;
  }

  function autoSleepStatusRetryable(status) {
    var reason = String(status && status.reason || "").toLowerCase();
    var detail = String(status && status.detail || "").toLowerCase();
    return reason === "request_failed" || detail === "registry_transport" || detail === "history_transport";
  }

  function autoSleepRequiresAreaText() {
    return cfg.i18nText("configure.auto_sleep.history_requires_area", "Assign this panel to a Home Assistant Area to calculate activity history.");
  }

  function autoSleepHistoryTerminalMessage(status) {
    var phase = String(status && status.phase || "").toLowerCase();
    var detail = String(status && status.detail || "").toLowerCase();
    if (phase === "no_area" && !autoSleepAwaitsSensors(status)) return autoSleepRequiresAreaText();
    // While the touch delay stands in, the panel wraps the cause in a sentence.
    if (phase === "no_credible_sources" && detail.indexOf("chosen_sources_missing") >= 0) return cfg.i18nText("configure.auto_sleep.chosen_sensors_missing", "Home Assistant does not list any of the sensors you chose, so Auto-sleep uses the touch inactivity delay. Choose another sensor, or select Back to automatic.");
    if (phase === "no_credible_sources" && detail.indexOf("no_device_source") >= 0) return cfg.i18nText("configure.auto_sleep.no_device_source", "Auto-sleep found no motion, occupancy or presence sensor it can use in this Area, so it uses the touch inactivity delay. Add one to the Area in Home Assistant, or choose a sensor under Activity sensors.");
    if (phase === "no_credible_sources" && detail.indexOf("insufficient_history") >= 0) return cfg.i18nText("configure.auto_sleep.insufficient_history", "The activity sensors in this Area are unavailable or have recorded too little, so Auto-sleep uses the touch inactivity delay. Check them in Home Assistant, or choose sensors under Activity sensors.");
    if (phase === "no_credible_sources") return cfg.i18nText("configure.auto_sleep.no_credible_sources", "Auto-sleep found no activity sensor it can use, so it uses the touch inactivity delay. Choose a sensor under Activity sensors.");
    if (phase === "auth_failed") return cfg.i18nText("configure.auto_sleep.auth_failed", "Home Assistant refused this panel’s sign-in, so Auto-sleep is paused. Select Reconnect under Configure → Home Assistant connection.");
    if (phase === "discovery_failed" && detail === "history_limit") return cfg.i18nText("configure.auto_sleep.history_too_large", "The activity sensors have too much recorded history to work with, so Auto-sleep is paused. Choose fewer sensors under Activity sensors.");
    if (phase === "discovery_failed") return cfg.i18nText("configure.auto_sleep.discovery_failed", "This panel could not work out which activity sensors to use, so Auto-sleep is paused. Turn Auto-sleep off and on again.");
    if (phase === "status_failed") return cfg.i18nText("configure.auto_sleep.status_failed", "The panel refused to show Auto-sleep activity. Reload this page to try again. Code: {status}", { status: status && status.status_code });
    if (phase === "unavailable" && detail.indexOf("presence_unsupported") >= 0) return cfg.i18nText("configure.auto_sleep.presence_too_old", "Update Panel Assistant in Home Assistant to use activity sensors. Until then, Auto-sleep uses the touch inactivity delay.");
    if (phase === "stopped") return cfg.i18nText("configure.auto_sleep.sources_stopped", "This panel has no live connection to the activity sensors, so Auto-sleep is paused. Check Configure → Home Assistant connection, then turn Auto-sleep off and on again.");
    return cfg.i18nText("configure.auto_sleep.history_unavailable", "Auto-sleep activity cannot be shown right now. Reload this page in a few minutes.");
  }

  // One failed read stays silent; from the second in a row the owner is told while the page keeps trying.
  function showAutoSleepRetryError(text) {
    if (cfg.autoSleepHistoryRetryDelayMs > 5000) cfg.autoSleepHistoryError = text;
  }

  function autoSleepStatusWaitingText() {
    return cfg.i18nText("configure.auto_sleep.status_waiting", "This page cannot read Auto-sleep activity from the panel right now. It keeps trying. If this continues, reload this page.");
  }

  function scheduleAutoSleepReadiness(afterFailure) {
    if (cfg.autoSleepHistoryReadyTimer) clearTimeout(cfg.autoSleepHistoryReadyTimer);
    var request = cfg.autoSleepRequest;
    var delay = afterFailure ? cfg.autoSleepHistoryRetryDelayMs : cfg.autoSleepReadinessDelayMs;
    if (afterFailure) cfg.autoSleepHistoryRetryDelayMs = Math.min(60 * 1000, cfg.autoSleepHistoryRetryDelayMs * 2);
    else cfg.autoSleepReadinessDelayMs = Math.min(5000, cfg.autoSleepReadinessDelayMs + 500);
    cfg.autoSleepHistoryReadyTimer = setTimeout(function () {
      cfg.autoSleepHistoryReadyTimer = null;
      if (request === cfg.autoSleepRequest && cfg.values.auto_sleep === "true") loadAutoSleepData();
    }, delay);
  }

  function autoSleepSegments(history) {
    var rows = history && history.segments;
    return Array.isArray(rows) ? rows.filter(function (row) {
      var start = row.start_epoch_ms != null ? row.start_epoch_ms : row.startEpochMs;
      var end = row.end_epoch_ms != null ? row.end_epoch_ms : row.endEpochMs;
      return typeof start === "number" && typeof end === "number" && end > start;
    }) : [];
  }

  function autoSleepSourceLanes(history) {
    var rows = history && (history.source_lanes || history.sourceLanes);
    return Array.isArray(rows) ? rows : [];
  }

  function toggleAutoSleepSource(source) {
    var sourceKey = source && (source.source_key != null ? source.source_key : source.sourceKey);
    var areaKey = cfg.autoSleepHistory && (cfg.autoSleepHistory.area_key != null ? cfg.autoSleepHistory.area_key : cfg.autoSleepHistory.areaKey);
    sourceKey = String(sourceKey || "").trim();
    areaKey = String(areaKey || "").trim();
    if (!areaKey || !sourceKey || cfg.autoSleepSourceUpdating[sourceKey]) return;
    var chosen = cfg.autoSleepPresenceSources && cfg.autoSleepPresenceSources.chosen;
    if (Array.isArray(chosen) && chosen.length) {
      cfg.autoSleepSourceError = cfg.i18nText("configure.auto_sleep.source_is_chosen", "You chose these sensors yourself, so they cannot be suppressed here. To stop using one, select Remove under Activity sensors.");
      updateAutoSleepHistory();
      return;
    }
    var included = source.included !== false;
    var updateGeneration = cfg.autoSleepAreaGeneration;
    var updateToken = {};
    cfg.autoSleepSourceUpdating[sourceKey] = updateToken;
    cfg.autoSleepHistoryWaiting = true;
    cfg.autoSleepSourceError = "";
    updateAutoSleepHistory(false);
    window.PaneldTransport.request("auto_sleep.source", { area_key: areaKey, source_key: sourceKey, included: !included }).then(function (reply) {
      if (reply.outcome !== "applied") throw saveError(reply);
      return reply.result;
    }).then(function () {
      if (updateGeneration !== cfg.autoSleepAreaGeneration || cfg.autoSleepSourceUpdating[sourceKey] !== updateToken) return;
      delete cfg.autoSleepSourceUpdating[sourceKey];
      invalidateAutoSleepData();
      loadAutoSleepData();
    }).catch(function (error) {
      if (updateGeneration !== cfg.autoSleepAreaGeneration || cfg.autoSleepSourceUpdating[sourceKey] !== updateToken) return;
      delete cfg.autoSleepSourceUpdating[sourceKey];
      cfg.autoSleepHistoryWaiting = false;
      cfg.autoSleepSourceError = saveErrorText(error);
      updateAutoSleepHistory();
    });
  }

  function autoSleepDisplayedHours(history) {
    var hours = history && history.hours;
    if (typeof hours === "number" && isFinite(hours) && hours > 0) return hours;
    var start = history && (history.window_start_epoch_ms != null ? history.window_start_epoch_ms : history.windowStartEpochMs);
    var end = history && (history.window_end_epoch_ms != null ? history.window_end_epoch_ms : history.windowEndEpochMs);
    return typeof start === "number" && typeof end === "number" && end > start ? Math.round((end - start) / 3600000) : cfg.autoSleepHistoryHours;
  }

  function autoSleepHistoryBounds(history) {
    var now = Date.now(), fallbackStart = now - cfg.autoSleepHistoryHours * 60 * 60 * 1000;
    return {
      start: history && (history.window_start_epoch_ms != null ? history.window_start_epoch_ms : history.windowStartEpochMs) || fallbackStart,
      end: history && (history.window_end_epoch_ms != null ? history.window_end_epoch_ms : history.windowEndEpochMs) || now
    };
  }

  function autoSleepHistorySummary(segments, bounds) {
    var totals = { hold_awake: 0, allow_sleep: 0, inhibited: 0 };
    segments.forEach(function (segment) {
      var output = String(segment.output || "inhibited").toLowerCase();
      var start = segment.start_epoch_ms != null ? segment.start_epoch_ms : segment.startEpochMs;
      var end = segment.end_epoch_ms != null ? segment.end_epoch_ms : segment.endEpochMs;
      if (totals[output] != null) totals[output] += Math.max(0, Math.min(bounds.end, end) - Math.max(bounds.start, start));
    });
    function duration(ms) {
      var minutes = Math.round(ms / 60000);
      return minutes >= 60
        ? cfg.i18nText("configure.duration.hours_minutes", "{hours} h {minutes} min", { hours: Math.floor(minutes / 60), minutes: minutes % 60 })
        : cfg.i18nText("configure.duration.minutes", "{count} min", { count: minutes });
    }
    return cfg.i18nText("configure.auto_sleep.calculated_summary", "Calculated auto-sleep: hold awake {awake}, allow sleep {sleep}, inhibited {inhibited}.", {
      awake: duration(totals.hold_awake), sleep: duration(totals.allow_sleep), inhibited: duration(totals.inhibited)
    });
  }

  function setAutoSleepOverlayHidden(overlay, hidden) {
    if (overlay && overlay.hidden !== hidden) overlay.hidden = hidden;
  }

  function drawAutoSleepChart(target, replaceSnapshot) {
    var chart = target && target.nodeType ? target : document.getElementById("auto-sleep-chart");
    if (!chart) return;
    var content = chart.querySelector(".auto-sleep-chart-content");
    var overlay = chart.querySelector(".auto-sleep-loading-overlay");
    if (!content) return;
    var history = cfg.autoSleepHistory;
    var shouldReplace = replaceSnapshot === true || !content.firstChild;
    if (!shouldReplace) {
      var retainedBusy = autoSleepHistoryBusy();
      var retainedSettled = content.getAttribute("data-settled") === "true";
      Array.prototype.forEach.call(chart.querySelectorAll(".auto-sleep-lane.source[role=button]"), function (row) {
        row.setAttribute("aria-disabled", retainedBusy ? "true" : "false");
      });
      chart.classList.toggle("busy", retainedBusy);
      chart.setAttribute("aria-busy", retainedBusy ? "true" : "false");
      setAutoSleepOverlayHidden(overlay, !retainedBusy || retainedSettled);
      return;
    }
    if (chart !== target && cfg.heldByPress && cfg.heldByPress(function () { drawAutoSleepChart(null, true); })) return;
    var displayedHours = autoSleepDisplayedHours(history);
    var policySegments = autoSleepSegments(history), sourceLanes = autoSleepSourceLanes(history), bounds = autoSleepHistoryBounds(history);
    var replacement = cfg.el("div", { class: "auto-sleep-chart-snapshot" });
    if (!policySegments.length) replacement.appendChild(cfg.el("div", { class: "auto-sleep-empty", text: cfg.autoSleepHistoryError || cfg.i18nText("configure.auto_sleep.no_replay_data", "No replay data") }));
    function span(segment, kind) {
      var start = segment.start_epoch_ms != null ? segment.start_epoch_ms : segment.startEpochMs;
      var end = segment.end_epoch_ms != null ? segment.end_epoch_ms : segment.endEpochMs;
      var state = kind === "policy" ? String(segment.output || "inhibited").toLowerCase() : String(segment.state || "unavailable").toLowerCase();
      var left = Math.max(0, Math.min(100, (start - bounds.start) / Math.max(1, bounds.end - bounds.start) * 100));
      var right = Math.max(left, Math.min(100, (end - bounds.start) / Math.max(1, bounds.end - bounds.start) * 100));
      var names = {
        hold_awake: cfg.i18nText("configure.auto_sleep.hold_awake", "Hold awake"),
        allow_sleep: cfg.i18nText("configure.auto_sleep.allow_sleep", "Allow sleep"),
        inhibited: cfg.i18nText("configure.auto_sleep.inhibited", "Inhibited"),
        on: cfg.i18nText("configure.auto_sleep.detected", "Detected"),
        off: cfg.i18nText("configure.auto_sleep.clear", "Clear"),
        unavailable: cfg.i18nText("configure.state.unavailable", "Unavailable")
      };
      var node = cfg.el("span", { class: "auto-sleep-interval " + state });
      node.style.left = left + "%"; node.style.width = Math.max(.15, right - left) + "%";
      if (right - left >= 9) node.setAttribute("data-label", node.textContent = names[state] || autoSleepHuman(state));
      return node;
    }
    function lane(label, segments, kind, source) {
      var trackAttrs = { class: "auto-sleep-track" };
      var counts = {};
      segments.forEach(function (segment) {
        var state = kind === "policy" ? String(segment.output || "inhibited").toLowerCase() : String(segment.state || "unavailable").toLowerCase();
        counts[state] = (counts[state] || 0) + 1;
      });
      var names = {
        hold_awake: cfg.i18nText("configure.auto_sleep.hold_awake_lower", "hold awake"),
        allow_sleep: cfg.i18nText("configure.auto_sleep.allow_sleep_lower", "allow sleep"),
        inhibited: cfg.i18nText("configure.auto_sleep.inhibited_lower", "inhibited"),
        on: cfg.i18nText("configure.auto_sleep.detected_lower", "detected"),
        off: cfg.i18nText("configure.auto_sleep.clear_lower", "clear"),
        unavailable: cfg.i18nText("configure.state.unavailable_lower", "unavailable")
      };
      var detail = Object.keys(counts).map(function (state) {
        return cfg.i18nText("configure.auto_sleep.interval_count", "{state} {count} interval(s)", { state: names[state] || autoSleepHuman(state), count: counts[state] });
      }).join(", ");
      var sourceKey = source && (source.source_key != null ? source.source_key : source.sourceKey);
      sourceKey = String(sourceKey || "").trim();
      var included = !source || source.included !== false;
      var updating = !!(sourceKey && cfg.autoSleepSourceUpdating[sourceKey]);
      var interactionBlocked = updating || autoSleepHistoryBusy();
      function sourceInteractionBlocked() {
        return !!cfg.autoSleepSourceUpdating[sourceKey] || autoSleepHistoryBusy();
      }
      var stateText = source ? (included ? cfg.i18nText("configure.auto_sleep.included", "included") : cfg.i18nText("configure.auto_sleep.suppressed_lower", "suppressed")) : cfg.i18nText("configure.auto_sleep.calculated", "calculated");
      var labelText = label + (source && !included ? cfg.i18nText("configure.auto_sleep.suppressed_suffix", " · Suppressed") : "") + (updating ? cfg.i18nText("configure.auto_sleep.updating_suffix", " · Updating…") : "");
      var rowAttrs = {
        class: "auto-sleep-lane " + (kind === "policy" ? "policy" : "source") + (included ? "" : " suppressed") + (updating ? " updating" : ""),
        role: sourceKey ? "button" : "img",
        "aria-label": cfg.i18nText("configure.auto_sleep.lane_label", "{label}{kind}{state}, over {hours} hours: {detail}", {
          label: labelText,
          kind: source ? cfg.i18nText("configure.auto_sleep.activity_source_separator", " activity source, ") : cfg.i18nText("configure.auto_sleep.result_separator", " result, "),
          state: stateText, hours: displayedHours, detail: detail || cfg.i18nText("configure.auto_sleep.no_intervals", "no intervals")
        })
      };
      if (sourceKey) {
        rowAttrs.tabindex = "0";
        rowAttrs["aria-pressed"] = included ? "true" : "false";
        rowAttrs["aria-disabled"] = interactionBlocked ? "true" : "false";
        trackAttrs.title = included ? cfg.i18nText("configure.auto_sleep.click_suppress", "Click to suppress this source") : cfg.i18nText("configure.auto_sleep.click_include", "Click to include this source");
      }
      var track = cfg.el("div", trackAttrs);
      segments.forEach(function (segment) { track.appendChild(span(segment, kind)); });
      var row = cfg.el("div", rowAttrs, [
        cfg.el("div", { class: "auto-sleep-label", text: labelText, title: label }), track
      ]);
      if (sourceKey) {
        row.onclick = function () { if (!sourceInteractionBlocked()) toggleAutoSleepSource(source); };
        row.onkeydown = function (event) {
          if (event.key !== "Enter" && event.key !== " ") return;
          event.preventDefault();
          if (!sourceInteractionBlocked()) toggleAutoSleepSource(source);
        };
      }
      return row;
    }
    if (policySegments.length) {
      replacement.appendChild(lane(cfg.i18nText("configure.auto_sleep.calculated_label", "Calculated auto-sleep"), policySegments, "policy"));
      var sources = cfg.el("div", { class: "auto-sleep-source-scroll" });
      sourceLanes.forEach(function (source) { sources.appendChild(lane(source.label || cfg.i18nText("configure.auto_sleep.activity_source", "Activity source"), Array.isArray(source.segments) ? source.segments : [], "source", source)); });
      replacement.appendChild(sources);
      var axis = cfg.el("div", { class: "auto-sleep-axis", "aria-hidden": "true" }, [cfg.el("span", { text: "" }), cfg.el("div", { class: "auto-sleep-axis-track" })]);
      var axisTrack = axis.lastChild;
      for (var tick = 0; tick <= 6; tick += 1) {
        var at = new Date(bounds.start + tick / 6 * (bounds.end - bounds.start));
        var marker = cfg.el("span", { text: ("0" + at.getHours()).slice(-2) + ":" + ("0" + at.getMinutes()).slice(-2) });
        marker.style.left = tick / 6 * 100 + "%";
        axisTrack.appendChild(marker);
      }
      replacement.appendChild(axis);
    }
    content.replaceChildren(replacement);
    fitAutoSleepIntervalLabels(replacement);
    if (history && history.available !== false) content.setAttribute("data-settled", "true");
    else content.removeAttribute("data-settled");
    var busy = autoSleepHistoryBusy();
    Array.prototype.forEach.call(chart.querySelectorAll(".auto-sleep-lane.source[role=button]"), function (row) {
      row.setAttribute("aria-disabled", busy ? "true" : "false");
    });
    chart.classList.toggle("busy", busy);
    chart.setAttribute("aria-busy", busy ? "true" : "false");
    setAutoSleepOverlayHidden(overlay, !busy || content.getAttribute("data-settled") === "true");
    var description = autoSleepHistorySummary(policySegments, bounds) + " " + cfg.i18nText("configure.auto_sleep.source_lanes_shown", "{count} source lanes are shown.", { count: sourceLanes.length });
    var accessible = document.getElementById("auto-sleep-chart-description");
    if (accessible) accessible.textContent = description;
  }

  function updateAutoSleepHistory(replaceSnapshot) {
    var message = document.getElementById("auto-sleep-history-message");
    var windowButtons = document.querySelectorAll(".auto-sleep-windows button");
    var busy = autoSleepHistoryBusy();
    var chartContent = document.querySelector("#auto-sleep-chart .auto-sleep-chart-content");
    var settled = chartContent && chartContent.getAttribute("data-settled") === "true";
    if (message) {
      var nextMessage = autoSleepHistoryMessage();
      if (autoSleepError()) {
        var detail = message.querySelector(".notice-detail");
        if (!detail || detail.textContent !== nextMessage) {
          window.HaNotice.fill(message, "warning", "", nextMessage);
          message.classList.add("notice-inline", "autobright-message");
        }
      } else {
        message.className = "autobright-message";
        message.removeAttribute("data-severity");
        if (message.textContent !== nextMessage) message.textContent = nextMessage;
      }
    }
    for (var index = 0; index < windowButtons.length; index += 1) {
      var selected = Number(windowButtons[index].getAttribute("data-hours")) === cfg.autoSleepHistoryHours;
      windowButtons[index].setAttribute("aria-pressed", selected ? "true" : "false");
      windowButtons[index].setAttribute("aria-disabled", busy ? "true" : "false");
      // Native disabled styling fades every button. Retain it only for a cold chart; a settled chart
      // remains visually unchanged while its request fencing is expressed through aria-disabled and
      // the click guard.
      windowButtons[index].disabled = busy && !settled;
    }
    drawAutoSleepChart(null, replaceSnapshot === true);
  }

  function loadAutoSleepHistory() {
    if (cfg.values.auto_sleep !== "true" || cfg.autoSleepHistoryLoading) return;
    cfg.autoSleepHistoryLoading = true; cfg.autoSleepHistoryWaiting = false;
    cfg.autoSleepSourceError = ""; updateAutoSleepHistory();
    var request = ++cfg.autoSleepHistoryRequest, retryAutomatically = false, receivedHistory = false, succeeded = false;
    if (cfg.autoSleepHistoryReadyTimer) { clearTimeout(cfg.autoSleepHistoryReadyTimer); cfg.autoSleepHistoryReadyTimer = null; }
    window.PaneldTransport.request("auto_sleep.history", { hours: cfg.autoSleepHistoryHours })
      .then(function (reply) {
        if (reply.outcome !== "applied") { var httpError = new Error("http"); httpError.status = reply.code || reply.outcome; httpError.outcome = reply.outcome; throw httpError; }
        return reply.result;
      })
      .then(function (body) {
        if (request !== cfg.autoSleepHistoryRequest) return;
        if (!body || body.available === false) {
          var unavailable = new Error("unavailable"); unavailable.detail = body && body.detail; throw unavailable;
        }
        if (!autoSleepAreaMatches(body)) {
          var staleArea = new Error("stale area"); staleArea.detail = "sources_changed"; throw staleArea;
        }
        cfg.autoSleepHistory = body;
        cfg.autoSleepHistoryCurrent = true;
        receivedHistory = true;
        succeeded = true;
        cfg.autoSleepHistoryError = "";
        resetAutoSleepRetryDelays();
      }).catch(function (error) {
        if (request !== cfg.autoSleepHistoryRequest) return;
        if (error && error.outcome === "refused") {
          cfg.autoSleepHistoryError = cfg.i18nText("configure.auto_sleep.history_request_failed", "The panel refused to show this activity history. Auto-sleep is not affected. Reload this page to try again. Code: {status}", { status: error.status });
        }
        else if (error && error.status) {
          retryAutomatically = true;
          showAutoSleepRetryError(autoSleepStatusWaitingText());
        }
        else if (error && (error.detail === "runtime_unavailable" || error.detail === "sources_changed")) retryAutomatically = true;
        else if (error && (error.detail === "history_transport" || error.detail === "history_unavailable")) {
          retryAutomatically = true;
          showAutoSleepRetryError(cfg.i18nText("configure.auto_sleep.ha_history_retrying", "This panel could not get the activity history from Home Assistant. This page keeps trying. If this continues, check that Panel Assistant is running in Home Assistant."));
        }
        else if (error && !error.detail) {
          // No answer at all: every transport rejects differently, but none names a detail.
          retryAutomatically = true;
          showAutoSleepRetryError(autoSleepStatusWaitingText());
        }
        else if (error && error.detail === "history_limit") cfg.autoSleepHistoryError = cfg.i18nText("configure.auto_sleep.history_rows_exceeded", "There is too much sensor history to draw this chart. Auto-sleep is not affected. Choose a shorter period, or fewer sensors under Activity sensors.");
        else cfg.autoSleepHistoryError = cfg.i18nText("configure.auto_sleep.response_unreadable", "This page could not show the activity history. Reload this page to try again.");
        if (retryAutomatically) cfg.autoSleepHistoryWaiting = true;
        else if (cfg.autoSleepHistory) cfg.autoSleepHistoryHours = autoSleepDisplayedHours(cfg.autoSleepHistory);
      }).then(function () {
        if (request !== cfg.autoSleepHistoryRequest) return;
        cfg.autoSleepHistoryLoading = false; updateAutoSleepHistory(receivedHistory);
        if ((succeeded || !retryAutomatically) && typeof window !== "undefined" && window.configCardSizeSourceReady) {
          window.configCardSizeSourceReady("autoSleep");
          if (window.configCardSizeGeometryChanged) window.configCardSizeGeometryChanged();
        }
        if (retryAutomatically) scheduleAutoSleepReadiness(true);
      });
  }

  function resetAutoSleepRetryDelays() {
    cfg.autoSleepReadinessDelayMs = 1000;
    cfg.autoSleepHistoryRetryDelayMs = 5000;
  }

  function invalidateAutoSleepHistory(clearSnapshot) {
    cfg.autoSleepHistoryRequest++;
    cfg.autoSleepHistoryLoading = false;
    if (clearSnapshot) cfg.autoSleepHistory = null;
    cfg.autoSleepHistoryCurrent = false; // A chart kept until its replacement arrives.
    cfg.autoSleepHistoryError = "";
    cfg.autoSleepSourceError = "";
    cfg.autoSleepHistoryWaiting = false;
    resetAutoSleepRetryDelays();
    if (cfg.autoSleepHistoryReadyTimer) { clearTimeout(cfg.autoSleepHistoryReadyTimer); cfg.autoSleepHistoryReadyTimer = null; }
  }

  function invalidateAutoSleepData(clearSnapshot) {
    cfg.autoSleepRequest++;
    cfg.autoSleepLoading = false;
    if (clearSnapshot === true) cfg.autoSleepStatus = null;
    invalidateAutoSleepHistory(clearSnapshot === true);
  }

  // Read status before history. Transitional discovery is followed automatically with capped backoff;
  // once LIVE, steady state owns no timer and the replay is fetched exactly once. An error already shown stays
  // until activity arrives or a new error replaces it.
  function loadAutoSleepData() {
    if (cfg.values.auto_sleep !== "true" || autoSleepUsesTouch() || cfg.autoSleepLoading) return;
    cfg.autoSleepLoading = true;
    cfg.autoSleepHistoryWaiting = true;
    updateAutoSleepSummary();
    updateAutoSleepHistory();
    var request = ++cfg.autoSleepRequest;
    window.PaneldTransport.request("auto_sleep")
      .then(function (reply) {
        if (reply.outcome !== "applied") { var statusError = new Error("status"); statusError.status = reply.status || reply.code || reply.outcome; statusError.outcome = reply.outcome; throw statusError; }
        return reply.result;
      })
      .then(function (body) {
        if (request !== cfg.autoSleepRequest) return;
        cfg.autoSleepStatus = body || { available: false, phase: "unavailable" };
      }).catch(function (error) {
        if (request !== cfg.autoSleepRequest) return;
        cfg.autoSleepStatus = error && error.outcome === "refused" ?
          { available: false, phase: "status_failed", reason: "status_http", status_code: error.status, source_count: 0, manual_suppression: false } :
          { available: false, phase: "unavailable", reason: "request_failed", source_count: 0, manual_suppression: false };
      }).then(function () {
      if (request !== cfg.autoSleepRequest) return;
      cfg.autoSleepLoading = false;
      updateAutoSleepSummary();
      if (autoSleepUsesPanel()) {
        cfg.autoSleepHistoryWaiting = false;
        scheduleAutoSleepReadiness(false);
        return;
      }
      if (autoSleepHistoryReady(cfg.autoSleepStatus)) {
        cfg.autoSleepHistoryWaiting = false;
        loadAutoSleepHistory();
      } else if (autoSleepAreaTransitioning(cfg.autoSleepStatus) || autoSleepHistoryPreparing(cfg.autoSleepStatus) || autoSleepStatusRetryable(cfg.autoSleepStatus)) {
        var retryAfterFailure = autoSleepStatusRetryable(cfg.autoSleepStatus);
        cfg.autoSleepHistoryWaiting = true;
        if (retryAfterFailure) showAutoSleepRetryError(String(cfg.autoSleepStatus.phase).toLowerCase() === "discovery_failed"
          ? cfg.i18nText("configure.auto_sleep.sensor_history_retrying", "Panel Assistant could not read the sensors’ history from Home Assistant, so Auto-sleep is paused. It tries again by itself. If this continues, check that History works in Home Assistant.") : autoSleepStatusWaitingText());
        updateAutoSleepHistory();
        scheduleAutoSleepReadiness(retryAfterFailure);
      } else {
        cfg.autoSleepHistoryWaiting = false;
        cfg.autoSleepHistoryError = autoSleepHistoryTerminalMessage(cfg.autoSleepStatus);
        updateAutoSleepHistory();
        if (typeof window !== "undefined" && window.configCardSizeSourceReady) {
          window.configCardSizeSourceReady("autoSleep");
          if (window.configCardSizeGeometryChanged) window.configCardSizeGeometryChanged();
        }
      }
    });
  }

  // An interval names its state only where the whole name fits: a longer translation in a narrow bar is
  // left unlabelled rather than cut off (the legend and the lane description still carry the state).
  function fitAutoSleepIntervalLabels(scope) {
    if (!scope || !scope.isConnected) return;
    Array.prototype.forEach.call(scope.querySelectorAll(".auto-sleep-interval[data-label]"), function (node) {
      if (node.textContent !== node.getAttribute("data-label")) node.textContent = node.getAttribute("data-label");
      // The label is centred, so a long one overflows both edges; compare the painted text with the bar.
      var range = document.createRange(); range.selectNodeContents(node);
      var text = range.getBoundingClientRect(), bar = node.getBoundingClientRect();
      if (text.left < bar.left - 0.5 || text.right > bar.right + 0.5) node.textContent = "";
    });
  }

  var autoSleepResizeTimer = null;
  if (window.addEventListener) {
    window.addEventListener("resize", function () {
      if (autoSleepResizeTimer) clearTimeout(autoSleepResizeTimer);
      autoSleepResizeTimer = setTimeout(drawAutoSleepChart, 100);
    });
  }

  cfg.autoSleepUsesTouch = autoSleepUsesTouch;
  cfg.autoSleepUsesHa = autoSleepUsesHa;
  cfg.autoSleepPrerequisiteNode = autoSleepPrerequisiteNode;
  cfg.updateAutoSleepPrerequisiteUi = updateAutoSleepPrerequisiteUi;
  cfg.loadAutoSleepPrerequisite = loadAutoSleepPrerequisite;
  cfg.scheduleAutoSleepPrerequisite = scheduleAutoSleepPrerequisite;
  cfg.autoSleepPanel = autoSleepPanel;
  cfg.roomLightsNode = roomLightsNode;
  cfg.invalidateRoomLights = invalidateRoomLights;
  cfg.updateAutoSleepSummary = updateAutoSleepSummary;
  cfg.updateAutoSleepHistory = updateAutoSleepHistory;
  cfg.invalidateAutoSleepData = invalidateAutoSleepData;
  cfg.loadAutoSleepData = loadAutoSleepData;
})(window.ConfigurePage);
