package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import com.alipay.pi.service.accessibility.GeneratedCodeSupport
import com.google.zxing.BarcodeFormat

enum class ScanStepMode(val wireValue: String) {
    SCHEME("scheme"),
    REMOTE_PARAMETERS("remote_parameters"),
    QR_CODE("qr_code"),
    BARCODE("barcode");

    companion object {
        fun fromWireValue(value: String?): ScanStepMode? = entries.firstOrNull { it.wireValue == value }
    }
}

data class ScannedStepResult(
    val step: TestStep? = null,
    val error: String? = null
) {
    val isSuccess: Boolean get() = step != null && error == null
}

/** Converts a scanner result into the same canonical steps used by legacy-case import. */
object ScannedResultStepFactory {
    private val supportedLinearFormats = setOf(
        BarcodeFormat.EAN_13,
        BarcodeFormat.EAN_8,
        BarcodeFormat.CODE_128,
        BarcodeFormat.CODE_39
    )

    fun create(mode: ScanStepMode, content: String, scannedFormat: String): ScannedStepResult {
        if (content.isEmpty()) return ScannedStepResult(error = "扫描内容不能为空")
        if (content.length > GeneratedCodeSupport.MAX_CONTENT_CHARS) {
            return ScannedStepResult(error = "扫描内容超过 ${GeneratedCodeSupport.MAX_CONTENT_CHARS} 个字符")
        }

        return when (mode) {
            ScanStepMode.SCHEME -> success("phone_open_scheme", mapOf("uri" to content))
            ScanStepMode.REMOTE_PARAMETERS -> {
                val validationError = runCatching {
                    ReplayRemoteParameterLoader.validateParameterUrl(content)
                }.exceptionOrNull()?.message
                if (validationError != null) {
                    ScannedStepResult(error = validationError)
                } else {
                    success(ReplayControlFlow.LOAD_VARIABLES, mapOf("url" to content))
                }
            }
            ScanStepMode.QR_CODE -> success(
                "phone_generate_barcode",
                mapOf("content" to content, "format" to BarcodeFormat.QR_CODE.name)
            )
            ScanStepMode.BARCODE -> createLinearBarcodeStep(content, scannedFormat)
        }
    }

    private fun createLinearBarcodeStep(content: String, scannedFormat: String): ScannedStepResult {
        val format = GeneratedCodeSupport.parseFormat(scannedFormat)
            ?: return ScannedStepResult(error = "不支持的条码格式: $scannedFormat")
        if (format !in supportedLinearFormats) {
            return ScannedStepResult(error = "条码步骤仅支持 EAN-13、EAN-8、Code 128 和 Code 39")
        }
        GeneratedCodeSupport.validate(content, format, width = 1_024, height = 512)?.let {
            return ScannedStepResult(error = it)
        }
        return success(
            "phone_generate_barcode",
            mapOf("content" to content, "format" to format.name)
        )
    }

    private fun success(toolName: String, arguments: Map<String, Any?>): ScannedStepResult =
        ScannedStepResult(step = TestStep(toolName = toolName, arguments = arguments))
}
