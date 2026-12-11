package com.doraemon.windsend.platform

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import java.util.Locale

/**
 * Supported in-app language overrides.
 *
 * On Android 13+ (API 33+), selection delegates directly to framework [LocaleManager] (persisted
 * by the OS with zero cold-start disk I/O and integrated with System Settings -> App Languages).
 * On Android 8–12 (API 26–32), selection hydrates asynchronously via `AppSettingsStore` and
 * applies via Compose [ProvideAppLocale] without pulling in `androidx.appcompat`.
 */
enum class AppLanguage(val languageTag: String?) {
    FOLLOW_SYSTEM(null),
    ENGLISH("en"),
    CHINESE("zh"),
    ;

    companion object {
        fun fromLanguageTag(rawTag: String?): AppLanguage {
            val normalized = rawTag
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.substringBefore(',')
                ?.trim()
                .orEmpty()
            return when {
                normalized.isEmpty() -> FOLLOW_SYSTEM
                normalized == "zh" || normalized.startsWith("zh-") || normalized.startsWith("zh_") -> CHINESE
                normalized == "en" || normalized.startsWith("en-") || normalized.startsWith("en_") -> ENGLISH
                else -> FOLLOW_SYSTEM
            }
        }
    }
}

object AppLocaleManager {
    fun currentLanguage(context: Context, fallbackStored: AppLanguage): AppLanguage {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val manager = context.getSystemService(LocaleManager::class.java)
            val tags = manager?.applicationLocales?.toLanguageTags().orEmpty()
            return AppLanguage.fromLanguageTag(tags)
        }
        return fallbackStored
    }

    /**
     * Applies [language] at the platform level on API 33+ (causing Activity recreation automatically).
     * Returns `true` when handled by framework [LocaleManager], `false` when caller relies on
     * pre-API-33 in-app state persistence + [ProvideAppLocale].
     */
    fun applyPlatformLocale(context: Context, language: AppLanguage): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return false
        }
        val manager = context.getSystemService(LocaleManager::class.java) ?: return false
        val targetList = when (val tag = language.languageTag) {
            null -> LocaleList.getEmptyLocaleList()
            else -> LocaleList.forLanguageTags(tag)
        }
        if (manager.applicationLocales != targetList) {
            manager.applicationLocales = targetList
        }
        return true
    }

    fun localizedConfiguration(baseConfig: Configuration, language: AppLanguage): Configuration {
        val tag = language.languageTag ?: return baseConfig
        val locale = Locale.forLanguageTag(tag)
        return Configuration(baseConfig).apply {
            setLocales(LocaleList(locale))
        }
    }
}

/**
 * Applies pre-API-33 per-app locale overrides cleanly inside Compose without AppCompat or
 * synchronous cold-start disk I/O. On API 33+, the OS already supplies localized Activity resources
 * before `onCreate()`, so this becomes a zero-cost pass-through.
 */
@Composable
fun ProvideAppLocale(
    language: AppLanguage,
    content: @Composable () -> Unit,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || language == AppLanguage.FOLLOW_SYSTEM) {
        content()
        return
    }
    val baseContext = LocalContext.current
    val baseConfig = LocalConfiguration.current
    val localizedConfig = remember(baseConfig, language) {
        AppLocaleManager.localizedConfiguration(baseConfig, language)
    }
    val localizedContext = remember(baseContext, localizedConfig) {
        baseContext.createConfigurationContext(localizedConfig)
    }
    CompositionLocalProvider(
        LocalContext provides localizedContext,
        LocalConfiguration provides localizedConfig,
        LocalResources provides localizedContext.resources,
        content = content,
    )
}
