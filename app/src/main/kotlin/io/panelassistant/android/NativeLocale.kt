package io.panelassistant.android

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.ConfigurationCompat
import androidx.core.os.LocaleListCompat
import io.panelassistant.android.i18n.AppLocale
import io.panelassistant.android.security.SensitiveOperation
import io.panelassistant.android.util.HaTransportFault
import java.util.Locale

/** Keep native Android resources aligned with ha-paneld's locale-selection policy. */
internal object NativeLocale {
    @Volatile private var resourceLanguageTag: String? = null

    /**
     * Runs [AppCompatDelegate.setApplicationLocales], which must run on the main thread: inline there,
     * otherwise posted to the main looper. HTTP config saves call [apply] from a request thread.
     */
    @Volatile internal var mainThreadPoster: (Runnable) -> Unit = { task ->
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else Handler(Looper.getMainLooper()).post(task)
    }

    /** Read only [PreDatabaseSettings.FILE]; Guard DB recovery must not construct Config/AppState. */
    fun applyBeforeDatabase(context: Context) {
        val raw = runCatching {
            context.applicationContext
                .getSharedPreferences(PreDatabaseSettings.FILE, Context.MODE_PRIVATE)
                .getString(PreDatabaseSettings.UI_LANGUAGE_KEY, AUTO_LANGUAGE)
        }.getOrNull()
        apply(raw ?: AUTO_LANGUAGE)
    }

    fun apply(raw: String) {
        val automatic = raw.equals(AUTO_LANGUAGE, ignoreCase = true)
        val locale = if (automatic) {
            val systemTag = systemLanguageTag()
            // Keep regional and script choices aligned with the panel's HTML language.
            when (Locale.forLanguageTag(systemTag.orEmpty()).language) {
                "pt", "zh", "no", "nb", "nn" -> AppLocale.automatic(systemTag) ?: AppLocale.ENGLISH
                else -> AppLocale.automaticLocaleOverride(systemTag, AppLocale.RELEASE_LOCALES)
            }
        } else {
            AppLocale.canonical(raw, allowPseudo = BuildConfig.DEBUG)
        }
        resourceLanguageTag = locale
        val desired = locale?.let(LocaleListCompat::forLanguageTags) ?: LocaleListCompat.getEmptyLocaleList()
        mainThreadPoster(Runnable {
            if (AppCompatDelegate.getApplicationLocales().toLanguageTags() != desired.toLanguageTags()) {
                AppCompatDelegate.setApplicationLocales(desired)
            }
        })
    }

    private fun systemLanguageTag(): String? =
        ConfigurationCompat.getLocales(Resources.getSystem().configuration)[0]?.toLanguageTag()

    fun string(context: Context, @StringRes id: Int, vararg formatArgs: Any): String {
        val localized = localized(context)
        return if (formatArgs.isEmpty()) localized.getString(id) else localized.getString(id, *formatArgs)
    }

    /** [context] in the panel's own language, for a plain Activity that AppCompat's locale does not reach. */
    fun localized(context: Context): Context {
        val tag = resourceLanguageTag ?: return context
        val configuration = Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(tag))
        }
        return context.createConfigurationContext(configuration)
    }

    private const val AUTO_LANGUAGE = "auto"
}

/**
 * The `config` settings read in `Application.onCreate` before the database opens: that runs inside the
 * `startForegroundService` deadline on a cold start, where opening the protected database costs whole
 * seconds on slow panel hardware. `PreDatabaseSettingsPersistence` copies them into [FILE] on every
 * durable `config` write, and `PaneldService.onCreate` re-asserts the database value once it has
 * promoted to the foreground. The file name is the one earlier builds mirrored all of `config` into,
 * so an updated panel starts with its own language and theme before the first rewrite trims it.
 */
internal object PreDatabaseSettings {
    const val NAMESPACE = "config"
    const val FILE = "ha-paneld"
    const val UI_LANGUAGE_KEY = "ui_language"
    const val DARK_MODE_KEY = "dark_mode"
    val KEYS = setOf(UI_LANGUAGE_KEY, DARK_MODE_KEY)
}

/**
 * Read `dark_mode` from [PreDatabaseSettings.FILE], without constructing Config/AppState; same contract
 * as [NativeLocale.applyBeforeDatabase]. The default matches the `dark_mode` SettingSpec default
 * (`true`), so a panel whose file predates the key themes exactly as the registry says it should.
 */
internal fun darkModeBeforeDatabase(context: Context): Boolean = runCatching {
    context.applicationContext
        .getSharedPreferences(PreDatabaseSettings.FILE, Context.MODE_PRIVATE)
        .getBoolean(PreDatabaseSettings.DARK_MODE_KEY, DARK_MODE_DEFAULT)
}.getOrDefault(DARK_MODE_DEFAULT)

private const val DARK_MODE_DEFAULT = true

/** Services and early callbacks must also honor the selected native resource locale. */
internal fun Context.nativeString(@StringRes id: Int, vararg formatArgs: Any): String =
    NativeLocale.string(this, id, *formatArgs)

internal fun Context.localizedLabel(operation: SensitiveOperation): String = getString(
    when (operation) {
        SensitiveOperation.GUARD_DB_MAINTENANCE -> R.string.approval_op_guard_db
        SensitiveOperation.CAMERA_ENABLE -> R.string.approval_op_camera_enable
    },
)

/** A closed transport classification becomes user guidance; opaque platform text remains evidence. */
internal fun Context.localizedHaTransportFault(fault: HaTransportFault): String =
    getString(haTransportFaultResource(fault))

@StringRes
internal fun haTransportFaultResource(fault: HaTransportFault): Int =
    when (fault) {
        HaTransportFault.NONE -> R.string.ha_transport_not_ready
        HaTransportFault.TLS_TRUST -> R.string.ha_transport_tls_trust
        HaTransportFault.TLS_OTHER -> R.string.ha_transport_secure_connection
        HaTransportFault.DNS -> R.string.ha_transport_name_not_found
        HaTransportFault.TIMEOUT -> R.string.ha_transport_timeout
        HaTransportFault.REFUSED -> R.string.ha_transport_refused
        HaTransportFault.UNREACHABLE -> R.string.ha_transport_no_route
        HaTransportFault.HTTP_STATUS -> R.string.ha_transport_error_answer
        HaTransportFault.PROTOCOL -> R.string.ha_transport_unusable_answer
        HaTransportFault.UNKNOWN -> R.string.ha_transport_unexplained
    }
