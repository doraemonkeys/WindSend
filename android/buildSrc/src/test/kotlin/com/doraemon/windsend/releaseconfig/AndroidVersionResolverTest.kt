package com.doraemon.windsend.releaseconfig

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidVersionResolverTest {
    @Test
    fun `derives strictly monotonic version codes across prerelease and stable stages`() {
        val orderedVersions = listOf(
            "0.1.0-alpha",
            "0.1.0-alpha.1",
            "1.7.5",
            "1.7.6-nightly",
            "1.7.6-dev",
            "1.7.6-dev.1",
            "1.7.6-alpha",
            "1.7.6-alpha.1",
            "1.7.6-alpha.29",
            "1.7.6-beta",
            "1.7.6-beta.1",
            "1.7.6-rc",
            "1.7.6-rc.1",
            "1.7.6-rc.27",
            "1.7.6",
            "1.8.0",
            "2.0.0",
        )

        val codes = orderedVersions.map(AndroidVersionResolver::deriveVersionCode)
        assertEquals(1_070_599, AndroidVersionResolver.deriveVersionCode("1.7.5"))
        assertEquals(1_080_042, AndroidVersionResolver.deriveVersionCode("1.8.0-beta.1"))
        assertTrue(codes.first() > 1, "All derived codes should upgrade cleanly from legacy versionCode 1")
        for (index in 1 until codes.size) {
            assertTrue(
                codes[index] > codes[index - 1],
                "Expected ${orderedVersions[index]} (${codes[index]}) > " +
                    "${orderedVersions[index - 1]} (${codes[index - 1]})",
            )
        }
    }

    @Test
    fun `resolves precedence gradle over env over version properties`() {
        val resolved = AndroidVersionResolver.resolve(
            gradleVersionName = "1.9.0",
            env = mapOf(
                AndroidVersionResolver.ENV_VERSION_NAME to "1.8.0",
                AndroidVersionResolver.ENV_VERSION_CODE to "2000001",
            ),
            versionProperties = mapOf(
                AndroidVersionResolver.PROP_VERSION_NAME to "1.7.5",
                AndroidVersionResolver.PROP_VERSION_CODE to "1070500",
            ),
        )

        assertEquals("1.9.0", resolved.versionName)
        assertEquals(2_000_001, resolved.versionCode)
    }

    @Test
    fun `re-derives versionCode when versionName is overridden via gradle without versionCode override`() {
        val resolved = AndroidVersionResolver.resolve(
            gradleVersionName = "1.8.0-rc.2",
            versionProperties = mapOf(
                AndroidVersionResolver.PROP_VERSION_NAME to "1.7.5",
                AndroidVersionResolver.PROP_VERSION_CODE to "1070500",
            ),
        )

        assertEquals("1.8.0-rc.2", resolved.versionName)
        assertEquals(1_080_073, resolved.versionCode)
    }

    @Test
    fun `uses explicit versionCode from version properties when versionName is not overridden`() {
        val resolved = AndroidVersionResolver.resolve(
            versionProperties = mapOf(
                AndroidVersionResolver.PROP_VERSION_NAME to "1.7.5",
                AndroidVersionResolver.PROP_VERSION_CODE to "1070599",
            ),
        )

        assertEquals("1.7.5", resolved.versionName)
        assertEquals(1_070_599, resolved.versionCode)
    }

    @Test
    fun `accepts SemVer build metadata without letting it downgrade versionCode`() {
        assertEquals(1_070_599, AndroidVersionResolver.deriveVersionCode("1.7.5+42"))
    }

    @Test
    fun `rejects leading v prefix, out of range components, and invalid explicit versionCode`() {
        assertFailsWith<IllegalArgumentException> {
            AndroidVersionResolver.deriveVersionCode("v1.7.5")
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidVersionResolver.deriveVersionCode("1.100.0")
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidVersionResolver.deriveVersionCode("1.7.6-alpha.30")
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidVersionResolver.deriveVersionCode("1.7.6-alpha.foo")
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidVersionResolver.deriveVersionCode("0.0.0-nightly")
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidVersionResolver.resolve(
                gradleVersionName = "1.7.5",
                gradleVersionCode = "0",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidVersionResolver.resolve()
        }
    }
}
