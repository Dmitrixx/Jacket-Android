package app.jacket.mobile.lampac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LampacPotokCompatibilityPatchesTest {
    private val controllerSource = """
        using System.Collections.Generic;
        namespace Potok;
        public class PotokController : BaseController
        {
            static readonly HashSet<string> NakedGunFiles = new(StringComparer.Ordinal)
            {
                "actions.js",
                "api.js",
                "index.js",
                "manifest.json",
                "media.js",
                "state.js",
                "stream-source.js",
                "ui.js"
            };
        }
    """.trimIndent()

    @Test
    fun addsClassicLampaClientToExistingPotokStaticResourceAllowList() {
        val patched = LampacPotokCompatibilityPatches.patchControllerSource(controllerSource)

        assertTrue(patched.contains("        \"lampa-client.js\""))
        assertTrue(patched.contains("\"stream-source.js\",\n        \"ui.js\",\n        \"lampa-client.js\""))
        assertFalse(patched.contains("\"ui.js\"\n            }"))
    }

    @Test
    fun controllerPatchIsIdempotent() {
        val once = LampacPotokCompatibilityPatches.patchControllerSource(controllerSource)
        assertEquals(
            once,
            LampacPotokCompatibilityPatches.patchControllerSource(once)
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesAnUnknownPotokControllerLayout() {
        LampacPotokCompatibilityPatches.patchControllerSource(
            "namespace Potok; public class PotokController {}"
        )
    }
}
