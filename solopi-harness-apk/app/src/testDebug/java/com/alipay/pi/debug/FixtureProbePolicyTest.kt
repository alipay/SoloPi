package com.alipay.pi.debug

import android.text.InputType
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FixtureProbePolicyTest {
    @Test fun acceptsOnlySignedTargetInstrumentationPackage() {
        assertTrue(FixtureProbePolicy.isTrustedFixture("com.example.test", "com.example", true, true))
        assertFalse(FixtureProbePolicy.isTrustedFixture("com.other", "com.example", true, true))
        assertFalse(FixtureProbePolicy.isTrustedFixture("com.example.test", "com.example", false, true))
        assertFalse(FixtureProbePolicy.isTrustedFixture("com.example.test", "com.example", true, false))
        assertEquals("package_mismatch", FixtureProbePolicy.trustResult("other", "com.example", true, true))
        assertEquals("signature_mismatch", FixtureProbePolicy.trustResult("com.example.test", "com.example", false, true))
        assertEquals("instrumentation_mismatch", FixtureProbePolicy.trustResult("com.example.test", "com.example", true, false))
        assertEquals("trusted", FixtureProbePolicy.trustResult("com.example.test", "com.example", true, true))
    }

    @Test fun classifiesOnlyTheFixedPackageCategories() {
        assertEquals("fixture", FixtureProbePolicy.packageCategory("com.example.test", "com.example"))
        assertEquals("target", FixtureProbePolicy.packageCategory("com.example", "com.example"))
        assertEquals("other", FixtureProbePolicy.packageCategory("com.other", "com.example"))
        assertEquals("null", FixtureProbePolicy.packageCategory(null, "com.example"))
        assertEquals("other", FixtureProbePolicy.packageCategory("", "com.example"))
    }

    @Test fun identifiesPasswordAndNullWithoutReadingText() {
        assertEquals("null", FixtureProbePolicy.inputKind(InputType.TYPE_NULL))
        assertEquals("password", FixtureProbePolicy.inputKind(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertEquals("password", FixtureProbePolicy.inputKind(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        assertEquals("password", FixtureProbePolicy.inputKind(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertEquals("other", FixtureProbePolicy.inputKind(InputType.TYPE_CLASS_TEXT))
    }

    @Test fun wechatProbeRequiresIsolatedDebugHostAndNonPasswordEditor() {
        val text = InputType.TYPE_CLASS_TEXT
        assertTrue(FixtureProbePolicy.isAllowedWechatEditor("com.alipay.pi.isolated", true, "com.tencent.mm", text))
        assertFalse(FixtureProbePolicy.isAllowedWechatEditor("com.alipay.pi", true, "com.tencent.mm", text))
        assertFalse(FixtureProbePolicy.isAllowedWechatEditor("com.alipay.pi.isolated", false, "com.tencent.mm", text))
        assertFalse(FixtureProbePolicy.isAllowedWechatEditor("com.alipay.pi.isolated", true, "com.other", text))
        assertFalse(FixtureProbePolicy.isAllowedWechatEditor("com.alipay.pi.isolated", true, null, text))
        assertFalse(FixtureProbePolicy.isAllowedWechatEditor("com.alipay.pi.isolated", true, "com.tencent.mm", InputType.TYPE_NULL))
        for (password in listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        )) {
            assertFalse(FixtureProbePolicy.isAllowedWechatEditor("com.alipay.pi.isolated", true, "com.tencent.mm", password))
        }
    }

    @Test fun wechatRequestResetsFixturePointsAndRecordsNewCallback() {
        FixtureProbeState.serviceCreated()
        FixtureProbeState.inputStarted("trusted", "fixture")
        FixtureProbeState.started("other", 7)
        FixtureProbeState.beginRequest(20, 20, 80, 80, 100)
        FixtureProbeState.bounds(50f, 50f, 100f, 100f, 200)
        FixtureProbeState.inputStarted("wechat_available", "wechat")
        FixtureProbeState.started("other", 7)
        FixtureProbeState.beginWechatRequest(300)
        FixtureProbeState.bounds(10f, 20f, 80f, 100f, 400)
        val snapshot = JsonParser.parseString(FixtureProbeState.snapshot()).asJsonObject
        assertEquals("wechat", snapshot.get("package_category").asString)
        assertEquals(snapshot.get("editor_epoch").asLong, snapshot.get("request_epoch").asLong)
        assertTrue(snapshot.get("callback_seq").asLong > snapshot.get("request_seq").asLong)
        assertEquals(400L, snapshot.get("callback_elapsed_nanos").asLong)
        assertFalse(snapshot.has("covers_fixture_a"))
        assertFalse(snapshot.has("covers_fixture_b"))
        assertEquals("unknown", snapshot.get("editor_display").asString)
        assertEquals("unverified", snapshot.get("freshness").asString)
    }

    @Test fun coversUsesFiniteNonemptyBoundsAndExclusiveRightBottom() {
        assertTrue(FixtureProbePolicy.covers(0f, 0f, 100f, 100f, 50f, 50f))
        assertFalse(FixtureProbePolicy.covers(0f, 0f, 100f, 100f, 100f, 50f))
        assertFalse(FixtureProbePolicy.covers(Float.NaN, 0f, 100f, 100f, 50f, 50f))
        assertFalse(FixtureProbePolicy.covers(0f, 0f, 0f, 100f, 0f, 50f))
    }

    @Test fun sessionResetRemovesPreviousFixtureObservations() {
        FixtureProbeState.serviceCreated()
        FixtureProbeState.inputStarted("trusted", "fixture")
        FixtureProbeState.started("other", 2)
        FixtureProbeState.requested("accepted")
        FixtureProbeState.beginRequest(20, 20, 80, 80, 100)
        FixtureProbeState.bounds(50f, 50f, 100f, 100f, 200)
        val active = JsonParser.parseString(FixtureProbeState.snapshot()).asJsonObject
        assertEquals("bounds_reported", active.get("state").asString)
        assertEquals("unknown", active.get("editor_display").asString)
        assertEquals("unverified", active.get("freshness").asString)
        assertFalse(active.get("covers_fixture_a").asBoolean)
        assertTrue(active.get("covers_fixture_b").asBoolean)
        assertTrue(active.get("callback_seq").asLong > active.get("request_seq").asLong)
        FixtureProbeState.inputFinished()
        val cleared = JsonParser.parseString(FixtureProbeState.snapshot()).asJsonObject
        assertEquals("inactive", cleared.get("state").asString)
        assertEquals("input_finished", cleared.get("lifecycle").asString)
        assertEquals("trusted", cleared.get("trust").asString)
        assertEquals("fixture", cleared.get("package_category").asString)
        assertFalse(cleared.has("covers_fixture_b"))
        assertFalse(cleared.has("ime_display_id"))
    }
}
