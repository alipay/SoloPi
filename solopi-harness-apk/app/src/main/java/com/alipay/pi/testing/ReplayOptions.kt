package com.alipay.pi.testing

import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.model.TestStep
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

data class ReplayOptions(
    val restartApp: Boolean? = null,
    val caseFingerprints: Map<String, String> = emptyMap(),
    val targetPackageOverride: String? = null
)

internal object ReplayTargetOverride {
    private val packagePattern = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    private val packageTools = setOf("phone_open_app", "phone_force_stop_app", "phone_reload_app", "phone_clear_app_data")
    private val packageKeys = setOf("package_name", "package", "app")
    private val resourceKeys = setOf("resource_id", "resourceId", "resource-id", "id")

    fun apply(case: TestCaseEntity, steps: List<TestStep>, target: String, allowed: Boolean): Pair<TestCaseEntity, List<TestStep>> {
        require(allowed) { "Replay target override requires allowReplayDifferentApp" }
        val original = case.targetPackage?.takeIf { packagePattern.matches(it) }
            ?: error("Replay target override requires a valid recorded target")
        require(packagePattern.matches(target)) { "Invalid replay target package" }
        if (target == original) return case to steps

        fun rewrite(value: Any?, key: String, toolName: String): Any? = when (value) {
            is String -> when {
                value.contains("${'$'}{") -> error("Dynamic step parameters cannot be safely remapped")
                toolName in packageTools && key in packageKeys -> {
                    require(value == original) { "Multi-application or dynamic target steps cannot be remapped" }
                    target
                }
                key in resourceKeys && value.startsWith("$original:id/") -> target + value.removePrefix(original)
                key in resourceKeys && ":id/" in value -> error("Multi-application resource IDs cannot be remapped")
                key in packageKeys -> error("Unsupported package argument cannot be remapped")
                original in value -> error("Unsupported reference to recorded target cannot be remapped")
                else -> value
            }
            is Map<*, *> -> value.entries.associate { (nestedKey, nestedValue) ->
                val name = nestedKey as? String ?: error("Invalid nested step parameter")
                name to rewrite(nestedValue, name, toolName)
            }
            is List<*> -> value.map { rewrite(it, key, toolName) }
            else -> value
        }
        val updated = steps.map { step ->
            require(step.toolName !in setOf("phone_open_scheme", "phone_shell")) {
                "Scheme and shell steps cannot be safely remapped"
            }
            if (step.toolName in packageTools) {
                val packageArguments = step.arguments.filterKeys { it in packageKeys }
                require(packageArguments.size == 1 && packageArguments.values.single() == original) {
                    "Multi-application or dynamic target steps cannot be remapped"
                }
            }
            val args = step.arguments.mapValues { (key, value) -> rewrite(value, key, step.toolName) }
            val assertion = step.assertion?.let { item ->
                item.copy(params = item.params.mapValues { (key, value) -> rewrite(value, key, step.toolName) })
            }
            step.copy(arguments = args, assertion = assertion)
        }
        return case.copy(targetPackage = target) to updated
    }
}

object ReplayCaseFingerprint {
    private val validDigest = Regex("^[0-9a-f]{64}$")

    fun of(case: TestCaseEntity): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            listOf("solopi-case-v1", case.id, case.name, case.intent, case.targetPackage.orEmpty(),
                case.stepsJson, case.parameterConfigJson).forEach { value ->
                val encoded = value.toByteArray(Charsets.UTF_8)
                out.writeInt(encoded.size)
                out.write(encoded)
            }
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun validate(case: TestCaseEntity, expected: String?) {
        if (expected == null) return
        require(validDigest.matches(expected)) { "Case fingerprint must be a lowercase SHA-256 value" }
        check(MessageDigest.isEqual(of(case).toByteArray(Charsets.US_ASCII), expected.toByteArray(Charsets.US_ASCII))) {
            "Case changed after fingerprint validation: ${case.id}"
        }
    }
}

internal object ReplayRunStatus {
    fun aggregate(statuses: List<String>, cancelled: Boolean, evidenceFailed: Boolean): String = when {
        cancelled || statuses.isEmpty() || evidenceFailed -> TestStatus.ABORTED
        statuses.any { it == TestStatus.FAILED || it == TestStatus.ABORTED } -> TestStatus.FAILED
        else -> TestStatus.PASSED
    }
}
