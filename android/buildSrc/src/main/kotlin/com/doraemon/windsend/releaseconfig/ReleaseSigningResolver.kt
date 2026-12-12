package com.doraemon.windsend.releaseconfig

/**
 * Exhaustive signing outcome for native Android release builds.
 */
sealed interface ReleaseSigningResolution {
    data class Configured(
        val storeFilePath: String,
        val storePassword: String,
        val keyAlias: String,
        val keyPassword: String,
    ) : ReleaseSigningResolution {
        // Never print signing secrets if this object reaches Gradle or CI diagnostic logs.
        override fun toString(): String =
            "Configured(storeFilePath=$storeFilePath, keyAlias=$keyAlias, storePassword=***, keyPassword=***)"
    }

    data object DebugFallback : ReleaseSigningResolution

    data object Unsigned : ReleaseSigningResolution

    data class Invalid(val reason: String) : ReleaseSigningResolution
}

/**
 * Resolves native Android release signing configuration without blocking debug/test tasks.
 *
 * Precedence per field:
 * 1. Explicit native env vars (`WINDSEND_ANDROID_*`)
 * 2. Local `android/app/key.properties`
 * 3. Shared CI legacy env vars (`KEY_PATH`, `KEY_STORE_PASSWORD`, `ALIAS`, `KEY_PASSWORD`)
 */
object ReleaseSigningResolver {
    const val KEY_STORE_FILE: String = "storeFile"
    const val KEY_STORE_PASSWORD: String = "storePassword"
    const val KEY_ALIAS: String = "keyAlias"
    const val KEY_PASSWORD: String = "keyPassword"

    const val ENV_NATIVE_STORE_FILE: String = "WINDSEND_ANDROID_STORE_FILE"
    const val ENV_NATIVE_STORE_PASSWORD: String = "WINDSEND_ANDROID_STORE_PASSWORD"
    const val ENV_NATIVE_KEY_ALIAS: String = "WINDSEND_ANDROID_KEY_ALIAS"
    const val ENV_NATIVE_KEY_PASSWORD: String = "WINDSEND_ANDROID_KEY_PASSWORD"

    const val ENV_LEGACY_STORE_FILE: String = "KEY_PATH"
    const val ENV_LEGACY_STORE_PASSWORD: String = "KEY_STORE_PASSWORD"
    const val ENV_LEGACY_KEY_ALIAS: String = "ALIAS"
    const val ENV_LEGACY_KEY_PASSWORD: String = "KEY_PASSWORD"

    const val GRADLE_PROP_SIGN_WITH_DEBUG: String = "windsend.signReleaseWithDebug"
    const val GRADLE_PROP_REQUIRE_SIGNING: String = "windsend.requireReleaseSigning"
    const val ENV_REQUIRE_SIGNING: String = "WINDSEND_ANDROID_REQUIRE_RELEASE_SIGNING"

    fun resolve(
        requireReleaseSigning: Boolean,
        signReleaseWithDebug: Boolean,
        keyPropertiesPresent: Boolean,
        keyProperties: Map<String, String> = emptyMap(),
        env: Map<String, String> = emptyMap(),
        storeFileExists: (String) -> Boolean,
    ): ReleaseSigningResolution {
        val storeFilePath = resolveField(
            nativeEnvKey = ENV_NATIVE_STORE_FILE,
            propKey = KEY_STORE_FILE,
            legacyEnvKey = ENV_LEGACY_STORE_FILE,
            keyProperties = keyProperties,
            env = env,
        )
        val storePassword = resolveField(
            nativeEnvKey = ENV_NATIVE_STORE_PASSWORD,
            propKey = KEY_STORE_PASSWORD,
            legacyEnvKey = ENV_LEGACY_STORE_PASSWORD,
            keyProperties = keyProperties,
            env = env,
        )
        val keyAlias = resolveField(
            nativeEnvKey = ENV_NATIVE_KEY_ALIAS,
            propKey = KEY_ALIAS,
            legacyEnvKey = ENV_LEGACY_KEY_ALIAS,
            keyProperties = keyProperties,
            env = env,
        )
        val keyPassword = resolveField(
            nativeEnvKey = ENV_NATIVE_KEY_PASSWORD,
            propKey = KEY_PASSWORD,
            legacyEnvKey = ENV_LEGACY_KEY_PASSWORD,
            keyProperties = keyProperties,
            env = env,
        )

        val missingFields = buildList {
            if (storeFilePath == null) add(KEY_STORE_FILE)
            if (storePassword == null) add(KEY_STORE_PASSWORD)
            if (keyAlias == null) add(KEY_ALIAS)
            if (keyPassword == null) add(KEY_PASSWORD)
        }

        if (missingFields.isEmpty()) {
            val resolvedPath = storeFilePath!!
            if (!storeFileExists(resolvedPath)) {
                return ReleaseSigningResolution.Invalid(
                    "Release keystore file not found: '$resolvedPath'. " +
                        "Paths in android/app/key.properties resolve relative to android/app/ unless absolute.",
                )
            }
            return ReleaseSigningResolution.Configured(
                storeFilePath = resolvedPath,
                storePassword = storePassword!!,
                keyAlias = keyAlias!!,
                keyPassword = keyPassword!!,
            )
        }

        // Ignore legacy ALIAS alone when deciding signing intent because ALIAS is a generic shell
        // variable name that may exist on unrelated developer machines.
        val signingAttempted = keyPropertiesPresent ||
            hasAnyNonBlank(
                env[ENV_NATIVE_STORE_FILE],
                env[ENV_NATIVE_STORE_PASSWORD],
                env[ENV_NATIVE_KEY_ALIAS],
                env[ENV_NATIVE_KEY_PASSWORD],
                env[ENV_LEGACY_STORE_FILE],
                env[ENV_LEGACY_STORE_PASSWORD],
                env[ENV_LEGACY_KEY_PASSWORD],
            )

        if (signingAttempted) {
            return ReleaseSigningResolution.Invalid(
                "Incomplete release signing configuration; missing: ${missingFields.joinToString(", ")}. " +
                    "Provide all four fields in android/app/key.properties or WINDSEND_ANDROID_* environment variables.",
            )
        }

        if (requireReleaseSigning) {
            return ReleaseSigningResolution.Invalid(
                "Release signing is required (-P$GRADLE_PROP_REQUIRE_SIGNING=true), but no release " +
                    "keystore is configured. Configure android/app/key.properties or WINDSEND_ANDROID_* " +
                    "environment variables (debug signing fallback is rejected when signing is required).",
            )
        }

        return if (signReleaseWithDebug) {
            ReleaseSigningResolution.DebugFallback
        } else {
            ReleaseSigningResolution.Unsigned
        }
    }

    private fun resolveField(
        nativeEnvKey: String,
        propKey: String,
        legacyEnvKey: String,
        keyProperties: Map<String, String>,
        env: Map<String, String>,
    ): String? = firstNonBlank(env[nativeEnvKey], keyProperties[propKey], env[legacyEnvKey])

    private fun hasAnyNonBlank(vararg values: String?): Boolean =
        values.any { !it.isNullOrBlank() }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) }
}
