package io.panelassistant.android.http

import io.panelassistant.android.i18n.Strings as AppStrings

/** Local profile status; authoring and delivery belong to Panel Assistant. */
internal fun profilesBody(strings: AppStrings): String = """
<main class="profile-page">
  <section class="card">
    <h2>${esc(strings.get("shell.nav.profile"))}</h2>
    <p id="profile-management">${esc(strings.get("profiles.management.central"))}</p>
    <p>${esc(strings.get("profiles.management.offline"))}</p>
    <div id="profile-status" role="status" aria-live="polite">${esc(strings.get("profiles.status.loading_catalog"))}</div>
    <dl id="profile-runtime"></dl>
    <div id="profile-catalog-issues"></div>
  </section>
</main>
<script src="assets/profiles.js"></script>"""
