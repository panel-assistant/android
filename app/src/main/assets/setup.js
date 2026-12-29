/* Guided setup (/setup): renders ONE step at a time from GET setup — the same authority the
 * panel itself reads, so the browser and the panel can never disagree about what comes next.
 *
 * Rules that keep this file safe and honest:
 *  - It NEVER reads GET config. That endpoint blanks secrets, and a POST assembled from its
 *    output has previously wiped a panel's credentials. Everything posted here was typed on this page
 *    (or accepted from the read-only discovery endpoint into a visibly editable field), and passwords
 *    are never pre-filled.
 *  - A 200 from POST config means "saved", not "working": after a save the page re-reads the
 *    journey and shows what the panel actually reports, never an assumed success.
 *  - While saving or verifying, the step's fields are disabled (a native <fieldset> disable), because
 *    the alternative is a user editing other values mid-validation and losing track of what applied.
 *    The escape link to full settings stays live; the wizard never traps.
 */
(function () {
  "use strict";

  var stepHost = document.getElementById("wiz-step");
  var dotsHost = document.getElementById("wiz-dots");

  var journey = null;        // last GET setup body
  var typed = {};            // values the user has touched THIS page-load; the only POST source
  var discovery = null;      // one-shot config/discovery result (read-only suggestions)
  var renderedKey = "";      // what the current DOM was built for — rebuild only on real change
  var journeyFeed = null;

  var i18nText = window.HaI18n.t;

  function requestedLocale() {
    return window.HaI18n && typeof window.HaI18n.locale === "string"
      ? window.HaI18n.locale : (document.documentElement.lang || "en");
  }

  function localizedNumber(value) {
    try { return Number(value).toLocaleString(requestedLocale()); }
    catch (_) { return Number(value).toLocaleString(); }
  }

  /* Authored links stay in the request locale. Opaque external OAuth and discovered URLs never pass
   * through this helper. Fragment-only links already retain the current query by browser semantics. */
  function internalHref(path) {
    var params = new URLSearchParams(location.search);
    var supported = (window.HaI18n && window.HaI18n.locales) || [];
    if (!params.has("lang") && !params.has("ha_lang")) return path;
    var lang = requestedLocale();
    if (supported.indexOf(lang) === -1) return path;
    var url = new URL(path, document.baseURI);
    if (url.origin !== location.origin) return path;
    url.searchParams.set("lang", lang);
    // Keep authored links base-relative, as the server renders them.
    var base = new URL(".", document.baseURI).href;
    if (url.href.indexOf(base) !== 0) return url.href;
    var relative = url.href.slice(base.length);
    return /^[?#]/.test(relative) || relative === "" ? "./" + relative : relative;
  }

  // The step is a live region, and rewriting it with the same words can announce them again.
  function setText(node, text) { if (node.textContent !== text) node.textContent = text; }

  function el(tag, attrs, kids) {
    var n = document.createElement(tag);
    Object.keys(attrs || {}).forEach(function (k) {
      if (k === "text") n.textContent = attrs[k];
      else if (k.indexOf("on") === 0) n.addEventListener(k.slice(2), attrs[k]);
      else n.setAttribute(k, attrs[k]);
    });
    (kids || []).forEach(function (k) { if (k) n.appendChild(k); });
    return n;
  }

  function step(name) {
    var s = (journey && journey.steps || []).filter(function (x) { return x.stage === name; })[0];
    return s || { stage: name, status: "unknown", detail: "" };
  }

  /* The registry's slug rule, mirrored so the preview shows what will actually be stored. */
  function slug(v) {
    return String(v || "").toLowerCase().replace(/[^a-z0-9]+/g, "_").replace(/^_+|_+$/g, "").slice(0, 63);
  }

  /* ---------- server I/O (POST bodies come from `typed`, never from a GET) ---------- */

  var transport = window.PaneldTransport;

  function getJourney() {
    return transport.request("setup", { presence: "active" }).then(function (r) {
      if (r.outcome !== "applied") throw r;
      return r.result;
    });
  }

  function unreachableText() {
    return i18nText("setup.error.panel_unreachable", "Couldn’t reach the panel — check the connection and try again.");
  }

  function managedText() {
    return i18nText("setup.error.managed", "Panel Assistant manages this panel, so this page can’t change its setup. Carry on from Panel Assistant in the Home Assistant sidebar, or on the panel’s own screen.");
  }

  /* What a step that was not applied says, from the panel's own code where it sent one. */
  function refusalText(name, fields, r) {
    // The sidebar answers a lost connection with a bare "failed"; a refusal by the panel carries its status.
    if (r.outcome === "failed" && !r.status) return unreachableText();
    var body = r.result && typeof r.result === "object" ? r.result : {};
    if (body.error === "rest_api_off" || body.error === "ha-binding-owner-required") return managedText();
    if (body.status === "operation-busy") return i18nText("setup.error.busy", "The panel is busy with another job, so it could not finish saving this step. Wait for that job to finish, then try again.");
    if (body.status === "configuration-stale") return i18nText("setup.error.changed", "The panel’s settings changed while this step was being saved. Try again.");
    var detail = (typeof r.result === "string" ? r.result.trim() : body.message || body.error) ||
      (r.status ? "HTTP " + r.status : r.code || r.outcome);
    if (r.status >= 500) return i18nText("setup.error.not_finished", "The panel could not finish this step. Try again; if it fails again, reload this page to see which step still needs doing. Details: {detail}", { detail: detail });
    if (r.status === 400 && name === "settings" && fields.dashboard_entity_learning === undefined) {
      return i18nText("setup.error.invalid_value", "The panel can’t use this entry, so it was not saved. Correct it and try again. Details: {detail}", { detail: detail });
    }
    return i18nText("setup.error.http_refused", "The panel did not accept this step. Reload this page and try again. Details: {status}", { status: detail });
  }

  function postForm(name, fields) {
    return postFormAttempt(name, fields, 2);
  }

  function postFormAttempt(name, fields, retriesLeft) {
    return transport.request(name, fields).then(function (r) {
      if (r.outcome !== "applied") throw { message: refusalText(name, fields, r) };
      return r.result && typeof r.result === "object" ? r.result : {};
    }, function (networkError) {
      // A network-level failure rejects the fetch itself with a TypeError whose text is browser-specific
      // (Safari and Chrome word it differently) — never show that raw. It means the request never
      // reached the panel. Retry ONCE, quietly: the panel's own brief restarts (config reconfigure,
      // deliberate process boundaries) failed real first-run saves under the user's finger on hardware,
      // and one two-second retry absorbs exactly that class of blip without hiding a genuine outage.
      if (retriesLeft > 0) {
        var delay = retriesLeft === 2 ? 2000 : 5000;
        return new Promise(function (resolve) { setTimeout(resolve, delay); })
          .then(function () { return postFormAttempt(name, fields, retriesLeft - 1); });
      }
      throw { message: unreachableText() };
    });
  }

  /* ---------- progress dots ---------- */

  /* The strip is a POSITION, not a checklist: exactly one dot is current — the one the journey's
   * `next` falls inside — dots before it read done, dots after it stay quiet. Deriving "current" from
   * per-stage status instead was tried and wrong: render_proof staying unknown made the Dashboard dot
   * claim "current" while the user was actually on Sign in. */
  var DOT_OF_STAGE = {
    identity: 0,
    renderer: 1, ha_url: 1,
    ha_credentials: 2,
    home_dashboard: 3,
    // The filter question and the render that follows it are the same final dot: the render is what the
    // answer causes, so showing it as a step of its own would claim there is another decision to make.
    entity_filter: 4, render_proof: 4,
  };

  var dotsDrawn = null;
  function renderDots() {
    // Repair mode: a numbered journey implies starting over, which is exactly the wrong message on a
    // panel that already worked. One thing broke; the step card names it. No strip.
    if (journey.repair) { dotsHost.textContent = ""; dotsHost.hidden = true; dotsDrawn = null; return; }
    dotsHost.hidden = false;
    // Dot 1 covers the renderer choice AND the HA server address; dot 3 is which HA dashboard shows.
    var labels = [
      i18nText("setup.progress.name", "Name"), i18nText("setup.progress.server", "Server"),
      i18nText("setup.progress.sign_in", "Sign-in"), i18nText("setup.progress.dashboard", "Dashboard"),
      i18nText("setup.progress.optimize", "Optimise")
    ];
    var currentIdx = journey.complete ? labels.length : (DOT_OF_STAGE[journey.next] !== undefined ? DOT_OF_STAGE[journey.next] : labels.length);
    var anyInFlight = (journey.steps || []).some(function (s) {
      return s.status === "in_flight" && DOT_OF_STAGE[s.stage] === currentIdx;
    });
    // Polled every two seconds: only a changed strip is drawn, so a link in it keeps its focus.
    var drawn = [currentIdx, anyInFlight, step("ha_credentials").status, step("home_dashboard").status, step("entity_filter").status].join();
    if (drawn === dotsDrawn) return;
    dotsDrawn = drawn;
    dotsHost.textContent = "";
    labels.forEach(function (label, i) {
      if (i === 2 && step("ha_credentials").status === "skipped") return; // foreign renderer signs itself in
      // A foreign renderer navigates itself, so there is no dashboard choice to promise either.
      if (i === 3 && step("home_dashboard").status === "skipped") return;
      // A foreign renderer owns its own subscription, so there is no filter question to promise.
      if (i === 4 && step("entity_filter").status === "skipped") return;
      var done = i < currentIdx || journey.complete;
      var cls = done ? "done" : i === currentIdx ? (anyInFlight ? "busy" : "current") : "";
      // Completed dots are LINKS back to their step (the strip stays a position indicator; the links are
      // navigation, not state). The current and future dots are not links — there is no skipping ahead,
      // the journey authority owns what comes next. The hash also makes every visitable page
      // URL-addressable (/setup#dash), so the browser back button and manual deep-links work too.
      if (done && HASH_OF_DOT[i]) {
        dotsHost.appendChild(el("li", { class: cls }, [el("a", { href: "#" + HASH_OF_DOT[i], text: label, onclick: hashLink })]));
      } else {
        dotsHost.appendChild(el("li", i === currentIdx ? { class: cls, text: label, "aria-current": "step" } : { class: cls, text: label }));
      }
    });
  }

  /* Under <base href="/"> a bare "#step" link would resolve against the base and leave this page, so hash
   * links set the fragment themselves and cancel the navigation. */
  function hashLink(ev) {
    ev.preventDefault();
    location.hash = ev.currentTarget.getAttribute("href");
  }

  /* Back-navigation: a hash naming a COMPLETED step forces that card; anything else — future steps,
   * unknown names, repair mode — is ignored in favour of the journey's real next. */
  var HASH_OF_DOT = { 0: "name", 1: "server", 2: "signin", 3: "dash", 4: "optimize" };
  var KEY_OF_HASH = { name: "identity", server: "ha_url", signin: "signin",
    dash: "home_dashboard", optimize: "entity_filter" };
  var DOT_OF_KEY = { identity: 0, ha_url: 1, signin: 2, home_dashboard: 3, entity_filter: 4 };
  var lastRealNext; // clears a revisit automatically once a re-save moves the real journey

  function forcedRevisitKey() {
    var key = KEY_OF_HASH[(location.hash || "").replace("#", "")];
    if (!key || !journey || journey.repair) return null;
    if (key === "entity_filter" && step(key).detail === "server_managed") return null;
    var currentIdx = journey.complete ? 99 : (DOT_OF_STAGE[journey.next] !== undefined ? DOT_OF_STAGE[journey.next] : 99);
    return DOT_OF_KEY[key] < currentIdx ? key : null;
  }

  function clearRevisit() {
    try { history.replaceState(null, "", location.pathname + location.search); } catch (e) { location.hash = ""; }
  }

  /* Continue the known journey just like the revisit link, even when its next step is unchanged or the
   * follow-up read fails. Ordinary polls still preserve the card. */
  function finishRevisit(key) {
    if (forcedRevisitKey() !== key) return;
    clearRevisit();
    renderedKey = "";
    render();
  }

  /* ---------- shared step scaffolding ---------- */

  function field(key, label, help, attrs) {
    var input = el("input", Object.assign({
      id: "wiz-" + key, type: "text", autocomplete: "off", autocapitalize: "none", spellcheck: "false",
      oninput: function (e) {
        if (attrs && attrs.sanitize) {
          var caret = e.target.selectionStart;
          var before = e.target.value;
          var after = attrs.sanitize(before);
          if (after !== before) {
            e.target.value = after;
            // The panel-id sanitizer is 1:1 length-preserving, so the caret does not move; guard anyway.
            try { e.target.setSelectionRange(caret, caret); } catch (x) { /* detached */ }
          }
        }
        typed[key] = e.target.value;
        if (attrs && attrs.oninputExtra) attrs.oninputExtra(e);
      },
    }, attrs && attrs.input || {}));
    if (typed[key] !== undefined) input.value = typed[key];
    else if (attrs && attrs.value) { input.value = attrs.value; }
    return el("label", { class: "wiz-fld" }, [
      el("b", { text: label }),
      input,
      help ? el("small", { text: help }) : null,
    ]);
  }

  function card(title, lead, kids) {
    return el("div", { class: "card" }, [
      el("h2", { text: title }),
      lead ? el("p", { class: "wiz-lead", text: lead }) : null,
    ].concat(kids));
  }

  function primary(label, onclick) {
    return el("button", { class: "wiz-primary", type: "button", text: label, onclick: onclick });
  }

  function statusLine(text, ok) {
    return el("p", {
      class: "wiz-status" + (ok ? " ok" : ""), id: "wiz-live",
      role: "status", "aria-live": "polite", "aria-atomic": "true", text: text,
    });
  }

  function failBanner(title, lines, crit) {
    return window.HaNotice.row(crit ? "action_needed" : "warning", title, lines.join(" "));
  }

  function show(kids, key) {
    renderedKey = key;
    stepHost.textContent = "";
    // A healthy panel passes through "proof" after every restart, so that card carries no such notice.
    // The single most important anti-factory-reset signal: a returning user seeing a step card must be
    // told their settings survived BEFORE they see an empty-looking password field and conclude a wipe.
    if (journey && journey.repair && key !== "done" && key !== "proof") {
      stepHost.appendChild(window.HaNotice.row("note",
        i18nText("setup.repair.title", "This panel has a setup step to finish."),
        i18nText("setup.repair.explanation", "Its settings are still here — nothing has been reset. One thing needs attention below.")));
    }
    if (journey.webview) {
      // Advisory, never blocking: the facts, then what to do about them. The update steps open in a new tab
      // so this page stays open to carry on.
      var wv = journey.webview;
      var lines = [];
      if (wv.found && wv.needed) lines.push(i18nText("setup.webview.found", "This panel’s browser engine (Android System WebView) has Chromium {found}. A current Home Assistant dashboard needs Chromium {needed} or newer.",
        { found: String(wv.found), needed: String(wv.needed) }));
      if (wv.play) lines.push(i18nText("setup.webview.play", "This panel updates its engine through Google Play: on the panel, open the Play Store and update Android System WebView."));
      // The note promises the page moves on to the Home Assistant address, true only up to that step.
      if (key === "identity" || key === "ha_url") {
        lines.push(i18nText("setup.webview.after_update", "After the update the panel restarts its app. Keep this page open: it carries on to the Home Assistant address by itself."));
      }
      var updateLink = wv.steps ? el("a", { href: wv.steps, target: "_blank", rel: "noopener",
        text: wv.model ? i18nText("setup.webview.update_steps", "Update steps for {model}", { model: wv.model }) : i18nText("setup.webview.update_steps_any", "WebView update steps") }) : null;
      stepHost.appendChild(window.HaNotice.row("warning",
        i18nText("setup.webview.title", "The panel’s browser engine needs updating"), lines.join(" "), updateLink));
    }
    kids.forEach(function (k) { if (k) stepHost.appendChild(k); });
    var h = stepHost.querySelector("h2");
    if (h) { h.setAttribute("tabindex", "-1"); h.focus({ preventScroll: false }); }
  }

  /* ---------- step 1: name this panel ---------- */

  function identityCard() {
    var id = typed.panel_id !== undefined ? typed.panel_id : (journey.panel && journey.panel.id || "");
    var preview = el("div", { class: "wiz-preview", "aria-live": "off" });
    function paint(v) {
      var s = slug(v) || "panel";
      preview.textContent = "";
      preview.appendChild(document.createTextNode(i18nText("setup.identity.preview_intro",
        "Example entity IDs using this panel ID:")));
      ["sensor." + s + "_temperature", "light." + s + "_screen", "button." + s + "_restart"]
        .forEach(function (entityId) {
          preview.appendChild(el("br"));
          preview.appendChild(document.createTextNode("\u00a0\u00a0"));
          preview.appendChild(el("b", { text: entityId }));
        });
    }
    paint(id);
    var body = card(i18nText("setup.identity.title", "Name this panel"),
      i18nText("setup.identity.lead", "Choose a name for this panel. Use Save and continue before leaving this page. Unsaved changes may be lost."), [
      el("fieldset", { id: "wiz-fs", style: "border:0;padding:0;margin:0" }, [
        field("panel_id", i18nText("setup.identity.panel_id.label", "Panel ID"),
          i18nText("setup.identity.panel_id.help", "Pick something you’ll recognise in a long list — where it is, usually. Lowercase letters, digits and underscores."),
          {
            // Home Assistant object_ids are [a-z0-9_], so prohibited characters are converted as typed
            // rather than silently rewritten on save: what the field shows is what gets stored.
            value: id,
            sanitize: function (v) { return String(v).toLowerCase().replace(/[^a-z0-9_]/g, "_"); },
            oninputExtra: function (e) { paint(e.target.value); },
          }),
        preview,
        el("p", { class: "wiz-consequence", text: i18nText("setup.identity.panel_id.consequence", "You can change the panel ID later. Check the actual entity IDs in Home Assistant before using them in automations, dashboards or scripts.") }),
        field("friendly_name", i18nText("setup.identity.friendly_name.label", "Friendly name"), i18nText("setup.identity.friendly_name.help", "Just the label in Home Assistant. Safe to change any time."),
          { value: typed.friendly_name !== undefined ? typed.friendly_name : (journey.panel && journey.panel.name || "") }),
        primary(i18nText("setup.action.save_continue", "Save and continue"), saveIdentity),
      ]),
      el("p", { class: "muted", id: "wiz-err", role: "alert" }),
    ]);
    show([body], "identity");
  }

  function saveIdentity() {
    var fields = {};
    var id = typed.panel_id !== undefined ? typed.panel_id : (journey.panel && journey.panel.id || "");
    if (slug(id) === "") { stepErr(i18nText("setup.identity.error.name_required", "Enter a Panel ID with at least one letter or digit.")); return; }
    if (typed.panel_id !== undefined) fields.panel_id = typed.panel_id;
    if (typed.friendly_name !== undefined) fields.friendly_name = typed.friendly_name;
    var startKey = renderedKey;
    lockStep(true);
    (Object.keys(fields).length ? postForm("settings", fields) : Promise.resolve({}))
      .then(function () { return postForm("setup.identity", {}); })
      .then(function () { typed = {}; finishRevisit("identity"); refresh(); })
      // A save can resolve after the poll has already advanced the step (server committed, response lost);
      // don't paint this step's stale error onto the next one.
      .catch(function (e) { lockStep(false); if (renderedKey === startKey) stepErr(e.message); });
  }

  /* ---------- discovery suggestions ---------- */

  function discoveryNote(forField) {
    var d = journey.discovery || {};
    if (discovery && discovery[forField] && typed[forField] === undefined) {
      return window.HaNotice.row("note", "", i18nText("setup.discovery.found", "Found on your network: {value}. Change it if that’s not right.", { value: discovery[forField] }));
    }
    if (d.outcome === "unavailable") {
      return window.HaNotice.row("note", "", i18nText("setup.discovery.unavailable.generic", "This panel couldn’t search your network for Home Assistant just now. Type its address below; setup works the same either way."));
    }
    return null;
  }

  /* ---------- step 3: Home Assistant URL ---------- */

  /* Why the handed-over address the panel already tried outranks the mDNS suggestion here: reaching this
   * card at all means it did NOT answer, so the user is correcting a specific wrong address rather than
   * answering an open question. Showing the field blank — or silently swapping in a discovery guess —
   * would hide which address failed and invite them to retype the same one. */
  function handoverFailure() {
    var h = journey && journey.handover;
    return h && h.reason && h.url ? h : null;
  }

  function handoverReasonText(reason) {
    switch (reason) {
      case "unresolvable": return i18nText("setup.ha_url.handover.unresolvable", "This panel could not look up that address on its network.");
      case "timeout": return i18nText("setup.ha_url.handover.timeout", "That address did not answer in time.");
      case "tls": return i18nText("setup.ha_url.handover.tls", "This panel could not make a secure connection to that address.");
      case "not_home_assistant": return i18nText("setup.ha_url.handover.not_home_assistant", "Something answered at that address, but not the way Home Assistant does.");
      default: return i18nText("setup.ha_url.handover.generic", "This panel could not reach Home Assistant at that address.");
    }
  }

  function haUrlCard() {
    var failed = handoverFailure();
    var kids = [];
    if (failed) {
      kids.push(failBanner(
        i18nText("setup.ha_url.handover.title", "Home Assistant’s address didn’t work from this panel"),
        [
          i18nText("setup.ha_url.handover.attempted", "Home Assistant said it is at {url}.", { url: failed.url }),
          handoverReasonText(failed.reason),
          i18nText("setup.ha_url.handover.explanation", "Change the address below to the one you use to open Home Assistant on this network."),
        ]));
    } else if (!savedHaUrl()) {
      kids.push(discoveryNote("ha_url"));
    }
    kids.push(el("fieldset", { id: "wiz-fs", style: "border:0;padding:0;margin:0" }, [
      field("ha_url", i18nText("setup.ha_url.label", "Home Assistant URL"), i18nText("setup.ha_url.help", "The address you open Home Assistant at, e.g. http://homeassistant.local:8123."),
        { input: { inputmode: "url", placeholder: "http://homeassistant.local:8123" },
          value: haUrlSuggestion() }),
      primary(i18nText("setup.action.save_continue", "Save and continue"), saveHaUrl),
    ]));
    kids.push(el("p", { class: "muted", id: "wiz-err", role: "alert" }));
    show([card(i18nText("setup.ha_url.title", "Where is Home Assistant?"),
      i18nText("setup.ha_url.lead", "Panel Assistant uses this address to connect to Home Assistant."), kids)], "ha_url");
  }

  function haUrlSuggestion() {
    var failed = handoverFailure();
    if (failed) return failed.url;
    return savedHaUrl() || discovery && discovery.ha_url || "";
  }

  /* The address in use, which a return to this step shows rather than whatever discovery found. */
  function savedHaUrl() {
    var saved = step("ha_url");
    return saved.status === "satisfied" ? saved.detail : "";
  }

  function saveHaUrl() {
    var url = document.getElementById("wiz-ha_url").value.trim();
    if (!/^https?:\/\//i.test(url)) { stepErr(i18nText("setup.ha_url.error.scheme", "The URL needs to start with http:// or https://.")); focusField("ha_url"); return; }
    var startKey = renderedKey;
    lockStep(true);
    setLive(i18nText("setup.state.saving", "Saving…"));
    postForm("settings", { ha_url: url })
      .then(function () { typed = {}; finishRevisit("ha_url"); refresh(); })
      .catch(function (e) { lockStep(false); if (renderedKey === startKey) { setLive(""); stepErr(e.message); } });
  }

  /* ---------- step 4: sign in ---------- */

  function signinCard(inFlight) {
    // Browser sign-in is recommended: in practice it shows the Home Assistant login and lets you sign in
    // as whichever account you want (confirmed in Safari), so it is both the easiest to type on and gives
    // you control over the panel's account. The "connects as you" case is softened to "may", because it
    // only happens when this browser is already logged in to Home Assistant — not the common case.
    // Browser sign-in returns to the panel's own address, which Panel Assistant's sidebar cannot reach, and the
    // integration never signs a panel in; embedded, only the on-panel route is offered.
    var embedded = document.body.hasAttribute("data-embedded");
    var deliveredCertificate = journey.ha_certificate_delivered === true;
    var browserRoute = embedded ? null : el("div", { class: deliveredCertificate ? "wiz-route" : "wiz-route recommended" }, [
      el("b", { text: i18nText("setup.sign_in.browser.title", "Sign in from this browser") }),
      deliveredCertificate ? null : el("span", { class: "pill", text: i18nText("setup.sign_in.recommended", "recommended") }),
      deliveredCertificate ? el("p", { text: i18nText("setup.sign_in.certificate", "If this browser can’t verify Home Assistant’s certificate, sign in on the panel.") }) : null,
      el("p", { text: i18nText("setup.sign_in.browser.explanation", "You’ll get the Home Assistant login here — sign in as whichever account you want the panel to use. You’ll leave this page and come back automatically.") }),
      el("p", { class: "muted", text: i18nText("setup.sign_in.browser.account_note", "If this browser is already signed in to Home Assistant, the panel may connect as you. To keep the panel on its own account, sign in as that account when the login appears.") }),
      el("button", { class: "wiz-primary", type: "button", text: i18nText("setup.sign_in.browser.action", "Sign in from this browser"), onclick: function (e) {
        e.target.disabled = true;
        // The card does not show the address, and this page can have missed a change to it, so ask for it now.
        // postForm for its retry and its wording: a panel that restarts briefly answers a moment later.
        postForm("setup", { presence: "active" }).then(function (j) {
          journey = j;
          return postForm("ha.oauth.start", {
            ha_url: step("ha_url").detail,
            ui_locale: requestedLocale(),
            return_surface: "setup",
            preserve_explicit_english: new URLSearchParams(location.search).has("lang") && requestedLocale() === "en" ? "1" : "0",
          });
        })
          .then(function (body) { location.assign(body.authorization_url); })
          .catch(function (err) { e.target.disabled = false; stepErr(err.message); });
      } }),
    ]);
    var panelRoute = el("div", { class: "wiz-route" }, [
      el("b", { text: i18nText("setup.sign_in.panel.title", "Or sign in on the panel") }),
      el("p", { text: i18nText("setup.sign_in.panel.explanation", "The panel shows its own Home Assistant login on its screen. It never reuses another login, so you always get a fresh one there — handy if you want to be sure the panel uses a dedicated account. Sign in on the panel and this page will notice.") }),
    ]);
    show([card(i18nText("setup.sign_in.title", "Sign in to Home Assistant"),
      i18nText("setup.sign_in.lead", "The built-in dashboard needs permission to read your Home Assistant."), [
      browserRoute,
      panelRoute,
      statusLine(inFlight ? i18nText("setup.sign_in.state.in_progress", "The panel is showing a Home Assistant login. Sign in there, or use this browser.") :
        i18nText("setup.sign_in.state.waiting", "Choose an option above. This page updates by itself once you’ve signed in.")),
      el("p", { class: "muted", id: "wiz-err", role: "alert" }),
    ])], "signin");
  }

  /* ---------- step 5: proof / attestation / done ---------- */

  /* Deterministic bring-up milestones — nobody trusts a spinner, and the wizard used to go silent
   * after the filter answer while the panel visibly reloaded. Derived from real signals only. */
  function learningMilestones() {
    var ef = journey.entity_filter || {};
    var l = ef.learning || {};
    if (!ef.enabled) return null;
    var steps = [];
    var expected = typeof l.expected_total === "number" && Number.isInteger(l.expected_total) && l.expected_total > 0 ? l.expected_total : null;
    if (l.scanned >= 0) {
      steps.push(expected ? i18nText("setup.proof.milestone.reading_total", "● Reading your entities — {count} of about {total}", { count: localizedNumber(l.scanned), total: localizedNumber(expected) }) :
        window.HaI18n.plural("setup.proof.milestone.reading", l.scanned, "● Reading your entities — {count} so far", "● Reading your entities — {count} so far", { count: localizedNumber(l.scanned) }));
      steps.push(i18nText("setup.proof.milestone.build_pending", "○ Build the filtered set"));
      steps.push(i18nText("setup.proof.milestone.apply_pending", "○ Apply it — the dashboard will reload"));
    } else if (!l.applied) {
      steps.push(l.catalog >= 0 ? window.HaI18n.plural("setup.proof.milestone.entities_read_count", l.catalog, "✓ Entities read ({count})", "✓ Entities read ({count})", { count: localizedNumber(l.catalog) }) : i18nText("setup.proof.milestone.entities_read", "✓ Entities read"));
      steps.push(i18nText("setup.proof.milestone.building", "● Building the filtered set…"));
      steps.push(i18nText("setup.proof.milestone.apply_pending", "○ Apply it — the dashboard will reload"));
    } else {
      steps.push(l.catalog >= 0 ? window.HaI18n.plural("setup.proof.milestone.entities_read_count", l.catalog, "✓ Entities read ({count})", "✓ Entities read ({count})", { count: localizedNumber(l.catalog) }) : i18nText("setup.proof.milestone.entities_read", "✓ Entities read"));
      steps.push(i18nText("setup.proof.milestone.applied", "✓ Filtered set applied"));
      steps.push(i18nText("setup.proof.milestone.loading", "● Loading the dashboard — it may reload once or twice more as the panel fine-tunes"));
    }
    var rows = steps.map(function (s) {
      return el("p", { class: "wiz-milestone", text: s });
    });
    if (l.scanned >= 0 && expected) {
      rows.splice(1, 0, el("progress", { max: "1", value: String(Math.min(0.99, Math.max(0, l.scanned / expected))), "aria-label": steps[0] }));
    }
    return el("div", { class: "wiz-milestones", "aria-live": "off" }, rows);
  }

  function proofCard() {
    show([card(i18nText("setup.proof.title", "Almost there"),
      null, [
      statusLine(i18nText("setup.proof.state", "The panel should be setting up its dashboard now. This page will confirm when Home Assistant is rendering.")),
      learningMilestones(),
      el("p", { class: "muted" }, [
        document.createTextNode(i18nText("setup.proof.slow_prompt", "Taking too long?") + " "),
        el("a", { href: internalHref("./"), text: i18nText("setup.proof.dashboard_help", "The Dashboard tab lists anything that’s wrong.") }),
      ]),
    ])], "proof");
  }

  function attestCard() {
    show([card(i18nText("setup.attest.title", "Is your dashboard on the panel now?"),
      i18nText("setup.attest.lead", "The dashboard app manages its own connection, so only you can confirm this."), [
      primary(i18nText("setup.attest.yes", "Yes, it’s there"), function () {
        postForm("setup.attest", {}).then(refresh).catch(function (e) { stepErr(e.message); });
      }),
      el("a", { class: "pbtn wiz-secondary", style: "display:block;text-align:center;padding:10px", href: internalHref("./"),
        text: i18nText("setup.attest.no", "No — it’s blank or wrong") }),
      el("p", { class: "muted", id: "wiz-err", role: "alert" }),
    ])], "attest");
  }

  /* ---------- step 4½: which dashboard this panel shows ----------
   * Asked right after sign-in and BEFORE the entity filter, because the filter's learned list is keyed by
   * the dashboard path — answering the filter first would scope it to a dashboard about to change. Home
   * Assistant stores the account's default dashboard server-side (per user) since 2025.12; when that
   * default exists its CONCRETE dashboard row comes preselected (confirming it writes an explicit path,
   * which keeps the panel deterministic), and following the default stays available as its own option.
   * With no default, the panel would land on Home Assistant's own Overview (the built-in `home` panel,
   * first in HA's order), so that row comes preselected the same way and the step is one tap.
   *
   * Both choices are NATIVE selects, deliberately: two custom pickers were tried on hardware — an open
   * icon list (swamped the page and buried the Area field) and a portal popup (escaped the card and the
   * viewport) — and the browser's own control beat both. Grouping survives as optgroups; icons did not
   * survive, by design: clean over decorated. */

  var hdCatalog = null;   // {items, default} from the read-only list endpoint; null = not loaded/failed
  var hdArea = null;      // {areas, device, admin, queried, requested} from the ha-area endpoint
  var hdCustom = false;   // "Custom…" is the live control, so the typed path owns the answer
  // Sentinel for the Custom option. A real dashboard root must match ^[a-z0-9][a-z0-9_-]*$, so a
  // leading underscore can never collide with one. Kept identical to configure.js by contract test.
  var CUSTOM_DASHBOARD = "__custom__";
  var DASHBOARD_PATH_PATTERN = "\\s*/?[a-z0-9][a-z0-9_-]*(?:/[^/?#]*)*(?:\\?[^#]*)?(?:#.*)?\\s*";
  function dashboardRootOf(path) {
    var route = String(path || "").trim().split("?")[0].split("#")[0];
    var first = route.split("/").filter(function (s) { return s !== ""; })[0] || "";
    return /^[a-z0-9][a-z0-9_-]*$/.test(first) ? "/" + first : "";
  }
  function wellFormedDashboardPath(path) {
    return new RegExp("^(?:" + DASHBOARD_PATH_PATTERN + ")$").test(String(path || ""));
  }

  function homeDashboardCard() {
    // Painting the list records its preselection as the answer, so each visit starts from the panel's own.
    delete typed.home_dashboard;
    hdCustom = false;
    var body = [
      el("p", { class: "wiz-lead", text: i18nText("setup.dashboard.lead", "The dashboard this panel keeps returning to — after a reload, after idle, on boot.") }),
      el("div", { id: "hd-host" }, [statusLine(i18nText("setup.dashboard.state.fetching", "Fetching your dashboards from Home Assistant…"))]),
      el("div", { id: "hd-area" }),
      primary(i18nText("setup.dashboard.action.use", "Use this dashboard"), function (e) { answerHomeDashboard(e.target); }),
      el("p", { class: "muted", id: "wiz-err", role: "alert" }),
    ];
    show([card(i18nText("setup.dashboard.title", "Select the Home Assistant dashboard for this panel"), null, body)], "home_dashboard");
    loadHomeDashboardCatalog();
  }

  function loadHomeDashboardCatalog() {
    stepHost.querySelector("button.wiz-primary").disabled = true;   // until the list shows what it would save
    // Read-only list endpoints — allowed. Neither is the redacted config endpoint, and nothing from them
    // is ever posted back except the values the user explicitly selects.
    transport.request("config.home_dashboards")
      .then(function (r) { return r.result; })
      .then(function (c) { hdCatalog = c; paintHomeDashboards(); })
      .catch(function () { hdCatalog = { queried: false, items: [], default: { explicit: false, path: "" } }; paintHomeDashboards(); });
    transport.request("config.ha_area")
      .then(function (r) { return r.result; })
      .then(function (a) { hdArea = a; paintHomeDashboardArea(); })
      .catch(function () { hdArea = null; paintHomeDashboardArea(); });
  }

  /* The panel's AREA, confirmed on the same page: HA increasingly builds dynamic dashboards from areas,
   * so a wall panel should sit in the right one. A pop-up list of HA's real areas, never free text —
   * nobody knows what to type — and no creation here: picking from what exists is the job, creating
   * areas belongs in Home Assistant. Editing is offered only where it can act (an admin account, or a
   * device with no area yet, whose request seeds first registration). The read endpoint has already
   * reconciled adopted values; a deliberate local override can still differ from HA's assignment. */
  function paintHomeDashboardArea() {
    var host = document.getElementById("hd-area");
    if (!host || renderedKey !== "home_dashboard") return;
    host.textContent = "";
    if (!hdArea || !hdArea.queried) return; // could not ask HA — the area is a bonus, never a blocker
    var current = hdArea.device && hdArea.device.found ? (hdArea.device.area_name || "") : "";
    // requested is the effective local value AFTER the endpoint's ownership/reconciliation rule.
    var savedArea = hdArea.requested || current;
    var chosenArea = typed.ha_area !== undefined ? typed.ha_area : savedArea;
    function overrideNote(area) {
      return area && current && area.toLowerCase() !== current.toLowerCase()
        ? i18nText("configure.area.local_override_ha", "Local override only — Home Assistant has “{area}”", { area: current }) : "";
    }
    var localOverrideNote = overrideNote(chosenArea);
    var editable = hdArea.admin || !current;
    host.appendChild(el("b", { class: "hd-area-label", id: "hd-area-label", text: i18nText("setup.area.label", "Set the Home Assistant Area that your panel is in") }));
    if (!editable) {
      // A DISABLED select, not bare text: it must read as "a control you don't have permission for",
      // not as missing UI (hardware-review note). Same control either way; only the permission differs.
      var locked = el("select", { "aria-labelledby": "hd-area-label" });
      locked.appendChild(el("option", { value: savedArea, text: savedArea }));
      locked.disabled = true;
      host.appendChild(locked);
      host.appendChild(el("small", { class: "hd-area-note", text: overrideNote(savedArea) || i18nText("setup.area.locked_note", "This panel is already registered in Home Assistant, so its area can only be changed there by a Home Assistant admin user — this panel will follow whatever is set.") }));
      return;
    }
    var areaNote = el("small", { class: "hd-area-note", text: localOverrideNote });
    areaNote.hidden = !localOverrideNote;
    var sel = el("select", { id: "wiz-ha_area", "aria-labelledby": "hd-area-label",
      onchange: function (e) {
        typed.ha_area = e.target.value;
        areaNote.textContent = overrideNote(typed.ha_area);
        areaNote.hidden = !areaNote.textContent;
      } });
    sel.appendChild(el("option", { value: "", text: current ? i18nText("setup.area.none", "No area") : i18nText("setup.area.none_yet", "No area yet — pick one") }));
    // Preserve a saved or typed choice even if HA no longer lists that area.
    if (chosenArea && !(hdArea.areas || []).some(function (a) { return a && a.name === chosenArea; })) {
      sel.appendChild(el("option", { value: chosenArea, text: chosenArea, selected: "selected" }));
    }
    (hdArea.areas || []).forEach(function (a) {
      if (!a || !a.name) return;
      var o = el("option", { value: a.name, text: a.name });
      if (a.name === chosenArea) o.selected = true;
      sel.appendChild(o);
    });
    host.appendChild(sel);
    host.appendChild(areaNote);
    host.appendChild(el("small", { class: "hd-area-note", text: hdArea.admin
      ? i18nText("setup.area.admin_help", "Where this panel lives. Home Assistant uses areas to build dashboards automatically.")
      // Non-admin with an unregistered/area-less device: the choice is recorded and applied by the
      // first registration (suggested_area) or by the reconcile pass when an admin next signs in.
      : i18nText("setup.area.non_admin_help", "Where this panel lives. Your choice is saved and applies when the panel registers, or when a Home Assistant admin next signs in.") }));
  }

  // Built-in dashboard names come from the one shared map (HaDashboardTitles, i18n.js).
  var panelTitle = window.HaDashboardTitles.panelTitle;

  function paintHomeDashboards() {
    var host = document.getElementById("hd-host");
    if (!host || renderedKey !== "home_dashboard") return;
    var items = (hdCatalog && hdCatalog.items) || [];
    var def = (hdCatalog && hdCatalog.default) || { explicit: false, path: "" };
    host.textContent = "";
    if (!hdCatalog || !hdCatalog.queried) {
      host.appendChild(window.HaNotice.row("note",
        i18nText("setup.dashboard.fetch_failed.title", "Couldn’t fetch the dashboard list from Home Assistant yet."),
        i18nText("setup.dashboard.fetch_failed.explanation", "That can happen right after signing in.") + " " +
          i18nText("setup.dashboard.fetch_failed.continue", "To carry on without the list, choose “Follow the account’s default” below."),
        el("a", { href: "#", text: i18nText("setup.dashboard.fetch_failed.retry", "Try again"), onclick: function (ev) {
          ev.preventDefault();
          host.textContent = "";
          host.appendChild(statusLine(i18nText("setup.dashboard.state.fetching", "Fetching your dashboards from Home Assistant…")));
          loadHomeDashboardCatalog();
        } })));
    } else if (!items.length) {
      host.appendChild(window.HaNotice.row("action_needed",
        i18nText("setup.dashboard.none_accessible.title", "This account cannot access any Home Assistant dashboards."),
        i18nText("setup.dashboard.none_accessible.explanation", "In Home Assistant, create a dashboard or give this account access to one, then reload this page.")));
    }
    var current = typed.home_dashboard !== undefined ? typed.home_dashboard
      : (journey.home_dashboard && journey.home_dashboard.value || "");
    // Preselection: an already-configured value wins; else an answered "follow"; else the account default's
    // CONCRETE row; else Overview; else a placeholder that keeps the primary button waiting for a real choice.
    var overview = items.filter(function (d) { return panelTitle(d) && d.path.slice(1) === "home"; })[0];
    // A blank value is "follow the account's default" once chosen here or answered; before that it is unset.
    var answeredFollow = typed.home_dashboard === "" ||
      (typed.home_dashboard === undefined && !current && !!(journey.home_dashboard && journey.home_dashboard.answered));
    var preselect = current || (answeredFollow ? "" : def.explicit ? def.path : (overview ? overview.path : null));
    // One change handler, attached below once the custom-path controls exist: selecting Custom must
    // never leave the sentinel sitting in the answer, even transiently.
    var sel = el("select", { id: "wiz-home_dashboard",
      "aria-label": i18nText("setup.dashboard.title", "Select the Home Assistant dashboard for this panel") });
    if (preselect === null) {
      var ph = el("option", { value: "", text: i18nText("setup.dashboard.option.choose", "Choose a dashboard…") });
      ph.disabled = true; ph.selected = true;
      sel.appendChild(ph);
    }
    var auto = el("option", { value: "", text: i18nText("setup.dashboard.action.follow_default", "Follow the account’s default") });
    if (preselect === "") { auto.selected = true; typed.home_dashboard = ""; }
    sel.appendChild(auto);
    var seen = { "": true };
    ["panel", "dashboard"].forEach(function (group) {
      var members = items.filter(function (d) { return (d.group || "dashboard") === group; });
      if (!members.length) return;
      var og = el("optgroup", { label: group === "panel" ? i18nText("setup.dashboard.group.ha", "Home Assistant dashboards") : i18nText("setup.dashboard.group.user", "Your dashboards") });
      members.forEach(function (d) {
        if (!d.path || seen[d.path]) return;
        seen[d.path] = true;
        var o = el("option", { value: d.path, text: panelTitle(d) || d.title });
        if (d.path === preselect) { o.selected = true; typed.home_dashboard = d.path; }
        og.appendChild(o);
      });
      sel.appendChild(og);
    });
    // Home Assistant's list endpoint returns dashboard ROOTS only, so a specific view below one
    // (/alpha/beta) can never appear as an option — it has to be typed. A configured path
    // that is not in the list opens here rather than as an uneditable row, which is what finally lets
    // it be corrected on the panel itself.
    var customActive = !!preselect && !seen[preselect];
    sel.appendChild(el("option", { value: CUSTOM_DASHBOARD, text: i18nText("setup.dashboard.option.custom", "Custom — enter a dashboard path…") }));
    if (customActive) { hdCustom = true; typed.home_dashboard = preselect; }
    if (hdCustom) sel.value = CUSTOM_DASHBOARD;
    if (preselect === null && items.length) {
      host.appendChild(el("p", { class: "wiz-consequence", text: i18nText("setup.dashboard.no_default", "This account has no default dashboard set — pick the dashboard this panel should show.") }));
    }
    host.appendChild(sel);
    var customValue = hdCustom && typed.home_dashboard !== undefined ? typed.home_dashboard
      : (preselect || "");
    var customInput = el("input", { type: "text", id: "wiz-home_dashboard_custom", class: "hd-custom-input",
      value: customValue, placeholder: "/dashboard-name/tab-name", "aria-label": i18nText("setup.dashboard.path.label", "Dashboard path"),
      "aria-describedby": "wiz-home_dashboard_custom_note" });
    var customNote = el("small", { class: "hd-area-note hd-custom-note",
      id: "wiz-home_dashboard_custom_note", role: "status", "aria-live": "polite" });
    var customWrap = el("div", { class: "hd-custom" }, [customInput, customNote]);
    var shownNote = null;
    // The renderer resolves an explicit path against this account's dashboards and quietly falls back
    // to its default when the ROOT is not one of them. Once a path can be typed, that silence is the
    // likeliest way to end up on the wrong dashboard, so name it here. A warning, never a block: the
    // list may have failed to load, and the dashboard may not have been created yet.
    function refreshCustomNote() {
      var path = typed.home_dashboard;
      // A lone "/" is how every path starts, so it is not called wrong yet.
      var malformed = !!path && path !== "/" && !wellFormedDashboardPath(path);
      if (malformed) customInput.setAttribute("aria-invalid", "true"); else customInput.removeAttribute("aria-invalid");
      var root = dashboardRootOf(path);
      var unknown = !malformed && root && hdCatalog && hdCatalog.queried && items.length && !seen[root];
      var noteText = unknown
        ? i18nText("setup.dashboard.path.unknown", "{root} is not in this panel’s list of Home Assistant dashboards, so the panel may open a different one. Choose one from the list, or create this one or grant access to it in Home Assistant.", { root: root })
        : malformed ? i18nText("setup.dashboard.error.path_required", "Enter a dashboard path, for example /dashboard-name/tab-name.")
        : i18nText("setup.dashboard.path.help", "A path on this Home Assistant, starting with a dashboard from the list.");
      if (noteText === shownNote) return;   // the note is announced, so typing on must not repeat it
      shownNote = noteText;
      if (unknown) {
        window.HaNotice.fill(customNote, "warning", "", noteText);
        customNote.classList.add("notice-inline", "hd-area-note", "hd-custom-note");
      } else {
        customNote.className = "hd-area-note hd-custom-note";
        customNote.removeAttribute("data-severity");
        customNote.textContent = noteText;
      }
    }
    customInput.addEventListener("input", function () {
      typed.home_dashboard = customInput.value.trim();
      refreshCustomNote();
      paintHomeDashboardChoice();
    });
    customWrap.hidden = !hdCustom;
    host.appendChild(customWrap);
    sel.addEventListener("change", function () {
      hdCustom = sel.value === CUSTOM_DASHBOARD;
      customWrap.hidden = !hdCustom;
      typed.home_dashboard = hdCustom ? customInput.value.trim() : sel.value;
      if (hdCustom) refreshCustomNote();
      paintHomeDashboardChoice();
    });
    if (hdCustom) refreshCustomNote();
    paintHomeDashboardChoice();
  }

  function paintHomeDashboardChoice() {
    var b = stepHost.querySelector("button.wiz-primary");
    if (!b) return;
    var def = (hdCatalog && hdCatalog.default) || { explicit: false, path: "" };
    var chosen = typed.home_dashboard !== undefined ? typed.home_dashboard
      : (journey.home_dashboard && journey.home_dashboard.value ||
        (hdCatalog === null ? undefined : (def.explicit ? def.path : undefined)));
    var noDashboards = !!(hdCatalog && hdCatalog.queried && !(hdCatalog.items || []).length);
    // With Custom live the answer is whatever has been typed so far, so the button waits for a path
    // that could actually address a dashboard. An empty box must never submit as "" — that is Auto,
    // and silently following the account default is the opposite of what Custom was chosen for.
    var customIncomplete = hdCustom && !(chosen && wellFormedDashboardPath(chosen));
    b.disabled = chosen === undefined || customIncomplete || (noDashboards && !hdCustom);
    setText(b, chosen === "" && !hdCustom ? i18nText("setup.dashboard.action.follow_default", "Follow the account’s default") : i18nText("setup.dashboard.action.use", "Use this dashboard"));
  }

  /* Save the SETTING first and record the ANSWER second — same load-bearing order as the entity filter:
   * the config POST re-targets the entity catalog to the chosen dashboard, so by the time the filter
   * question is asked its count and learned list are already scoped to the right dashboard. */
  function answerHomeDashboard(button) {
    var def = (hdCatalog && hdCatalog.default) || { explicit: false, path: "" };
    var chosen = typed.home_dashboard !== undefined ? typed.home_dashboard
      : (journey.home_dashboard && journey.home_dashboard.value ||
        (hdCatalog === null ? undefined : (def.explicit ? def.path : undefined)));
    if (chosen === undefined) { stepErr(i18nText("setup.dashboard.error.choose_first", "Pick a dashboard first.")); return; }
    // The button is already disabled for this, so reaching here means the DOM was driven some other
    // way. Refuse rather than post a blank as Auto — the server would accept it, and the panel would
    // quietly follow the account default instead of the view the user came here to set.
    if (hdCustom && !(chosen && wellFormedDashboardPath(chosen))) {
      stepErr(i18nText("setup.dashboard.error.path_required", "Enter a dashboard path, for example /dashboard-name/tab-name."));
      return;
    }
    lockStep(true);
    button.disabled = true;
    button.textContent = i18nText("setup.state.saving", "Saving…");
    var fields = { home_dashboard: chosen };
    // The area rides in the same save when the user touched it; HA remains canonical afterwards.
    if (typed.ha_area !== undefined) fields.ha_area = typed.ha_area;
    postForm("settings", fields)
      .then(function () { return postForm("setup.home_dashboard", {}); })
      .then(function () {
        // A new setup defaults the filter on, before its answer releases the first dashboard render.
        // A repair (a re-armed journey on a panel that once completed setup) asks instead.
        if (journey.repair || !(journey.entity_filter &&
          journey.entity_filter.relevant && !journey.entity_filter.answered)) return;
        return postForm("settings", { dashboard_entity_learning: "true" })
          .then(function () { return postForm("setup.entity_filter", {}); });
      })
      .then(function () {
        typed = {};
        finishRevisit("home_dashboard");
        refresh();
      })
      .catch(function (e) {
        lockStep(false);
        button.disabled = false;
        paintHomeDashboardChoice();
        stepErr(e.message);
      });
  }

  /* ---------- step 5: the entity-filter question, asked BEFORE the first render ---------- */

  /* Copy per verdict level. The count and the panel are facts; these say what they mean, and the
   * confidence tag beside them says whether we measured it or inferred it. */
  var EF_COPY = {
    green: {
      head: i18nText("setup.filter.green.head", "Your dashboard should feel fine either way"),
      measured: i18nText("setup.filter.green.measured", "A panel with this chip handles this many entities without trouble — we have measured it at about this load."),
      estimated: i18nText("setup.filter.green.estimated", "This looks like a comfortable load for this panel, judging from its hardware and your entity count."),
      consequence: i18nText("setup.filter.green.consequence", "Filtering is still worth turning on — it keeps things quick as your setup grows, and you can change it later on the Configure tab."),
    },
    amber: {
      head: i18nText("setup.filter.amber.head", "Filtering is worth turning on"),
      measured: i18nText("setup.filter.amber.measured", "We have measured this chip at about this many entities, and filtering made a clear difference."),
      estimated: i18nText("setup.filter.amber.estimated", "That is a lot of updates for this chip. We have not measured this exact combination, so this is a judgement from the panel’s hardware and your entity count, not a measurement."),
      consequence: i18nText("setup.filter.amber.consequence", "Unfiltered, the panel spends its time keeping up with entities nothing on screen is showing. You can change this later on the Configure tab."),
    },
    red: {
      head: i18nText("setup.filter.red.head", "Turn filtering on — this panel will struggle without it"),
      measured: i18nText("setup.filter.red.measured", "We tested this on the same chip with about this many entities. Unfiltered, the part of the panel that draws your dashboard was busy 81% of the time instead of 6%, and it took roughly 60% longer to respond to a touch."),
      estimated: i18nText("setup.filter.red.estimated", "That is far more updates than this chip is likely to keep up with, judging from its hardware and your entity count."),
      consequence: i18nText("setup.filter.red.consequence", "You can still load it unfiltered if you want to see the difference for yourself. It will work — it will just feel very slow and laggy."),
    },
  };

  /* Tween the displayed count between poll samples. The server reports a real partial total every couple of
   * seconds; easing between samples is what turns that into a number that visibly climbs, which is the whole
   * reason for showing it — it tells the user the wait is doing something. It never displays more than the
   * last reported figure, so nothing here invents progress. */
  var efShown = 0, efTarget = 0, efAnim = null;

  function efReduceMotion() {
    return window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  }

  /* The band the DISPLAYED count falls in. Deliberately computed from what is on screen rather than taken
   * from the server's newest sample: the sample leads the tween, so trusting it turned the card red while
   * the number still read 640 — the colour changing before the number reaches the threshold, which is both
   * incoherent and throws away the one moment worth watching. Crossing the line is the point. */
  function efLevelOf(count) {
    var ef = journey.entity_filter || {};
    if (ef.struggle_above !== null && ef.struggle_above !== undefined && count >= ef.struggle_above) return "red";
    if (ef.recommend_above !== undefined && count >= ef.recommend_above) return "amber";
    return "green";
  }

  function efTween() {
    efAnim = null;
    if (efShown === efTarget) return;
    var delta = efTarget - efShown;
    efShown += Math.abs(delta) < 4 ? delta : Math.round(delta * 0.18);
    var n = document.getElementById("ef-count");
    if (n) n.textContent = localizedNumber(efShown);
    efApplyTone();
    if (efShown !== efTarget) efAnim = setTimeout(efTween, 60);
  }

  /* Tone + headline for the currently displayed count. Split out so the tween can repaint it on every step
   * without re-running the whole card. */
  function efApplyTone() {
    var ef = journey.entity_filter || {};
    var v = document.getElementById("ef-verdict");
    var head = document.getElementById("ef-head");
    if (!v || !head) return;
    var counting = !!ef.counting;
    // Once settled, the server's verdict is authoritative — it is the one bound to the confidence tag.
    var level = counting ? efLevelOf(efShown) : (ef.level || "green");
    var severity = level === "red" ? "action_needed" : level === "amber" ? "warning" : "note";
    var pill = document.getElementById("ef-severity");
    pill.parentNode.setAttribute("data-severity", severity);
    setText(pill, i18nText("shell.notice.severity." + severity,
      severity === "action_needed" ? "Action needed" : severity === "warning" ? "Warning" : "Note"));
    if (counting) {
      setText(head, level === "red" ? i18nText("setup.filter.counting.red", "Heading past what this panel can keep up with")
        : level === "amber" ? i18nText("setup.filter.counting.amber", "Filtering is looking worthwhile")
        : i18nText("setup.filter.counting.green", "Counting what Home Assistant would send…"));
    } else {
      setText(head, (EF_COPY[level] || EF_COPY.green).head);
    }
    return level;
  }

  function entityFilterCard() {
    var body = [
      el("p", { class: "wiz-lead", text: i18nText("setup.filter.lead", "Home Assistant will send this panel a live update for every entity it can see. Filtering cuts that down to the ones your dashboard actually uses.") }),
      el("div", { class: "ef-verdict", id: "ef-verdict" }, [
        el("p", { class: "notice notice-inline ef-verdict-head" }, [
          el("span", { class: "notice-pill", id: "ef-severity" }),
          el("b", { id: "ef-head" }),
        ]),
        el("div", { class: "ef-facts" }, [
          el("p", { class: "fact" }, [
            el("span", { text: i18nText("setup.filter.fact.entities", "Entities in Home Assistant") }),
            el("b", {}, [
              el("span", { id: "ef-count", "aria-live": "off", text: "0" }),
              el("span", { class: "ef-counting", id: "ef-counting", text: i18nText("setup.filter.state.still_counting", "still counting") }),
            ]),
          ]),
          el("p", { class: "fact" }, [
            el("span", { text: i18nText("setup.filter.fact.panel", "This panel") }),
            el("b", { id: "ef-panel" }),
          ]),
        ]),
        el("p", { class: "ef-basis", id: "ef-basis" }, [
          el("span", { class: "pill", id: "ef-tag" }),
          el("span", { id: "ef-basis-text" }),
        ]),
      ]),
      el("p", { class: "wiz-consequence", id: "ef-consequence" }),
      primary(i18nText("setup.filter.action.enable", "Turn on filtering and load the dashboard"), function (e) {
        answerEntityFilter(true, e.target);
      }),
      el("button", { class: "pbtn wiz-secondary", type: "button", id: "ef-decline",
        text: i18nText("setup.filter.action.disable", "Load the dashboard unfiltered"), onclick: function (e) { answerEntityFilter(false, e.target); } }),
      el("details", {}, [
        el("summary", { text: i18nText("setup.filter.details.title", "What filtering actually does") }),
        el("p", { text: i18nText("setup.filter.details.body", "The panel asks Home Assistant for updates on a named list of entities instead of all of them. It builds that list by reading your dashboard, then adds anything it sees the dashboard reach for while running. Nothing is hidden from you — the full list is on the Entities tab.") }),
      ]),
      el("p", { class: "muted", id: "wiz-err", role: "alert" }),
    ];
    show([card(i18nText("setup.filter.title", "One thing before we load your dashboard"), null, body)], "entity_filter");
    efShown = 0;
    paintEntityFilter();
  }

  /* Patch the verdict in place rather than rebuilding the card. A rebuild on every 2s poll would tear down
   * the buttons under the user's cursor and restart the count from zero — a focus loss
   * that once stole the cursor on every poll, which is why the card key stays constant and only these fields change. */
  function paintEntityFilter() {
    var ef = journey.entity_filter || {};
    var v = document.getElementById("ef-verdict");
    if (!v) return;
    var counting = !!ef.counting;

    setText(document.getElementById("ef-panel"), ef.tier_label || TIER_WORDS[ef.tier] || i18nText("setup.filter.tier.unknown", "This panel"));
    document.getElementById("ef-counting").hidden = !counting;

    efTarget = ef.count || 0;
    // Belt to the server's sticky count: a non-zero number on screen never collapses to 0 while a
    // recount is in flight — a settled red flashing 0/green mid-read looked flaky on hardware.
    if (counting && efTarget === 0 && efShown > 0) efTarget = efShown;
    if (efReduceMotion() || efShown > efTarget) {
      // Never animate downwards: a settled total below the last partial would read as losing entities.
      efShown = efTarget;
      document.getElementById("ef-count").textContent = localizedNumber(efShown);
    } else if (!efAnim) {
      efAnim = setTimeout(efTween, 60);
    }

    var level = efApplyTone();
    var copy = EF_COPY[level] || EF_COPY.green;
    var basis = document.getElementById("ef-basis");
    var tag = document.getElementById("ef-tag");
    var text = document.getElementById("ef-basis-text");
    tag.className = counting ? "pill dot" : "pill";   // counting is work in progress, so its pill carries the dot
    if (counting) {
      // A verdict that moves while counting must read as measurement in progress, never as the panel
      // changing its mind — so it stays provisional and says so until the scan finishes.
      basis.className = "ef-basis counting";
      setText(tag, i18nText("setup.filter.confidence.counting", "Counting"));
      setText(text, i18nText("setup.filter.confidence.counting_explanation", "Reading your entity list. The recommendation may change until the count finishes; you can choose without waiting."));
    } else {
      basis.className = "ef-basis " + (ef.confidence === "measured" ? "measured" : "estimated");
      setText(tag, ef.confidence === "measured" ? i18nText("setup.filter.confidence.measured", "Measured") : i18nText("setup.filter.confidence.estimated", "Estimated"));
      setText(text, ef.confidence === "measured" ? copy.measured : copy.estimated);
    }
    setText(document.getElementById("ef-consequence"), copy.consequence);
  }

  var TIER_WORDS = {
    capable: i18nText("setup.filter.tier.capable", "A capable panel"),
    middling: i18nText("setup.filter.tier.middling", "A mid-range panel"),
    modest: i18nText("setup.filter.tier.modest", "A modest panel"),
    unknown: i18nText("setup.filter.tier.unknown", "This panel"),
  };

  /* Enabling posts the SETTING first and records the ANSWER second, and the order is load-bearing: the
   * answer is what releases the renderer's first load, so reversing it would let the panel start rendering
   * unfiltered — the exact outcome this step exists to prevent. */
  function answerEntityFilter(enable, button) {
    lockStep(true);
    button.disabled = true;
    var other = document.getElementById(enable ? "ef-decline" : "");
    if (other) other.disabled = true;
    button.textContent = enable ? i18nText("setup.filter.action.enabling", "Turning on filtering…") : i18nText("setup.filter.action.loading", "Loading the dashboard…");
    postForm("settings", { dashboard_entity_learning: enable ? "true" : "false" })
      .then(function () { return postForm("setup.entity_filter", {}); })
      .then(function () { typed = {}; finishRevisit("entity_filter"); refresh(); })
      .catch(function (e) {
        lockStep(false);
        button.disabled = false;
        if (other) other.disabled = false;
        button.textContent = enable ? i18nText("setup.filter.action.enable", "Turn on filtering and load the dashboard") : i18nText("setup.filter.action.disable", "Load the dashboard unfiltered");
        stepErr(e.message);
      });
  }

  /* ---------- step 6: done ---------- */

  function doneCard() {
    var proof = step("render_proof");
    var attested = proof.detail === "user_attested";
    var ef = journey.entity_filter || {};

    var unproven = proof.status !== "satisfied";
    var completeStatus = attested
      ? i18nText("setup.done.status.attested", "Dashboard confirmed by you.")
      : i18nText("setup.done.status.rendering", "Home Assistant is rendering on the panel.");
    var top = unproven ? [] : [statusLine(completeStatus, true)];
    // Confirm the filter state so answering the question earlier is never a silent no-op.
    if (ef.relevant && ef.enabled) {
      top.push(el("p", { class: "muted", text: i18nText("setup.done.filter_note", "Entity filter is on — it’s learning which entities to show; review the list any time on the Entities tab. The panel’s dashboard may reload a few times in the first minutes while that settles — nothing is wrong.") }));
    }
    top.push(el("p", { class: "wiz-lead", text: i18nText("setup.done.configure_note", "Everything else — brightness, sleep, sounds, behaviour — is on the Configure tab, and the defaults are sensible, so there’s nothing you have to change.") }));
    if (journey.voice_on) {
      top.push(el("p", { class: "wiz-lead", text: i18nText("setup.done.voice_note", "Voice control is on: this panel listens for its wake word and sends what you say next to Home Assistant. To turn it off, open Configure → Voice and switch off Voice assistant.") }));
    }
    // The two things a new owner actually wants next, as prominent buttons rather than quiet links: keep
    // configuring, or look at the panel overview. Labels match the nav tabs so they’re recognisable.
    top.push(el("p", { class: "wiz-cta" }, [
      el("a", { class: "pbtn primary", href: internalHref("configure"), text: i18nText("setup.done.action.configure", "Configure the panel") }),
      el("a", { class: "pbtn", href: internalHref("./"), text: i18nText("setup.done.action.dashboard", "Panel dashboard") }),
    ]));
    // The entity filter is NOT offered here any more. It is its own step, asked before the first render,
    // because on a weak panel an unfiltered first load is slow and laggy and that is the first thing a new
    // owner sees — so by the time this screen appears the question has already been answered.
    // Without the proof this page cannot say that setup is finished, nor that it is not: a restart also drops the proof.
    var title = unproven ? i18nText("setup.done.action.configure", "Configure the panel") : i18nText("setup.done.title", "✓ This panel is set up");
    var cards = [card(title, null, top)];
    // A tip, not a step, and explicitly optional.
    cards.push(el("p", { class: "wiz-lead" }, [
      document.createTextNode(i18nText("setup.done.taming_intro", "Optional: panels often ship with vendor apps that pop up over the dashboard. Panel Assistant can quieten them.") + " "),
      el("a", { href: internalHref("install"), text: i18nText("setup.done.taming_link", "Package taming is on the Install tab.") }),
    ]));
    show(cards, "done");
    var escape = document.querySelector(".wiz-escape");
    if (escape) escape.hidden = true; // the done card carries its own navigation
    if (journeyFeed) { journeyFeed.close(); journeyFeed = null; }
  }

  /* ---------- small helpers ---------- */

  function lockStep(locked) {
    var fs = document.getElementById("wiz-fs");
    if (fs) fs.disabled = locked;
    var b = stepHost.querySelector("button.wiz-primary");
    if (b) b.disabled = locked;
  }

  function setLive(text, ok) {
    var live = document.getElementById("wiz-live");
    if (!live) {
      live = statusLine(text, ok);
      var btn = stepHost.querySelector("button.wiz-primary");
      if (btn && btn.parentNode) btn.parentNode.insertBefore(live, btn.nextSibling);
      else stepHost.appendChild(live);
      return;
    }
    if (live.textContent !== text) live.textContent = text; // announce transitions only, not poll ticks
    live.classList.toggle("ok", !!ok);
  }

  function stepErr(msg) {
    var e = document.getElementById("wiz-err");
    if (e) e.textContent = msg || "";
  }

  function focusField(key) {
    var f = document.getElementById("wiz-" + key);
    if (f) f.focus();
    return f;
  }

  /* ---------- the render decision ---------- */

  /* The ONE card the current journey should show, as a stable key. render() rebuilds only when this
   * changes, which is what stops a 2s in-flight poll from tearing down a field the user is typing in. */
  function desiredKey() {
    if (journey.complete) return "done";
    switch (journey.next) {
      case "identity": return "identity";
      case "ha_url": return "ha_url";
      case "ha_credentials": return "signin";
      case "home_dashboard": return "home_dashboard";
      // One key for the whole question: the count climbing and the verdict moving are patched in place, so
      // the card must NOT be keyed on the level or every band crossing would rebuild it mid-read.
      case "entity_filter": return "entity_filter";
      case "render_proof": return step("render_proof").status === "blocked" ? "attest" : "proof";
      default: return "done";
    }
  }

  function buildCard(key) {
    if (key.indexOf("done") === 0) return doneCard();
    switch (key) {
      case "identity": return identityCard();
      case "entity_filter": return entityFilterCard();
      case "ha_url": return haUrlCard();
      case "signin": return signinCard(step("ha_credentials").status === "in_flight");
      case "home_dashboard": return homeDashboardCard();
      case "attest": return attestCard();
      case "proof": return proofCard();
      default: return doneCard();
    }
  }

  function render() {
    if (!journey) return;
    renderDots();
    // A revisit ends by itself the moment a re-save moves the real journey forward — the user acted, so
    // show them the consequence rather than the old card.
    if (forcedRevisitKey() && lastRealNext !== undefined && journey.next !== lastRealNext) clearRevisit();
    lastRealNext = journey.next;
    var forced = forcedRevisitKey();
    var key = forced || desiredKey();
    if (key === renderedKey) {
      // Same card, but the entity-filter step has live contents: the count and the verdict are patched in
      // place so the number keeps climbing without the card being torn down under the user.
      if (key === "entity_filter") paintEntityFilter();
      if (key === "proof") {
        var stale = document.querySelector(".wiz-milestones");
        var fresh = learningMilestones();
        if (stale && fresh) stale.replaceWith(fresh);
      }
      return; // otherwise nothing material changed — leave the user's fields untouched
    }
    buildCard(key);
    if (forced) {
      // Revisits must never read as the journey moving backwards: say what this is, offer the way on.
      stepHost.insertBefore(window.HaNotice.row("note",
        i18nText("setup.revisit.notice", "You’re revisiting an earlier step."), "",
        el("a", { href: "#", text: i18nText("setup.revisit.continue", "Continue setup →"), onclick: function (ev) {
          ev.preventDefault();
          clearRevisit();
          renderedKey = "";
          render();
        } })), stepHost.firstChild);
    }
  }

  window.addEventListener("hashchange", function () {
    renderedKey = "";
    // A completed journey is no longer followed, so read it again before an earlier step opens on old values.
    if (journeyFeed) render(); else refresh().then(render);
  });

  /* ---------- the journey: one read on demand, then the setup family until the journey completes ---------- */

  function refresh() {
    return getJourney().then(function (j) {
      journey = j;
      render();
      follow();
    }).catch(function (e) {
      // The first read failed, so there is no card yet: say why. A later read that succeeds replaces this.
      if (!journey) stepHost.textContent = e && e.result && e.result.error === "rest_api_off" ? managedText()
        : i18nText("setup.error.load_unreachable", "This page can’t load setup from the panel yet. It keeps trying; if nothing changes after a minute, check that the panel is on and connected to your network.");
      follow();
    });
  }

  function follow() {
    if (journeyFeed || (journey && journey.complete)) return;
    // The wizard is visible while it follows the family (a hidden tab ends the subscription), so every read
    // carries its presence: the panel defers its own restarts while someone is mid-walk.
    journeyFeed = transport.subscribe("setup", function (value, state) {
      if (state !== "known" || !value || !value["setup"]) return;
      journey = value["setup"];
      render();
      if (journey.complete && journeyFeed) { journeyFeed.close(); journeyFeed = null; }
    }, { presence: "active" });
  }

  /* A sign-in finishing in another tab announces itself; the poll is the fallback (the panel's own
   * WebView cannot broadcast to this browser, so for the panel route the poll IS the signal). */
  if (typeof BroadcastChannel !== "undefined") {
    try { new BroadcastChannel("ha-paneld-ha-oauth").onmessage = function () { refresh(); }; } catch (e) { /* older WebView */ }
  }

  /* One-shot discovery suggestions for blank fields — read-only, never persisted by the server. */
  transport.request("config.discovery")
    .then(function (r) { return r.result; })
    .then(function (d) {
      discovery = d;
      var editing = document.activeElement && document.activeElement.tagName === "INPUT" && stepHost.contains(document.activeElement);
      if (!editing && renderedKey === "ha_url") { renderedKey = ""; render(); }
    })
    .catch(function () { discovery = null; });

  refresh();
})();
