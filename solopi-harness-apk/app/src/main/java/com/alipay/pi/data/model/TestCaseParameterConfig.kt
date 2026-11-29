package com.alipay.pi.data.model

data class TestCaseParameterDefinition(
    val name: String,
    val description: String = "",
    val defaultValue: String = ""
)

data class TestCaseParameterConfig(
    val definitions: List<TestCaseParameterDefinition> = emptyList(),
    val mode: String = TestCaseParameterMode.DEFAULT,
    val separateValues: Map<String, List<String>> = emptyMap(),
    val unionValues: List<Map<String, String>> = emptyList()
)

object TestCaseParameterMode {
    const val DEFAULT = "default"
    const val SEPARATE = "separate"
    const val UNION = "union"
}
