// Configure page-specific connection, camera, radio and voice cards.
(function (cfg) {
  "use strict";


  function validHaUrlForOAuth() {
    try {
      var url = new URL(String(cfg.values.ha_url || "").trim());
      return (url.protocol === "http:" || url.protocol === "https:") && !!url.hostname &&
        !url.username && !url.password && !url.search && !url.hash;
    } catch (_) { return false; }
  }

  function syncHaOAuthAvailability() {
    if (!cfg.haOauthButton) return;
    cfg.haOauthButton.disabled = !validHaUrlForOAuth();
    cfg.haOauthButton.title = cfg.haOauthButton.disabled ? cfg.i18nText("configure.oauth.valid_url_first", "Enter a valid Home Assistant URL first.") : "";
  }

  function copyText(value) {
    if (navigator.clipboard && navigator.clipboard.writeText) return navigator.clipboard.writeText(value);
    var input = cfg.el("textarea", { "aria-hidden": "true" });
    input.value = value; input.style.position = "fixed"; input.style.left = "-9999px";
    document.body.appendChild(input); input.select();
    var copied = document.execCommand("copy");
    document.body.removeChild(input);
    return copied ? Promise.resolve() : Promise.reject(new Error("copy unavailable"));
  }

  function startHaOAuth() {
    if (!cfg.haOauthButton || !validHaUrlForOAuth()) return;
    var target = String(cfg.values.ha_url || "").trim().replace(/\/+$/, "");
    // Reserve the tab during the click: the relay's asynchronous answer has no user activation.
    // The sign-in tab never needs access to Configure or its Home Assistant parent.
    var signInWindow = null;
    try {
      if (!cfg.EMBEDDED) signInWindow = window.open("", "_blank");
      if (signInWindow) signInWindow.opener = null;
    } catch (_) {
      if (signInWindow) signInWindow.close();
      signInWindow = null;
    }
    // Choosing browser sign-in supersedes a manually typed token immediately. This also prevents a
    // private-window completion, which cannot signal the ordinary browser context, from being overwritten
    // by that stale form value on a later unrelated save.
    cfg.values.ha_token = "";
    var tokenInput = document.querySelector("#cfg-ha_token input");
    if (tokenInput) tokenInput.value = "";
    cfg.haOauthButton.disabled = true;
    setHaOauthStatus(cfg.i18nText("configure.oauth.starting", "Starting sign-in…"));
    cfg.haOauthAuthorizationUrl = "";
    cfg.haOauthTargetUrl = "";
    cfg.haOauthLinks.hidden = true;
    var oauthLocale = window.HaI18n && typeof window.HaI18n.locale === "string"
      ? window.HaI18n.locale : (document.documentElement.lang || "en");
    window.PaneldTransport.request("ha.oauth.start", {
      ha_url: target,
      ui_locale: oauthLocale,
      return_surface: "configure",
      preserve_explicit_english: new URLSearchParams(location.search).has("lang") && oauthLocale === "en" ? "1" : "0"
    }).then(function (reply) {
      return Promise.resolve(reply.result && typeof reply.result === "object" ? reply.result : {}).then(function (body) {
        if (reply.outcome !== "applied" || !body.authorization_url) {
          // A frame that was lost or timed out settles as failed with no body.
          if (reply.outcome === "failed" && !reply.result) throw new Error("no answer");
          var failure = new Error(body && body.error === "invalid-ha-url"
            ? cfg.i18nText("configure.oauth.valid_url_first", "Enter a valid Home Assistant URL first.")
            : body.error === "ha-binding-owner-required" || body.error === "rest_api_off"
            ? cfg.i18nText("configure.oauth.start_elsewhere", "Sign-in cannot start from this page while the REST API is off. Start it on the panel, or from this panel's Configure page in Panel Assistant.")
            : cfg.i18nText("configure.oauth.start_failed", "Sign-in could not start. Try again, or sign in on the panel."));
          failure.localizedMessage = failure.message;
          throw failure;
        }
        return body.authorization_url;
      });
    }).then(function (authorizationUrl) {
      cfg.haOauthAuthorizationUrl = authorizationUrl;
      cfg.haOauthTargetUrl = target;
      var openLink = cfg.haOauthLinks.querySelector("a");
      openLink.href = authorizationUrl;
      cfg.haOauthLinks.hidden = false;
      setHaOauthStatus(cfg.i18nText("configure.oauth.link_ready", "Sign-in link ready. Open it normally or copy it into a private window."));
      if (signInWindow && !signInWindow.closed) signInWindow.location.replace(authorizationUrl);
    }).catch(function (error) {
      if (signInWindow && !signInWindow.closed) signInWindow.close();
      setHaOauthStatus(error && error.localizedMessage
        ? error.localizedMessage
        : cfg.i18nText("configure.oauth.start_unanswered", "The panel did not answer, so sign-in has not started. Check that the panel is on and connected, then try again."));
    }).then(function () { syncHaOAuthAvailability(); });
  }

  function haConnectionStatusText() {
    if (cfg.haUserStatus.phase === "connected") {
      return cfg.haUserStatus.display_name
        ? cfg.i18nText("configure.oauth.connected_as", "Connected as {name}", { name: cfg.haUserStatus.display_name })
        : cfg.i18nText("configure.oauth.connected", "Connected");
    }
    if (cfg.haUserStatus.phase === "rejected") return cfg.i18nText("configure.oauth.rejected", "Sign-in rejected — reconnect to Home Assistant");
    if (cfg.haUserStatus.phase === "unavailable" && cfg.haAuth.configured) {
      return cfg.i18nText("configure.oauth.status_unavailable", "{method}. The sign-in could not be checked just now. Reload this page to check again.", {
        method: cfg.haAuth.oauth ? cfg.i18nText("configure.oauth.method_oauth", "OAuth configured") : cfg.i18nText("configure.oauth.method_token", "Long-lived token configured")
      });
    }
    return cfg.haAuth.oauth ? cfg.i18nText("configure.oauth.method_oauth", "OAuth configured")
      : cfg.haAuth.configured ? cfg.i18nText("configure.oauth.method_token", "Long-lived token configured")
      : cfg.i18nText("configure.oauth.not_configured", "Not configured");
  }

  // A sign-in step: shown on the row and announced.
  function setHaOauthStatus(text) {
    if (!cfg.haOauthStatus) return;
    cfg.haOauthStatus.textContent = text;
    cfg.haOauthStatus.classList.remove("connected");
    cfg.announce(text);
  }

  function renderHaConnectionStatus() {
    if (!cfg.haOauthStatus) return;
    cfg.haOauthStatus.textContent = haConnectionStatusText();
    cfg.haOauthStatus.classList.toggle("connected", cfg.haUserStatus.phase === "connected");
  }

  var haUserStatusWatch = null, haReportedText = "";
  function loadHaUserStatus() {
    // An opaque sidebar cannot hear the LAN callback's BroadcastChannel. Follow the panel's
    // existing setup family instead; configured/oauth flags alone cannot identify a user switch.
    if (cfg.EMBEDDED) {
      if (!haUserStatusWatch) haUserStatusWatch = window.PaneldTransport.subscribe("setup", function (body, state) {
        var status = state === "known" && body && body["ha.oauth.status"];
        cfg.haUserStatus = status || { phase: cfg.haAuth.configured ? "unavailable" : "not_configured" };
        renderHaConnectionStatus();
        // A sign-in finished in another tab shows only here; the panel's first report is not news.
        if (status) {
          var text = haConnectionStatusText();
          if (status.phase === "connected" && haReportedText && haReportedText !== text) cfg.announce(text);
          haReportedText = text;
        }
        if (state === "known") cfg.reloadSchemaForHaLanguage();
      });
      return;
    }
    var request = ++cfg.haUserStatusRequest;
    if (!cfg.haAuth.configured) {
      cfg.haUserStatus = { phase: "not_configured" };
      renderHaConnectionStatus();
      return;
    }
    var succeeded = false;
    window.PaneldTransport.request("ha.oauth.status")
      .then(function (reply) { if (reply.outcome !== "applied") throw reply.code; return reply.result; })
      .then(function (body) {
        if (request !== cfg.haUserStatusRequest) return;
        cfg.haUserStatus = body || { phase: "unavailable" };
        succeeded = true;
      })
      .catch(function () {
        if (request === cfg.haUserStatusRequest) { cfg.haUserStatus = { phase: "unavailable" };
          if (typeof window !== "undefined" && window.configCardSizeGeometryInvalid) window.configCardSizeGeometryInvalid(); }
      })
      .then(function () {
        if (request === cfg.haUserStatusRequest) { renderHaConnectionStatus(); if (succeeded && typeof window !== "undefined" && window.configCardSizeSourceReady) {
          window.configCardSizeSourceReady("ha");if (window.configCardSizeGeometryChanged) window.configCardSizeGeometryChanged(); }
          if (succeeded) cfg.reloadSchemaForHaLanguage(); }
      });
  }

  function haOAuthRow() {
    cfg.haOauthButton = cfg.el("button", {
      class: "pbtn", type: "button", text: cfg.haAuth.configured ? cfg.i18nText("configure.oauth.reconnect", "Reconnect") : cfg.i18nText("configure.oauth.connect", "Connect")
    });
    cfg.haOauthButton.addEventListener("click", startHaOAuth);
    cfg.haOauthStatus = cfg.el("div", {
      class: "ha-oauth-status",
      text: haConnectionStatusText()
    });
    renderHaConnectionStatus();
    var openLink = cfg.el("a", {
      class: "pbtn", target: "_blank", rel: "noopener noreferrer", referrerpolicy: "no-referrer", text: cfg.i18nText("configure.oauth.open_sign_in", "Open sign-in")
    });
    var copyButton = cfg.el("button", { class: "pbtn", type: "button", text: cfg.i18nText("configure.oauth.copy_link", "Copy link") });
    copyButton.addEventListener("click", function () {
      copyText(cfg.haOauthAuthorizationUrl).then(function () {
        setHaOauthStatus(cfg.i18nText("configure.oauth.link_copied", "Sign-in link copied."));
      }).catch(function () { setHaOauthStatus(cfg.i18nText("configure.oauth.copy_failed", "The browser did not copy the link. Press and hold or right-click Open sign-in, then copy the link from there.")); });
    });
    cfg.haOauthLinks = cfg.el("div", { class: "ha-oauth-links" }, [openLink, copyButton]);
    cfg.haOauthLinks.hidden = !cfg.haOauthAuthorizationUrl;
    if (cfg.haOauthAuthorizationUrl) openLink.href = cfg.haOauthAuthorizationUrl;
    var guidance = !cfg.haAuth.configured
      ? cfg.i18nText("configure.oauth.enter_url", "Enter the Home Assistant URL above, then connect this panel.")
      : !cfg.haAuth.oauth ? cfg.i18nText("configure.oauth.browser_recommended", "Browser sign-in is recommended; the long-lived token remains available as an advanced fallback.") : "";
    var row = cfg.el("div", { class: "frow ha-oauth-row", id: "cfg-ha-oauth" }, [
      cfg.el("div", { class: "flabel" }, [
        cfg.el("span", { text: cfg.i18nText("configure.oauth.browser_sign_in", "Browser sign-in") }),
        cfg.haOauthStatus,
        cfg.el("small", { text: cfg.i18nText("configure.oauth.sign_in_help", "Sign in from this computer. To sign in as another user, copy the link into a private window.") }),
        cfg.EMBEDDED ? cfg.el("small", { class: "ha-oauth-guidance", text: cfg.i18nText("configure.oauth.panel_reachability", "To finish sign-in, this browser must reach the panel's address. If it cannot, open Configure from the panel's network or sign in on the panel.") }) : null,
        guidance ? cfg.el("small", { class: "ha-oauth-guidance", text: guidance }) : null
      ]),
      cfg.el("div", { class: "fctl ha-oauth-actions" }, [cfg.haOauthButton, cfg.haOauthLinks])
    ]);
    syncHaOAuthAvailability();
    return row;
  }

  // Why the Camera group is not offered. The panel already answers this on camera.status —
  // state plus fault_detail — and reusing it keeps Configure, the Dashboard card and the status endpoint
  // reading one classification instead of three that drift apart inside a release.
  var cameraCapability = null, cameraCapabilityLoading = false;
  function loadCameraCapability() {
    if (cameraCapabilityLoading || cameraCapability) return;
    cameraCapabilityLoading = true;
    window.PaneldTransport.request("camera.status")
      .then(function (r) { if (r.outcome !== "applied") throw r.code; return r.result; })
      .then(function (d) { cameraCapability = d; cfg.render(); })
      .catch(function () { /* the block stays on its generic wording */ })
      .then(function () { cameraCapabilityLoading = false; });
  }

  // True only when the panel does not offer the camera at all.
  function cameraGroupUnavailable() {
    var camera = cfg.schema.filter(function (f) { return cfg.presentationGroup(f) === "Camera"; });
    return camera.length > 0 && camera.every(function (f) { return !f.available; });
  }

  function cameraUnavailableNode() {
    var reason = cameraCapability && cameraCapability.state === "absent" ? cameraCapability.fault_detail : null;
    var text;
    if (reason === "suppressed_by_profile") {
      text = cfg.i18nText("configure.camera.suppressed", "This panel's device profile sets hardware.camera to false, so the camera is not offered. Edit the profile to offer it.");
    } else if (reason === "undetermined") {
      text = cfg.i18nText("configure.camera.undetermined", "This panel is still checking whether it has a camera. Reload this page in a few minutes.");
    } else if (reason === "not_enumerated") {
      text = cfg.i18nText("configure.camera.not_enumerated", "Android lists no camera on this panel, so there are no camera settings here. Changing the device profile cannot add one.");
    } else {
      text = cfg.i18nText("configure.camera.not_offered", "This panel does not offer a camera. If no reason appears here, reload this page.");
    }
    return cfg.el("div", { class: "camera-unavailable", role: "status", text: text });
  }

  // What the panel's microphone is and what its own capture check found (the microphone family), so the
  // Voice card says why voice is quiet instead of vanishing or failing silently. Watched while the page is
  // visible on a panel with a microphone, so a mute switch pressed meanwhile shows within seconds.
  var voiceMicrophone = null, voiceMicrophoneWatch = null;
  function loadVoiceMicrophone() {
    if (voiceMicrophoneWatch) return;
    voiceMicrophoneWatch = window.PaneldTransport.subscribe("microphone", function (d, state) {
      if (state !== "known") return; // the card keeps what it last knew
      var changed = JSON.stringify(d) !== JSON.stringify(voiceMicrophone);
      voiceMicrophone = d;
      // A panel with no microphone has nothing to re-read.
      if (d && d.presence === "absent" && d.check !== "running") voiceMicrophoneWatch.close();
      if (changed) cfg.render();
    });
  }

  // True only when the panel does not offer voice at all.
  function voiceGroupUnavailable() {
    var voice = cfg.schema.filter(function (f) { return cfg.presentationGroup(f) === "Voice"; });
    return voice.length > 0 && voice.every(function (f) { return !f.available; });
  }

  // Why voice is not listening, or null when nothing needs saying.
  function voiceMicrophoneNode() {
    loadVoiceMicrophone();
    var status = voiceMicrophone, text = null;
    if (voiceGroupUnavailable()) {
      text = cfg.i18nText("configure.voice.microphone_absent", "This panel reports no microphone, or its device profile sets hardware.microphone to false, so voice is not offered.");
    } else if (status && status.muted === true) {
      text = cfg.i18nText("configure.voice.microphone_muted", "Microphone muted. The panel hears nothing until its microphone is unmuted.");
    } else if (status && status.check === "silent") {
      text = cfg.i18nText("configure.voice.microphone_silent", "The microphone recorded only silence when the panel checked it, so the panel is not listening. Try another audio source, or turn the voice assistant off and on to check again.");
    } else if (status && status.check === "no_audio") {
      text = cfg.i18nText("configure.voice.microphone_no_audio", "The microphone delivered no audio when the panel checked it, so the panel is not listening. Turn the voice assistant off and on to check again.");
    }
    return text ? cfg.el("div", { class: "camera-unavailable", role: "status", text: text }) : null;
  }

  function radioJoined() {
    return !!(cfg.radio && cfg.radio.attributes && cfg.radio.attributes.joined === true);
  }

  function requestJoin(btn) {
    if (!cfg.radio || !cfg.radio.router_enabled || radioJoined()) return;
    if (!confirm(cfg.i18nText("configure.zigbee.join_confirm", "Enable Permit join in Zigbee2MQTT or ZHA first.\n\nThis will request Repeater mode and begin a new 15-minute joining period. It will not reboot or restart the panel.\n\nPermit join is enabled — request join?"))) return;
    btn.disabled = true;
    window.PaneldTransport.request("radio.join")
      .then(function (r) {
        var body = r.result && typeof r.result === "object" ? r.result : {};
        if (r.outcome !== "applied") {
          var refused = new Error("join");
          refused.status = body.status || (r.outcome === "refused" ? r.code : "");
          throw refused;
        }
        return body;
      })
      .then(function () {
        cfg.joinCooldownUntil = Date.now() + 60000;
        cfg.radio.state = "starting";
        if (!cfg.radio.attributes) cfg.radio.attributes = {};
        cfg.radio.attributes.joined = null;
        cfg.render();
        pollRadio();
      })
      .catch(function (e) {
        btn.disabled = false;
        // Without a status the panel gave no answer, whichever way the transport reported it.
        alert(!e || !e.status ? cfg.i18nText("configure.zigbee.join_unanswered", "No answer came from the panel, so it may or may not have started joining. Check that it is on and connected, then try again.")
          : e.status === "disabled" ? cfg.i18nText("configure.zigbee.enable_first", "Turn on the Zigbee router switch first.")
          : cfg.i18nText("configure.zigbee.join_failed", "The panel did not start joining. Reload this page, then try again. Details: {error}", { error: e.status }));
      });
  }

  function zigbeeJoinRow() {
    if (!cfg.radio || !cfg.radio.present) return null;
    var joined = radioJoined();
    var enabled = cfg.radio.router_enabled === true;
    var coolingDown = Date.now() < cfg.joinCooldownUntil;
    var request = cfg.el("button", { class: "pbtn", type: "button", text: cfg.i18nText("configure.zigbee.request_join", "Request join") });
    request.disabled = !enabled || joined || coolingDown;
    request.title = joined ? cfg.i18nText("configure.zigbee.already_joined", "This Zigbee router is already joined.")
      : !enabled ? cfg.i18nText("configure.zigbee.enable_first", "Turn on the Zigbee router switch first.")
      : coolingDown ? cfg.i18nText("configure.zigbee.recent_request", "A join request was sent recently.")
      : cfg.i18nText("configure.zigbee.request_help", "Request Repeater mode while Permit join is enabled on your coordinator.");
    request.onclick = function () { requestJoin(request); };
    return cfg.el("div", { class: "frow", id: "cfg-zigbee_join" }, [
      cfg.el("div", { class: "flabel" }, [
        cfg.el("span", { text: cfg.i18nText("configure.zigbee.join_network", "Join Zigbee network") }),
        cfg.el("small", { text: cfg.i18nText("configure.zigbee.join_help", "Enable Permit join on your coordinator, then request Repeater mode.") }),
      ]),
      cfg.el("div", { class: "fctl" }, [request]),
    ]);
  }

  // Per-card maturity badges: [text, css-modifier]. Applied to the card heading by render().
  // The custom wake word guide, through the site's own redirect so the page can move.
  var WAKE_WORD_GUIDE_URL = "https://panel-assistant.io/go/custom-wake-words";

  function loadHomeDashboards() {
    if (cfg.haAuth.configured !== true) return;
    var request = ++cfg.homeDashboardRequest;
    cfg.homeDashboardFailed = false;
    window.PaneldTransport.request("config.home_dashboards").then(function (r) {
      if (r.outcome !== "applied") throw new Error(r.code || r.outcome);
      return r.result;
    }).then(function (body) {
      if (request !== cfg.homeDashboardRequest) return;
      var next = (body && body.items || []).map(function (dashboard) {
        return {
          path: String(dashboard && dashboard.path || "").trim(),
          title: String(dashboard && dashboard.title || "").trim(),
          icon: String(dashboard && dashboard.icon || "").trim(),
          group: String(dashboard && dashboard.group || "dashboard").trim(),
        };
      }).filter(function (dashboard) { return dashboard.path; });
      var nextDefault = {
        explicit: !!(body && body.default && body.default.explicit),
        path: String(body && body.default && body.default.path || "").trim(),
      };
      var nextQueried = !!(body && body.queried);
      var changed = next.length !== cfg.homeDashboardItems.length || next.some(function (dashboard, index) {
        var previous = cfg.homeDashboardItems[index];
        return !previous || dashboard.path !== previous.path || dashboard.title !== previous.title ||
          dashboard.icon !== previous.icon || dashboard.group !== previous.group;
      }) || nextDefault.explicit !== cfg.homeDashboardDefault.explicit || nextDefault.path !== cfg.homeDashboardDefault.path ||
        nextQueried !== cfg.homeDashboardQueried;
      cfg.homeDashboardFailed = !nextQueried;
      if (!changed && nextQueried) return;
      cfg.homeDashboardItems = next;
      cfg.homeDashboardDefault = nextDefault;
      cfg.homeDashboardQueried = nextQueried;
      cfg.render();
      cfg.configCardGeometryChanged();
    }).catch(function () {
      if (request !== cfg.homeDashboardRequest) return;
      cfg.homeDashboardFailed = true;
      cfg.render();
      cfg.configCardGeometryChanged();
    });
  }

  // Fetched once per Home Assistant connection; a 503 (no Home Assistant connection, or the coordinator
  // lane not wired up yet) is remembered as false rather than retried on every render, and the picker
  // degrades to the raw JSON textarea until the connection settings change (refreshDependents in
  // configure.js fetches it again).
  function loadVoicePipelines() {
    if (cfg.voicePipelinesCatalog !== null) return;
    var request = ++cfg.voicePipelinesRequest;
    cfg.voicePipelinesError = "";
    window.PaneldTransport.request("voice.pipelines").then(function (r) {
      if (r.outcome !== "applied") {
        if (request === cfg.voicePipelinesRequest) cfg.voicePipelinesError = r.result && r.result.error || "";
        throw new Error(r.code || r.outcome);
      }
      return r.result;
    }).then(function (body) {
      if (request !== cfg.voicePipelinesRequest) return;
      cfg.voicePipelinesCatalog = (body && Array.isArray(body.pipelines)) ? body.pipelines : [];
      cfg.render();
    }).catch(function () {
      if (request !== cfg.voicePipelinesRequest) return;
      cfg.voicePipelinesCatalog = false;
      cfg.render();
    });
  }

  // The wake-word list, the downloads and Panel Assistant's central record. A card with none loads them; a card
  // that has them asks again each time it is drawn, because Panel Assistant may change its central record while
  // the page is open and nothing else tells the page. One read runs at a time: a draw during a read marks it
  // stale, and one more read follows when it settles, so the card always ends on a read begun after its last
  // draw. Only the newest read issued is applied, and an answer that changes nothing draws nothing, so a redraw
  // never asks twice for the same state.
  var voiceWakeWordsInFlight = false, voiceWakeWordsStale = false;
  function loadVoiceWakeWords() {
    var held = cfg.voiceWakeWordsCatalog !== null;
    if (held && voiceWakeWordsInFlight) {
      voiceWakeWordsStale = true;
      return;
    }
    var request = ++cfg.voiceWakeWordsRequest;
    voiceWakeWordsInFlight = true;
    voiceWakeWordsStale = false;
    function settled() {
      voiceWakeWordsInFlight = false;
      if (!voiceWakeWordsStale) return;
      voiceWakeWordsStale = false;
      loadVoiceWakeWords();
    }
    window.PaneldTransport.request("voice.wake_words").then(function (r) {
      if (r.outcome !== "applied") throw new Error(r.code || r.outcome);
      return r.result;
    }).then(function (body) {
      if (request !== cfg.voiceWakeWordsRequest) return;
      var catalog = (body && Array.isArray(body.wake_words)) ? body.wake_words : [];
      var downloads = (body && Array.isArray(body.downloads)) ? body.downloads : [];
      var central = body && body.central && Array.isArray(body.central.wake_words) ? body.central : null;
      var before = JSON.stringify([cfg.voiceWakeWordsCatalog, cfg.voiceWakeWordDownloads || [], cfg.voiceCentral]);
      cfg.voiceWakeWordsCatalog = catalog;
      cfg.voiceWakeWordDownloads = downloads;
      cfg.voiceCentral = central;
      if (JSON.stringify([catalog, downloads, central]) === before) return settled();
      // The redraw asks again itself, a read begun after this draw.
      voiceWakeWordsInFlight = voiceWakeWordsStale = false;
      cfg.render();
    }).catch(function () {
      if (request !== cfg.voiceWakeWordsRequest) return;
      settled();
      // A failed refresh keeps what the card shows; only a card that had nothing says the list is unavailable.
      if (held) return;
      cfg.voiceWakeWordsCatalog = false;
      cfg.render();
    });
  }

  // A community wake word from the app's own pinned list, across the whole Voice card. The author and
  // licence of the one picked are shown before anything is fetched; the panel then checks the download
  // against its pinned SHA-256 and its own engine. Nothing is offered that the panel already holds; the
  // row stays while a status is showing, so the result of downloading the last offered model is seen.
  function voiceWakeWordDownloadRow() {
    var offered = (cfg.voiceWakeWordDownloads || []).filter(function (d) { return d && d.id && !d.installed; });
    var status = cfg.voiceWakeWordDownloadStatus ? cfg.el("small", { class: "voice-wake-word-download-status", text: cfg.voiceWakeWordDownloadStatus }) : null;
    var title = cfg.el("span", { text: cfg.i18nText("configure.voice.download_wake_word", "Download a community wake word") });
    if (!offered.length) {
      return status ? cfg.el("div", { class: "frow frow-action voice-wake-word-download" }, [cfg.el("div", { class: "flabel" }, [title, status])]) : null;
    }
    var picked = offered.find(function (d) { return d.id === cfg.voiceWakeWordDownloadPick; }) || offered[0];
    var select = cfg.el("select", { class: "voice-wake-word-download-pick", "aria-label": title.textContent });
    offered.forEach(function (d) {
      var op = cfg.el("option", { value: d.id, text: String(d.wake_word || d.id) });
      if (d.id === picked.id) op.selected = true;
      select.appendChild(op);
    });
    select.addEventListener("change", function () {
      cfg.voiceWakeWordDownloadPick = select.value;
      cfg.render();
    });
    var downloadButton = cfg.el("button", { type: "button", class: "pbtn", text: cfg.i18nText("configure.voice.download_button", "Download") });
    // A download can take a while; the flag outlives re-renders so the button cannot start a second one.
    downloadButton.disabled = cfg.voiceWakeWordDownloading;
    downloadButton.addEventListener("click", function () {
      if (cfg.voiceWakeWordDownloading) return;
      downloadVoiceWakeWord(picked);
    });
    return cfg.el("div", { class: "frow frow-action voice-wake-word-download" }, [
      cfg.el("div", { class: "flabel" }, [
        title,
        cfg.el("small", { text: cfg.i18nText("configure.voice.download_help", "Models trained and published by others. Check who made them and their licences before downloading.") }),
        cfg.el("small", { class: "voice-wake-word-download-terms" }, [
          cfg.el("span", { text: cfg.i18nText("configure.voice.download_author", "By {author}", { author: String(picked.author || "") }) + " · " }),
          cfg.el("a", {
            href: String(picked.license_url || ""), target: "_blank", rel: "noopener noreferrer",
            text: cfg.i18nText("configure.voice.download_license", "Licence: {license}", { license: String(picked.license || "") })
          }),
        ]),
        status,
      ]),
      cfg.el("div", { class: "fctl" }, [select, downloadButton]),
    ]);
  }

  // Asks the panel to fetch the picked model and shows what it said; a refused download changes nothing.
  function downloadVoiceWakeWord(entry) {
    var name = String(entry.wake_word || entry.id);
    var unanswered = cfg.i18nText("configure.voice.download_unanswered", "The panel did not confirm the download, so {wake_word} may still be installed. Reload this page in a minute and check the list of wake words.", { wake_word: name });
    cfg.voiceWakeWordDownloading = true;
    cfg.voiceWakeWordDownloadStatus = cfg.i18nText("configure.voice.downloading", "Downloading {wake_word}…", { wake_word: name });
    cfg.announce(cfg.voiceWakeWordDownloadStatus);
    cfg.render();
    window.PaneldTransport.request("voice.wake_words.set", { download: entry.id }).then(function (r) {
      cfg.voiceWakeWordDownloading = false;
      var body = r.result && typeof r.result === "object" ? r.result : {};
      cfg.voiceWakeWordDownloadStatus = r.outcome === "applied"
        ? cfg.i18nText("configure.voice.download_done", "Downloaded {wake_word}.", { wake_word: String(body.wake_word || body.id || "") })
        : !body.error ? unanswered
        : body.code === "incomplete" ? cfg.i18nText("configure.voice.download_incomplete", "The download of {wake_word} did not finish, so nothing was installed. Check this panel's internet connection, then select Download again.", { wake_word: name })
        : cfg.i18nText("configure.voice.download_failed", "{wake_word} was not installed, and the wake words on this panel are unchanged. Choose another one, or try again later. Reason: {reason}", { wake_word: name, reason: String(body.error) });
      cfg.announce(cfg.voiceWakeWordDownloadStatus);
      cfg.voiceWakeWordsCatalog = null;
      loadVoiceWakeWords();
    }).catch(function () {
      cfg.voiceWakeWordDownloading = false;
      cfg.voiceWakeWordDownloadStatus = unanswered;
      cfg.announce(cfg.voiceWakeWordDownloadStatus);
      cfg.render();
    });
  }

  // The import of a wake word the owner trained, across the whole Voice card: the microWakeWord .json
  // manifest and .tflite model are picked together, and the panel checks them with its own engine
  // before offering the word. The way to train one is one tap away.
  function voiceWakeWordImportRow() {
    var filesInput = cfg.el("input", { type: "file", multiple: "", accept: ".json,.tflite,application/json", "aria-label": cfg.i18nText("configure.voice.import_wake_word", "Import trained wake word") });
    var importButton = cfg.el("button", { type: "button", class: "pbtn", text: cfg.i18nText("configure.voice.import_button", "Import") });
    importButton.addEventListener("click", function () {
      var files = Array.prototype.slice.call(filesInput.files || []);
      var modelFile = files.find(function (file) { return /\.tflite$/i.test(file.name); });
      var manifestFile = files.find(function (file) { return /\.json$/i.test(file.name); });
      if (!manifestFile || !modelFile) {
        cfg.voiceWakeWordImportStatus = cfg.i18nText("configure.voice.import_choose_files", "Choose the .json manifest and the .tflite model first.");
        cfg.announce(cfg.voiceWakeWordImportStatus);
        cfg.render();
        return;
      }
      importButton.disabled = true;
      importVoiceWakeWord(manifestFile, modelFile);
    });
    return cfg.el("div", { class: "frow frow-action voice-wake-word-import" }, [
      cfg.el("div", { class: "flabel" }, [
        cfg.el("span", { text: cfg.i18nText("configure.voice.import_wake_word", "Import trained wake word") }),
        cfg.el("small", { text: cfg.i18nText("configure.voice.import_help", "Import a microWakeWord model you trained: its .json manifest and .tflite file.") }),
        // Opened in the Panel Assistant sidebar, an import goes to every panel (Panel Assistant's wake_words.py).
        cfg.EMBEDDED ? cfg.el("small", { class: "voice-wake-word-shared", text: cfg.i18nText("configure.voice.import_shared", "Panel Assistant also installs it on every other panel with a microphone.") }) : null,
        cfg.el("small", {}, [cfg.el("a", {
          class: "voice-wake-word-guide", href: WAKE_WORD_GUIDE_URL, target: "_blank", rel: "noopener noreferrer",
          text: cfg.i18nText("configure.voice.import_guide", "How to train your own wake word")
        })]),
        cfg.voiceWakeWordImportStatus ? cfg.el("small", { class: "voice-wake-word-import-status", text: cfg.voiceWakeWordImportStatus }) : null,
      ]),
      cfg.el("div", { class: "fctl" }, [filesInput, importButton]),
    ]);
  }

  // Reads the two files, sends them to the panel, and shows what the panel said. A model the panel's
  // engine refuses is not added, and one of the same name that was already there stays as it was.
  function importVoiceWakeWord(manifestFile, modelFile) {
    function failure(body) {
      if (!body.error) return cfg.i18nText("configure.voice.import_unanswered", "The panel did not confirm the import. Reload this page and check the list of wake words before importing again.");
      if (body.code === "name") return cfg.i18nText("configure.voice.import_name_refused", "This panel cannot use the name of the .tflite file, so nothing was added. Rename the file so that it starts with a letter from a to z and is not the name of a built-in wake word, then import it again.");
      if (body.code === "files" || body.error === "too-large") return cfg.i18nText("configure.voice.import_files_refused", "This panel cannot use these files, so nothing was added. Choose the .json manifest and .tflite model from the same microWakeWord training. Reason: {reason}", { reason: String(body.error) });
      return cfg.i18nText("configure.voice.import_failed", "This wake word was not added, and the ones on this panel are unchanged. Check the reason, then try the import again. Reason: {reason}", { reason: String(body.error) });
    }
    Promise.all([manifestFile.text(), modelFile.arrayBuffer()]).then(function (parts) {
      var bytes = new Uint8Array(parts[1]), binary = "";
      for (var i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
      return window.PaneldTransport.request("voice.wake_words.set", { name: modelFile.name, manifest: parts[0], model: btoa(binary) });
    }).then(function (r) {
      return { ok: r.outcome === "applied", body: r.result && typeof r.result === "object" ? r.result : {} };
    }).then(function (result) {
      cfg.voiceWakeWordImportStatus = result.ok
        ? cfg.i18nText("configure.voice.import_done", "Imported {wake_word}.", { wake_word: String(result.body.wake_word || result.body.id || "") })
        : failure(result.body);
      cfg.announce(cfg.voiceWakeWordImportStatus);
      cfg.voiceWakeWordsCatalog = null;
      loadVoiceWakeWords();
    }).catch(function () {
      cfg.voiceWakeWordImportStatus = failure({});
      cfg.announce(cfg.voiceWakeWordImportStatus);
      cfg.render();
    });
  }

  // ----- Central voice settings and the Voice card's wake-word rows -----
  // While Panel Assistant sets the wake words, their pipelines and the stop word for every panel, the card shows
  // them read only, with the way to change them; the panel's own picker, download and import rows are not offered.
  var ALL_PANELS_SETTINGS_PATH = "/panel-assistant/all/settings";
  // Panel Assistant's sidebar shows this page in a sandboxed frame, which may not navigate the top page. The sidebar
  // says, in the word it posts once the page is ready, whether it opens an All panels tab on request; the request
  // goes to that same parent, and only its answer, from the parent window itself, is believed.
  var OPEN_ALL_TYPE = "panel-assistant-open-all";
  var allPanelsOpener = false;
  if (window.parent !== window) window.addEventListener("message", function (event) {
    if (event.source === window.parent && event.data && event.data.type === "panel-assistant-moves" &&
        Array.isArray(event.data.opens) && event.data.opens.indexOf(OPEN_ALL_TYPE) >= 0) allPanelsOpener = true;
  });

  function wakeWordName(id) {
    var known = (Array.isArray(cfg.voiceWakeWordsCatalog) ? cfg.voiceWakeWordsCatalog : []).concat(cfg.voiceWakeWordDownloads || [])
      .filter(function (w) { return w && w.id === id && w.wake_word; })[0];
    if (known) return String(known.wake_word);
    var words = String(id).split("_").filter(Boolean);
    return words.map(function (w) { return w.charAt(0).toUpperCase() + w.slice(1); }).join(" ");
  }

  function wakeWordList(ids) {
    var names = ids.map(wakeWordName);
    try {
      return new Intl.ListFormat(document.documentElement.lang || undefined, { type: "conjunction" }).format(names);
    } catch (_) {
      return names.join(", ");
    }
  }

  // In Panel Assistant's sidebar the link asks the sidebar to open its All panels Settings tab in the same page; a
  // sidebar that cannot gets the link's own new tab, which the sandbox allows. On the panel's own page there is no
  // Panel Assistant to open, so it is plain text.
  function allPanelsLink() {
    var text = cfg.i18nText("configure.voice.central.change", "Change in All panels");
    if (!cfg.EMBEDDED) return cfg.el("span", { class: "voice-central-change", text: text });
    var link = cfg.el("a", { class: "voice-central-change", href: ALL_PANELS_SETTINGS_PATH, target: "_blank", rel: "noopener", text: text });
    link.addEventListener("click", function (event) {
      if (!allPanelsOpener || event.button || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
      event.preventDefault();
      window.parent.postMessage({ type: OPEN_ALL_TYPE, tab: "settings" }, location.origin);
    });
    return link;
  }

  function centralWakeWordsRow(central) {
    return cfg.el("div", { class: "frow voice-central-wake-words" }, [
      cfg.el("div", { class: "flabel" }, [
        cfg.el("span", { text: cfg.i18nText("configure.voice.central.wake_words", "Wake words") }),
        cfg.el("small", {}, [
          cfg.el("span", { class: "voice-central-names", text: wakeWordList(central.wake_words) + ". " }),
          cfg.el("span", { class: "fsum", text: cfg.i18nText("configure.voice.central.chosen", "Chosen for every panel.") + " " }),
          allPanelsLink(),
        ]),
      ]),
    ]);
  }

  function centralValueRow(label, value, className) {
    return cfg.el("div", { class: "frow " + className }, [
      cfg.el("div", { class: "flabel" }, [cfg.el("span", { text: label })]),
      cfg.el("div", { class: "fctl" }, [cfg.el("span", { class: "muted", text: value })]),
    ]);
  }

  // Which pipeline each central wake word starts, and the stop word, read only.
  function centralMapRows(central) {
    if (cfg.voicePipelinesCatalog === null) loadVoicePipelines();
    var catalog = Array.isArray(cfg.voicePipelinesCatalog) ? cfg.voicePipelinesCatalog : [];
    var rows = central.wake_words.map(function (id) {
      var pipelineId = central.pipelines && typeof central.pipelines[id] === "string" ? central.pipelines[id] : "";
      var pipeline = catalog.filter(function (p) { return p && p.id === pipelineId; })[0];
      var value = !pipelineId ? cfg.i18nText("configure.voice.preferred_pipeline", "Preferred pipeline")
        : pipeline && pipeline.name ? String(pipeline.name) : pipelineId;
      return centralValueRow(wakeWordName(id), value, "voice-central-pipeline");
    });
    rows.push(centralValueRow(
      cfg.i18nText("configure.voice.central.stop_word", "Stop word"),
      central.stop_word ? cfg.i18nText("configure.voice.central.on", "On") : cfg.i18nText("configure.voice.central.off", "Off"),
      "voice-central-stop-word"
    ));
    return rows;
  }

  // The Voice card's wake-word part, in order: the wake words (the picker, or Panel Assistant's words read only),
  // then in the advanced view the pipeline map (central) or the download and import rows (the panel's own), then
  // the microphone tuning while voice is on.
  function voiceWakeWordsNodes(f, showAdvanced) {
    if (cfg.voiceWakeWordsCatalog !== false) loadVoiceWakeWords();
    var central = cfg.voiceCentral;
    var nodes = [central ? centralWakeWordsRow(central) : cfg.settingRow(f)];
    if (showAdvanced && central) nodes = nodes.concat(centralMapRows(central));
    if (showAdvanced && !central && Array.isArray(cfg.voiceWakeWordsCatalog)) {
      var download = voiceWakeWordDownloadRow();
      if (download) nodes.push(download);
      nodes.push(voiceWakeWordImportRow());
    }
    if (cfg.values.voice_enabled === "true" && cfg.voiceTuningNodes) nodes = nodes.concat(cfg.voiceTuningNodes(showAdvanced));
    return nodes;
  }

  // ----- Wake clips (protocol section 29) -----
  // The setting is an end time. Its status rides on the microphone family the Voice card already watches; the
  // clips themselves live in Home Assistant, so only the sidebar's embedded page lists, plays or deletes them,
  // through ops Panel Assistant answers itself.
  var WAKE_CLIP_SPANS = { "1h": 3600000, "1d": 86400000, "7d": 604800000 };
  var wakeClipList = null, wakeClipLoading = false, wakeClipShown = 5;

  function wakeClipStatus() { return voiceMicrophone && voiceMicrophone.wake_clips ? voiceMicrophone.wake_clips : null; }
  function wakeClipsUntil() { var until = Number(cfg.values.voice_wake_clips_until) || 0; return until > Date.now() ? until : 0; }
  function wakeClipTime(ms) {
    return new Date(ms).toLocaleString(undefined, { weekday: "short", day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" });
  }
  function setWakeClipsUntil(value) {
    cfg.values.voice_wake_clips_until = String(value);
    cfg.localChange("voice_wake_clips_until");
    cfg.render();
  }

  function voiceWakeClipsControl(f) {
    var on = wakeClipsUntil() > 0;
    var options = on ? [
      ["on", cfg.i18nText("configure.voice.wake_clips.on", "On")],
      ["off", cfg.i18nText("configure.voice.wake_clips.stop", "Stop now")],
      ["1h", cfg.i18nText("configure.voice.wake_clips.hour_from_now", "For 1 hour from now")],
      ["1d", cfg.i18nText("configure.voice.wake_clips.day_from_now", "For 1 day from now")],
      ["7d", cfg.i18nText("configure.voice.wake_clips.week_from_now", "For 7 days from now")]
    ] : [
      ["off", cfg.i18nText("configure.voice.wake_clips.off", "Off")],
      ["1h", cfg.i18nText("configure.voice.wake_clips.hour", "For 1 hour")],
      ["1d", cfg.i18nText("configure.voice.wake_clips.day", "For 1 day")],
      ["7d", cfg.i18nText("configure.voice.wake_clips.week", "For 7 days")]
    ];
    var select = cfg.el("select");
    options.forEach(function (o) { select.appendChild(cfg.el("option", { value: o[0], text: o[1] })); });
    select.value = on ? "on" : "off";
    select.addEventListener("change", function () {
      if (select.value === "off") setWakeClipsUntil(0);
      else if (WAKE_CLIP_SPANS[select.value]) setWakeClipsUntil(Date.now() + WAKE_CLIP_SPANS[select.value]);
    });
    return select;
  }

  // The lines at the top of the Voice card, in every view, while clips are being kept.
  function voiceWakeClipsNotes() {
    var until = wakeClipsUntil(), status = wakeClipStatus();
    if (!until) return [];
    // Where the panel would refuse Stop, the line says where to stop instead: the setting's own row is Advanced.
    var locked = cfg.schema.some(function (f) { return f.key === "voice_wake_clips_until" && f.lockedForViewer; });
    var stop = locked ?
      cfg.el("span", { text: cfg.i18nText("configure.owner_only.change_elsewhere", "Change this on the panel itself, or on this panel's Configure page in Panel Assistant.") })
    : cfg.el("button", { type: "button", class: "pbtn", text: cfg.i18nText("configure.voice.wake_clips.stop_link", "Stop") });
    if (!locked) stop.addEventListener("click", function () { setWakeClipsUntil(0); });
    var notes = [cfg.el("div", { class: "camera-unavailable", role: "status" }, [
      cfg.el("span", { text: cfg.i18nText("configure.voice.wake_clips.keeping", "Until {time}, the sound of each wake word that starts a conversation is saved in Home Assistant.", { time: wakeClipTime(until) }) + " " }),
      stop
    ])];
    var paused = status && status.paused, text = null;
    if (paused === "queue_full") {
      text = cfg.i18nText("configure.voice.wake_clips.paused_full", "{count} clips are waiting on this panel, the most it holds, so saving is paused until Home Assistant collects them. If this lasts, check in Home Assistant that Panel Assistant is connected to this panel.", { count: String(status.queued) });
      if (status.last_handover) text += " " + cfg.i18nText("configure.voice.wake_clips.last_handover", "Home Assistant last collected a clip {time}.", { time: wakeClipTime(status.last_handover) });
    } else if (paused === "storage_pressure") {
      text = cfg.i18nText("configure.voice.wake_clips.paused_storage", "Clips are not being saved because the panel is short of storage. This does not stop voice control, and saving starts again by itself when there is enough space.");
    } else if (paused === "not_granted") {
      text = cfg.i18nText("configure.voice.wake_clips.paused_not_granted", "No clips are being saved, because Panel Assistant has not accepted them from this panel yet. Check in Home Assistant that Panel Assistant is up to date and connected to this panel; saving then starts by itself.");
    }
    if (text) notes.push(cfg.el("div", { class: "camera-unavailable", role: "status", text: text }));
    return notes;
  }

  function loadWakeClips() {
    if (wakeClipLoading) return;
    wakeClipLoading = true;
    // Panel Assistant pages at most 50 clips a read.
    window.PaneldTransport.request("voice.wake_clips.list", { limit: Math.min(wakeClipShown, 50) }).then(function (r) {
      var body = r.result && typeof r.result === "object" ? r.result : null;
      wakeClipList = r.outcome === "applied" && body && Array.isArray(body.clips) ? body
        : r.outcome === "refused" ? { refused: true, clips: [] } : { failed: true, clips: [] };
    }).catch(function () {
      wakeClipList = { failed: true, clips: [] };
    }).then(function () {
      wakeClipLoading = false;
      cfg.render();
    });
  }

  function wakeClipAction(op, args) {
    wakeClipMessage = "";
    return window.PaneldTransport.request(op, args).then(function (r) {
      if (r.outcome !== "applied") throw new Error(r.code || r.outcome);
      return r.result && typeof r.result === "object" ? r.result : {};
    });
  }

  function refreshWakeClips() { wakeClipList = null; loadWakeClips(); }

  var wakeClipMessage = "";
  function wakeClipFailed(text) { wakeClipMessage = text; cfg.render(); }
  function wakeClipGetFailed() { wakeClipFailed(cfg.i18nText("configure.voice.wake_clips.get_failed", "The clip could not be played or downloaded. Try again; if it keeps failing, reload this page.")); }
  function wakeClipDeleteFailed() { wakeClipFailed(cfg.i18nText("configure.voice.wake_clips.delete_failed", "Home Assistant did not confirm the deletion, so the clips may still be there. Reload this page and check the list.")); }

  function playWakeClip(id, button) {
    button.disabled = true;
    // Panel Assistant answers with a short-lived signed link, so the audio never rides a logged WebSocket frame.
    wakeClipAction("voice.wake_clips.get", { clip: id }).then(function (body) {
      if (!body.url) throw new Error("no link");
      var audio = new Audio(String(body.url));
      audio.onended = audio.onerror = function () { button.disabled = false; };
      return audio.play();
    }).catch(function () { button.disabled = false; wakeClipGetFailed(); });
  }

  // Under the Keep wake clips row: the clip list in Panel Assistant, the queue on the panel's own page.
  function voiceWakeClipsBlock() {
    var status = wakeClipStatus();
    if (!cfg.EMBEDDED) {
      var parts = [];
      if (status && status.queued > 0) parts.push(cfg.i18nText("configure.voice.wake_clips.waiting", "{count} waiting on this panel.", { count: String(status.queued) }));
      parts.push(cfg.i18nText("configure.voice.wake_clips.in_panel_assistant", "Play, download or delete clips on this panel's Configure page in Panel Assistant."));
      return cfg.el("div", { class: "frow adv" }, [cfg.el("div", { class: "flabel" }, [cfg.el("small", { class: "fsum", text: parts.join(" ") })])]);
    }
    if (!wakeClipList) { loadWakeClips(); return null; }
    if (wakeClipList.refused) return null; // A Panel Assistant that keeps no clips.
    if (wakeClipList.failed) return cfg.el("div", { class: "frow adv voice-wake-clips" }, [cfg.el("div", { class: "flabel" }, [
      cfg.el("small", { class: "fsum", role: "status", text: cfg.i18nText("configure.voice.wake_clips.list_failed", "The wake clips could not be read from Home Assistant. Reload this page to try again.") })])]);
    var clips = wakeClipList.clips, count = Number(wakeClipList.count) || clips.length;
    var box = cfg.el("div", { class: "frow adv voice-wake-clips" });
    var list = cfg.el("div", { class: "flabel" }, [
      cfg.el("span", { text: cfg.i18nText("configure.voice.wake_clips.title", "Wake clips") }),
      cfg.el("small", { class: "fsum", text: count ? cfg.i18nText("configure.voice.wake_clips.count", "{count} in Home Assistant", { count: String(count) })
        : cfg.i18nText("configure.voice.wake_clips.empty", "No clips yet. While Keep wake clips is on, one is saved each time the wake word starts a conversation.") })
    ]);
    if (wakeClipMessage) list.appendChild(cfg.el("small", { class: "fsum", role: "status", text: wakeClipMessage }));
    box.appendChild(list);
    clips.slice(0, wakeClipShown).forEach(function (c) {
      var play = cfg.el("button", { type: "button", class: "pbtn", text: cfg.i18nText("configure.voice.wake_clips.play", "Play") });
      play.addEventListener("click", function () { playWakeClip(c.clip, play); });
      var del = cfg.el("button", { type: "button", class: "pbtn", text: cfg.i18nText("configure.voice.wake_clips.delete", "Delete") });
      del.addEventListener("click", function () {
        del.disabled = true;
        wakeClipAction("voice.wake_clips.delete", { clips: [c.clip] }).then(refreshWakeClips, wakeClipDeleteFailed);
      });
      var detail = String(c.phrase || c.wake_word || "") + " · " + cfg.i18nText("configure.voice.wake_clips.score", "score {score}, needed {cutoff}", {
        score: Number(c.score || 0).toFixed(2), cutoff: Number(c.cutoff || 0).toFixed(2)
      }) + " · " + (c.command_followed ? cfg.i18nText("configure.voice.wake_clips.command", "a command followed")
        : cfg.i18nText("configure.voice.wake_clips.no_command", "nothing was said after it"));
      // Compact: Play and Delete stay beside the clip at phone width, as in the approved design.
      list.appendChild(cfg.el("div", { class: "frow frow-compact" }, [
        cfg.el("div", { class: "flabel" }, [cfg.el("span", { text: wakeClipTime(Date.parse(c.recorded_at)) }), cfg.el("small", { class: "fsum", text: detail })]),
        cfg.el("div", { class: "fctl" }, [play, del])
      ]));
    });
    // As many as the next read adds: at most 20 more, and never past the 50 a read returns.
    var older = Math.min(count - wakeClipShown, 20, 50 - wakeClipShown);
    if (older > 0) {
      var more = cfg.el("button", { type: "button", class: "cfg-more", text: cfg.i18nText("configure.voice.wake_clips.more", "Show {count} older clips", { count: String(older) }) });
      more.addEventListener("click", function () { wakeClipShown += older; refreshWakeClips(); });
      list.appendChild(more);
    }
    if (count) {
      var download = cfg.el("button", { type: "button", class: "pbtn", text: cfg.i18nText("configure.voice.wake_clips.download", "Download all") });
      download.addEventListener("click", function () {
        // A link click rather than window.open, which Safari blocks once the request has been awaited.
        wakeClipAction("voice.wake_clips.download", {}).then(function (body) {
          if (!body.url) throw new Error("no link");
          var link = cfg.el("a", { href: String(body.url), download: "wake-clips.zip" });
          document.body.appendChild(link); link.click(); link.remove();
        }).catch(wakeClipGetFailed);
      });
      var deleteAll = cfg.el("button", { type: "button", class: "pbtn", text: cfg.i18nText("configure.voice.wake_clips.delete_all", "Delete all") });
      deleteAll.addEventListener("click", function () {
        if (!window.confirm(cfg.i18nText("configure.voice.wake_clips.delete_all_confirm", "Delete all {count} wake clips of this panel from Home Assistant?", { count: String(count) }))) return;
        wakeClipAction("voice.wake_clips.delete", { all: true }).then(refreshWakeClips, function () { wakeClipDeleteFailed(); refreshWakeClips(); });
      });
      list.appendChild(cfg.el("div", { class: "frow frow-action" }, [
        cfg.el("div", { class: "flabel" }, [cfg.el("small", { class: "fsum", text: cfg.i18nText("configure.voice.wake_clips.download_help", "Each clip is the sound the wake word detector heard, before any gain. Downloads are WAV files with a list of times, wake words and scores.") })]),
        cfg.el("div", { class: "fctl" }, [download, deleteAll])
      ]));
    }
    return box;
  }

  // The end time under the row's label while clips are being kept.
  function voiceWakeClipsUntilNode() {
    var until = wakeClipsUntil();
    return until ? cfg.el("small", { text: cfg.i18nText("configure.voice.wake_clips.on_until", "On until {time}", { time: wakeClipTime(until) }) }) : null;
  }

  // ----- Gestures: this panel's own action for a gesture (gesture_overrides) -----
  // Panel Assistant sends every panel the All panels gesture map; this card holds only this panel's
  // exceptions. Each exception is its own Configure row (label, description, one native menu), the
  // "Set for this panel" row is the setting's own row, and the gestures that follow All panels sit behind
  // the card's cfg-more button.
  var GESTURE_TRIGGERS = ["edge_top", "edge_left", "edge_right", "two_left", "two_right", "two_up", "two_down",
    "two_double_tap", "hold_top_left", "hold_top_right", "hold_bottom_left", "hold_bottom_right", "wave"];

  function gesturesUnavailableText() {
    return cfg.i18nText("configure.gestures.unavailable", "The All panels gestures could not be read from this panel. Reload this page to try again.");
  }

  function loadGestures() {
    if (cfg.gesturesCatalog !== null) return;
    var request = ++cfg.gesturesRequest;
    window.PaneldTransport.request("config.gestures").then(function (r) {
      if (r.outcome !== "applied") throw new Error(r.code || r.outcome);
      return r.result;
    }).then(function (body) {
      if (request !== cfg.gesturesRequest) return;
      cfg.gesturesCatalog = body && typeof body === "object" ? body : false;
      cfg.render();
    }).catch(function () {
      if (request !== cfg.gesturesRequest) return;
      cfg.gesturesCatalog = false;
      cfg.announce(gesturesUnavailableText());
      cfg.render();
    });
  }

  function gestureCatalog() {
    return cfg.gesturesCatalog && typeof cfg.gesturesCatalog === "object" ? cfg.gesturesCatalog : null;
  }

  function gestureTriggerName(id) {
    var names = {
      edge_top: cfg.i18nText("configure.gestures.trigger.edge_top", "Top edge, pull down"),
      edge_left: cfg.i18nText("configure.gestures.trigger.edge_left", "Left edge, swipe in"),
      edge_right: cfg.i18nText("configure.gestures.trigger.edge_right", "Right edge, swipe in"),
      two_left: cfg.i18nText("configure.gestures.trigger.two_left", "Two fingers, swipe left"),
      two_right: cfg.i18nText("configure.gestures.trigger.two_right", "Two fingers, swipe right"),
      two_up: cfg.i18nText("configure.gestures.trigger.two_up", "Two fingers, swipe up"),
      two_down: cfg.i18nText("configure.gestures.trigger.two_down", "Two fingers, swipe down"),
      two_double_tap: cfg.i18nText("configure.gestures.trigger.two_double_tap", "Two fingers, double tap"),
      hold_top_left: cfg.i18nText("configure.gestures.trigger.hold_top_left", "Hold top-left corner"),
      hold_top_right: cfg.i18nText("configure.gestures.trigger.hold_top_right", "Hold top-right corner"),
      hold_bottom_left: cfg.i18nText("configure.gestures.trigger.hold_bottom_left", "Hold bottom-left corner"),
      hold_bottom_right: cfg.i18nText("configure.gestures.trigger.hold_bottom_right", "Hold bottom-right corner"),
      wave: cfg.i18nText("configure.gestures.trigger.wave", "Wave while dark")
    };
    return Object.prototype.hasOwnProperty.call(names, id) ? names[id] : id;
  }

  function gestureTriggerSummary(id) {
    var summaries = {
      edge_top: cfg.i18nText("configure.gestures.trigger_summary.edge_top", "Start within 24 dp of the top edge and pull down."),
      edge_left: cfg.i18nText("configure.gestures.trigger_summary.edge_left", "One finger from the left edge."),
      edge_right: cfg.i18nText("configure.gestures.trigger_summary.edge_right", "One finger from the right edge."),
      two_left: cfg.i18nText("configure.gestures.trigger_summary.two_left", "Anywhere on the dashboard."),
      two_right: cfg.i18nText("configure.gestures.trigger_summary.two_right", "Anywhere on the dashboard."),
      two_up: cfg.i18nText("configure.gestures.trigger_summary.two_up", "Anywhere on the dashboard."),
      two_down: cfg.i18nText("configure.gestures.trigger_summary.two_down", "Anywhere on the dashboard."),
      two_double_tap: cfg.i18nText("configure.gestures.trigger_summary.two_double_tap", "Anywhere on the dashboard."),
      hold_top_left: cfg.i18nText("configure.gestures.trigger_summary.hold_top_left", "About one second. Seven quick taps here still unlock the dashboard lock."),
      hold_top_right: cfg.i18nText("configure.gestures.trigger_summary.hold_top_right", "About one second."),
      hold_bottom_left: cfg.i18nText("configure.gestures.trigger_summary.hold_bottom_left", "About one second."),
      hold_bottom_right: cfg.i18nText("configure.gestures.trigger_summary.hold_bottom_right", "About one second."),
      wave: cfg.i18nText("configure.gestures.trigger_summary.wave", "A hand passed over the panel while the screen is off. Panels with a proximity sensor only.")
    };
    return Object.prototype.hasOwnProperty.call(summaries, id) ? summaries[id] : "";
  }

  // The action menu's groups, in the All panels card's order: [group id, label, [[value, text]]]. Targets
  // come from Home Assistant through the catalogue; without it only the fixed actions are offered.
  function gestureMenuGroups() {
    var targets = (gestureCatalog() || {}).targets || {};
    function listed(kind, prefix, template) {
      var list = Array.isArray(targets[kind]) ? targets[kind] : [];
      return list.filter(function (t) { return t && t.target; }).map(function (t) {
        return [prefix + ":" + String(t.target), template(String(t.name || t.target))];
      });
    }
    return [
      ["navigation", cfg.i18nText("configure.gestures.group.navigation", "Navigation"), [
        ["back", cfg.i18nText("configure.gestures.action.back", "Back")],
        ["next_view", cfg.i18nText("configure.gestures.action.next_view", "Next view")],
        ["previous_view", cfg.i18nText("configure.gestures.action.previous_view", "Previous view")],
        ["default_dashboard", cfg.i18nText("configure.gestures.action.default_dashboard", "Default dashboard")],
        ["reload", cfg.i18nText("configure.gestures.action.reload", "Reload the page")],
        ["search", cfg.i18nText("configure.gestures.action.search", "Quick search")]]],
      ["dashboards", cfg.i18nText("configure.gestures.group.dashboards", "Dashboards"), listed("dashboards", "dashboard", function (name) {
        return cfg.i18nText("configure.gestures.target.dashboard", "Open {name}", { name: name });
      })],
      ["screen", cfg.i18nText("configure.gestures.group.screen", "Screen"), [
        ["wake", cfg.i18nText("configure.gestures.action.wake", "Wake the screen")],
        ["screen_off", cfg.i18nText("configure.gestures.action.screen_off", "Turn the screen off")],
        ["screensaver", cfg.i18nText("configure.gestures.action.screensaver", "Start or stop the screensaver")],
        ["brightness_up", cfg.i18nText("configure.gestures.action.brightness_up", "Brightness up")],
        ["brightness_down", cfg.i18nText("configure.gestures.action.brightness_down", "Brightness down")]]],
      ["panel", cfg.i18nText("configure.gestures.group.panel", "Panel"), [
        ["navbar", cfg.i18nText("configure.gestures.action.navbar", "Show navigation bar")],
        ["settings", cfg.i18nText("configure.gestures.action.settings", "Open panel settings")],
        ["launcher", cfg.i18nText("configure.gestures.action.launcher", "App launcher")],
        ["lock", cfg.i18nText("configure.gestures.action.lock", "Lock or unlock the dashboard")],
        ["guide", cfg.i18nText("configure.gestures.action.guide", "Show the gesture guide")]]],
      ["cameras", cfg.i18nText("configure.gestures.group.cameras", "Cameras"), listed("cameras", "camera", function (name) {
        return cfg.i18nText("configure.gestures.target.camera", "Show {name}", { name: name });
      })],
      ["assist", cfg.i18nText("configure.gestures.group.assist", "Assist"), [
        ["assist", cfg.i18nText("configure.gestures.action.assist", "Start Assist")],
        ["assist_stop", cfg.i18nText("configure.gestures.action.assist_stop", "Stop Assist")]]],
      ["scripts", cfg.i18nText("configure.gestures.group.scripts", "Scripts"), listed("scripts", "script", function (name) {
        return cfg.i18nText("configure.gestures.target.script", "Run {name}", { name: name });
      })],
      ["automations", cfg.i18nText("configure.gestures.group.automations", "Automations"), listed("automations", "automation", function (name) {
        return cfg.i18nText("configure.gestures.target.automation", "Trigger {name}", { name: name });
      })],
      ["area", cfg.i18nText("configure.gestures.group.area", "This panel's area"), [
        ["area:lights_off", cfg.i18nText("configure.gestures.action.area_lights_off", "Lights off in this area")],
        ["area:lights_on", cfg.i18nText("configure.gestures.action.area_lights_on", "Lights on in this area")]]],
      ["home_assistant", cfg.i18nText("configure.gestures.group.home_assistant", "Home Assistant"), [
        ["event", cfg.i18nText("configure.gestures.action.event", "Send a gesture event")]]],
      ["media", cfg.i18nText("configure.gestures.group.media", "Media"), [
        ["play_pause", cfg.i18nText("configure.gestures.action.play_pause", "Play or pause this panel's media")]]]
    ];
  }

  var GESTURE_TARGET_GROUP = { dashboard: "dashboards", camera: "cameras", script: "scripts", automation: "automations" };

  // The groups with a bound value Home Assistant does not list kept under its own id, as the voice
  // pipeline picker keeps a pipeline Home Assistant no longer offers.
  function gestureMenuWith(value) {
    var groups = gestureMenuGroups();
    var known = value === "none" || value === "ignore" || groups.some(function (g) { return g[2].some(function (o) { return o[0] === value; }); });
    if (value && !known) {
      var kind = value.indexOf(":") > 0 ? value.slice(0, value.indexOf(":")) : "";
      var target = kind ? value.slice(kind.length + 1) : value;
      var catalogue = gestureCatalog();
      var queried = !!(catalogue && catalogue.targets && catalogue.targets.queried);
      var text = GESTURE_TARGET_GROUP[kind] && queried
        ? cfg.i18nText("configure.gestures.target_not_listed", "{target} · not in Home Assistant's list", { target: target })
        : value;
      var home = groups.filter(function (g) { return g[0] === GESTURE_TARGET_GROUP[kind]; })[0];
      if (home) home[2].push([value, text]);
      else groups.push(["", "", [[value, text]]]);
    }
    return groups;
  }

  // Off: this panel leaves the gesture to the dashboard. Nothing: this panel catches it and does nothing.
  function gestureActionName(value) {
    if (value === "none") return cfg.i18nText("configure.gestures.action.none", "Off");
    if (value === "ignore") return cfg.i18nText("configure.gestures.action.ignore", "Nothing");
    var found = null;
    gestureMenuWith(value).forEach(function (g) { g[2].forEach(function (o) { if (o[0] === value) found = o[1]; }); });
    return found || value;
  }

  function gesturePerformed(action) {
    if (action === "ignore") return true;
    var kind = action.split(":")[0];
    return (cfg.gestureActions || ["reload"]).indexOf(GESTURE_TARGET_GROUP[kind] ? kind + ":" : action) >= 0;
  }

  function gestureActionSelect(value, trigger) {
    var select = cfg.el("select", { class: "pkgsel" });
    select.appendChild(cfg.el("option", { value: "none", text: gestureActionName("none") }));
    // A wave takes no touch from the dashboard, so catching it to ignore it would be the same as Off.
    if (trigger !== "wave" || value === "ignore") select.appendChild(cfg.el("option", { value: "ignore", text: gestureActionName("ignore") }));
    gestureMenuWith(value).forEach(function (g) {
      if (!g[2].length) return;
      var parent = g[1] ? cfg.el("optgroup", { label: g[1] }) : select;
      g[2].forEach(function (o) {
        var offered = gesturePerformed(o[0]);
        if (!offered && o[0] !== value) return;
        var option = cfg.el("option", { value: o[0], text: o[1] });
        option.disabled = !offered;
        parent.appendChild(option);
      });
      if (parent !== select && parent.firstChild) select.appendChild(parent);
    });
    select.value = value;
    return select;
  }

  function gestureOverrides(f) {
    try {
      var parsed = JSON.parse(cfg.values[f.key] || "{}");
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) return parsed;
    } catch (_) {}
    return {};
  }

  // Triggers in the card's order. The wave is offered only on a panel with a proximity sensor; a trigger
  // this panel already overrides always keeps its row, so it can be reset.
  function gestureTriggers(map) {
    var catalogue = gestureCatalog();
    var list = catalogue && Array.isArray(catalogue.triggers) && catalogue.triggers.length ? catalogue.triggers.map(String) : GESTURE_TRIGGERS.slice();
    var proximity = !!(catalogue && catalogue.proximity === true);
    list = list.filter(function (t) { return t !== "wave" || proximity || Object.prototype.hasOwnProperty.call(map, t); });
    Object.keys(map).forEach(function (t) { if (list.indexOf(t) < 0 && GESTURE_TRIGGERS.indexOf(t) >= 0) list.push(t); });
    return list;
  }

  function gestureFleetValue(trigger) {
    var catalogue = gestureCatalog();
    var fleet = catalogue && catalogue.fleet && typeof catalogue.fleet === "object" ? catalogue.fleet[trigger] : null;
    return typeof fleet === "string" && fleet ? fleet : null;
  }

  // Writes the map in trigger order, keeping any key this card does not show.
  // Per trigger, how many times its choice changed on this page: a pending add owns its trigger only while
  // this has not moved since it was asked for (a later choice, add or Reset takes ownership away).
  var gestureEpochs = {};

  function gestureEpoch(trigger) { return gestureEpochs[trigger] || 0; }

  function writeGestureOverrides(f, map) {
    var before = gestureOverrides(f);
    GESTURE_TRIGGERS.concat(Object.keys(map), Object.keys(before)).forEach(function (t) {
      if (before[t] !== map[t]) gestureEpochs[t] = gestureEpoch(t) + 1;
    });
    var ordered = {};
    GESTURE_TRIGGERS.forEach(function (t) { if (Object.prototype.hasOwnProperty.call(map, t)) ordered[t] = map[t]; });
    Object.keys(map).forEach(function (t) { if (!Object.prototype.hasOwnProperty.call(ordered, t)) ordered[t] = map[t]; });
    cfg.values[f.key] = JSON.stringify(ordered);
    cfg.localChange(f.key);
    cfg.render();
  }

  // The setting's own control is the "Set for this panel" menu: the gestures with no override of their own.
  function gestureSetControl(f) {
    if (cfg.gesturesCatalog === null) loadGestures();
    var map = gestureOverrides(f);
    var select = cfg.el("select", { class: "pkgsel", id: "cfg-" + f.key + "-choose" });
    select.appendChild(cfg.el("option", { value: "", text: cfg.i18nText("configure.gestures.choose", "Choose…") }));
    gestureTriggers(map).forEach(function (t) {
      if (!Object.prototype.hasOwnProperty.call(map, t)) select.appendChild(cfg.el("option", { value: t, text: gestureTriggerName(t) }));
    });
    select.value = cfg.gestureAdding && !Object.prototype.hasOwnProperty.call(map, cfg.gestureAdding) ? cfg.gestureAdding : "";
    // Choosing a gesture shows how it is done and an Add button (gestureAddPreview); only Add writes.
    select.addEventListener("change", function () {
      cfg.gestureAdding = select.value || null;
      cfg.render();
    });
    return select;
  }

  function gestureAddPreview(f) {
    var trigger = cfg.gestureAdding;
    if (!trigger || Object.prototype.hasOwnProperty.call(gestureOverrides(f), trigger)) return null;
    var add = cfg.el("button", { class: "pbtn primary", type: "button", id: "cfg-" + f.key + "-add", text: cfg.i18nText("configure.gestures.add", "Add") });
    add.addEventListener("click", function () {
      // Both stay disabled until the add lands (its write renders the card again).
      add.disabled = true;
      var menu = document.getElementById("cfg-" + f.key + "-choose");
      if (menu) menu.disabled = true;
      cfg.gestureAdding = null;
      gestureAdd(f, trigger);
    });
    var text = cfg.el("div", {}, [cfg.el("p", { text: gestureTriggerSummary(trigger) }), add]);
    var drawing = window.PaneldGestureAnimation ? window.PaneldGestureAnimation.svg(document, trigger, gestureTriggerName(trigger)) : null;
    return cfg.el("div", { class: "gesture-preview", id: "cfg-" + f.key + "-preview" }, drawing ? [drawing, text] : [text]);
  }

  function gestureAdd(f, trigger) {
    // All panels may have changed since the page opened: start the new choice from what it says now.
    var request = ++cfg.gesturesRequest;
    // Reserve the trigger: a later Add, choice or Reset moves this on, and this Add then never writes.
    var epoch = gestureEpochs[trigger] = gestureEpoch(trigger) + 1;
    // The new choice starts from THIS read's answer only, never the shared cache: another read may
    // be pending or have failed meanwhile. Unread, it starts from Reload.
    var add = function (fleet) {
      var next = gestureOverrides(f);
      // Only an add still waiting for its trigger writes: once the trigger has a choice (an earlier add
      // landed, or the owner picked an action), a late answer must not overwrite it.
      if (gestureEpoch(trigger) !== epoch || Object.prototype.hasOwnProperty.call(next, trigger)) return;
      next[trigger] = typeof fleet === "string" && fleet && gesturePerformed(fleet) ? fleet : "reload";
      writeGestureOverrides(f, next);
    };
    window.PaneldTransport.request("config.gestures").then(function (r) {
      if (r.outcome !== "applied" || !r.result || typeof r.result !== "object") throw new Error(r.code || r.outcome);
      if (request === cfg.gesturesRequest) cfg.gesturesCatalog = r.result;
      var fleet = r.result.fleet && typeof r.result.fleet === "object" ? r.result.fleet[trigger] : null;
      return fleet;
    }).catch(function () {
      if (request === cfg.gesturesRequest) { cfg.gesturesCatalog = false; cfg.announce(gesturesUnavailableText()); }
      return null;
    }).then(add);
  }

  // A long action name is cut short by its menu, so the row shows it in full under the label.
  function gestureFullName(value) {
    var name = gestureActionName(value);
    return name.length > 20 ? cfg.el("small", { class: "gesture-full-name", text: name }) : null;
  }

  function gestureOverrideRow(f, trigger, map) {
    var value = String(map[trigger]);
    var name = gestureTriggerName(trigger);
    var pseudo = {
      key: f.key + "-" + trigger, label: name, summary: gestureTriggerSummary(trigger),
      help: cfg.i18nText("configure.gestures.help_ha", "Scripts, automations, area actions and the gesture event run in Home Assistant with this panel's name, area and the gesture, so one choice works in every room."),
      shortDescriptionUsefulInPopover: true, type: "STRING", picker: "gesture_action", tier: f.tier, available: true,
      labelLanguage: f.labelLanguage, summaryLanguage: f.labelLanguage,
      gestureField: f, gestureTrigger: trigger, gestureValue: value
    };
    var node = cfg.settingRow(pseudo);
    var status = cfg.el("small", { class: "cfg-row-message gesture-status" }, [
      cfg.el("span", { class: "pill dot", text: cfg.i18nText("configure.gestures.this_panel", "This panel") })
    ]);
    var fleet = gestureFleetValue(trigger);
    if (fleet) status.appendChild(document.createTextNode(cfg.i18nText("configure.gestures.all_panels_value", "All panels: {action}.", { action: gestureActionName(fleet) }) + " "));
    var reset = cfg.el("button", {
      class: "linkbtn", type: "button", id: "cfg-" + f.key + "-" + trigger + "-reset",
      "aria-label": cfg.i18nText("configure.gestures.reset_label", "Reset {gesture} to the All panels value", { gesture: name }),
      text: cfg.i18nText("configure.gestures.reset", "Reset")
    });
    reset.addEventListener("click", function () {
      var next = gestureOverrides(f);
      delete next[trigger];
      writeGestureOverrides(f, next);
    });
    status.appendChild(reset);
    var label = node.querySelector(".flabel");
    var full = gestureFullName(value);
    if (full) label.appendChild(full);
    if (value === "ignore") label.appendChild(cfg.el("small", { class: "fsum", text: cfg.i18nText("configure.gestures.ignore_note", "Caught and ignored: the dashboard does not see it.") }));
    label.appendChild(status);
    return node;
  }

  function gestureActionControl(f) {
    var select = gestureActionSelect(f.gestureValue, f.gestureTrigger);
    select.addEventListener("change", function () {
      var next = gestureOverrides(f.gestureField);
      next[f.gestureTrigger] = select.value;
      writeGestureOverrides(f.gestureField, next);
    });
    return select;
  }

  // Every node of the Gestures card for the gesture_overrides setting, in order.
  function gestureRows(f) {
    var map = gestureOverrides(f);
    var triggers = gestureTriggers(map);
    var nodes = triggers.filter(function (t) { return Object.prototype.hasOwnProperty.call(map, t); })
      .map(function (t) { return gestureOverrideRow(f, t, map); });
    var setRow = cfg.settingRow(Object.assign({}, f, {
      label: cfg.i18nText("configure.gestures.set", "Set for this panel"),
      summary: cfg.i18nText("configure.gestures.set_summary", "Choose a gesture to do something different here. Everything else follows All panels."),
      summaryLanguage: f.labelLanguage
    }));
    if (cfg.gesturesCatalog === false) {
      var unavailable = cfg.el("small", { class: "gesture-unavailable", text: gesturesUnavailableText() });
      var setLabel = setRow.querySelector(".flabel");
      setLabel.insertBefore(unavailable, setLabel.querySelector(".cfg-row-message"));
    }
    var preview = gestureAddPreview(f);
    if (preview) {
      // The chosen gesture's name fills the menu; on a phone the menu then goes under the label (info.css).
      setRow.classList.add("gesture-set");
      setRow.appendChild(preview);
    }
    nodes.push(setRow);
    if (!gestureCatalog()) return nodes;
    var followed = triggers.filter(function (t) {
      var fleet = gestureFleetValue(t);
      return !Object.prototype.hasOwnProperty.call(map, t) && fleet && fleet !== "none";
    });
    if (!followed.length) return nodes;
    var shown = cfg.gesturesShowFollowed === true;
    var listId = "cfg-" + f.key + "-followed";
    var more = cfg.el("button", {
      class: "cfg-more", type: "button", id: "cfg-" + f.key + "-more", "aria-expanded": shown ? "true" : "false", "aria-controls": listId,
      text: shown ? cfg.i18nText("configure.gestures.hide_followed", "Hide the gestures that follow All panels")
        : followed.length === 1 ? cfg.i18nText("configure.gestures.show_followed_one", "Show the 1 gesture that follows All panels")
        : cfg.i18nText("configure.gestures.show_followed", "Show the {count} gestures that follow All panels", { count: followed.length })
    });
    more.addEventListener("click", function () {
      cfg.gesturesShowFollowed = !cfg.gesturesShowFollowed;
      cfg.render();
      cfg.configCardGeometryChanged();
      var again = document.getElementById(more.id);
      if (again) { try { again.focus({ preventScroll: true }); } catch (_) { again.focus(); } }
    });
    nodes.push(more);
    if (shown) {
      nodes.push(cfg.el("ul", { class: "gesture-followed", id: listId }, followed.map(function (t) {
        return cfg.el("li", {}, [cfg.el("span", { text: gestureTriggerName(t) }), cfg.el("span", { text: gestureActionName(gestureFleetValue(t)) })]);
      })));
    }
    return nodes;
  }

  function showRadio(body) {
    cfg.radio = body && body.present ? body : null;
    cfg.render();
    cfg.configCardSourceReady("radio");
    cfg.configCardGeometryChanged();
    return cfg.radio;
  }

  function loadRadio() {
    return window.PaneldTransport.request("radio").then(function (r) { return showRadio(r.result); }).catch(function () {
      cfg.radio = null;
      cfg.render();
      cfg.configCardGeometryInvalid();
      return null;
    });
  }

  // Watch the radio until it has joined or the router is off; give up after the 15-minute join period.
  function pollRadio() {
    if (cfg.joinPollTimer) cfg.joinPollTimer.close();
    var watch = cfg.joinPollTimer = window.PaneldTransport.subscribe("radio", function (body, state) {
      if (state !== "known") return;
      showRadio(body);
      if (radioJoined() || !cfg.radio || !cfg.radio.router_enabled) watch.close();
    });
    setTimeout(function () { watch.close(); }, 15 * 60 * 1000);
  }

  function handleHaOAuthResult(status) {
      cfg.haOauthAuthorizationUrl = "";
      if (cfg.haOauthLinks) {
        cfg.haOauthLinks.hidden = true;
        var openLink = cfg.haOauthLinks.querySelector("a");
        if (openLink) openLink.removeAttribute("href");
      }
      if (status === "success") {
        cfg.homeDashboardRequest++;
        cfg.homeDashboardItems = [];
        cfg.homeDashboardDefault = { explicit: false, path: "" };
        cfg.homeDashboardQueried = false;
        cfg.haAuth = { configured: true, oauth: true };
        if (cfg.haOauthTargetUrl) cfg.values.ha_url = cfg.haOauthTargetUrl;
        // Browser sign-in supersedes any manually typed token still present in this form.
        cfg.values.ha_token = "";
        cfg.haOauthTargetUrl = "";
        cfg.autoSleepAreaGeneration++;
        cfg.autoSleepSourceUpdating = Object.create(null);
        cfg.invalidateAutoSleepData(true);
        cfg.autoSleepAssignedAreaName = "";
        cfg.autoSleepPrerequisiteRequest++;
        cfg.autoSleepPrerequisite = { eligible: false, phase: "checking", area_name: "" };
        cfg.render();
        cfg.scheduleAutoSleepPrerequisite();
        if (cfg.values.auto_sleep === "true") setTimeout(cfg.loadAutoSleepData, 0);
        loadHaUserStatus();
        loadHomeDashboards();
        document.getElementById("cfg-msg").textContent = cfg.i18nText("configure.oauth.configured", "Home Assistant configured.");
      } else {
        cfg.haOauthTargetUrl = "";
        setHaOauthStatus(cfg.i18nText("configure.oauth.not_completed", "Sign-in was not completed. Start again."));
        syncHaOAuthAvailability();
      }
  }



  cfg.handleHaOAuthResult = handleHaOAuthResult;
  cfg.syncHaOAuthAvailability = syncHaOAuthAvailability;
  cfg.loadHaUserStatus = loadHaUserStatus;
  cfg.haOAuthRow = haOAuthRow;
  cfg.loadCameraCapability = loadCameraCapability;
  cfg.cameraGroupUnavailable = cameraGroupUnavailable;
  cfg.cameraUnavailableNode = cameraUnavailableNode;
  cfg.voiceGroupUnavailable = voiceGroupUnavailable;
  cfg.voiceMicrophoneNode = voiceMicrophoneNode;
  cfg.zigbeeJoinRow = zigbeeJoinRow;
  cfg.loadHomeDashboards = loadHomeDashboards;
  cfg.loadVoicePipelines = loadVoicePipelines;
  cfg.loadVoiceWakeWords = loadVoiceWakeWords;
  cfg.voiceWakeWordImportRow = voiceWakeWordImportRow;
  cfg.voiceWakeWordsNodes = voiceWakeWordsNodes;
  cfg.voiceWakeClipsControl = voiceWakeClipsControl;
  cfg.voiceWakeClipsNotes = voiceWakeClipsNotes;
  cfg.voiceWakeClipsBlock = voiceWakeClipsBlock;
  cfg.voiceWakeClipsUntilNode = voiceWakeClipsUntilNode;
  cfg.voiceWakeWordDownloadRow = voiceWakeWordDownloadRow;
  cfg.loadRadio = loadRadio;
  cfg.loadGestures = loadGestures;
  cfg.gestureRows = gestureRows;
  cfg.gestureSetControl = gestureSetControl;
  cfg.gestureActionControl = gestureActionControl;
})(window.ConfigurePage);
