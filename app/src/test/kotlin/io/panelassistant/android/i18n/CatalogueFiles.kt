package io.panelassistant.android.i18n

import java.security.MessageDigest
import org.json.JSONObject

/*
 * The catalogues under assets/i18n as translators keep them, for the contract tests over them. These only
 * read: the build checks every record before it writes what the app packages (tools/i18n_catalogue.py compact).
 */

/** The original machine-preview locales, which also show ordinary drafts (EARLY_ACCESS_LOCALES in the tool). */
internal val EARLY_ACCESS_LOCALES = setOf("nl", "pl", "uk", "cs", "pt-BR")

internal enum class TranslationState { ENGLISH_FALLBACK, MACHINE_DRAFT, MACHINE_CROSS_CHECKED, COMMUNITY_CORRECTED }

internal data class SourceString(val key: String, val text: String, val sourceHash: String, val placeholders: List<String>)

internal data class TargetString(val key: String, val text: String, val sourceHash: String, val state: TranslationState)

internal class SourceCatalogue(val strings: Map<String, SourceString>) {
    companion object {
        fun parse(json: String) = SourceCatalogue(records(json) { key, record ->
            SourceString(key, record.getString("text"), record.getString("sourceHash"), record.getJSONArray("placeholders").let { list -> List(list.length(), list::getString) })
        })
    }
}

internal class TargetCatalogue(val strings: Map<String, TargetString>) {
    companion object {
        fun parse(json: String) = TargetCatalogue(records(json) { key, record ->
            val state = TranslationState.valueOf(record.getString("state").uppercase().replace('-', '_'))
            TargetString(key, record.getString("text"), record.getString("sourceHash"), state)
        })
    }
}

private fun <T> records(json: String, read: (String, JSONObject) -> T): Map<String, T> {
    val strings = JSONObject(json).getJSONObject("strings")
    return strings.keys().asSequence().sorted().associateWith { read(it, strings.getJSONObject(it)) }
}

internal fun sourceHash(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
