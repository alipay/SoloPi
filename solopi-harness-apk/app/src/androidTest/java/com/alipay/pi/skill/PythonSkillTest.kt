package com.alipay.pi.skill

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.alipay.pi.skill.builtin.PythonSkill
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PythonSkillTest {

    private lateinit var pythonSkill: PythonSkill

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        pythonSkill = PythonSkill(context)
    }

    @Test
    fun test1_ToolDefinitionsRegistered() {
        val tools = pythonSkill.getToolDefinitions()
        Log.d("PythonSkillTest", "Registered tools: ${tools.map { it.name }}")
        assertTrue("Should have 6 tool definitions, got ${tools.size}", tools.size == 6)
        assertTrue("Should have execute_python", tools.any { it.name == "execute_python" })
        assertTrue("Should have install_python_package", tools.any { it.name == "install_python_package" })
        assertTrue("Should have list_python_packages", tools.any { it.name == "list_python_packages" })
    }

    @Test
    fun test2_SimplePythonExecution() = runBlocking {
        ensurePythonEnvironment()
        val args = JsonObject().apply { addProperty("code", "print('Hello from Python!')") }
        val result = pythonSkill.execute(ToolCall("test-1", "execute_python", args))
        Log.d("PythonSkillTest", "Simple execution result: ${result.content}")
        assertFalse("Should not be an error", result.isError)
        assertTrue("Should contain hello", result.content.contains("Hello from Python!"))
    }

    @Test
    fun test3_PythonArithmetic() = runBlocking {
        ensurePythonEnvironment()
        val args = JsonObject().apply { addProperty("code", "result = 2 + 3\nprint(f'Result: {result}')") }
        val result = pythonSkill.execute(ToolCall("test-2", "execute_python", args))
        Log.d("PythonSkillTest", "Arithmetic result: ${result.content}")
        assertFalse("Should not be an error", result.isError)
        assertTrue("Should contain Result: 5", result.content.contains("Result: 5"))
    }

    @Test
    fun test4_PythonBlockedImport() = runBlocking {
        ensurePythonEnvironment()
        val args = JsonObject().apply { addProperty("code", "import subprocess\nprint('should not reach')") }
        val result = pythonSkill.execute(ToolCall("test-3", "execute_python", args))
        Log.d("PythonSkillTest", "Blocked import result: ${result.content}")
        assertTrue("Should mention blocked/error",
            result.content.contains("blocked") || result.content.contains("ImportError") || result.content.contains("error"))
    }

    @Test
    fun test5_PythonListPackages() = runBlocking {
        ensurePythonEnvironment()
        val result = pythonSkill.execute(ToolCall("test-4", "list_python_packages", JsonObject()))
        Log.d("PythonSkillTest", "List packages result: ${result.content}")
        assertFalse("Package listing should succeed: ${result.content}", result.isError)
        assertTrue("Package listing should include pip", result.content.contains("pip", ignoreCase = true))
    }

    @Test
    fun test6_PythonTimeout() = runBlocking {
        ensurePythonEnvironment()
        val args = JsonObject().apply {
            addProperty("code", "import time\ntime.sleep(60)\nprint('should not reach')")
            addProperty("timeout", 3)
        }
        val result = pythonSkill.execute(ToolCall("test-5", "execute_python", args))
        Log.d("PythonSkillTest", "Timeout result: ${result.content}")
        assertTrue("Should indicate timeout or error",
            result.content.contains("timeout") || result.content.contains("timed out") || result.content.contains("error") || result.isError)
    }

    @Test
    fun test7_PythonSandboxedFileAccess() = runBlocking {
        ensurePythonEnvironment()
        val args = JsonObject().apply {
            addProperty("code", "with open('test_file.txt', 'w') as f:\n    f.write('sandbox test')\nwith open('test_file.txt', 'r') as f:\n    print(f'File content: {f.read()}')")
        }
        val result = pythonSkill.execute(ToolCall("test-6", "execute_python", args))
        Log.d("PythonSkillTest", "Sandboxed file access result: ${result.content}")
        assertTrue("Should contain sandbox test", result.content.contains("sandbox test"))
    }

    @Test
    fun test8_PythonBlockedFileAccess() = runBlocking {
        ensurePythonEnvironment()
        val args = JsonObject().apply {
            addProperty("code", "try:\n    with open('/etc/passwd', 'r') as f:\n        print(f.read())\nexcept PermissionError as e:\n    print(f'Access blocked: {e}')")
        }
        val result = pythonSkill.execute(ToolCall("test-7", "execute_python", args))
        Log.d("PythonSkillTest", "Blocked file access result: ${result.content}")
        assertTrue("Should indicate access blocked",
            result.content.contains("blocked") || result.content.contains("Access denied") || result.content.contains("PermissionError"))
    }

    private suspend fun ensurePythonEnvironment() {
        if (pythonEnvironmentReady) return

        val args = JsonObject().apply { addProperty("install_default_packages", false) }
        val result = pythonSkill.execute(ToolCall("setup-python", "setup_python_environment", args))
        assertFalse("Python setup should succeed: ${result.content}", result.isError)
        assertTrue("Python setup should complete", result.content.contains("Setup complete!"))
        pythonEnvironmentReady = true
    }

    companion object {
        @Volatile
        private var pythonEnvironmentReady = false
    }
}
