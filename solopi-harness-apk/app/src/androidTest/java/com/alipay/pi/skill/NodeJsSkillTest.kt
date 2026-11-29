package com.alipay.pi.skill

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.alipay.pi.skill.builtin.CodeSandbox
import com.alipay.pi.skill.builtin.NodeJsSkill
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NodeJsSkillTest {

    private lateinit var nodeJsSkill: NodeJsSkill

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        nodeJsSkill = NodeJsSkill(context)
    }

    @Test
    fun test1_ToolDefinitionsRegistered() {
        val tools = nodeJsSkill.getToolDefinitions()
        Log.d("NodeJsSkillTest", "Registered tools: ${tools.map { it.name }}")
        assertTrue("Should have 4 tool definitions", tools.size == 4)
        assertTrue("Should have execute_javascript", tools.any { it.name == "execute_javascript" })
        assertTrue("Should have run_npm_command", tools.any { it.name == "run_npm_command" })
        assertTrue("Should have install_node_package", tools.any { it.name == "install_node_package" })
        assertTrue("Should have setup_nodejs_environment", tools.any { it.name == "setup_nodejs_environment" })
    }

    @Test
    fun test2_NpmWhitelistAllowed() {
        // Test that allowed npm commands pass validation
        val allowedCommands = listOf(
            "install express", "uninstall express", "remove express",
            "list", "run build", "info lodash", "version", "view react"
        )
        for (cmd in allowedCommands) {
            val result = CodeSandbox.validateNpmCommand(cmd)
            assertNotNull("npm '$cmd' should be allowed", result)
            Log.d("NodeJsSkillTest", "Whitelist allowed: '$cmd' -> '$result'")
        }
    }

    @Test
    fun test3_NpmWhitelistBlocked() {
        // Test that dangerous npm commands are blocked
        val blockedCommands = listOf("config set", "cache clean", "publish", "access", "owner", "deprecate", "dist-tag")
        for (cmd in blockedCommands) {
            val result = CodeSandbox.validateNpmCommand(cmd)
            assertNull("npm '$cmd' should be blocked", result)
            Log.d("NodeJsSkillTest", "Whitelist blocked: '$cmd' -> null")
        }
    }

    @Test
    fun test4_ExecuteJavascript() = runBlocking {
        ensureNodeEnvironment()
        val args = JsonObject().apply { addProperty("code", "console.log(2 + 3)") }
        val result = nodeJsSkill.execute(ToolCall("test-4", "execute_javascript", args))
        Log.d("NodeJsSkillTest", "Execute JS result: ${result.content}")
        assertFalse("JavaScript execution should succeed: ${result.content}", result.isError)
        assertEquals("5", result.content.trim())
    }

    @Test
    fun test5_RunNpmCommand() = runBlocking {
        ensureNodeEnvironment()
        val args = JsonObject().apply { addProperty("command", "list") }
        val result = nodeJsSkill.execute(ToolCall("test-5", "run_npm_command", args))
        Log.d("NodeJsSkillTest", "Run npm result: ${result.content}")
        assertFalse("npm list should succeed: ${result.content}", result.isError)
        assertTrue("npm list should report the workspace", result.content.contains("nodejs_workspace"))
    }

    @Test
    fun test6_RunNpmCommandBlocked() = runBlocking {
        // Dangerous npm commands should be blocked before checking Termux
        val args = JsonObject().apply { addProperty("command", "publish") }
        val result = nodeJsSkill.execute(ToolCall("test-6", "run_npm_command", args))
        Log.d("NodeJsSkillTest", "Blocked npm command result: ${result.content}")
        assertTrue("Should indicate command not allowed",
            result.content.contains("not allowed") || result.content.contains("Whitelisted"))
        assertTrue("Should be an error", result.isError)
    }

    @Test
    fun test7_InstallNodePackage() = runBlocking {
        ensureNodeEnvironment()
        val args = JsonObject().apply { addProperty("package_name", "is-number") }
        val result = nodeJsSkill.execute(ToolCall("test-7", "install_node_package", args))
        Log.d("NodeJsSkillTest", "Install node package result: ${result.content}")
        assertFalse("npm package install should succeed: ${result.content}", result.isError)

        val verifyArgs = JsonObject().apply {
            addProperty("code", "console.log(require('is-number')('42'))")
        }
        val verify = nodeJsSkill.execute(ToolCall("test-7-verify", "execute_javascript", verifyArgs))
        assertFalse("Installed package should be executable: ${verify.content}", verify.isError)
        assertEquals("true", verify.content.trim())
    }

    @Test
    fun test8_CodeSandboxUtils() {
        // Test truncateOutput
        val longOutput = "x".repeat(20000)
        val truncated = CodeSandbox.truncateOutput(longOutput)
        assertTrue("Should be truncated", truncated.contains("truncated"))

        // Test clampTimeout
        assertEquals("Default timeout", 30, CodeSandbox.clampTimeout(null))
        assertEquals("Clamped to max", 120, CodeSandbox.clampTimeout(999))
        assertEquals("Negative returns default", 30, CodeSandbox.clampTimeout(-5))
        assertEquals("Clamped to min", 1, CodeSandbox.clampTimeout(1))
        assertEquals("Valid timeout", 60, CodeSandbox.clampTimeout(60))
    }

    private suspend fun ensureNodeEnvironment() {
        if (nodeEnvironmentReady) return

        val result = nodeJsSkill.execute(
            ToolCall("setup-node", "setup_nodejs_environment", JsonObject())
        )
        assertFalse("Node.js setup should succeed: ${result.content}", result.isError)
        assertTrue("Node.js setup should report a version", result.content.contains("Node.js version:"))
        assertTrue("Node.js setup should report an npm version", result.content.contains("npm version:"))
        nodeEnvironmentReady = true
    }

    companion object {
        @Volatile
        private var nodeEnvironmentReady = false
    }
}
