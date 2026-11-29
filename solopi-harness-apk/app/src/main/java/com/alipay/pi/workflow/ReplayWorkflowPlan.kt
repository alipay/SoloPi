package com.alipay.pi.workflow

import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.testing.ReplayCaseFingerprint
import com.alipay.pi.testing.ReplayOptions

internal data class ReplayWorkflowPlan(
    val selected: TestCaseEntity,
    val fingerprint: String,
    val requestId: String?,
    val headless: Boolean,
    val options: ReplayOptions
)

internal object ReplayWorkflowPlanner {
    private val requestIdPattern = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    private val packagePattern = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    fun create(parameters: Map<String, String>, cases: List<TestCaseEntity>): ReplayWorkflowPlan {
        val name = parameters["caseName"]?.takeIf(String::isNotBlank)
            ?: error("Workflow parameter 'caseName' is required")
        val id = parameters["caseId"]?.also { require(it.isNotBlank() && it.length <= 128) { "Invalid caseId" } }
        val requestId = parameters["requestId"]?.also {
            require(requestIdPattern.matches(it)) { "Invalid requestId" }
        }
        val target = parameters["targetApp"]?.also {
            require(packagePattern.matches(it)) { "Invalid targetApp package name" }
        }
        val restartApp = optionalBoolean(parameters, "restartApp")
        val headless = optionalBoolean(parameters, "headless") ?: false
        val named = cases.filter { it.name == name }
        val candidates = when {
            id != null -> named.filter { it.id == id }
            named.size > 1 && target != null -> named.filter { it.targetPackage == target }
            else -> named
        }
        require(candidates.isNotEmpty()) { "No saved case matches the supplied selector" }
        require(candidates.size == 1) { "Multiple saved cases match; provide a caseId" }
        val selected = candidates.single()
        val fingerprint = ReplayCaseFingerprint.of(selected)
        ReplayCaseFingerprint.validate(selected, parameters["caseFingerprint"])
        return ReplayWorkflowPlan(
            selected = selected,
            fingerprint = fingerprint,
            requestId = requestId,
            headless = headless,
            options = ReplayOptions(
                restartApp = restartApp,
                caseFingerprints = mapOf(selected.id to fingerprint),
                targetPackageOverride = target?.takeIf { it != selected.targetPackage }
            )
        )
    }

    private fun optionalBoolean(parameters: Map<String, String>, key: String): Boolean? =
        parameters[key]?.let {
            when {
                it.equals("true", ignoreCase = true) -> true
                it.equals("false", ignoreCase = true) -> false
                else -> error("Parameter '$key' must be true or false")
            }
        }
}
