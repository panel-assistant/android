package io.panelassistant.android.dashboard

import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import io.panelassistant.android.PreDatabaseSettings
import io.panelassistant.android.config.SettingsRegistry
import java.io.File

/** Settings a version before 1.0 stored. This app refuses to open them and leaves every file as it is. */
internal object SettingsBeforeVersion1 {
    class Refused : SQLException("the settings on this panel are from before version 1.0")

    /**
     * For the main thread. Versions before 1.0 kept a copy of every setting in the XML file, and 1.0 removes it,
     * so on any other panel this opens no database.
     */
    fun present(context: Context): Boolean = isBefore(copiedSchema(context)) && isBefore(schema(context))

    /**
     * Throws [Refused] for such settings. Where their copy is missing, it notes their version there first, so that
     * the next start says why instead of failing again.
     */
    fun refuseStored(context: Context) {
        val schema = schema(context)
        if (!isBefore(schema)) return
        if (copiedSchema(context) != schema) copy(context).edit().putInt(SettingsRegistry.SCHEMA_KEY, schema!!).commit()
        throw Refused()
    }

    /** The database decides; the copy counts only when the database cannot say, as when it is damaged. */
    private fun schema(context: Context): Int? =
        storedSchema(context.getDatabasePath(DatabaseCompatibilityBoundary.DATABASE_NAME)) ?: copiedSchema(context)

    private fun copy(context: Context) = context.getSharedPreferences(PreDatabaseSettings.FILE, Context.MODE_PRIVATE)

    /** Null, where nothing is stored, is a new panel. */
    private fun isBefore(schema: Int?): Boolean = schema != null && SettingsRegistry.isBeforeVersion1(schema)

    private fun copiedSchema(context: Context): Int? = runCatching {
        copy(context).run { if (contains(SettingsRegistry.SCHEMA_KEY)) getInt(SettingsRegistry.SCHEMA_KEY, 0) else null }
    }.getOrNull()

    private fun storedSchema(database: File): Int? = if (!database.isFile) null else runCatching {
        SQLiteDatabase.openDatabase(
            database.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        ) { }.use { db ->
            db.rawQuery(
                "SELECT value_text FROM app_state WHERE namespace=? AND state_key=?",
                arrayOf(PreDatabaseSettings.NAMESPACE, SettingsRegistry.SCHEMA_KEY),
            ).use { if (it.moveToFirst()) it.getString(0).toIntOrNull() else null }
        }
    }.getOrNull()
}
