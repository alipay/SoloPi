package com.alipay.pi.testing

internal object LegacyScreenshotName {
    fun fileName(name: String): String {
        require(name.isNotBlank() && name != "." && name != "..") { "Invalid screenshot name" }
        require(!name.contains("\${") && name.none { it == '/' || it == '\\' || it.isISOControl() }) {
            "Invalid screenshot name"
        }
        val fileName = "$name.png"
        require(fileName.toByteArray(Charsets.UTF_8).size <= 255) { "Screenshot name is too long" }
        return fileName
    }
}
