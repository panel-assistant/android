package io.panelassistant.android.http

import io.panelassistant.android.i18n.Strings as AppStrings

/** Read-only guidance for older Panel Assistant integrations that request this embedded page. */
internal fun profilesBody(strings: AppStrings, managementGuidance: String): String = """
  <section class="card">
    <h2>${esc(strings.get("shell.nav.profile"))}</h2>
    <p id="profile-management">${esc(managementGuidance)}</p>
  </section>
""".trimIndent()
