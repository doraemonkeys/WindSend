package com.doraemon.windsend.releaseconfig

/**
 * Resolved Android `defaultConfig` version coordinates.
 */
data class ResolvedAndroidVersion(
    val versionName: String,
    val versionCode: Int,
)

/**
 * Resolves native Android versionName / versionCode from Gradle properties, environment overrides,
 * and `android/version.properties`, deriving a strictly monotonic `versionCode` from SemVer unless
 * an explicit override is supplied.
 */
object AndroidVersionResolver {
    const val PROP_VERSION_NAME: String = "versionName"
    const val PROP_VERSION_CODE: String = "versionCode"

    const val GRADLE_PROP_VERSION_NAME: String = "windsend.versionName"
    const val GRADLE_PROP_VERSION_CODE: String = "windsend.versionCode"

    const val ENV_VERSION_NAME: String = "WINDSEND_ANDROID_VERSION_NAME"
    const val ENV_VERSION_CODE: String = "WINDSEND_ANDROID_VERSION_CODE"

    // Layout: MMM_mm_pp_ss -> max 2_099_999_999, staying below Android's 2_100_000_000 Play limit
    // while preserving strict monotonic ordering across dev < alpha < beta < rc < stable.
    private const val MAX_MAJOR: Int = 2099
    private const val MAX_MINOR: Int = 99
    private const val MAX_PATCH: Int = 99
    private const val MAJOR_MULTIPLIER: Int = 1_000_000
    private const val MINOR_MULTIPLIER: Int = 10_000
    private const val PATCH_MULTIPLIER: Int = 100

    private const val UNKNOWN_PRERELEASE_SLOT: Int = 0
    private const val DEV_SLOT_BASE: Int = 1
    private const val DEV_MAX_INDEX: Int = 9
    private const val ALPHA_SLOT_BASE: Int = 11
    private const val ALPHA_MAX_INDEX: Int = 29
    private const val BETA_SLOT_BASE: Int = 41
    private const val BETA_MAX_INDEX: Int = 29
    private const val RC_SLOT_BASE: Int = 71
    private const val RC_MAX_INDEX: Int = 27
    private const val STABLE_PRERELEASE_SLOT: Int = 99

    private val SEMVER_REGEX = Regex(
        """^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""",
    )

    fun resolve(
        gradleVersionName: String? = null,
        gradleVersionCode: String? = null,
        env: Map<String, String> = emptyMap(),
        versionProperties: Map<String, String> = emptyMap(),
    ): ResolvedAndroidVersion {
        val overriddenVersionName = firstNonBlank(gradleVersionName, env[ENV_VERSION_NAME])
        val versionName = overriddenVersionName
            ?: firstNonBlank(versionProperties[PROP_VERSION_NAME])
            ?: throw IllegalArgumentException(
                "Missing Android versionName. Set '$PROP_VERSION_NAME' in android/version.properties " +
                    "or pass -P$GRADLE_PROP_VERSION_NAME=<semver>.",
            )

        val explicitOverrideCode = firstNonBlank(gradleVersionCode, env[ENV_VERSION_CODE])
        // Ignore a static versionCode in version.properties when versionName is overridden via
        // CLI/env so an ad-hoc build never pairs a newer versionName with a stale versionCode.
        val rawVersionCode = explicitOverrideCode
            ?: if (overriddenVersionName == null) {
                firstNonBlank(versionProperties[PROP_VERSION_CODE])
            } else {
                null
            }

        val versionCode = if (rawVersionCode != null) {
            parsePositiveVersionCode(rawVersionCode)
        } else {
            deriveVersionCode(versionName)
        }

        return ResolvedAndroidVersion(
            versionName = versionName,
            versionCode = versionCode,
        )
    }

    fun deriveVersionCode(versionName: String): Int {
        val match = SEMVER_REGEX.matchEntire(versionName.trim())
            ?: throw IllegalArgumentException(
                "Cannot derive Android versionCode from '$versionName'. Expected SemVer " +
                    "'MAJOR.MINOR.PATCH[-prerelease]' (without a leading 'v'), or provide an explicit " +
                    "versionCode via -P$GRADLE_PROP_VERSION_CODE=<int>.",
            )

        val major = parseBoundedComponent(match.groupValues[1], "major", MAX_MAJOR, versionName)
        val minor = parseBoundedComponent(match.groupValues[2], "minor", MAX_MINOR, versionName)
        val patch = parseBoundedComponent(match.groupValues[3], "patch", MAX_PATCH, versionName)
        val preRelease = match.groupValues[4].takeIf { it.isNotEmpty() }
        val preReleaseSlot = computePreReleaseSlot(preRelease, versionName)

        val code = major * MAJOR_MULTIPLIER +
            minor * MINOR_MULTIPLIER +
            patch * PATCH_MULTIPLIER +
            preReleaseSlot
        require(code >= 1) {
            "Derived Android versionCode for '$versionName' must be >= 1; provide an explicit " +
                "versionCode via -P$GRADLE_PROP_VERSION_CODE=<int>."
        }
        return code
    }

    private fun parsePositiveVersionCode(raw: String): Int {
        val parsed = raw.toIntOrNull()
        require(parsed != null && parsed >= 1) {
            "Invalid Android versionCode '$raw': expected a positive integer (>= 1)."
        }
        return parsed
    }

    private fun parseBoundedComponent(
        raw: String,
        label: String,
        maxInclusive: Int,
        versionName: String,
    ): Int {
        val value = raw.toIntOrNull()
        require(value != null && value in 0..maxInclusive) {
            "SemVer $label '$raw' in '$versionName' exceeds auto-derivation range 0..$maxInclusive; " +
                "set an explicit versionCode via -P$GRADLE_PROP_VERSION_CODE=<int>."
        }
        return value
    }

    private fun computePreReleaseSlot(preRelease: String?, versionName: String): Int {
        if (preRelease == null) {
            return STABLE_PRERELEASE_SLOT
        }
        val tokens = preRelease.split('.')
        val channel = tokens.first().lowercase()
        val (base, maxIndex) = when (channel) {
            "dev" -> DEV_SLOT_BASE to DEV_MAX_INDEX
            "alpha" -> ALPHA_SLOT_BASE to ALPHA_MAX_INDEX
            "beta" -> BETA_SLOT_BASE to BETA_MAX_INDEX
            "rc" -> RC_SLOT_BASE to RC_MAX_INDEX
            else -> return UNKNOWN_PRERELEASE_SLOT
        }

        // Reject multi-part or non-numeric qualifiers on known channels rather than silently
        // collapsing distinct prerelease versions onto the same Android versionCode.
        require(tokens.size <= 2) {
            "Unsupported prerelease format '$preRelease' in '$versionName'; expected '$channel' or " +
                "'$channel.<0..$maxIndex>', or set an explicit versionCode."
        }
        val index = if (tokens.size == 1) {
            0
        } else {
            val parsed = tokens[1].toIntOrNull()
            require(parsed != null && parsed in 0..maxIndex) {
                "Prerelease index '${tokens[1]}' in '$versionName' is outside 0..$maxIndex; " +
                    "set an explicit versionCode via -P$GRADLE_PROP_VERSION_CODE=<int>."
            }
            parsed
        }
        return base + index
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) }
}
