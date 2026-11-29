package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScannedResultStepFactoryTest {
    @Test
    fun createsSchemeAndRemoteParameterSteps() {
        val scheme = ScannedResultStepFactory.create(
            ScanStepMode.SCHEME,
            "alipays://platformapi/startapp?appId=20000003",
            "QR_CODE"
        )
        assertTrue(scheme.isSuccess)
        assertEquals("phone_open_scheme", scheme.step?.toolName)
        assertEquals("alipays://platformapi/startapp?appId=20000003", scheme.step?.arguments?.get("uri"))

        val remote = ScannedResultStepFactory.create(
            ScanStepMode.REMOTE_PARAMETERS,
            "https://example.test/parameters.json",
            "QR_CODE"
        )
        assertTrue(remote.isSuccess)
        assertEquals(ReplayControlFlow.LOAD_VARIABLES, remote.step?.toolName)
        assertEquals("https://example.test/parameters.json", remote.step?.arguments?.get("url"))
    }

    @Test
    fun rejectsUnsafeRemoteParameterUrls() {
        val cleartextRemote = ScannedResultStepFactory.create(
            ScanStepMode.REMOTE_PARAMETERS,
            "http://example.test/parameters.json",
            "QR_CODE"
        )
        val unrelatedScheme = ScannedResultStepFactory.create(
            ScanStepMode.REMOTE_PARAMETERS,
            "file:///sdcard/parameters.json",
            "QR_CODE"
        )

        assertFalse(cleartextRemote.isSuccess)
        assertFalse(unrelatedScheme.isSuccess)
        assertTrue(cleartextRemote.error.orEmpty().contains("HTTPS"))
    }

    @Test
    fun createsQrAndPreservesSupportedLinearFormat() {
        val qr = ScannedResultStepFactory.create(
            ScanStepMode.QR_CODE,
            "SOLOPI-AI-2026",
            "CODE_128"
        )
        val barcode = ScannedResultStepFactory.create(
            ScanStepMode.BARCODE,
            "SOLOPI-AI-2026",
            "CODE_128"
        )

        assertEquals("QR_CODE", qr.step?.arguments?.get("format"))
        assertEquals("CODE_128", barcode.step?.arguments?.get("format"))
        assertEquals("phone_generate_barcode", barcode.step?.toolName)
    }

    @Test
    fun rejectsTwoDimensionalOrUnsupportedBarcodeFormats() {
        val qrAsBarcode = ScannedResultStepFactory.create(
            ScanStepMode.BARCODE,
            "content",
            "QR_CODE"
        )
        val upc = ScannedResultStepFactory.create(
            ScanStepMode.BARCODE,
            "012345678905",
            "UPC_A"
        )

        assertFalse(qrAsBarcode.isSuccess)
        assertFalse(upc.isSuccess)
    }
}
