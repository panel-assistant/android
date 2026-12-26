// On-panel loopback Wi-Fi scan and join controller (GET /wifi).
// Passwords stay strictly local to a join request, are cleared immediately on submit/error/change/unload,
// and are never stored in browser storage, cookies, URLs, or logs.
(function () {
  "use strict";

  var i18nText = window.HaI18n ? window.HaI18n.t : function (_, fallback) { return fallback || ""; };
  var OTHER = "__other__";
  var JOIN_TIMEOUT_MS = 30000;
  var POLL_MS = 1500;
  var SECURITY_LABELS = {
    open: function () { return i18nText("configure.wifi.security.open", "Open"); },
    owe: function () { return i18nText("configure.wifi.security.owe", "Enhanced Open (OWE)"); },
    wpa2: function () { return i18nText("configure.wifi.security.wpa2", "WPA / WPA2"); },
    wpa3: function () { return i18nText("configure.wifi.security.wpa3", "WPA3"); },
    unsupported: function () { return i18nText("configure.wifi.security.unsupported", "Unsupported"); }
  };

  var statusEl = document.getElementById("wifi-status");
  var noticeEl = document.getElementById("wifi-notice");
  var formEl = document.getElementById("wifi-form");
  var networkEl = document.getElementById("wifi-network");
  var scanBtn = document.getElementById("wifi-scan");
  var manualWrap = document.getElementById("wifi-manual-wrap");
  var ssidEl = document.getElementById("wifi-ssid");
  var securityEl = document.getElementById("wifi-security");
  var hiddenWrap = document.getElementById("wifi-hidden-wrap");
  var hiddenEl = document.getElementById("wifi-hidden");
  var pwWrap = document.getElementById("wifi-pw-wrap");
  var pwEl = document.getElementById("wifi-password");
  var togglePwBtn = document.getElementById("wifi-toggle-pw");
  var joinBtn = document.getElementById("wifi-join");
  if (!formEl || !networkEl || !pwEl) return;

  var networks = [];
  var supportedSecurities = ["open", "wpa2"];
  var hiddenSupported = true;
  var busy = false;
  var runToken = 0;

  function clearPassword() {
    pwEl.value = "";
    pwEl.type = "password";
    togglePwBtn.textContent = i18nText("configure.wifi.action.show_password", "Show");
  }

  function clearNotice() {
    noticeEl.hidden = true;
    noticeEl.textContent = "";
  }

  function showNotice(severity, title, detail) {
    if (window.HaNotice) {
      window.HaNotice.fill(noticeEl, severity, title, detail || "");
    } else {
      noticeEl.textContent = detail ? title + " " + detail : title;
    }
    noticeEl.hidden = false;
  }

  function setBusy(next) {
    busy = next;
    networkEl.disabled = next;
    scanBtn.disabled = next;
    ssidEl.disabled = next;
    securityEl.disabled = next;
    hiddenEl.disabled = next;
    pwEl.disabled = next;
    togglePwBtn.disabled = next;
    joinBtn.disabled = next;
  }

  function needsPassword(sec) {
    return sec === "wpa2" || sec === "wpa3";
  }

  function selectedChoice() {
    var val = networkEl.value;
    if (val && val.indexOf("net:") === 0) {
      var idx = Number(val.slice(4));
      if (idx >= 0 && idx < networks.length) {
        return { manual: false, ssid: networks[idx].ssid, security: networks[idx].security, hidden: false };
      }
    }
    return {
      manual: true,
      ssid: ssidEl.value,
      security: securityEl.value || "wpa2",
      hidden: Boolean(hiddenSupported && hiddenEl.checked)
    };
  }

  function syncFields() {
    var choice = selectedChoice();
    manualWrap.hidden = !choice.manual;
    hiddenWrap.hidden = !choice.manual || !hiddenSupported;
    pwWrap.hidden = !needsPassword(choice.security);
    if (pwWrap.hidden) clearPassword();
  }

  function populateSecurities(list) {
    supportedSecurities = Array.isArray(list) && list.length ? list.slice() : ["open", "wpa2"];
    var prev = securityEl.value;
    securityEl.textContent = "";
    for (var i = 0; i < supportedSecurities.length; i++) {
      var sec = supportedSecurities[i];
      var opt = document.createElement("option");
      opt.value = sec;
      opt.textContent = SECURITY_LABELS[sec] ? SECURITY_LABELS[sec]() : sec;
      securityEl.appendChild(opt);
    }
    if (supportedSecurities.indexOf(prev) >= 0) {
      securityEl.value = prev;
    } else if (supportedSecurities.indexOf("wpa2") >= 0) {
      securityEl.value = "wpa2";
    }
  }

  function populateNetworks(list, selectManual) {
    networks = Array.isArray(list) ? list : [];
    clearPassword();
    networkEl.textContent = "";
    for (var i = 0; i < networks.length; i++) {
      var net = networks[i];
      var opt = document.createElement("option");
      opt.value = "net:" + i;
      var secLabel = SECURITY_LABELS[net.security] ? SECURITY_LABELS[net.security]() : net.security;
      opt.textContent = net.ssid + " (" + secLabel + ")";
      networkEl.appendChild(opt);
    }
    var other = document.createElement("option");
    other.value = OTHER;
    other.textContent = i18nText("configure.wifi.network.other", "Other network…");
    networkEl.appendChild(other);
    networkEl.value = (!selectManual && networks.length > 0) ? "net:0" : OTHER;
    syncFields();
  }

  function renderStatus(snap) {
    if (!snap || typeof snap !== "object") {
      statusEl.textContent = i18nText("configure.wifi.status.unavailable", "Could not read Wi-Fi status.");
      return;
    }
    if (!snap.wifi_enabled) {
      statusEl.textContent = i18nText("configure.wifi.status.off", "Wi-Fi is off.");
    } else if (snap.connected && snap.connected_ssid) {
      statusEl.textContent = i18nText("configure.wifi.status.connected_ssid", "Connected to {ssid}.", { ssid: snap.connected_ssid });
    } else if (snap.connected) {
      statusEl.textContent = i18nText("configure.wifi.status.connected", "Connected to Wi-Fi.");
    } else {
      statusEl.textContent = i18nText("configure.wifi.status.disconnected", "Not connected to Wi-Fi.");
    }
  }

  function apiJson(path, method, payload) {
    var init = { method: method || "GET", cache: "no-store", headers: {} };
    if (payload !== undefined) {
      init.headers["Content-Type"] = "application/json";
      init.body = JSON.stringify(payload);
    }
    return fetch(path, init).then(function (resp) {
      return resp.text().then(function (text) {
        var data = null;
        try { data = text ? JSON.parse(text) : null; } catch (_) {}
        return { status: resp.status, data: data };
      });
    });
  }

  function sleep(ms) {
    return new Promise(function (resolve) { setTimeout(resolve, ms); });
  }

  function refreshStatus(token) {
    return apiJson("api/v1/wifi/status", "GET").then(function (st) {
      if (token !== runToken) return;
      if (st.status === 200) renderStatus(st.data);
      else statusEl.textContent = i18nText("configure.wifi.status.unavailable", "Could not read Wi-Fi status.");
    }).catch(function () {
      if (token === runToken) {
        statusEl.textContent = i18nText("configure.wifi.status.unavailable", "Could not read Wi-Fi status.");
      }
    });
  }

  function runScan() {
    var token = ++runToken;
    clearPassword();
    clearNotice();
    setBusy(true);
    statusEl.textContent = i18nText("configure.wifi.status.scanning", "Scanning for Wi-Fi networks…");
    return apiJson("api/v1/wifi/scan", "POST", {}).then(function (res) {
      if (token !== runToken) return;
      if (res.status === 501 || res.status === 404) {
        formEl.hidden = true;
        showNotice("note", i18nText("configure.wifi.unsupported.title", "Use Android Wi-Fi settings"),
          i18nText("configure.wifi.unsupported.body", "Wi-Fi switching on this panel uses Android's own Wi-Fi settings."));
        return refreshStatus(token);
      }
      if (res.status !== 200 || !res.data || res.data.ok !== true) {
        populateNetworks([], true);
        showNotice("warning", i18nText("configure.wifi.error.scan_failed", "Could not scan for Wi-Fi networks."));
        return refreshStatus(token);
      }
      var restricted = res.data.scan_restricted === true;
      populateNetworks(res.data.networks || [], restricted);
      if (restricted) {
        showNotice("note", i18nText("configure.wifi.scan_restricted.title", "Scan unavailable"),
          i18nText("configure.wifi.scan_restricted.body", "Location is off on this panel, so enter the network name below."));
      }
      return refreshStatus(token);
    }).catch(function () {
      if (token !== runToken) return;
      populateNetworks([], true);
      showNotice("warning", i18nText("configure.wifi.error.scan_failed", "Could not scan for Wi-Fi networks."));
      statusEl.textContent = i18nText("configure.wifi.status.unavailable", "Could not read Wi-Fi status.");
    }).then(function () {
      if (token === runToken) setBusy(false);
    });
  }

  function forgetAdded(isSuggestion, netId, added) {
    if (!added) return Promise.resolve();
    if (!isSuggestion && typeof netId !== "number") return Promise.resolve();
    return apiJson("api/v1/wifi/forget", "POST", isSuggestion ? {} : { net_id: netId }).catch(function () {});
  }

  function matchesJoin(snap, ssid, netId) {
    if (!snap || snap.connected !== true || snap.wrong_password === true) return false;
    if (typeof netId === "number" && typeof snap.connected_net_id === "number") {
      return snap.connected_net_id === netId;
    }
    if (typeof snap.connected_ssid === "string" && snap.connected_ssid) return snap.connected_ssid === ssid;
    return false;
  }

  function pollJoin(token, ssid, isSuggestion, netId, added) {
    var deadline = Date.now() + JOIN_TIMEOUT_MS;
    var statusPath = typeof netId === "number" ? "api/v1/wifi/status?net_id=" + netId : "api/v1/wifi/status";
    function step() {
      if (token !== runToken) return Promise.resolve();
      return apiJson(statusPath, "GET").then(function (st) {
        if (token !== runToken) return;
        if (st.status === 200 && st.data) {
          var d = st.data;
          if (matchesJoin(d, ssid, netId)) {
            renderStatus(d);
            showNotice("resolved", i18nText("configure.wifi.joined.title", "Connected"),
              i18nText("configure.wifi.joined.body", "The panel joined {ssid}.", { ssid: ssid }));
            return;
          }
          if (d.wrong_password === true && d.connected === false) {
            return forgetAdded(isSuggestion, netId, added).then(function () {
              if (token !== runToken) return;
              renderStatus(d);
              showNotice("action_needed", i18nText("configure.wifi.error.wrong_password", "Incorrect Wi-Fi password. Try again."));
            });
          }
        }
        if (Date.now() >= deadline) {
          return apiJson(statusPath, "GET").then(function (finalSt) {
            if (token !== runToken) return;
            var f = finalSt.status === 200 ? finalSt.data : null;
            if (f) renderStatus(f);
            if (matchesJoin(f, ssid, netId)) {
              showNotice("resolved", i18nText("configure.wifi.joined.title", "Connected"),
                i18nText("configure.wifi.joined.body", "The panel joined {ssid}.", { ssid: ssid }));
              return;
            }
            if (f && f.connected === true) {
              // Still connected (e.g. previous network A or redacted SSID during slow DHCP):
              // preserve live Wi-Fi without calling /forget, and warn instead of falsely reporting success.
              showNotice("warning", i18nText("configure.wifi.error.timeout", "Timed out waiting for Wi-Fi to connect."));
              return;
            }
            var explicitlyDisconnected = f && f.connected === false &&
              typeof f.supplicant_state === "string" && f.supplicant_state && f.supplicant_state !== "UNKNOWN";
            var cleanup = explicitlyDisconnected ? forgetAdded(isSuggestion, netId, added) : Promise.resolve();
            return cleanup.then(function () {
              if (token !== runToken) return;
              showNotice("warning", i18nText("configure.wifi.error.timeout", "Timed out waiting for Wi-Fi to connect."));
            });
          });
        }
        return sleep(POLL_MS).then(step);
      });
    }
    return step();
  }

  function handleJoin(event) {
    event.preventDefault();
    if (busy) return;
    var choice = selectedChoice();
    var ssid = choice.ssid;
    var security = choice.security;
    var password = needsPassword(security) ? pwEl.value : "";
    clearPassword();
    clearNotice();

    if (!ssid || (typeof TextEncoder !== "undefined" && new TextEncoder().encode(ssid).length > 32)) {
      showNotice("action_needed", i18nText("configure.wifi.error.invalid_ssid", "Enter a valid Wi-Fi network name."));
      return;
    }
    if (security === "unsupported" || supportedSecurities.indexOf(security) < 0) {
      showNotice("warning", i18nText("configure.wifi.error.unsupported_security", "This network's security type is not supported on this panel."));
      return;
    }
    if (needsPassword(security) && (password.length < 8 || password.length > 63)) {
      showNotice("action_needed", i18nText("configure.wifi.error.invalid_password", "Wi-Fi passwords must be 8 to 63 characters."));
      return;
    }

    var token = ++runToken;
    setBusy(true);
    statusEl.textContent = i18nText("configure.wifi.status.connecting", "Connecting to {ssid}…", { ssid: ssid });
    apiJson("api/v1/wifi/join", "POST", {
      ssid: ssid,
      security: security,
      password: password,
      hidden: Boolean(choice.hidden)
    }).then(function (res) {
      password = "";
      if (token !== runToken) return;
      if (res.status === 200 && res.data && res.data.ok === true) {
        var isSuggestion = res.data.mode === "suggestion";
        var netId = typeof res.data.net_id === "number" ? res.data.net_id : null;
        var added = res.data.added === true;
        return pollJoin(token, ssid, isSuggestion, netId, added);
      }
      var err = res.data && res.data.error;
      if (err === "invalid_ssid") {
        showNotice("action_needed", i18nText("configure.wifi.error.invalid_ssid", "Enter a valid Wi-Fi network name."));
      } else if (err === "invalid_password") {
        showNotice("action_needed", i18nText("configure.wifi.error.invalid_password", "Wi-Fi passwords must be 8 to 63 characters."));
      } else if (err === "unsupported_security") {
        showNotice("warning", i18nText("configure.wifi.error.unsupported_security", "This network's security type is not supported on this panel."));
      } else if (err === "suggestions_disallowed") {
        showNotice("action_needed", i18nText("configure.wifi.error.suggestions_disallowed", "Wi-Fi suggestions are disallowed for Panel Assistant. Join from Android's Wi-Fi settings instead."));
      } else if (err === "wifi_enable_failed") {
        showNotice("action_needed", i18nText("configure.wifi.error.wifi_off", "Turn Wi-Fi on in Android settings first, then try again."));
      } else {
        showNotice("warning", i18nText("configure.wifi.error.join_failed", "Could not join that Wi-Fi network."));
      }
      return refreshStatus(token);
    }).catch(function () {
      password = "";
      if (token !== runToken) return;
      showNotice("warning", i18nText("configure.wifi.error.join_failed", "Could not join that Wi-Fi network."));
      statusEl.textContent = i18nText("configure.wifi.status.unavailable", "Could not read Wi-Fi status.");
    }).then(function () {
      if (token === runToken) setBusy(false);
    });
  }

  networkEl.addEventListener("change", function () { clearNotice(); clearPassword(); syncFields(); });
  securityEl.addEventListener("change", function () { clearNotice(); clearPassword(); syncFields(); });
  ssidEl.addEventListener("input", function () { clearPassword(); });
  togglePwBtn.addEventListener("click", function () {
    var showing = pwEl.type === "text";
    pwEl.type = showing ? "password" : "text";
    togglePwBtn.textContent = showing
      ? i18nText("configure.wifi.action.show_password", "Show")
      : i18nText("configure.wifi.action.hide_password", "Hide");
  });
  scanBtn.addEventListener("click", function () { if (!busy) runScan(); });
  formEl.addEventListener("submit", handleJoin);
  window.addEventListener("pagehide", function () { runToken++; clearPassword(); });
  window.addEventListener("beforeunload", function () { runToken++; clearPassword(); });

  // Initial status & capability probe.
  apiJson("api/v1/wifi/status", "GET").then(function (st) {
    if (st.status !== 200 || !st.data || st.data.supported !== true) {
      formEl.hidden = true;
      renderStatus(st.data);
      showNotice("note", i18nText("configure.wifi.unsupported.title", "Use Android Wi-Fi settings"),
        i18nText("configure.wifi.unsupported.body", "Wi-Fi switching on this panel uses Android's own Wi-Fi settings."));
      return;
    }
    hiddenSupported = st.data.hidden_supported === true;
    populateSecurities(st.data.securities);
    renderStatus(st.data);
    formEl.hidden = false;
    return runScan();
  }).catch(function () {
    statusEl.textContent = i18nText("configure.wifi.status.unavailable", "Could not read Wi-Fi status.");
  });
})();
