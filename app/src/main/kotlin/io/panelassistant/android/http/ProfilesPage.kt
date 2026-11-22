package io.panelassistant.android.http

import io.panelassistant.android.i18n.Strings as AppStrings

/** Local status and recovery; profile authoring belongs to Panel Assistant. */
internal fun profilesBody(strings: AppStrings, managementGuidance: String?): String = """
<main class="profile-page">
  <section class="card">
    <h2>${esc(strings.get("shell.nav.profile"))}</h2>
    ${managementGuidance?.let { "<p id=\"profile-management\">${esc(it)}</p>" }.orEmpty()}
    <p>${esc(strings.get("profiles.management.offline"))}</p>
    <div id="profile-status" role="status" aria-live="polite">${esc(strings.get("profiles.status.loading_catalog"))}</div>
    <dl id="profile-runtime"></dl>
    <div id="profile-catalog-issues"></div>
    <p>
      <button class="pbtn" id="profile-auto" type="button"${hardenedApprovalAttrs(strings = strings)} disabled>${esc(strings.get("profiles.action.use_automatic"))}</button>
      <button class="pbtn" id="profile-rollback" type="button"${hardenedApprovalAttrs(strings = strings)} disabled>${esc(strings.get("profiles.action.rollback"))}</button>
      <button class="pbtn" id="profile-export" type="button" disabled>${esc(strings.get("profiles.action.export"))}</button>
    </p>
  </section>
</main>
<dialog id="profile-modal" aria-labelledby="profile-modal-title">
  <h2 id="profile-modal-title"></h2><p id="profile-modal-detail" style="white-space:pre-wrap;overflow-wrap:anywhere"></p>
  <p><button class="pbtn" id="profile-modal-cancel" type="button">${esc(strings.get("profiles.action.cancel"))}</button>
  <button class="pbtn primary" id="profile-modal-confirm" type="button"${hardenedApprovalAttrs(strings = strings)}>${esc(strings.get("profiles.action.confirm"))}</button></p>
</dialog>
<script src="assets/profiles.js"></script>"""
