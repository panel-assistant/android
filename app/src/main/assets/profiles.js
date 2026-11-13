(function () {
  "use strict";

  var t = window.HaI18n.t;
  var status = document.getElementById("profile-status");
  var runtime = document.getElementById("profile-runtime");
  var issues = document.getElementById("profile-catalog-issues");

  function text(value) { return value == null ? "" : String(value); }
  function ref(value) { return value ? text(value.id) + " · " + text(value.revision) : "—"; }
  function presentedText(owner, compatibility) {
    var fallback = text(compatibility);
    if (!owner || typeof owner !== "object" || Array.isArray(owner)) return fallback;
    var code = owner.presentation_code;
    var params = owner.presentation_params;
    if (typeof code !== "string" || !/^[a-z0-9-]+$/.test(code)) return fallback;
    if (!params || typeof params !== "object" || Array.isArray(params) || Object.keys(params).some(function (name) {
      return typeof params[name] !== "string" || params[name].length > 512;
    })) return fallback;
    var key = ["profiles.issue." + code, "profiles.result." + code].filter(window.HaI18n.has)[0];
    if (!key) return fallback;
    var names = (t(key, "").match(/\{[A-Za-z][A-Za-z0-9_]*\}/g) || []).map(function (placeholder) {
      return placeholder.slice(1, -1);
    }).filter(function (name, index, all) { return all.indexOf(name) === index; });
    if (names.length !== Object.keys(params).length || names.some(function (name) { return !Object.prototype.hasOwnProperty.call(params, name); })) {
      return fallback;
    }
    return t(key, fallback, params);
  }
  function selection(value) {
    return value && value.ref ? ref(value.ref) : t("profiles.action.use_automatic", "Use automatic");
  }
  function row(label, value) {
    var term = document.createElement("dt");
    var description = document.createElement("dd");
    term.textContent = label;
    description.textContent = value;
    description.style.overflowWrap = "anywhere";
    runtime.appendChild(term);
    runtime.appendChild(description);
  }
  window.PaneldTransport.request("profiles").then(function (reply) {
    if (reply.outcome !== "applied") {
      throw new Error(text(reply.result && (reply.result.message || reply.result.error)) || text(reply.code || reply.outcome));
    }
    var data = reply.result || {};
    // Current production responses project status at the root. Older relayed responses may wrap it.
    var current = data.status || data;
    var active = current.active;
    runtime.textContent = "";
    row(t("profiles.state.active", "Active"), active ? text(active.display_name || active.ref.id) + " · " + ref(active.ref) : "—");
    row(t("profiles.state.selected", "Selected"), selection(current.selection));
    row(t("profiles.state.last_known_good", "Last known good"), current.rollback_auto
      ? t("profiles.action.use_automatic", "Use automatic") : ref(current.rollback_ref));
    var activation = current.activation || {};
    var phase = text(activation.state).toLowerCase();
    var message = text(activation.message);
    if (phase === "pending") message = message || t("profiles.activation.pending", "pending");
    if (phase === "applying") message = message || t("profiles.activation.applying", "applying");
    status.textContent = presentedText(activation, message);
    issues.textContent = "";
    (current.issues || []).forEach(function (issue) {
      var item = document.createElement("p");
      item.textContent = (issue.path ? text(issue.path) + ": " : "") + presentedText(issue, text(issue.message || issue.code));
      issues.appendChild(item);
    });
  }).catch(function (error) {
    status.textContent = t("profiles.error.load_catalog", "Could not load profiles: {error}", { error: error.message });
  });
}());
