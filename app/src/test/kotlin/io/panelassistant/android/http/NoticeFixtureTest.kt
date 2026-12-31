package io.panelassistant.android.http

import java.io.File
import org.json.JSONArray
import org.junit.Test

/** The rows [notice] draws, for tools/test/notice-parity.test.mjs to compare with the page's own `HaNotice.row`. */
class NoticeFixtureTest {
    @Test fun `export server notice rows for the browser parity test`() {
        val rows = JSONArray()
        for ((severity, title, detail, action) in listOf(
            listOf("action_needed", "Database storage failure", "Recovery is not yet verified.", "Open logs"),
            listOf("warning", "Panel Assistant is required", "", ""),
            listOf("note", "", "Found on your network: panel.example.", ""),
        )) {
            val html = notice(NoticeSeverity.entries.first { it.wire == severity }, englishCatalogue, title, detail, action)
            rows.put(JSONArray(listOf(JSONArray(listOf(severity, title, detail, action)), html)))
        }
        File("build/test-fixtures/notices").apply { mkdirs() }.resolve("rows.json").writeText(rows.toString())
    }
}
