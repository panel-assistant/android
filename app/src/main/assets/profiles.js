(function () {
  "use strict";

  var t = window.HaI18n.t;
  var status = document.getElementById("profile-status");
  var runtime = document.getElementById("profile-runtime");
  var issues = document.getElementById("profile-catalog-issues");
  var model = { status: {}, profiles: [], catalogRevision: null, busy: false };
  var modal = document.getElementById("profile-modal");
  var auto = document.getElementById("profile-auto");
  var rollback = document.getElementById("profile-rollback");
  var exportButton = document.getElementById("profile-export");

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
  function jsonFetch(op, args) {
    return window.PaneldTransport.request(op, args).then(function (reply) {
      var body = reply.result || {};
      // A successful staged restart is also 202; the transport outcome distinguishes approval.
      if (reply.outcome !== "applied") {
        var error = new Error(text(body.message || body.error) || text(reply.code || reply.outcome));
        error.body = body; error.status = reply.outcome;
        throw error;
      }
      return body;
    });
  }
  function updateActions() {
    var unavailable = model.busy || model.catalogRevision === null;
    auto.disabled = unavailable || model.status.selection && model.status.selection.mode === "auto";
    rollback.disabled = unavailable || !(model.status.rollback_ref || model.status.rollback_auto);
    exportButton.disabled = model.busy || !(model.status.active && model.status.active.ref);
  }
  function render(data) {
    var current = data.status || data;
    model.status = current;
    model.profiles = data.profiles || [];
    model.catalogRevision = typeof data.catalog_revision === "number" ? data.catalog_revision : null;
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
    updateActions();
  }
  function loadCatalog() {
    return jsonFetch("profiles").then(render).catch(function (error) {
      model.catalogRevision = null; updateActions();
      status.textContent = t("profiles.error.load_catalog", "Could not load profiles: {error}", { error: error.message });
    });
  }
  function refKey(value) { return value ? value.id + "@" + value.revision : ""; }
  function pollAfterRestart(target, attempt) {
    if (attempt > 60) {
      model.busy = false; updateActions();
      status.textContent = t("profiles.error.restart_slow", "The restart is taking longer than expected. Reload to check the active profile.");
      return;
    }
    setTimeout(function () {
      jsonFetch("health").then(function () { return jsonFetch("profiles"); }).then(function (data) {
        render(data);
        var current = model.status;
        var activation = current.activation || {};
        var healthy = activation.state === "active" && (target
          ? current.active && refKey(current.active.ref) === refKey(target)
          : current.selection && current.selection.mode === "auto");
        var rolledBack = activation.state === "rolled_back" || activation.state === "auto_rolled_back";
        if (healthy || rolledBack) {
          model.busy = false; updateActions();
          status.textContent = healthy ? t("profiles.status.active_healthy", "Profile is active and healthy.")
            : t("profiles.error.auto_rollback", "The candidate did not become healthy; Panel Assistant automatically restored the last-known-good profile.");
        } else pollAfterRestart(target, attempt + 1);
      }).catch(function () { pollAfterRestart(target, attempt + 1); });
    }, attempt < 5 ? 1000 : 2500);
  }
  function recover(isRollback) {
    var target = isRollback ? model.status.rollback_ref : null;
    var revision = model.catalogRevision;
    if (model.busy || revision === null) return;
    var summary = model.profiles.find(function (item) { return target && refKey(item.ref) === refKey(target); });
    if (summary && summary.matches_this_device === false) {
      status.textContent = t("profiles.error.activation_wrong_device", "Activation blocked: this imported profile does not match this device's immutable build identity.");
      return;
    }
    var risks = (summary && summary.risks || []).map(function (risk) {
      var key = "profiles.risk." + risk;
      return window.HaI18n.has(key) ? t(key, risk) : text(risk);
    });
    document.getElementById("profile-modal-title").textContent = isRollback
      ? t("profiles.modal.rollback_title", "Roll back profile?") : t("profiles.modal.activate_title", "Activate profile?");
    document.getElementById("profile-modal-detail").textContent = [
      target ? t("profiles.modal.profile_line", "Profile: {profile}", { profile: text(summary && summary.display_name || target.id) })
        : t("profiles.modal.profile_auto_line", "Profile: automatic device matching"),
      target ? t("profiles.modal.revision_line", "Revision: sha256:{sha256}", { sha256: target.revision })
        : t("profiles.modal.revision_auto_line", "Revision: the best compatible profile selected at restart"),
      risks.length ? t("profiles.modal.risks_line", "Privileged/risk flags: {risks}", { risks: risks.join(", ") })
        : t("profiles.modal.no_risks_line", "Privileged/risk flags: none declared"),
      "", t("profiles.modal.restart_warning", "The panel service will restart. If the revision does not become healthy, Panel Assistant will return to the last-known-good profile."),
      "", t("profiles.modal.hardened_body", "Shielded action: when Hardened mode is enabled, approve this request on the physical panel."),
    ].join("\n");
    var confirm = document.getElementById("profile-modal-confirm");
    confirm.textContent = isRollback ? t("profiles.action.confirm_rollback", "Confirm rollback") : t("profiles.action.confirm_restart", "Confirm and restart");
    confirm.onclick = function () {
      if (model.busy) return;
      modal.close(); model.busy = true; updateActions();
      status.textContent = isRollback ? t("profiles.status.rollback_starting", "Starting rollback…") : t("profiles.status.activating", "Activating profile…");
      var request = { expected_catalog_revision: revision, confirm: true };
      if (target) { request.id = target.id; request.revision = target.revision; } else request.auto = true;
      jsonFetch(isRollback ? "profiles.rollback" : "profiles.select", request).then(function (result) {
        status.textContent = presentedText(result, result.message || t("profiles.status.selection_saved", "Selection saved; waiting for the panel service to restart."));
        if (result.restart_required) pollAfterRestart(target, 0);
        else { model.busy = false; return loadCatalog(); }
      }).catch(function (error) {
        model.busy = false;
        var body = error.body || {};
        if (body.error === "approval-required") status.textContent = body.message || t("profiles.approval.retry", "Approve this request on the panel, then retry it.");
        else {
          var issue = body.issues && body.issues[0];
          var reason = issue ? presentedText(issue, issue.message || issue.code) : presentedText(body, error.message);
          status.textContent = error.status === "not_commandable"
            ? presentedText(body, t("profiles.error.activation_catalog_changed", "The profile catalogue changed in another tab. Reload and confirm again."))
            : t("profiles.error.activation_failed", "Activation failed: {error}", { error: reason });
          model.catalogRevision = null;
        }
      }).finally(updateActions);
    };
    modal.showModal(); document.getElementById("profile-modal-cancel").focus();
  }
  function exportActive() {
    var active = model.status.active;
    if (model.busy || !active || !active.ref) return;
    model.busy = true; updateActions();
    window.PaneldTransport.request("profiles.revision", { id: active.ref.id, revision: active.ref.revision }).then(function (reply) {
      if (reply.outcome !== "applied") throw new Error(text(reply.result && reply.result.message) || text(reply.code || reply.outcome));
      var blob = reply.result instanceof Blob ? reply.result : new Blob([reply.result], { type: "application/yaml;charset=utf-8" });
      var url = URL.createObjectURL(blob); var link = document.createElement("a");
      link.href = url; link.download = active.ref.id.replace(/[^a-zA-Z0-9._-]+/g, "-") + ".yaml";
      document.body.appendChild(link); link.click(); link.remove(); URL.revokeObjectURL(url);
    }).catch(function (error) {
      status.textContent = t("profiles.error.load_profile", "Could not load profile: {error}", { error: error.message });
    }).finally(function () { model.busy = false; updateActions(); });
  }
  auto.addEventListener("click", function () { recover(false); });
  rollback.addEventListener("click", function () { recover(true); });
  exportButton.addEventListener("click", exportActive);
  document.getElementById("profile-modal-cancel").addEventListener("click", function () { modal.close(); });
  loadCatalog();
}());
