// Shared explicit repair/acknowledgement interaction for Information, Configure, and Install banners.
(function () {
  "use strict";
  var t = window.HaI18n.t;
  function repairMessage(body) {
    if (body && body.status === 'repaired') return t('runtime.power_safety.repair.repaired', body.message || 'Power safety repaired and verified.') + ' ' + t('runtime.power_safety.repair.refreshing', 'Refreshing…');
    if (body && body.status === 'partial') return t('runtime.power_safety.repair.partial', body.message || 'Power safety repair was partial. No reboot was attempted.');
    return t('runtime.power_safety.repair.failed_no_reboot', body && body.message || 'Power safety repair failed; no reboot was attempted.');
  }

  function send(op, args) {
    return window.PaneldTransport.request(op, args).then(function (reply) {
      if (reply.outcome === 'failed' && reply.result == null) throw new Error('no answer');
      var body = reply.result;
      if (typeof body === 'string') body = { message: body };
      return { reply: reply, body: body && typeof body === 'object' ? body : {} };
    });
  }

  function offerAcknowledgement(form, body) {
    var powerSafety = body && body.power_safety;
    var fingerprint = powerSafety && powerSafety.acknowledgement_fingerprint;
    if (!powerSafety || !powerSafety.acknowledge_available || !fingerprint) return false;
    form.removeAttribute('data-power-safety-repair');
    form.setAttribute('data-power-safety-acknowledge', '');
    var hidden = document.createElement('input');
    hidden.type = 'hidden';
    hidden.name = 'fingerprint';
    hidden.value = fingerprint;
    form.insertBefore(hidden, form.firstChild);
    var button = form.querySelector('button[type="submit"]');
    if (button) {
      button.disabled = false;
      button.textContent = t('runtime.power_safety.button.hide', 'Hide this caution');
      button.removeAttribute('title');
    }
    var result = form.querySelector('.power-safety-repair-result');
    if (result) result.className = 'power-safety-acknowledge-result';
    return true;
  }

  document.addEventListener('submit', function (event) {
    var form = event.target;
    if (!form || !form.matches) return;
    if (form.matches('form[data-power-safety-acknowledge]')) {
      event.preventDefault();
      var acknowledgeButton = form.querySelector('button[type="submit"]');
      var acknowledgeResult = form.querySelector('.power-safety-acknowledge-result');
      if (acknowledgeButton) acknowledgeButton.disabled = true;
      if (acknowledgeResult) acknowledgeResult.textContent = t('runtime.power_safety.ack.saving', 'Saving acknowledgement…');
      var fields = {};
      new FormData(form).forEach(function (value, key) { fields[key] = value; });
      send('power_safety.acknowledge', fields)
        .then(function (reply) {
          var body = reply.body;
          if (reply.reply.outcome === 'applied' && body.acknowledged) {
            var banner = form.closest('[data-power-safety-banner]');
            if (banner) banner.remove();
            return;
          }
          if (acknowledgeResult) acknowledgeResult.textContent = body.error === 'stale-assessment' || body.error === 'not-acknowledgeable'
            ? t('runtime.power_safety.ack.changed', 'The panel\'s state has changed since this page was loaded, so the caution was not hidden. Reload this page to see the current state.')
            : t('runtime.power_safety.ack.not_hidden', body.message || 'The caution was not hidden. Reload this page and try again.');
          if (acknowledgeButton) acknowledgeButton.disabled = false;
        })
        .catch(function () {
          if (acknowledgeResult) acknowledgeResult.textContent = t('runtime.power_safety.ack.endpoint_failed', 'This page got no answer, so the caution may or may not have been hidden. Reload this page. If the caution is still there, select Hide this caution again.');
          if (acknowledgeButton) acknowledgeButton.disabled = false;
        });
      return;
    }
    if (!form.matches('form[data-power-safety-repair]')) return;
    event.preventDefault();
    var button = form.querySelector('button[type="submit"]');
    var result = form.querySelector('.power-safety-repair-result');
    if (button) button.disabled = true;
    if (result) result.textContent = t('runtime.power_safety.repair.applying', 'Applying and verifying…');
    send('power_safety.repair', {})
      .then(function (reply) {
          var outcome = reply.reply.outcome;
          var body = reply.body;
          if (result) result.textContent = repairMessage(body);
          if (outcome !== 'applied' || (body.status !== 'repaired' && body.status !== 'partial')) {
            if (button) button.disabled = false;
            return;
          }
          if (body.status === 'partial') {
            if (offerAcknowledgement(form, body)) {
              // Hide this caution now stands in this row, so the message says when to use it.
              if (result) result.textContent = t('runtime.power_safety.action.acknowledgeable', body.message || '');
            } else if (button) button.disabled = false;
            return;
          }
          setTimeout(function () { location.reload(); }, 1200);
      })
      .catch(function () {
        if (result) result.textContent = t('runtime.power_safety.repair.endpoint_failed', 'This page got no answer, so the repair may or may not have finished. Reload this page. If the message is still there, select Repair power safety again.');
        if (button) button.disabled = false;
      })
      .finally(function () {
        if (button && result && bodyRefreshing(result.textContent) === false) button.disabled = false;
      });
  });
  function bodyRefreshing(text) {
    return String(text || '').indexOf(t('runtime.power_safety.repair.refreshing', 'Refreshing…')) >= 0;
  }
})();
