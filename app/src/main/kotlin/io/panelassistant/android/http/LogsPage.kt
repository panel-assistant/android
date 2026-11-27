package io.panelassistant.android.http

import io.panelassistant.android.i18n.Strings as AppStrings

/** Read-only guidance for older Panel Assistant integrations that request this embedded page. */
internal fun logsBody(strings: AppStrings): String = """
  <section class="card">
    <h2>${esc(strings.get("shell.nav.logs"))}</h2>
    <p id="logs-management">${esc(strings.get("logs.management.central"))}</p>
  </section>
""".trimIndent()
