package com.doraemon.windsend.releaseconfig

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ReleaseSigningResolverTest {
    @Test
    fun `returns unsigned when unconfigured and not required`() {
        val resolution = ReleaseSigningResolver.resolve(
            requireReleaseSigning = false,
            signReleaseWithDebug = false,
            keyPropertiesPresent = false,
            storeFileExists = { false },
        )

        assertEquals(ReleaseSigningResolution.Unsigned, resolution)
    }

    @Test
    fun `ignores unrelated shell ALIAS variable when no other signing inputs exist`() {
        val resolution = ReleaseSigningResolver.resolve(
            requireReleaseSigning = false,
            signReleaseWithDebug = false,
            keyPropertiesPresent = false,
            env = mapOf(ReleaseSigningResolver.ENV_LEGACY_KEY_ALIAS to "my-shell-alias"),
            storeFileExists = { false },
        )

        assertEquals(ReleaseSigningResolution.Unsigned, resolution)
    }

    @Test
    fun `allows debug signing fallback only when unconfigured and not required`() {
        val fallback = ReleaseSigningResolver.resolve(
            requireReleaseSigning = false,
            signReleaseWithDebug = true,
            keyPropertiesPresent = false,
            storeFileExists = { false },
        )
        assertEquals(ReleaseSigningResolution.DebugFallback, fallback)

        val rejected = ReleaseSigningResolver.resolve(
            requireReleaseSigning = true,
            signReleaseWithDebug = true,
            keyPropertiesPresent = false,
            storeFileExists = { false },
        )
        val invalid = assertIs<ReleaseSigningResolution.Invalid>(rejected)
        assertTrue(invalid.reason.contains("required", ignoreCase = true))
    }

    @Test
    fun `prefers native env vars over key properties and legacy env vars`() {
        val resolution = ReleaseSigningResolver.resolve(
            requireReleaseSigning = true,
            signReleaseWithDebug = false,
            keyPropertiesPresent = true,
            keyProperties = mapOf(
                ReleaseSigningResolver.KEY_STORE_FILE to "local.jks",
                ReleaseSigningResolver.KEY_STORE_PASSWORD to "local-store-pass",
                ReleaseSigningResolver.KEY_ALIAS to "local-alias",
                ReleaseSigningResolver.KEY_PASSWORD to "local-key-pass",
            ),
            env = mapOf(
                ReleaseSigningResolver.ENV_NATIVE_STORE_FILE to "/ci/native.jks",
                ReleaseSigningResolver.ENV_LEGACY_STORE_FILE to "/ci/legacy.jks",
                ReleaseSigningResolver.ENV_LEGACY_KEY_ALIAS to "legacy-alias",
            ),
            storeFileExists = { it == "/ci/native.jks" },
        )

        val configured = assertIs<ReleaseSigningResolution.Configured>(resolution)
        assertEquals("/ci/native.jks", configured.storeFilePath)
        assertEquals("local-store-pass", configured.storePassword)
        assertEquals("local-alias", configured.keyAlias)
        assertEquals("local-key-pass", configured.keyPassword)
        assertFalse(configured.toString().contains("local-store-pass"))
        assertFalse(configured.toString().contains("local-key-pass"))
    }

    @Test
    fun `fails fast when configured keystore file does not exist`() {
        val resolution = ReleaseSigningResolver.resolve(
            requireReleaseSigning = false,
            signReleaseWithDebug = true,
            keyPropertiesPresent = true,
            keyProperties = mapOf(
                ReleaseSigningResolver.KEY_STORE_FILE to "missing.jks",
                ReleaseSigningResolver.KEY_STORE_PASSWORD to "store-pass",
                ReleaseSigningResolver.KEY_ALIAS to "release-key",
                ReleaseSigningResolver.KEY_PASSWORD to "key-pass",
            ),
            storeFileExists = { false },
        )

        val invalid = assertIs<ReleaseSigningResolution.Invalid>(resolution)
        assertTrue(invalid.reason.contains("missing.jks"))
    }

    @Test
    fun `fails fast when signing configuration is incomplete`() {
        val resolution = ReleaseSigningResolver.resolve(
            requireReleaseSigning = false,
            signReleaseWithDebug = false,
            keyPropertiesPresent = true,
            keyProperties = mapOf(
                ReleaseSigningResolver.KEY_STORE_FILE to "release.jks",
                ReleaseSigningResolver.KEY_ALIAS to "release-key",
            ),
            storeFileExists = { true },
        )

        val invalid = assertIs<ReleaseSigningResolution.Invalid>(resolution)
        assertTrue(invalid.reason.contains("storePassword"))
        assertTrue(invalid.reason.contains("keyPassword"))
    }
}
