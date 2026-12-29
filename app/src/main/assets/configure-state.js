// Shared Configure state, localization and DOM helpers. Load first.
window.ConfigurePage = {};
(function (cfg) {
  "use strict";
  // Basic is the default view: each card shows its BASIC rows and offers its own advanced rows.
  cfg.schema = [];
  cfg.values = {};
  cfg.expose = {};
  cfg.haAuth = {};
  cfg.applyPending = {};
  cfg.applyStalled = {};
  // Settings the dashboard on screen does not show yet (the panel's renderer_pending), as a key set.
  cfg.rendererPending = {};
  // Panel Assistant's central settings as the panel reports them, one block per group (renderer_central,
  // system_central, bluetooth_central): null with none. [CENTRAL_GROUPS] names each block's state field and the Reset that clears one
  // of its keys from the panel's own set.
  cfg.rendererCentral = null;
  cfg.systemCentral = null;
  cfg.bluetoothCentral = null;
  cfg.assistCentral = null;
  cfg.behaviourCentral = null;
  cfg.CENTRAL_GROUPS = [
    { state: "rendererCentral", status: "renderer_central", clear: "renderer_own_clear" },
    { state: "systemCentral", status: "system_central", clear: "system_own_clear" },
    { state: "bluetoothCentral", status: "bluetooth_central", clear: "bluetooth_own_clear" },
    { state: "assistCentral", status: "assist_central", clear: "assist_own_clear" },
    { state: "behaviourCentral", status: "behaviour_central", clear: "behaviour_own_clear" }
  ];
  // The panel's state as last read or pushed; the form shows it for every key it is not holding.
  cfg.panel = {};
  cfg.panelExpose = {};
  // Per-row outcome of the last change ("Not saved: …"), until the row is changed again.
  cfg.rowMessages = Object.create(null);
  cfg.advanced = false;
  cfg.configDiscoveryRequest = 0;
  cfg.schemaLanguageRequest = 0;
  cfg.apps = [];
  cfg.rendererChoices = [];
  cfg.radio = null;
  cfg.joinCooldownUntil = 0;
  cfg.joinPollTimer = null;
  cfg.hashJumpUntil = 0;
  // Viewer-local presentation state. None of it is a setting, so none of it is sent to the panel.
  cfg.descriptions = true;
  cfg.revealedGroups = Object.create(null);
  cfg.linkedKey = null; // the setting a followed link names: drawn even while another setting makes it moot
  cfg.filterText = "";
  cfg.CONFIG_VIEW_STORAGE_KEY = "ha-paneld.configure.view.v1";
  cfg.haSourceItems = [];
  // The panel's newest answer covering the chosen light sensor, whether the picker or the page asked.
  cfg.chosenSourceItems = [];
  cfg.homeDashboardItems = [];
  cfg.homeDashboardRequest = 0;
  cfg.homeDashboardQueried = false;
  cfg.homeDashboardFailed = false;
  // Assist pipeline catalogue for the voice_pipelines picker. null = not fetched yet, false = the
  // endpoint returned an error/503 (degrade to the raw JSON textarea), an array = the fetched catalogue.
  cfg.voicePipelinesCatalog = null;
  cfg.voicePipelinesRequest = 0;
  // The wake words this panel holds, bundled and imported, for the voice_wake_words picker; same
  // null / false / list convention as the pipeline catalogue.
  cfg.voiceWakeWordsCatalog = null;
  cfg.voiceWakeWordsRequest = 0;
  cfg.voiceWakeWordImportStatus = "";
  // Panel Assistant's central voice record from the same response: {wake_words, pipelines, stop_word, missing},
  // or null while the panel uses its own wake words, pipelines and stop word.
  cfg.voiceCentral = null;
  // The gesture catalogue for the gesture_overrides card (GET config/gestures): the triggers, the All panels
  // actions and Home Assistant's targets. Same null / false / object convention as the pipeline catalogue.
  cfg.gesturesCatalog = null;
  cfg.gesturesRequest = 0;
  // Whether the card lists the gestures that follow All panels. Viewer-local, never sent.
  cfg.gesturesShowFollowed = false;
  // The gesture chosen under "Set for this panel", shown with its drawing and an Add button until added.
  cfg.gestureAdding = null;
  // The community models the panel offers for download, from the same response, and the one picked.
  cfg.voiceWakeWordDownloads = [];
  cfg.voiceWakeWordDownloadPick = "";
  cfg.voiceWakeWordDownloadStatus = "";
  cfg.voiceWakeWordDownloading = false;
  // A per-load, owner-safe seed supplied by the config response. The endpoint is still fetched every
  // render so a failed query, credential change or Home Assistant area edit can recover immediately.
  cfg.haAreaSeed = null;
  cfg.haAreaSeedGeneration = 0;
  cfg.haAreaCatalogRequest = 0;
  cfg.haAreaUserOverride = false;
  cfg.homeDashboardDefault = { explicit: false, path: "" };
  // Sentinel for the "Custom…" option. Not a reachable path: a real dashboard root must match
  // ^[a-z0-9][a-z0-9_-]*$, which no leading underscore can satisfy, so it can never collide.
  cfg.CUSTOM_DASHBOARD = "__custom__";
  // A fast client-side reject for the shapes that can never address a dashboard (a URL, a protocol-
  // relative host, a traversal, whitespace). It is deliberately NOT the authority — SettingsRegistry's
  // home_dashboard validator is, running the same rule the renderer admits routes with — so this only
  // has to be tight enough to catch a typo before the round trip, never to be trusted.
  //
  // Evaluated through new RegExp, never as an HTML `pattern` attribute: current Chromium compiles
  // `pattern` with the `v` flag, where the unescaped `/` and `?` in `[^/?#\s]` are invalid, and a
  // browser that cannot parse a pattern silently IGNORES the constraint. That made this check inert on
  // Configure while the wizard's identical expression worked, and no string-comparing contract test
  // could see the difference. A trailing slash is accepted because the server canonicalizes `/alpha/`
  // to `/alpha`; the client must never refuse what the authority would accept.
  var DASHBOARD_PATH_PATTERN = "\\s*/?[a-z0-9][a-z0-9_-]*(?:/[^/?#]*)*(?:\\?[^#]*)?(?:#.*)?\\s*";
  function wellFormedDashboardPath(path) {
    return new RegExp("^(?:" + DASHBOARD_PATH_PATTERN + ")$").test(String(path || ""));
  }
  // The dashboard root a path belongs to (/alpha/view?k=1 → /alpha), or "" when it has none.
  function dashboardRootOf(path) {
    var route = String(path || "").trim().split("?")[0].split("#")[0];
    var first = route.split("/").filter(function (s) { return s !== ""; })[0] || "";
    return /^[a-z0-9][a-z0-9_-]*$/.test(first) ? "/" + first : "";
  }
  cfg.haPickerCleanups = [];
  cfg.haPickerCleanup = function () {
    cfg.haPickerCleanups.splice(0).forEach(function (cleanup) { cleanup(); });
  };
  cfg.autoBrightStatus = null;
  cfg.autoBrightHistory = null;
  cfg.autoBrightLoading = false;
  cfg.autoBrightMessage = "";
  cfg.autoBrightFailure = "";
  cfg.autoBrightHistoryTimer = null;
  cfg.autoBrightRefreshTimer = null;
  cfg.autoBrightTransitionTimer = null;
  cfg.autoBrightRequest = 0;
  cfg.autoBrightSourceTransition = false;
  cfg.autoBrightTransitionAttempts = 0;
  cfg.autoBrightTransitionSource = "";
  cfg.AUTO_BRIGHTNESS_REFRESH_MS = 5 * 60 * 1000;
  cfg.AUTO_BRIGHTNESS_TRANSITION_POLL_MS = 1000;
  cfg.AUTO_BRIGHTNESS_TRANSITION_MAX_ATTEMPTS = 10;
  cfg.autoSleepStatus = null;
  cfg.autoSleepLoading = false;
  cfg.autoSleepRequest = 0;
  cfg.autoSleepHistory = null;
  cfg.autoSleepHistoryCurrent = false;
  cfg.autoSleepHistoryLoading = false;
  cfg.autoSleepHistoryError = "";
  cfg.autoSleepSourceError = "";
  cfg.autoSleepHistoryRequest = 0;
  cfg.autoSleepHistoryHours = 24;
  cfg.autoSleepSourceUpdating = Object.create(null);
  cfg.autoSleepHistoryWaiting = false;
  cfg.autoSleepHistoryReadyTimer = null;
  cfg.autoSleepReadinessDelayMs = 1000;
  cfg.autoSleepHistoryRetryDelayMs = 5000;
  cfg.autoSleepPrerequisite = { eligible: false, phase: "checking", area_name: "" };
  cfg.autoSleepPrerequisiteRequest = 0;
  cfg.autoSleepPrerequisiteTimer = null;
  cfg.autoSleepAssignedAreaName = "";
  cfg.autoSleepAreaGeneration = 0;
  cfg.haOauthButton = null;
  cfg.haOauthStatus = null;
  cfg.haOauthLinks = null;
  cfg.haOauthEnterUrl = null;
  cfg.haOauthAuthorizationUrl = "";
  cfg.haOauthTargetUrl = "";
  cfg.haUserStatus = { phase: "unknown" };
  cfg.haUserStatusRequest = 0;
  var UI_LANGUAGE_LABELS = {
    "auto": "Automatic", "en": "English", "de": "Deutsch", "fr": "Français",
    "it": "Italiano", "es": "Español", "zh-Hans": "简体中文",
    "nl": "Nederlands", "pl": "Polski", "uk": "Українська", "cs": "Čeština", "pt-BR": "Português (Brasil)",
    "sv": "Svenska", "da": "Dansk", "pt-PT": "Português (Portugal)", "nb": "Norsk bokmål",
    "ro": "Română", "hu": "Magyar", "zh-Hant": "繁體中文", "fi": "Suomi"
  };
  var i18nText = window.HaI18n.t;

  function localizedPlaceholder(value) {
    if (value === "auto") return i18nText("configure.option.auto", "auto");
    if (value === "Auto-detect") return i18nText("configure.package.auto_detect", "Auto-detect");
    return value;
  }
  // Option values are API/storage vocabulary and stay in option.value; the schema carries each one's
  // display label, which is the value itself when no label record exists.
  function localizedEnumOption(field, wireValue, index) {
    var fieldKey = field.key;
    if (fieldKey === "ui_language" && Object.prototype.hasOwnProperty.call(UI_LANGUAGE_LABELS, wireValue)) {
      return wireValue === "auto"
        ? i18nText("configure.language.automatic", "Automatic")
        : UI_LANGUAGE_LABELS[wireValue];
    }
    var label = Array.isArray(field.optionLabels) ? field.optionLabels[index] : null;
    return typeof label === "string" ? label : String(wireValue);
  }

  function validLanguageTag(value) {
    return typeof value === "string" && value.length <= 63 &&
      /^[A-Za-z0-9]{1,8}(?:[-_][A-Za-z0-9]{1,8})*$/.test(value);
  }

  // Keep HA's syntactically valid selectedLanguage value intact even when this release cannot render
  // it. Only an admitted locale is an override: an unsupported stored tag must not suppress the
  // connected HA user's later, supported language signal.
  function admittedBrowserLanguage(value) {
    if (!validLanguageTag(value)) return false;
    var lower = value.replace(/_/g, "-").toLowerCase();
    var admitted = Object.keys(UI_LANGUAGE_LABELS).filter(function (locale) { return locale !== "auto"; });
    if (admitted.some(function (locale) {
      var candidate = locale.toLowerCase();
      return lower === candidate || lower.indexOf(candidate + "-") === 0;
    })) return true;
    return lower === "pt" || lower === "no" || lower === "no-no" || lower === "zh" ||
      /^zh-(cn|sg|tw|hk|mo)(-|$)/.test(lower);
  }

  // Embedded in Panel Assistant's sidebar the page shares Home Assistant's origin, where selectedLanguage
  // is Home Assistant's own language setting: never read or write it there. The sidebar sends the
  // Home Assistant user's language with every request instead.
  cfg.EMBEDDED = !!(document.body && document.body.hasAttribute("data-embedded"));

  function storeBrowserLanguage(value) {
    if (cfg.EMBEDDED) return;
    try {
      if (value) window.localStorage.setItem("selectedLanguage", JSON.stringify(value));
      else window.localStorage.removeItem("selectedLanguage");
    } catch (_) {}
  }

  function stripLanguageQuery() {
    if (!window.history || !window.history.replaceState) return;
    var params = new URLSearchParams(window.location.search);
    if (!params.has("lang")) return;
    params.delete("lang");
    var query = params.toString();
    window.history.replaceState(null, "", window.location.pathname + (query ? "?" + query : "") + window.location.hash);
  }

  function localizedPageHref(path) {
    var locale = window.HaI18n && typeof window.HaI18n.locale === "string" ? window.HaI18n.locale : "";
    if (!validLanguageTag(locale) || locale.toLowerCase() === "en") return path;
    var fragmentAt = path.indexOf("#");
    var address = fragmentAt < 0 ? path : path.slice(0, fragmentAt);
    var fragment = fragmentAt < 0 ? "" : path.slice(fragmentAt);
    return address + (address.indexOf("?") < 0 ? "?" : "&") + "lang=" + encodeURIComponent(locale) + fragment;
  }

  // HA uses this JSON-encoded localStorage key for its own browser language choice. The same shape
  // gives Configure a durable browser override without inventing another client-side authority.
  function browserLanguageChoice() {
    var query = new URLSearchParams(window.location.search).get("lang");
    if (query && query.toLowerCase() === "auto") {
      storeBrowserLanguage("");
      stripLanguageQuery();
      return "";
    }
    if (validLanguageTag(query)) {
      storeBrowserLanguage(query);
      return query;
    }
    if (cfg.EMBEDDED) return "";
    try {
      var stored = JSON.parse(window.localStorage.getItem("selectedLanguage") || "null");
      return validLanguageTag(stored) ? stored : "";
    } catch (_) { return ""; }
  }

  function configSchemaArgs(haLanguage) {
    var args = {};
    var explicit = browserLanguageChoice();
    if (explicit) args.lang = explicit;
    if (validLanguageTag(haLanguage)) args.ha_lang = haLanguage;
    return args;
  }

  // The Configure selector is the explicit panel setting. Once the panel has it, an older browser/query
  // override must not continue to outrank the value the user just chose, so the document is recreated
  // and every localized field is fetched under the resulting precedence.
  function reloadForSavedUiLanguage() {
    storeBrowserLanguage("");
    stripLanguageQuery();
    if (window.KeepFocus) window.KeepFocus.afterReload("#cfg-ui_language select");
    window.location.reload();
  }

  function reloadSchemaForHaLanguage() {
    if (cfg.values.ui_language !== "auto" || admittedBrowserLanguage(browserLanguageChoice()) ||
        cfg.haUserStatus.phase !== "connected" || !validLanguageTag(cfg.haUserStatus.language)) return;
    var request = ++cfg.schemaLanguageRequest;
    window.PaneldTransport.request("config.schema", configSchemaArgs(cfg.haUserStatus.language))
      .then(function (reply) {
        return reply.result;
      })
      .then(function (nextSchema) {
        if (request !== cfg.schemaLanguageRequest || !Array.isArray(nextSchema)) return;
        cfg.schema = nextSchema;
        cfg.renderWhenIdle();
      })
      .catch(function () {});
  }
  function el(tag, attrs, kids) {
    var e = document.createElement(tag);
    attrs = attrs || {};
    for (var k in attrs) {
      if (k === "class") e.className = attrs[k];
      else if (k === "text") e.textContent = attrs[k];
      else if (k === "html") e.innerHTML = attrs[k];
      else e.setAttribute(k, attrs[k]);
    }
    (kids || []).forEach(function (c) { if (c) e.appendChild(c); });
    return e;
  }

  // Says a result aloud through the page's one live region: a rebuilt card's own text is not announced.
  // Cleared first, so a message identical to the last one is announced again.
  function announce(message) {
    var live = document.getElementById("cfg-msg");
    live.textContent = "";
    setTimeout(function () { live.textContent = message; }, 50);
  }

  cfg.wellFormedDashboardPath = wellFormedDashboardPath;
  cfg.dashboardRootOf = dashboardRootOf;
  cfg.i18nText = i18nText;
  cfg.localizedPlaceholder = localizedPlaceholder;
  cfg.localizedEnumOption = localizedEnumOption;
  cfg.localizedPageHref = localizedPageHref;
  cfg.configSchemaArgs = configSchemaArgs;
  cfg.reloadForSavedUiLanguage = reloadForSavedUiLanguage;
  cfg.reloadSchemaForHaLanguage = reloadSchemaForHaLanguage;
  cfg.el = el;
  cfg.announce = announce;
})(window.ConfigurePage);
