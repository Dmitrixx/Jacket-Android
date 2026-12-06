package app.jacket.mobile.lampac

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class LampaWebAssetUpdaterTest {
    @Test
    fun fallbackMarkerSurvivesProcessRestart() {
        val updateRoot = Files.createTempDirectory("lampa-web-fallback").toFile()
        try {
            assertFalse(LampaWebAssetUpdater.isBundledFallbackActive(updateRoot))
            assertTrue(LampaWebAssetUpdater.activateBundledFallback(updateRoot))

            // Re-read only from disk, as a newly started process would do.
            assertTrue(LampaWebAssetUpdater.isBundledFallbackActive(updateRoot))
            assertFalse(LampaWebAssetUpdater.activateBundledFallback(updateRoot))
        } finally {
            updateRoot.deleteRecursively()
        }
    }

    @Test
    fun verifiedUpdateCanClearFallbackMarker() {
        val updateRoot = Files.createTempDirectory("lampa-web-update").toFile()
        try {
            assertTrue(LampaWebAssetUpdater.activateBundledFallback(updateRoot))
            assertTrue(LampaWebAssetUpdater.isBundledFallbackActive(updateRoot))

            LampaWebAssetUpdater.clearBundledFallback(updateRoot)

            assertFalse(LampaWebAssetUpdater.isBundledFallbackActive(updateRoot))
        } finally {
            updateRoot.deleteRecursively()
        }
    }

    @Test
    fun clearingMissingFallbackMarkerIsSafe() {
        val updateRoot = Files.createTempDirectory("lampa-web-no-fallback").toFile()
        try {
            LampaWebAssetUpdater.clearBundledFallback(updateRoot)
            assertFalse(LampaWebAssetUpdater.isBundledFallbackActive(updateRoot))
        } finally {
            updateRoot.deleteRecursively()
        }
    }
}
