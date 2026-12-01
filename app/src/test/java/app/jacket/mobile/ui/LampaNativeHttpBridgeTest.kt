package app.jacket.mobile.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

class LampaNativeHttpBridgeTest {
    @Test
    fun falseSentinelMeansGetWithoutRequestBody() {
        assertFalse(hasNativeHttpRequestBody(true, false))
    }

    @Test
    fun missingOrNullDataMeansNoRequestBody() {
        assertFalse(hasNativeHttpRequestBody(false, null))
        assertFalse(hasNativeHttpRequestBody(true, null))
        assertFalse(hasNativeHttpRequestBody(true, JSONObject.NULL))
    }

    @Test
    fun actualPayloadsStillCountAsRequestBodies() {
        assertTrue(hasNativeHttpRequestBody(true, "title=Example"))
        assertTrue(hasNativeHttpRequestBody(true, JSONObject().put("title", "Example")))
        assertTrue(hasNativeHttpRequestBody(true, true))
    }
}
