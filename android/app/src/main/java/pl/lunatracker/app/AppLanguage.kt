package pl.lunatracker.app

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.core.content.edit
import java.util.Locale

internal enum class AppLanguage(val tag: String, val label: Int) {
    SYSTEM("", R.string.language_system), POLISH("pl", R.string.language_polish), ENGLISH("en", R.string.language_english),
}

private val Context.settings get() = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
private const val LANGUAGE = "language"

internal fun Context.appLanguage(): AppLanguage {
    val tag = if (Build.VERSION.SDK_INT >= 33) {
        val locales = getSystemService(LocaleManager::class.java).applicationLocales
        if (locales.isEmpty) null else locales[0].language
    } else settings.getString(LANGUAGE, null)
    return AppLanguage.entries.firstOrNull { it.tag == tag } ?: AppLanguage.SYSTEM
}

// Android 13+ persists the choice and also exposes it in the system's per-app language picker.
internal fun Activity.selectLanguage(language: AppLanguage) {
    if (language == appLanguage()) return
    if (Build.VERSION.SDK_INT >= 33) {
        getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(language.tag)
    } else {
        settings.edit { putString(LANGUAGE, language.tag) }
        recreate()
    }
}

internal fun Context.localized(): Context {
    if (Build.VERSION.SDK_INT >= 33) return this
    val language = appLanguage()
    if (language == AppLanguage.SYSTEM) return this
    return createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(language.tag)) })
}
