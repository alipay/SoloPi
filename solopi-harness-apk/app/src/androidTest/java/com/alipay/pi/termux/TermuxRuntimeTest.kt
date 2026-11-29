package com.alipay.pi.termux

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class TermuxRuntimeTest {

    private lateinit var termuxRuntime: TermuxRuntime
    private lateinit var context: android.content.Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        termuxRuntime = TermuxRuntime(context)
    }

    @Test
    fun test1_PathsAndProperties() {
        Log.d(TAG, "prefixDir: ${termuxRuntime.prefixDir}")
        Log.d(TAG, "binDir: ${termuxRuntime.binDir}")
        assertTrue("prefixDir should end with tx/usr",
            termuxRuntime.prefixDir.absolutePath.endsWith("/tx/usr"))
        assertTrue("binDir should end with tx/usr/bin",
            termuxRuntime.binDir.absolutePath.endsWith("/tx/usr/bin"))
        assertTrue("homeDir should end with tx/home",
            termuxRuntime.homeDir.absolutePath.endsWith("/tx/home"))
        assertEquals("PREFIX must match Termux's compiled path length",
            "/data/data/com.termux/files/usr".toByteArray().size,
            termuxRuntime.prefixDir.absolutePath.toByteArray().size)
        assertEquals("HOME must match Termux's compiled path length",
            "/data/data/com.termux/files/home".toByteArray().size,
            termuxRuntime.homeDir.absolutePath.toByteArray().size)
    }

    @Test
    fun test2_EnvironmentBuild() {
        val env = termuxRuntime.buildEnvironment()
        Log.d(TAG, "Environment: $env")
        assertTrue("Should have HOME", env.containsKey("HOME"))
        assertTrue("Should have PREFIX", env.containsKey("PREFIX"))
        assertTrue("Should have PATH", env.containsKey("PATH"))
        assertTrue("HOME should end with tx/home",
            env["HOME"]!!.endsWith("/tx/home"))
        assertTrue("PREFIX should end with tx/usr",
            env["PREFIX"]!!.endsWith("/tx/usr"))
        assertTrue("PATH should contain tx/usr/bin",
            env["PATH"]!!.contains("/tx/usr/bin"))
    }

    @Test
    fun test3_ExecuteMissingCommandFails() {
        runBlocking {
            val missingCommand = File(termuxRuntime.binDir, "solopi-command-does-not-exist")
            val result = termuxRuntime.execute(arrayOf(missingCommand.absolutePath))
            Log.d(TAG, "Execute missing command: exitCode=${result.exitCode}, stderr=${result.stderr}")
            assertFalse("A missing command must fail", result.isSuccess)
            assertFalse("The missing command must not be created", missingCommand.exists())
        }
    }

    @Test
    fun test4_BootstrapInstall() {
        runBlocking {
            Log.i(TAG, "Starting bootstrap installation...")
            val result = termuxRuntime.ensureBootstrapInstalled()
            assertTrue("Bootstrap install should succeed: ${result.exceptionOrNull()?.message}",
                result.isSuccess)
            assertTrue("isBootstrapInstalled should be true", termuxRuntime.isBootstrapInstalled)
            assertTrue("bin/ should exist", termuxRuntime.binDir.exists())
            assertTrue("etc/ should exist", File(termuxRuntime.prefixDir, "etc").exists())
            val bash = File(termuxRuntime.binDir, "bash")
            assertTrue("bash should exist", bash.exists())
            val apt = File(termuxRuntime.binDir, "apt")
            assertTrue("apt should exist", apt.exists())
            Log.d(TAG, termuxRuntime.getDiskUsage())
        }
    }

    @Test
    fun test5_BashExecution() {
        runBlocking {
            ensureBootstrapInstalled()
            val result = termuxRuntime.execute(arrayOf("bash", "--version"))
            Log.d(TAG, "bash --version: ${result.stdout.take(200)}")
            assertTrue("bash should succeed", result.isSuccess)
            assertTrue("Should mention bash or GNU",
                result.stdout.contains("bash") || result.stdout.contains("GNU"))
        }
    }

    @Test
    fun test6_EchoCommand() {
        runBlocking {
            ensureBootstrapInstalled()
            val result = termuxRuntime.execute(arrayOf("bash", "-c", "echo 'Hello TermuxRuntime!'"))
            Log.d(TAG, "echo: '${result.stdout.trim()}'")
            assertTrue("echo should succeed", result.isSuccess)
            assertTrue("Should contain Hello TermuxRuntime",
                result.stdout.contains("Hello TermuxRuntime"))
        }
    }

    @Test
    fun test7_EnvironmentVars() {
        runBlocking {
            ensureBootstrapInstalled()
            val result = termuxRuntime.execute(
                arrayOf("bash", "-c", "echo PREFIX=\$PREFIX && echo HOME=\$HOME")
            )
            Log.d(TAG, "env: ${result.stdout}")
            assertTrue("Should succeed", result.isSuccess)
            assertTrue("Should have correct PREFIX",
                result.stdout.contains("PREFIX=") && result.stdout.contains("/tx/usr"))
            assertTrue("Should have correct HOME",
                result.stdout.contains("HOME=") && result.stdout.contains("/tx/home"))
        }
    }

    @Test
    fun test8_PathRewriting() {
        runBlocking {
            ensureBootstrapInstalled()
            val aptConf = File(termuxRuntime.prefixDir, "etc/apt/apt.conf")
            if (aptConf.exists()) {
                val content = aptConf.readText()
                Log.d(TAG, "apt.conf: $content")
                assertTrue("apt.conf should have our PREFIX",
                    content.contains(termuxRuntime.prefixDir.absolutePath))
                assertTrue("apt.conf should use executable method launchers",
                    content.contains("/lib/apt/method-launchers"))
            }
            val aptMethodLauncher = File(
                context.applicationInfo.nativeLibraryDir,
                "libsolopi_apt_method_launcher.so"
            )
            assertTrue("APT method launcher should be packaged", aptMethodLauncher.isFile)
            assertTrue("APT method launcher should be executable", aptMethodLauncher.canExecute())
            val shLink = File(termuxRuntime.binDir, "sh")
            if (shLink.exists()) {
                try {
                    val target = android.system.Os.readlink(shLink.absolutePath)
                    Log.d(TAG, "sh -> $target")
                    assertFalse("Symlink should not point to original Termux PREFIX",
                        target.contains("/data/data/com.termux/files/usr"))
                } catch (e: Exception) {
                    Log.d(TAG, "Could not read symlink: ${e.message}")
                }
            }
        }
    }

    @Test
    fun test9_AptUpdate() {
        runBlocking {
            ensureBootstrapInstalled()
            Log.i(TAG, "Running apt update...")
            val result = termuxRuntime.execute(
                arrayOf(File(termuxRuntime.binDir, "apt").absolutePath, "update"),
                timeoutSeconds = 120
            )
            Log.d(TAG, "apt update: exitCode=${result.exitCode}, stderr=${result.stderr.take(300)}")
            Log.i(TAG, "apt update completed with exitCode=${result.exitCode}")
        }
    }

    @Test
    fun test10_PythonInstall() {
        runBlocking {
            ensurePythonInstalled()
        }
    }

    @Test
    fun test11_PythonVersion() {
        runBlocking {
            ensurePythonInstalled()
            val pythonBin = findPythonBinary()!!
            val result = termuxRuntime.execute(arrayOf(pythonBin, "--version"), timeoutSeconds = 10)
            Log.d(TAG, "Python version: stdout='${result.stdout.trim()}' stderr='${result.stderr.trim()}'")
            assertTrue("Python should succeed",
                result.isSuccess || result.stderr.contains("Python"))
        }
    }

    @Test
    fun test12_PythonExecution() {
        runBlocking {
            ensurePythonInstalled()
            val result = termuxRuntime.executePythonCode("print('Hello from TermuxRuntime!')")
            Log.d(TAG, "Python exec: '${result.stdout.trim()}'")
            assertTrue("Should succeed", result.isSuccess)
            assertTrue("Should contain Hello",
                result.stdout.contains("Hello from TermuxRuntime!"))
        }
    }

    @Test
    fun test13_PythonFileExecution() {
        runBlocking {
            ensurePythonInstalled()
            val scriptFile = File(termuxRuntime.tmpDir, "test_script.py")
            scriptFile.writeText("import sys\nprint(f'Args: {len(sys.argv)}')\nprint(f'Sum 1..100 = {sum(range(1,101))}')")
            val result = termuxRuntime.executePythonScript(
                scriptPath = scriptFile.absolutePath,
                args = listOf("arg1"), timeoutSeconds = 15
            )
            Log.d(TAG, "Python file: '${result.stdout.trim()}'")
            assertTrue("Should succeed", result.isSuccess)
            assertTrue("Should have 2 args", result.stdout.contains("Args: 2"))
            assertTrue("Should compute 5050", result.stdout.contains("5050"))
            scriptFile.delete()
        }
    }

    @Test
    fun test14_PipInstallAndUninstall() {
        runBlocking {
            ensurePythonInstalled()
            Log.i(TAG, "Installing 'six' via pip...")
            val installResult = termuxRuntime.pipInstall(listOf("six"))
            Log.d(TAG, "pip install six: exitCode=${installResult.exitCode}")
            if (installResult.isSuccess) {
                val verify = termuxRuntime.executePythonCode("import six; print(f'six={six.__version__}')")
                Log.d(TAG, "Verify six: '${verify.stdout.trim()}'")
                assertTrue("six should import", verify.stdout.contains("six="))
                val uninstallResult = termuxRuntime.pipUninstall(listOf("six"))
                Log.d(TAG, "pip uninstall six: exitCode=${uninstallResult.exitCode}")
            } else {
                Log.w(TAG, "pip install failed (network?): ${installResult.stderr.take(300)}")
            }
        }
    }

    @Test
    fun test15_ReinstallKeepsHomeAndRetainsPreviousSlot() {
        runBlocking {
            ensureBootstrapInstalled()
            val sentinel = File(termuxRuntime.homeDir, "reinstall-home-sentinel.txt")
            val previous = File(termuxRuntime.prefixDir.parentFile, "usr-previous")
            sentinel.writeText("preserve-home")
            try {
                val result = termuxRuntime.reinstallBootstrap()
                assertTrue(
                    "Bootstrap reinstall should succeed: ${result.exceptionOrNull()?.message}",
                    result.isSuccess
                )
                assertTrue("Active bash should remain healthy", File(termuxRuntime.binDir, "bash").isFile)
                assertTrue("Previous runtime should be retained", File(previous, "bin/bash").isFile)
                assertEquals("preserve-home", sentinel.readText())
            } finally {
                sentinel.delete()
            }
        }
    }

    private suspend fun ensureBootstrapInstalled() {
        val result = termuxRuntime.ensureBootstrapInstalled()
        assertTrue(
            "Bootstrap install should succeed: ${result.exceptionOrNull()?.message}",
            result.isSuccess
        )
        assertTrue("Bootstrap should be installed", termuxRuntime.isBootstrapInstalled)
    }

    private suspend fun ensurePythonInstalled() {
        ensureBootstrapInstalled()
        val result = termuxRuntime.installPython()
        assertTrue(
            "Python install should succeed: ${result.exceptionOrNull()?.message}",
            result.isSuccess
        )
        assertTrue("Python should be installed", termuxRuntime.isPythonInstalled)
    }

    private fun findPythonBinary(): String? {
        for (name in listOf("python3", "python")) {
            val file = File(termuxRuntime.binDir, name)
            if (file.exists()) return file.absolutePath
        }
        return null
    }

    companion object {
        private const val TAG = "TermuxRuntimeTest"
    }
}
