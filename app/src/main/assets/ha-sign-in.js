// Home Assistant's browser sign-in, started from the Configure row or from the button of a sign-in notice on any page.
(function () {
  "use strict";
  var t = window.HaI18n.t;
  var embedded = document.body.hasAttribute("data-embedded");

  // [reply] is the panel's answer to a start, or null when none came.
  function failureText(reply) {
    // A frame that was lost or timed out settles as failed with no body.
    if (!reply || (reply.outcome === "failed" && !reply.result)) {
      return t("configure.oauth.start_unanswered", "The panel did not answer, so sign-in has not started. Check that the panel is on and connected, then try again.");
    }
    var error = reply.result && reply.result.error;
    if (error === "invalid-ha-url") return t("configure.oauth.valid_url_first", "Enter a valid Home Assistant URL first.");
    if (error === "rest_api_off" || error === "ha-binding-owner-required") {
      return t("configure.oauth.start_elsewhere", "Sign-in cannot start from this page while the REST API is off. Sign in on the panel's own screen, under Configure → Home Assistant connection.");
    }
    return t("configure.oauth.start_failed", "Sign-in could not start. Try again, or sign in on the panel.");
  }

  // A completed sign-in ends in another tab, and in the sidebar the callback cannot reach this page, so ask the panel.
  var watch = null;
  function removeNoticesOnceSignedIn() {
    if (watch) return;
    watch = window.PaneldTransport.subscribe("setup", function (body, state) {
      var account = state === "known" && body && body["ha.oauth.status"];
      if (!watch || !account || account.phase !== "connected") return;
      stopWatching();
      Array.prototype.forEach.call(document.querySelectorAll("[data-ha-sign-in]"), function (button) {
        button.closest(".notice").remove();
      });
    });
    setTimeout(stopWatching, 15 * 60 * 1000);
  }
  function stopWatching() {
    if (watch) watch.close();
    watch = null;
  }

  // Starts a sign-in at [address], a Home Assistant URL or a promise of one. [view] shows its progress:
  // status(text), and link(url) with the sign-in page's address or "" while there is none.
  function start(address, view) {
    // Reserve the tab during the click: the relay's asynchronous answer has no user activation.
    // The sign-in tab never needs access to this page or its Home Assistant parent.
    var signInWindow = null;
    try {
      if (!embedded) signInWindow = window.open("", "_blank");
      if (signInWindow) signInWindow.opener = null;
    } catch (_) {
      if (signInWindow) signInWindow.close();
      signInWindow = null;
    }
    view.link("");
    view.status(t("configure.oauth.starting", "Starting sign-in…"));
    var locale = window.HaI18n && typeof window.HaI18n.locale === "string"
      ? window.HaI18n.locale : (document.documentElement.lang || "en");
    var answer = null;
    return Promise.resolve(address).then(function (haUrl) {
      return window.PaneldTransport.request("ha.oauth.start", {
        ha_url: haUrl,
        ui_locale: locale,
        return_surface: "configure",
        preserve_explicit_english: new URLSearchParams(location.search).has("lang") && locale === "en" ? "1" : "0"
      });
    }).then(function (reply) {
      answer = reply;
      var body = reply.result && typeof reply.result === "object" ? reply.result : {};
      if (reply.outcome !== "applied" || !body.authorization_url) throw new Error("not started");
      view.status("");
      view.link(body.authorization_url);
      if (signInWindow && !signInWindow.closed) signInWindow.location.replace(body.authorization_url);
      removeNoticesOnceSignedIn();
    }).catch(function () {
      if (signInWindow && !signInWindow.closed) signInWindow.close();
      view.status(failureText(answer));
    });
  }

  document.addEventListener("click", function (event) {
    var button = event.target.closest && event.target.closest("[data-ha-sign-in]");
    if (!button) return;
    var status = button.parentNode.querySelector("[role=status]"), link = button.parentNode.querySelector("a");
    // Once loaded, Configure may hold an address newer than the one stored; otherwise the panel is asked for it.
    var configure = window.ConfigurePage;
    var address = configure && configure.schema.length ? configure.claimHaOAuthTarget()
      : window.PaneldTransport.request("config.values").then(function (reply) { return reply.result.settings.ha_url; });
    button.disabled = true;
    start(address, {
      status: function (text) { status.textContent = text; },
      link: function (url) { if (url) link.href = url; link.hidden = !url; }
    }).then(function () { button.disabled = false; });
  });

  window.HaSignIn = { start: start };
})();
