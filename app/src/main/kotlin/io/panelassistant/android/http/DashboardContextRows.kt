package io.panelassistant.android.http

import io.panelassistant.android.i18n.Strings as AppStrings

internal fun contextRowsHtml(
    keys: List<String>,
    reportingQuirk: String?,
    strings: AppStrings,
    valueFor: (String) -> String?,
): String {
    val rows = keys.mapNotNull { key ->
        val current = valueFor(key)
        current?.let { value ->
            val label = factLabel(key, strings)
            val cellId = when (key) {
                "HA lifecycle" -> " id=\"halifecell\""
                "HA network path" -> " id=\"hanetcell\""
                else -> ""
            }
            "<tr><th>${esc(label)}</th><td$cellId>${esc(localizedRuntimeValue(key, value, strings))}</td></tr>"
        }
    }.toMutableList()
    reportingQuirk?.let {
        rows += "<tr><th>${esc(factLabel("System WebView reporting", strings))}</th><td>${esc(it)}</td></tr>"
    }
    return rows.joinToString("\n")
}
