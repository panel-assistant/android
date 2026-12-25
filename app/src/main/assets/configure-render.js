// Configure schema rows and card-wall rendering.
(function (cfg) {
  "use strict";


  function row(f) {
    var summary = f.summary ? cfg.el("small", { class: "fsum", lang: f.summaryLanguage, text: f.summary }) : null;
    var secretNote = f.secret ? cfg.el("small", {
      id: "cfg-" + f.key + "-secret-note",
      text: cfg.i18nText("configure.secret.blank_keeps_current", "blank keeps current")
    }) : null;
    var isAdvanced = cfg.advancedField(f);
    var labelText = cfg.el("span", { lang: f.labelLanguage });
    // Keep the last word of a wrapped label with the advanced marker and help button.
    // A hyphenated last word ("Panel-Benachrichtigungen") keeps its line break at the hyphen: only the part
    // after the last hyphen joins the run, or the whole compound plus the icons outgrows a phone row. A
    // short side ("Wi-Fi", "IP-адреса") stays whole.
    var words = f.label.trim().split(/\s+/);
    var last = words.pop() || f.label;
    var hyphen = Math.max(last.lastIndexOf("-"), last.lastIndexOf("‐"));
    var lead = words.length ? words.join(" ") + " " : "";
    if (hyphen >= 3 && last.length - hyphen > 3) { lead += last.slice(0, hyphen + 1); last = last.slice(hyphen + 1); }
    if (lead) labelText.appendChild(document.createTextNode(lead));
    // WebKit takes no line break between a hyphen and the unbreakable run that follows it, so say so.
    if (/[-‐]$/.test(lead)) labelText.appendChild(document.createElement("wbr"));
    var lastWord = cfg.el("span", { class: "flabel-word", text: last });
    var advancedMark = isAdvanced ? cfg.el("span", {
      class: "adv-mark", role: "img", text: "\u25C6",
      title: cfg.i18nText("configure.advanced.marker", "Advanced setting"),
      "aria-label": cfg.i18nText("configure.advanced.marker", "Advanced setting")
    }) : null;
    labelText.appendChild(cfg.el("span", { class: "flabel-tail" }, [lastWord, advancedMark, cfg.helpButton(f)]));
    // Explain the owner's choices when Keep ADB off holds ADB or when ADB is on although this app keeps nothing open
    // (the projection cannot tell what turned it on, so the note names no opener). Keep ADB off says it is waiting only until it holds
    // ADB closed; the open-ADB note says whether Keep ADB off is set to close that ADB.
    var adbHeld = f.key === "network_adb" && cfg.networkAdbManaged === true;
    var keepOffChosen = cfg.values.adb_keep_off === "true";
    var adbNoteText = adbHeld ? (keepOffChosen ?
          cfg.i18nText("configure.network_adb.kept_off", "ADB is off because Keep ADB off is on. Turning this on switches that option off and opens ADB.")
        : null)
      : f.key === "adb_keep_off" && keepOffChosen && cfg.networkAdbManaged !== true ?
        cfg.i18nText("configure.adb_keep_off.waiting", "Keep ADB off is on but is not holding ADB closed yet. It can only do so while the panel is connected to Home Assistant.")
      // Observed before intended: open ADB is named whatever desired value is still queued (configure.js shows
      // a queued value in place of the observed one).
      : f.key === "network_adb" && cfg.networkAdbExternal === true ? (keepOffChosen ?
          cfg.i18nText("configure.network_adb.external_closing", "The panel reports ADB as on for the network, but not through Network ADB. Keep ADB off is on but has not closed it yet.")
        : cfg.i18nText("configure.network_adb.external", "The panel reports ADB as on for the network, but not through Network ADB. Anyone on your network may be able to use it. Keep ADB off below can close it."))
      : null;
    var managedNote = adbNoteText ? cfg.el("small", { id: "cfg-" + f.key + "-managed", class: "managed-status", text: adbNoteText }) : null;
    // An owner-only setting on a page opened from another device (the schema's lockedForViewer): the row shows
    // its value and says where it is changed, in place of a control whose every change the panel refuses.
    var lockedNote = f.lockedForViewer ? cfg.el("small", {
      id: "cfg-" + f.key + "-elsewhere", class: "managed-status",
      text: cfg.i18nText("configure.owner_only.change_elsewhere", "Change this on the panel itself, or on this panel's Configure page in Panel Assistant.")
    }) : null;
    var label = cfg.el("div", { class: "flabel" }, [
      labelText,
      summary,
      secretNote,
      lockedNote,
      managedNote,
      // An ADB row's state note already accounts for a queued value, so it is the row's one state line.
      !(managedNote && (f.key === "network_adb" || f.key === "adb_keep_off")) && Object.prototype.hasOwnProperty.call(cfg.applyPending, f.key) ?
        cfg.el("small", { class: "apply-pending-status", text: cfg.applyPendingStatusText(f.key) })
      : cfg.rendererPending[f.key] === true ?
        cfg.el("small", { class: "renderer-pending-status", text: cfg.i18nText("configure.renderer.pending", "Saved; not on the dashboard yet.") }) : null,
      cfg.rowMessages[f.key] ? cfg.el("small", { class: "cfg-row-message", text: cfg.rowMessages[f.key] }) : null,
      centralLine(f),
    ]);
    // Read-only rows (diagnostic sensors) have no editable value — just the expose-to-HA pip.
    var valueControl = f.readOnly ? null : cfg.control(f);
    if (valueControl) {
      if (!valueControl.getAttribute("aria-label")) valueControl.setAttribute("aria-label", f.label);
      // A picker's wrapper may carry the label and the notes below only with a role; its controls name themselves.
      if (valueControl.tagName === "DIV" && !valueControl.getAttribute("role")) valueControl.setAttribute("role", "group");
      valueControl.setAttribute("lang", f.labelLanguage);
      if (secretNote) valueControl.setAttribute("aria-describedby", ((valueControl.getAttribute("aria-describedby") || "") + " " + secretNote.id).trim());
      if (managedNote) valueControl.setAttribute("aria-describedby", ((valueControl.getAttribute("aria-describedby") || "") + " " + managedNote.id).trim());
      if (lockedNote) {
        valueControl.setAttribute("aria-describedby", ((valueControl.getAttribute("aria-describedby") || "") + " " + lockedNote.id).trim());
        if ("disabled" in valueControl) valueControl.disabled = true;   // a switch is locked where it is built
      }
    }
    var ctl = cfg.el("div", { class: "fctl" }, f.readOnly ? [cfg.pip(f)] : [cfg.pip(f), valueControl]);
    // Anchor id so dashboard "edit" icons can deep-link straight to this setting.
    // A switch or a lone exposure icon fits beside the label even on a phone.
    var compact = !valueControl || valueControl.classList.contains("toggle");
    var dependencyDisabled = cfg.blockingPrerequisites(f).length > 0;
    return cfg.el("div", {
      class: "frow" + (compact ? " frow-compact" : "") + (isAdvanced ? " adv" : "") + (f.available ? "" : " muted") + (dependencyDisabled ? " dependency-disabled" : ""),
      id: "cfg-" + f.key
    }, [label, ctl]);
  }

  // A central setting (Built-in renderer, System, Bluetooth proxy) while Panel Assistant sends its group's values: "From All panels."
  // when this panel follows them; otherwise the "This panel" pill, the All panels value and a Reset that makes the
  // panel follow All panels again. Nothing with no central values (today's card).
  function centralValueText(f, value) {
    if (typeof value === "boolean") return value ? cfg.i18nText("configure.renderer.central.on", "On") : cfg.i18nText("configure.renderer.central.off", "Off");
    var options = Array.isArray(f.options) ? f.options : [];
    var index = options.indexOf(String(value));
    return index >= 0 && cfg.localizedEnumOption ? cfg.localizedEnumOption(f, options[index], index) : String(value);
  }
  function centralGroupOf(key) {
    var groups = cfg.CENTRAL_GROUPS || [];
    for (var i = 0; i < groups.length; i++) {
      var central = cfg[groups[i].state];
      if (central && central.fleet && Object.prototype.hasOwnProperty.call(central.fleet, key)) return { group: groups[i], central: central };
    }
    return null;
  }
  function centralLine(f) {
    var found = centralGroupOf(f.key);
    if (!found) return null;
    var central = found.central;
    var own = Array.isArray(central.own) && central.own.indexOf(f.key) >= 0;
    if (!own) return cfg.el("small", { class: "renderer-central-follow", id: "cfg-" + f.key + "-central", text: cfg.i18nText("configure.renderer.central.follows", "From All panels.") });
    var fleetValue = central.fleet[f.key];
    var reset = cfg.el("button", {
      class: "linkbtn", type: "button", id: "cfg-" + f.key + "-central-reset",
      "aria-label": cfg.i18nText("configure.renderer.central.reset_label", "Reset {setting} to the All panels value", { setting: f.label }),
      text: cfg.i18nText("configure.renderer.central.reset", "Reset")
    });
    reset.addEventListener("click", function () { cfg.resetToAllPanels(f.key, found.group.clear); });
    var text = cfg.i18nText("configure.renderer.central.all_panels_value", "All panels: {value}.", { value: centralValueText(f, fleetValue) });
    // Turning Network ADB on gives Keep ADB off this panel's own Off while All panels keeps it On.
    if (f.key === "adb_keep_off" && fleetValue === true && cfg.values.adb_keep_off !== "true" && cfg.values.network_adb === "true") {
      text += " " + cfg.i18nText("configure.system.central.adb_keep_off_network_adb", "Set when Network ADB was turned on.");
    }
    return cfg.el("small", { class: "cfg-row-message renderer-central-own", id: "cfg-" + f.key + "-central" }, [
      cfg.el("span", { class: "pill dot", text: cfg.i18nText("configure.renderer.central.this_panel", "This panel") }),
      document.createTextNode(text + " "),
      reset
    ]);
  }

  function shouldRenderRow(f) {
    // Panel Assistant's pipelines and stop word are shown read only beside its wake words (configure-cards.js).
    if ((f.key === "voice_pipelines" || f.key === "voice_stop_word") && cfg.voiceCentral) return false;
    if (f.key === cfg.linkedKey) return true;
    if ((f.key === "auto_brightness_minimum_percent" || f.key === "auto_brightness_maximum_percent" || f.key === "auto_brightness_response_percent") && cfg.values.auto_brightness !== "true") return false;
    // The touch delay applies to presence Off, and to Home Assistant device as its fallback.
    if (f.key === "auto_sleep_touch_delay_seconds" && cfg.values.presence_mode !== "off" &&
        cfg.values.presence_mode !== "home_assistant") return false;
    return true;
  }
  var CARD_NOTES = {
    "Sensors": "Home Assistant reporting",
    "Diagnostics": "Home Assistant reporting"
  };
  function groupTitle(group) {
    var titles = {
      "Identity": cfg.i18nText("configure.group.identity", "Identity"),
      "Behaviour": cfg.i18nText("configure.group.behaviour", "Behaviour"),
      "Auto-sleep": cfg.i18nText("configure.group.auto_sleep", "Auto-sleep"),
      "Display": cfg.i18nText("configure.group.display", "Display"),
      "Camera": cfg.i18nText("configure.group.camera", "Camera"),
      "System": cfg.i18nText("configure.group.system", "System"),
      "Sensors": cfg.i18nText("configure.group.sensors", "Sensors"),
      "Diagnostics": cfg.i18nText("configure.group.diagnostics", "Diagnostics"),
      "Voice": cfg.i18nText("configure.group.voice", "Voice"),
      "Home Assistant connection": cfg.i18nText("configure.group.ha_connection", "Home Assistant connection"),
      "Dashboard": cfg.i18nText("configure.group.dashboard", "Dashboard"),
      "Built-in renderer": cfg.i18nText("configure.group.builtin_renderer", "Built-in renderer"),
      "Gestures": cfg.i18nText("configure.group.gestures", "Gestures")
    };
    return Object.prototype.hasOwnProperty.call(titles, group) ? titles[group] : group;
  }
  var BUILTIN_RENDERER_KEYS = {
    dashboard_entity_learning: true, dashboard_fullscreen: true, dashboard_native_kiosk: true,
    dashboard_idle_return_min: true, dashboard_zoom: true, dashboard_theme: true
  };
  var BUILTIN_RENDERER_ONLY_KEYS = { dashboard_idle_return_min: true };
  var HA_CONNECTION_KEYS = { ha_url: true, ha_token: true };
  var AUTO_SLEEP_KEYS = { presence_mode: true, auto_sleep_touch_delay_seconds: true, auto_sleep: true, room_lights_presence: true };
  var CONFIG_LAYOUT_KEYS = {
    "Identity": "configure-identity", "Behaviour": "configure-behaviour",
    "Auto-sleep": "configure-auto-sleep",
    "Display": "configure-display", "System": "configure-system", "Sensors": "configure-sensors",
    "Diagnostics": "configure-diagnostics",
    "Home Assistant connection": "configure-ha-connection", "Dashboard": "configure-dashboard",
    "Built-in renderer": "configure-builtin-renderer"
  };
  function configLayoutKey(group) {
    return CONFIG_LAYOUT_KEYS[group] || ("configure-" + String(group).toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "").slice(0, 50));
  }
  function presentationGroup(f) {
    if (AUTO_SLEEP_KEYS[f.key]) return "Auto-sleep";
    if (f.group !== "Dashboard") return f.group;
    if (BUILTIN_RENDERER_KEYS[f.key]) return "Built-in renderer";
    if (HA_CONNECTION_KEYS[f.key]) return "Home Assistant connection";
    return "Dashboard";
  }

  var scheduleConfigColumnAlignment = window.CardColumnAlignment
    ? window.CardColumnAlignment.attach("cfg-groups")
    : function () {};

  function fieldsForConfigGroup(group) {
    return cfg.schema.filter(function (field) {
      return presentationGroup(field) === group && field.available &&
        (!BUILTIN_RENDERER_ONLY_KEYS[field.key] || !cfg.values.dashboard_package || cfg.values.dashboard_package === "builtin");
    });
  }

  function autoSleepCardSignature(fields) {
    return JSON.stringify([
      cfg.advanced,
      cfg.revealedGroups["Auto-sleep"] === true,
      cfg.filterText,
      cfg.values.auto_sleep === "true",
      fields.map(function (field) {
        return [
          field.key,
          field.label,
          field.help,
          field.summary,
          field.tier,
          field.type,
          field.picker,
          field.readOnly,
          field.min,
          field.max,
          field.maxLength,
          field.options,
          shouldRenderRow(field),
          cfg.values[field.key],
          field.ha ? cfg.expose[field.key] !== false : null,
          Object.prototype.hasOwnProperty.call(cfg.applyPending, field.key),
          cfg.applyStalled[field.key] === true
        ];
      })
    ]);
  }

  function syncAutoSleepCardSignature() {
    var card = document.querySelector('[data-config-group="Auto-sleep"]');
    if (card) card.setAttribute("data-render-signature", autoSleepCardSignature(fieldsForConfigGroup("Auto-sleep")));
  }

  function reconcileConfigCards(root, cards) {
    Array.prototype.slice.call(root.children).forEach(function (child) {
      if (cards.indexOf(child) < 0) child.remove();
    });
    cards.forEach(function (card, index) {
      var current = root.children[index] || null;
      if (current !== card) root.insertBefore(card, current);
    });
  }

  // Every caller renders through here: asynchronous loads and pushed values alike. A rebuild waits while a
  // field holds typed text that has not been sent (the field's commit runs it) or a button or link is pressed
  // (its release runs it), and focus returns to the
  // same control of the same row afterwards, with its caret or selection, so a periodic update cannot pull
  // a person out of a control or make the next keystroke land somewhere else in the text.
  function focusables(row) {
    return row ? row.querySelectorAll("input,select,textarea,button,[tabindex]") : [];
  }
  function render() {
    if (cfg.renderHeld && cfg.renderHeld()) { cfg.renderOwed = true; return; }
    cfg.renderOwed = false;
    var active = document.activeElement;
    var row = active && active.closest ? active.closest(".frow") : null;
    var index = Array.prototype.indexOf.call(focusables(row), active);
    var caret = null;
    try {
      if (active && typeof active.selectionStart === "number") {
        caret = { value: active.value, start: active.selectionStart, end: active.selectionEnd, direction: active.selectionDirection };
      }
    } catch (_) { caret = null; }
    // Rebuilding removes the cards; removing a control that still has focus (a select whose picker has just
    // closed) made the browser lay the emptied grid out at once and clamp the scroll to the top (android #211).
    // Let go of focus first; it returns to the same control below without scrolling.
    // Cards above can come back a few pixels shorter or taller, and nothing anchors the scroll to the rebuilt
    // row, so the row is put back where it was on screen.
    var rowTop = row ? row.getBoundingClientRect().top : null;
    if (row && typeof active.blur === "function") active.blur();
    renderNow();
    var rebuilt = row && document.getElementById(row.id);
    if (rebuilt && rowTop !== null) {
      var drift = rebuilt.getBoundingClientRect().top - rowTop;
      if (Math.abs(drift) >= 1) window.scrollBy(0, drift);
    }
    if (index < 0 || document.activeElement !== document.body) return;
    var again = focusables(document.getElementById(row.id))[index];
    if (!again) return;
    try { again.focus({ preventScroll: true }); } catch (_) { again.focus(); }
    if (caret && again.value === caret.value) {
      try { again.setSelectionRange(caret.start, caret.end, caret.direction || "none"); } catch (_) {}
    }
  }

  function renderNow() {
    cfg.revealHashTarget(); // may change the view and clear the filter, so before anything reads them
    var root = document.getElementById("cfg-groups");
    var proximityCard = document.querySelector("#cfg-proximity-learning");
    var groups = [];
    cfg.schema.forEach(function (f) {
      var group = presentationGroup(f);
      if (groups.indexOf(group) < 0) groups.push(group);
    });
    function moveGroupTo(name, index) {
      var currentIndex = groups.indexOf(name);
      if (currentIndex < 0) return;
      groups.splice(currentIndex, 1);
      groups.splice(Math.min(index, groups.length), 0, name);
    }
    moveGroupTo("Home Assistant connection", 2);
    moveGroupTo("Dashboard", 3);
    moveGroupTo("Built-in renderer", 4);
    var behaviourIndex = groups.indexOf("Behaviour");
    if (behaviourIndex >= 0) moveGroupTo("Auto-sleep", behaviourIndex + 1);
    var autoSleepFields = fieldsForConfigGroup("Auto-sleep");
    var nextAutoSleepSignature = autoSleepCardSignature(autoSleepFields);
    var retainedAutoSleepPanel = document.getElementById("auto-sleep-status");
    if (!retainedAutoSleepPanel || !retainedAutoSleepPanel.parentNode || typeof retainedAutoSleepPanel.contains !== "function") retainedAutoSleepPanel = null;
    var existingAutoSleepCard = retainedAutoSleepPanel && retainedAutoSleepPanel.closest('[data-config-group="Auto-sleep"]');
    var retainedAutoSleepCard = existingAutoSleepCard && cfg.values.auto_sleep === "true" &&
      existingAutoSleepCard.getAttribute("data-render-signature") === nextAutoSleepSignature ? existingAutoSleepCard : null;
    var retainedAutoSleepFocus = retainedAutoSleepPanel && retainedAutoSleepPanel.contains(document.activeElement) ? document.activeElement : null;
    var retainedAutoSleepScroll = retainedAutoSleepPanel && retainedAutoSleepPanel.querySelector(".auto-sleep-source-scroll");
    var retainedAutoSleepScrollTop = retainedAutoSleepScroll ? retainedAutoSleepScroll.scrollTop : 0;
    var retainedAutoSleepViewportAnchor = retainedAutoSleepCard ? cfg.configViewportAnchor(retainedAutoSleepPanel) : null;
    // Fresh off-screen cards normally use content-visibility's intrinsic placeholder until a later
    // frame. If Auto-sleep is already being viewed, that delayed replacement would relocate it after
    // this render has finished. Lay out this transaction's cards exactly; the narrow-screen lazy
    // optimization remains active whenever the auto-sleep panel is outside the viewport.
    root.classList.toggle("config-viewport-anchored", !!retainedAutoSleepViewportAnchor);
    var autoSleepParking = null;
    if (retainedAutoSleepPanel && !retainedAutoSleepCard) {
      // render() rebuilds unrelated Configure cards after asynchronous probes. Keep the activity
      // subtree connected while that happens so its chart, scroll and focus do not flash away.
      autoSleepParking = cfg.el("div", { hidden: "", "aria-hidden": "true" });
      root.parentNode.insertBefore(autoSleepParking, root.nextSibling);
      autoSleepParking.appendChild(retainedAutoSleepPanel);
    }
    if (cfg.haPickerCleanup) cfg.haPickerCleanup();
    cfg.haOauthButton = null; cfg.haOauthStatus = null; cfg.haOauthLinks = null; cfg.haOauthEnterUrl = null;
    var shown = 0, total = 0, explained = 0, desiredCards = [];
    var terms = cfg.filterTerms();
    // Basic includes the available prerequisites of its blocked settings, in schema order. Keep this
    // independent of cards: a prerequisite may live in another group or have prerequisites of its own.
    var basicKeys = Object.create(null);
    function includeBasic(field) {
      if (basicKeys[field.key]) return;
      basicKeys[field.key] = true;
      cfg.blockingPrerequisites(field).forEach(function (key) {
        var prerequisite = cfg.schema.find(function (candidate) { return candidate.key === key && candidate.available; });
        if (prerequisite && shouldRenderRow(prerequisite)) includeBasic(prerequisite);
      });
    }
    cfg.schema.forEach(function (field) {
      if (field.available && !cfg.advancedField(field) && shouldRenderRow(field)) includeBasic(field);
    });
    groups.forEach(function (g) {
      var fields = fieldsForConfigGroup(g);
      if (!fields.length) {
        // The one group that explains itself when it has nothing to show: a missing Camera card is the
        // documented complaint, because nothing connected "my panel has a camera" to "set the flag".
        // Every camera setting is advanced, so the explanation belongs to the Advanced view.
        // Voice explains itself the same way, in every view: its switch is a basic setting.
        var voice = g === "Voice" && cfg.voiceGroupUnavailable() && !terms.length;
        if (!voice && (g !== "Camera" || !cfg.cameraGroupUnavailable() || !cfg.advanced || terms.length)) return;
        if (!voice) cfg.loadCameraCapability();
        var absent = cfg.el("div", { class: "card" }, [
          cfg.el("h2", {}, [cfg.el("span", { text: groupTitle(g) })]),
          voice ? cfg.voiceMicrophoneNode() : cfg.cameraUnavailableNode(),
        ]);
        absent.setAttribute("data-config-group", g);
        absent.setAttribute("data-layout-key", configLayoutKey(g));
        desiredCards.push(absent);
        explained += 1;
        return;
      }
      var rows = fields.filter(shouldRenderRow);
      var basicRows = rows.filter(function (f) { return basicKeys[f.key]; }).length;
      var advancedRows = rows.length - basicRows;
      // Basic includes blocking prerequisites and offers the remaining advanced rows. A filter searches
      // every row whatever the view.
      var revealed = !cfg.advanced && !terms.length && cfg.revealedGroups[g] === true;
      var visibleFields = terms.length ? rows.filter(function (f) { return cfg.fieldMatchesFilter(f, terms); })
        : cfg.advanced || revealed ? rows
        : rows.filter(function (f) { return basicKeys[f.key]; });
      total += rows.length;
      if (!visibleFields.length) return;
      shown += visibleFields.length;
      if (g === "Auto-sleep" && retainedAutoSleepCard) {
        desiredCards.push(retainedAutoSleepCard);
        return;
      }
      var h2kids = [cfg.el("span", { text: groupTitle(g) })];
      if (CARD_NOTES[g]) h2kids.push(cfg.el("small", { text: cfg.i18nText("configure.group.ha_reporting_note", " · Home Assistant reporting") }));
      var card = cfg.el("div", { class: "card" }, [cfg.el("h2", {}, h2kids)]);
      card.setAttribute("data-config-group", g);
      card.setAttribute("data-layout-key", configLayoutKey(g) + (revealed ? ".adv" : ""));
      if (g === "Auto-sleep") card.setAttribute("data-render-signature", nextAutoSleepSignature);
      // The parts of a card that are not settings rows follow the view: shown in Advanced or once revealed.
      var showAdvanced = !terms.length && (cfg.advanced || revealed);
      var wakeWordsShown = visibleFields.some(function (f) { return f.picker === "voice_wake_words"; });
      visibleFields.forEach(function (f) {
        // The Voice card's wake words, with their pipelines or the download and import rows, and the tuning.
        if (f.picker === "voice_wake_words") {
          cfg.voiceWakeWordsNodes(f, showAdvanced).forEach(function (node) { card.appendChild(node); });
          return;
        }
        // The Gestures card is one setting shown as one Configure row per gesture this panel overrides,
        // then the setting's own row and the gestures that follow All panels (configure-cards.js).
        if (f.picker === "gesture_overrides") {
          cfg.gestureRows(f).forEach(function (node) { card.appendChild(node); });
          return;
        }
        var fieldRow = row(f);
        card.appendChild(fieldRow);
        if (g === "Auto-sleep" && f.key === "auto_sleep") card.appendChild(cfg.autoSleepPrerequisiteNode());
        if (g === "Auto-sleep" && f.key === "auto_sleep" && cfg.values.auto_sleep === "true") {
          card.appendChild(retainedAutoSleepPanel || cfg.autoSleepPanel());
          if (!cfg.autoSleepUsesTouch() && !cfg.autoSleepStatus && !cfg.autoSleepLoading) setTimeout(cfg.loadAutoSleepData, 0);
        }
        if (g === "Auto-sleep" && f.key === "room_lights_presence" && cfg.values.auto_sleep === "true" &&
          cfg.values.room_lights_presence === "true") card.appendChild(cfg.roomLightsNode());
        if (g === "Home Assistant connection" && f.key === "ha_url") card.appendChild(cfg.haOAuthRow());
        // With voice off only a mute is reported: the check does not run then, but a muted
        // microphone is worth knowing before turning voice on.
        if (f.key === "voice_enabled") {
          var quiet = cfg.voiceMicrophoneNode();
          if (quiet) card.appendChild(quiet);
          cfg.voiceWakeClipsNotes().forEach(function (note) { card.appendChild(note); });
          // The tuning follows the wake words; without them in view it follows the switch.
          if (!wakeWordsShown && cfg.values.voice_enabled === "true" && cfg.voiceTuningNodes) {
            cfg.voiceTuningNodes(showAdvanced).forEach(function (node) { card.appendChild(node); });
          }
        }
        if (f.key === "voice_wake_clips_until") {
          var untilNode = cfg.voiceWakeClipsUntilNode();
          if (untilNode) fieldRow.querySelector(".flabel").appendChild(untilNode);
          var clipBlock = cfg.voiceWakeClipsBlock();
          if (clipBlock) card.appendChild(clipBlock);
        }
        if (f.key === "zigbee_router") {
          var join = cfg.zigbeeJoinRow();
          if (join) card.appendChild(join);
        }
      });
      if (g === "Display") {
        if (!terms.length && cfg.values.auto_brightness === "true" && cfg.ambientLightSourceConfigured()) card.appendChild(cfg.autoBrightnessPanel());
        if (!cfg.autoBrightStatus && !cfg.autoBrightLoading) cfg.loadAutoBrightnessData(false);
      }
      // Dashboard card action: clear the built-in renderer's browsing storage — the heal for a
      // corrupted localStorage/IndexedDB that survives reloads. Never logs the panel out (auth lives
      // in ha-paneld's config, not the WebView).
      if (g === "Built-in renderer" && !terms.length) {
        var st = cfg.el("span", { class: "muted", role: "status" });
        var clearStatusTimer = null;
        function setClearStatus(text, transient) {
          if (clearStatusTimer) clearTimeout(clearStatusTimer);
          clearStatusTimer = null;
          st.textContent = text;
          if (transient) clearStatusTimer = setTimeout(function () {
            clearStatusTimer = null;
            st.textContent = "";
          }, 4000);
        }
        var btn = cfg.el("button", {
          class: "pbtn", text: cfg.i18nText("configure.renderer.clear_storage", "Clear renderer storage")
        });
        btn.onclick = function () {
          setClearStatus(cfg.i18nText("configure.renderer.clearing", "Clearing…"), false);
          window.PaneldTransport.request("dashboard.clear_storage")
            .then(function (r) { var ok = r.outcome === "applied"; setClearStatus(ok ? cfg.i18nText("configure.renderer.clear_requested", "Clear requested.") : cfg.i18nText("configure.renderer.clear_unconfirmed", "The panel did not confirm that it cleared the stored dashboard data. Check that the panel is on and connected, then select Clear renderer storage again."), ok); })
            .catch(function () { setClearStatus(cfg.i18nText("configure.renderer.clear_unconfirmed", "The panel did not confirm that it cleared the stored dashboard data. Check that the panel is on and connected, then select Clear renderer storage again."), false); });
        };
        card.appendChild(cfg.el("div", { class: "frow frow-action" }, [
          cfg.el("div", { class: "flabel" }, [
            cfg.el("span", { text: cfg.i18nText("configure.renderer.storage", "Renderer storage") }),
            cfg.el("small", { text: cfg.i18nText("configure.renderer.clear_storage_help", "Clear cached dashboard data. Keeps sign-in.") }),
          ]),
          cfg.el("div", { class: "fctl" }, [btn, st]),
        ]));
      }
      if (!cfg.advanced && !terms.length && (basicRows || revealed) && advancedRows) card.appendChild(cfg.advancedRevealButton(g, revealed, advancedRows));
      desiredCards.push(card);
    });
    var countNode = document.getElementById("cfg-count");
    if (countNode) countNode.textContent = cfg.i18nText("configure.count", "{shown} of {total} settings", { shown: shown, total: total });
    var autoSleepCard = desiredCards.find(function (card) {
      return card.getAttribute("data-config-group") === "Auto-sleep";
    });
    var behaviourCard = desiredCards.find(function (card) {
      return card.getAttribute("data-config-group") === "Behaviour";
    });
    if (autoSleepCard && behaviourCard) {
      desiredCards.splice(desiredCards.indexOf(autoSleepCard), 1);
      desiredCards.splice(desiredCards.indexOf(behaviourCard) + 1, 0, autoSleepCard);
    }
    if (proximityCard) {
      var autoSleepCardIndex = desiredCards.findIndex(function (card) {
        return card.getAttribute("data-config-group") === "Auto-sleep";
      });
      var behaviourCardIndex = desiredCards.findIndex(function (card) {
        return card.getAttribute("data-config-group") === "Behaviour";
      });
      var anchorIndex = autoSleepCardIndex >= 0 ? autoSleepCardIndex : behaviourCardIndex;
      desiredCards.splice(anchorIndex < 0 ? desiredCards.length : anchorIndex + 1, 0, proximityCard);
    }
    // Reconcile by card instead of emptying the grid. In particular, an unchanged Auto-sleep card
    // never leaves the rendered tree while Home-dashboard and adaptive-brightness requests finish,
    // so low-end WebViews do not discard and repaint the large Auto-sleep chart raster.
    reconcileConfigCards(root, desiredCards);
    if (retainedAutoSleepPanel && retainedAutoSleepPanel.isConnected && !retainedAutoSleepCard) {
      cfg.updateAutoSleepSummary();
      cfg.updateAutoSleepHistory();
    }
    var anyContent = shown || explained;
    document.getElementById("cfg-status").style.display = anyContent ? "none" : "block";
    if (!anyContent) document.getElementById("cfg-status").textContent = cfg.i18nText("configure.empty", "No settings in this view.");
    if (retainedAutoSleepFocus && retainedAutoSleepFocus.isConnected && document.activeElement !== retainedAutoSleepFocus) {
      try { retainedAutoSleepFocus.focus({ preventScroll: true }); }
      catch (_) { retainedAutoSleepFocus.focus(); }
    }
    if (retainedAutoSleepScroll && retainedAutoSleepScroll.isConnected) retainedAutoSleepScroll.scrollTop = retainedAutoSleepScrollTop;
    if (autoSleepParking) autoSleepParking.remove();
    if (window.CardSizeMemory) {
      // Filtered heights describe no layout worth remembering.
      if (retainedAutoSleepViewportAnchor || terms.length) window.CardSizeMemory.invalidate("cfg-groups");
      else window.CardSizeMemory.restore("cfg-groups");
    }
    cfg.restoreConfigViewportAnchor(retainedAutoSleepViewportAnchor);
    // Keep exact layout through the card-memory settle window. The bounded release restores normal
    // lazy rendering after the latest asynchronous result; direct user input cancels compensation so
    // a late timer can never pull the viewport away from a scroll or key navigation in progress.
    cfg.scheduleConfigExactLayoutRelease(root, retainedAutoSleepViewportAnchor);
    cfg.focusHash();
    scheduleConfigColumnAlignment();
  }

  cfg.presentationGroup = presentationGroup;
  cfg.syncAutoSleepCardSignature = syncAutoSleepCardSignature;
  cfg.render = render;
  cfg.settingRow = row;
})(window.ConfigurePage);
