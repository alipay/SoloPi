package com.alipay.pi.skill.builtin

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.termux.TermuxRuntime
import com.alipay.pi.termux.RuntimeStoragePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Built-in skill: Python code execution via TermuxRuntime.
 *
 * Exposes six tools:
 * - execute_python: Run Python code via sandbox.py wrapper in Termux environment
 * - execute_python_file: Run a Python script file via sandbox.py wrapper
 * - install_python_package: Install a pip package via Termux runtime
 * - uninstall_python_package: Uninstall a pip package via Termux runtime
 * - list_python_packages: List installed Python packages
 * - setup_python_environment: Initialize the Termux environment (bootstrap + Python + pip)
 *
 * Single execution model:
 * All Python execution goes through TermuxRuntime which provides a full CPython environment
 * with pip support. The sandbox.py wrapper (deployed from assets) provides security sandboxing
 * (blocked imports, restricted file access, timeout enforcement).
 */
class PythonSkill(private val context: Context) : Skill {

    companion object {
        private const val TAG = "PythonSkill"
        private const val WORK_DIR_NAME = "python_workspace"
        private const val SKILL_SCRIPTS_DIR_NAME = "skill_scripts"
        private const val SANDBOX_SCRIPT_NAME = "sandbox.py"

        /** Dangerous packages that should not be installed */
        private val DANGEROUS_PACKAGES = setOf("subprocess", "ptyprocess", "pwntools")

        /** Default packages to install after Python setup (previously bundled with Chaquopy) */
        val DEFAULT_PACKAGES = listOf(
            "pypdf", "defusedxml", "openpyxl", "Pillow",
            "chardet", "beautifulsoup4", "json5"
        )
    }

    /** Termux runtime for all Python execution */
    private val termuxRuntime: TermuxRuntime by lazy { TermuxRuntime(context) }

    override val id = "builtin_python"
    override val displayName = "Python 执行器"
    override val description = "在嵌入式 Termux 环境中执行 Python 代码和 .py 文件，支持运行时 pip 安装任意包。代码运行在沙箱中（受限导入、文件访问隔离），需先调用 setup 初始化环境。"
    override val category = "builtin"

    private val gson = Gson()

    /** Lazy-initialized work directory for sandboxed file operations */
    private val workDir: File by lazy {
        File(context.filesDir, WORK_DIR_NAME).also { it.mkdirs() }
    }

    /** Lazy-initialized skill scripts directory for imported skill scripts */
    private val skillScriptsDir: File by lazy {
        File(context.filesDir, SKILL_SCRIPTS_DIR_NAME).also { it.mkdirs() }
    }

    /** Location of the deployed sandbox.py script */
    private val sandboxScript: File
        get() = File(workDir, SANDBOX_SCRIPT_NAME)

    /**
     * Ensure the sandbox.py wrapper script is deployed from assets to the workspace.
     * This script provides security sandboxing for code execution.
     */
    private fun ensureSandboxDeployed() {
        if (!sandboxScript.exists() || shouldUpdateSandbox()) {
            try {
                val bytes = context.assets.open("python/$SANDBOX_SCRIPT_NAME").use { it.readBytes() }
                requireWorkspaceWriteAllowed(sandboxScript, bytes.size.toLong())
                sandboxScript.writeBytes(bytes)
                Log.d(TAG, "Deployed sandbox.py to ${sandboxScript.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to deploy sandbox.py", e)
                throw e
            }
        }
    }

    private fun requireWorkspaceWriteAllowed(file: File, newBytes: Long) {
        val usedBytes = RuntimeStoragePolicy.directorySize(workDir)
        val existingBytes = file.takeIf(File::isFile)?.length() ?: 0L
        RuntimeStoragePolicy.projectedHardQuotaError(
            usedBytes = usedBytes,
            replacedBytes = existingBytes,
            newBytes = newBytes,
            hardQuotaBytes = RuntimeStoragePolicy.PYTHON_WORKSPACE_HARD_QUOTA_BYTES,
            scope = "Python workspace"
        )?.let { throw IllegalStateException(it) }
    }

    /**
     * Check if sandbox.py needs to be updated (e.g., after app update).
     */
    private fun shouldUpdateSandbox(): Boolean {
        return try {
            val assetSize = context.assets.open("python/$SANDBOX_SCRIPT_NAME").use { it.available() }
            sandboxScript.length() != assetSize.toLong()
        } catch (e: Exception) {
            true
        }
    }

    override fun getToolDefinitions(): List<ToolDefinition> {
        val executeParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("code", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "要执行的 Python 源代码")
                })
                add("timeout", JsonObject().apply {
                    addProperty("type", "integer")
                    addProperty("description", "执行超时时间（秒），默认 30，最大 120")
                })
            })
            add("required", gson.toJsonTree(listOf("code")))
        }

        val executeFileParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("file_path", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "要执行的 Python 脚本文件的绝对路径，文件须在沙箱工作区或技能脚本目录内")
                })
                add("args", JsonObject().apply {
                    addProperty("type", "array")
                    add("items", JsonObject().apply { addProperty("type", "string") })
                    addProperty("description", "传递给脚本的命令行参数（可选）")
                })
                add("timeout", JsonObject().apply {
                    addProperty("type", "integer")
                    addProperty("description", "执行超时时间（秒），默认 60，最大 300")
                })
            })
            add("required", gson.toJsonTree(listOf("file_path")))
        }

        val installParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("package_name", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "要安装的 pip 包名（如 'numpy'、'requests'、'flask'）")
                })
                add("version", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "可选版本号（如 '1.2.3'、'>=1.0'）")
                })
            })
            add("required", gson.toJsonTree(listOf("package_name")))
        }

        val uninstallParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("package_name", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "要卸载的 pip 包名")
                })
            })
            add("required", gson.toJsonTree(listOf("package_name")))
        }

        val listParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject())
        }

        val setupParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("install_default_packages", JsonObject().apply {
                    addProperty("type", "boolean")
                    addProperty("description", "是否在 Python 安装后一并安装默认工具包（pypdf、openpyxl、Pillow 等），默认 true")
                })
            })
        }

        return listOf(
            ToolDefinition(
                name = "execute_python",
                description = "执行 Python 代码并返回 stdout/stderr 输出。代码运行在沙箱环境中，受限导入（subprocess、socket 等被屏蔽），文件访问限于沙箱工作区。需先调用 setup_python_environment。默认超时 30 秒。",
                parameters = executeParams
            ),
            ToolDefinition(
                name = "execute_python_file",
                description = "直接执行 Python 脚本文件（.py）。支持导入技能的脚本或用户提供的脚本。运行在沙箱安全环境中，sys.argv 设为脚本路径及传入参数。需先调用 setup_python_environment。默认超时 60 秒。",
                parameters = executeFileParams
            ),
            ToolDefinition(
                name = "install_python_package",
                description = "使用 pip 安装 Python 包。支持运行时安装任意 PyPI 包。如尚未初始化，需先调用 setup_python_environment。安装后立即可用于代码执行。",
                parameters = installParams
            ),
            ToolDefinition(
                name = "uninstall_python_package",
                description = "通过 pip 卸载 Python 包。",
                parameters = uninstallParams
            ),
            ToolDefinition(
                name = "list_python_packages",
                description = "列出所有已安装的 Python 包（pip list）。",
                parameters = listParams
            ),
            ToolDefinition(
                name = "setup_python_environment",
                description = "初始化 Python 环境。下载 Termux bootstrap（约 27MB），通过 apt 安装 Python（含 pip），可选安装默认工具包。在任何 Python 执行或 pip install 之前必须调用。重复调用会执行轻量健康检查。",
                parameters = setupParams
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        return when (toolCall.name) {
            "execute_python" -> executePython(toolCall)
            "execute_python_file" -> executePythonFile(toolCall)
            "install_python_package" -> installPackage(toolCall)
            "uninstall_python_package" -> uninstallPackage(toolCall)
            "list_python_packages" -> listPackages(toolCall)
            "setup_python_environment" -> setupEnvironment(toolCall)
            else -> ToolResult(toolCall.id, "Unknown tool: ${toolCall.name}", isError = true)
        }
    }

    /**
     * Execute Python code via the sandbox.py wrapper in Termux environment.
     */
    private suspend fun executePython(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val code = toolCall.arguments.get("code")?.asString
            ?: return@withContext ToolResult(toolCall.id, "Missing 'code' parameter", isError = true)

        val timeout = CodeSandbox.clampTimeout(
            toolCall.arguments.get("timeout")?.asInt
        )

        if (!termuxRuntime.isPythonInstalled) {
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "Python environment is not set up. Call setup_python_environment first.",
                isError = true
            )
        }

        return@withContext try {
            ensureSandboxDeployed()
            Log.d(TAG, "Executing Python code via Termux (timeout=${timeout}s)")

            // Build the skill dirs list as a JSON array string for the sandbox
            val skillDirs = getSkillScriptDirs().map { it.absolutePath }
            val skillDirsJson = gson.toJson(skillDirs)

            // Write code to a temp file to avoid shell escaping issues
            val tempCodeFile = File(workDir, ".tmp_exec_code.py")
            requireWorkspaceWriteAllowed(tempCodeFile, code.toByteArray(Charsets.UTF_8).size.toLong())
            tempCodeFile.writeText(code)

            // Invoke sandbox.py with exec_code mode via a wrapper script
            val wrapperCode = buildString {
                appendLine("import sys, json")
                appendLine("sys.path.insert(0, ${gson.toJson(workDir.absolutePath)})")
                appendLine("import sandbox")
                appendLine("sandbox.set_work_dir(${gson.toJson(workDir.absolutePath)})")
                appendLine("sandbox.set_skill_dirs(json.loads(${gson.toJson(skillDirsJson)}))")
                appendLine("with open(${gson.toJson(tempCodeFile.absolutePath)}, 'r') as f:")
                appendLine("    code = f.read()")
                appendLine("result = sandbox.exec_code(code, $timeout)")
                appendLine("print(result)")
            }

            val result = try {
                termuxRuntime.executePythonCode(
                    code = wrapperCode,
                    timeoutSeconds = timeout + 5,
                    extraEnv = mapOf("PYTHONDONTWRITEBYTECODE" to "1"),
                    workspaceQuotaRoot = workDir
                )
            } finally {
                tempCodeFile.delete()
            }

            val resultStr = if (result.isSuccess && result.stdout.isNotBlank()) {
                result.stdout.trim()
            } else if (result.exitCode == 124) {
                """{"status":"timeout","exit_code":124,"stdout":"","stderr":"Code execution timed out"}"""
            } else {
                """{"status":"error","exit_code":${result.exitCode},"stdout":"${escapeJson(result.stdout)}","stderr":"${escapeJson(result.stderr)}"}"""
            }

            Log.d(TAG, "Python execution completed: ${resultStr.take(200)}")
            ToolResult(toolCallId = toolCall.id, content = resultStr)
        } catch (e: Exception) {
            Log.e(TAG, "Python execution failed", e)
            ToolResult(
                toolCallId = toolCall.id,
                content = "Execution error: ${e.javaClass.simpleName}: ${e.message}",
                isError = true
            )
        }
    }

    /**
     * Execute a Python script file via the sandbox.py wrapper.
     */
    private suspend fun executePythonFile(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val filePath = toolCall.arguments.get("file_path")?.asString
            ?: return@withContext ToolResult(toolCall.id, "Missing 'file_path' parameter", isError = true)

        // Parse optional args array
        val argsList = mutableListOf<String>()
        val argsElement = toolCall.arguments.get("args")
        if (argsElement != null && argsElement.isJsonArray) {
            argsList.addAll(argsElement.asJsonArray.map { it.asString })
        }

        // Timeout for file execution: default 60s, max 300s
        val requestedTimeout = toolCall.arguments.get("timeout")?.asInt
        val timeout = when {
            requestedTimeout == null -> 60
            requestedTimeout <= 0 -> 60
            requestedTimeout > 300 -> 300
            else -> requestedTimeout
        }

        if (!termuxRuntime.isPythonInstalled) {
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "Python environment is not set up. Call setup_python_environment first.",
                isError = true
            )
        }

        return@withContext try {
            ensureSandboxDeployed()
            Log.d(TAG, "Executing Python file: $filePath (timeout=${timeout}s, args=$argsList)")

            // Build the skill dirs list
            val skillDirs = getSkillScriptDirs().map { it.absolutePath }
            val skillDirsJson = gson.toJson(skillDirs)
            val argsJson = gson.toJson(argsList)

            // Invoke sandbox.py with exec_file mode
            val wrapperCode = buildString {
                appendLine("import sys, json")
                appendLine("sys.path.insert(0, ${gson.toJson(workDir.absolutePath)})")
                appendLine("import sandbox")
                appendLine("sandbox.set_work_dir(${gson.toJson(workDir.absolutePath)})")
                appendLine("sandbox.set_skill_dirs(json.loads(${gson.toJson(skillDirsJson)}))")
                appendLine("args = json.loads(${gson.toJson(argsJson)})")
                appendLine("result = sandbox.exec_file(${gson.toJson(filePath)}, args, $timeout)")
                appendLine("print(result)")
            }

            val result = termuxRuntime.executePythonCode(
                code = wrapperCode,
                timeoutSeconds = timeout + 5,
                extraEnv = mapOf("PYTHONDONTWRITEBYTECODE" to "1"),
                workspaceQuotaRoot = workDir
            )

            val resultStr = if (result.isSuccess && result.stdout.isNotBlank()) {
                result.stdout.trim()
            } else if (result.exitCode == 124) {
                """{"status":"timeout","exit_code":124,"stdout":"","stderr":"Script execution timed out"}"""
            } else {
                """{"status":"error","exit_code":${result.exitCode},"stdout":"${escapeJson(result.stdout)}","stderr":"${escapeJson(result.stderr)}"}"""
            }

            Log.d(TAG, "Python file execution completed: ${resultStr.take(200)}")
            ToolResult(toolCallId = toolCall.id, content = resultStr)
        } catch (e: Exception) {
            Log.e(TAG, "Python file execution failed", e)
            ToolResult(
                toolCallId = toolCall.id,
                content = "Execution error: ${e.javaClass.simpleName}: ${e.message}",
                isError = true
            )
        }
    }

    /**
     * Install a Python package using pip via Termux runtime.
     */
    private suspend fun installPackage(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val packageName = toolCall.arguments.get("package_name")?.asString
            ?: return@withContext ToolResult(toolCall.id, "Missing 'package_name' parameter", isError = true)

        val version = toolCall.arguments.get("version")?.asString

        // Validate package name - block dangerous packages
        if (packageName.lowercase() in DANGEROUS_PACKAGES) {
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "Package '$packageName' is blocked for security reasons.",
                isError = true
            )
        }

        if (!termuxRuntime.isPythonInstalled) {
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "Python environment is not set up. Call setup_python_environment first.",
                isError = true
            )
        }

        // Build pip install spec
        val installSpec = if (version != null) "${packageName}==${version}" else packageName
        Log.i(TAG, "Installing package via pip: $installSpec")

        val result = termuxRuntime.pipInstall(listOf(installSpec))
        if (result.isSuccess) {
            Log.i(TAG, "Package $installSpec installed successfully")
        } else {
            Log.e(TAG, "Failed to install $installSpec: ${result.stderr}")
        }

        return@withContext ToolResult(
            toolCallId = toolCall.id,
            content = result.toJson(),
            isError = !result.isSuccess
        )
    }

    /**
     * Uninstall a Python package via pip.
     */
    private suspend fun uninstallPackage(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val packageName = toolCall.arguments.get("package_name")?.asString
            ?: return@withContext ToolResult(toolCall.id, "Missing 'package_name' parameter", isError = true)

        if (!termuxRuntime.isPythonInstalled) {
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "Python is not installed. No packages to uninstall.",
                isError = true
            )
        }

        Log.i(TAG, "Uninstalling package via pip: $packageName")
        val result = termuxRuntime.pipUninstall(listOf(packageName))
        return@withContext ToolResult(
            toolCallId = toolCall.id,
            content = result.toJson(),
            isError = !result.isSuccess
        )
    }

    /**
     * List installed Python packages via pip list.
     */
    private suspend fun listPackages(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        if (!termuxRuntime.isPythonInstalled) {
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "Python is not installed. Call setup_python_environment first.",
                isError = true
            )
        }

        val result = termuxRuntime.pipList()
        if (result.isSuccess) {
            ToolResult(toolCallId = toolCall.id, content = result.stdout)
        } else {
            ToolResult(
                toolCallId = toolCall.id,
                content = "Error listing packages: ${result.stderr}",
                isError = true
            )
        }
    }

    /**
     * Set up the Termux environment: bootstrap + Python + pip + default packages.
     */
    private suspend fun setupEnvironment(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val installDefaultPackages = toolCall.arguments.get("install_default_packages")?.asBoolean ?: true

        val statusMessages = mutableListOf<String>()
        statusMessages.add("Setting up Python environment...")

        // Step 1: Install or refresh bootstrap configuration after an APK update.
        val bootstrapWasInstalled = termuxRuntime.isBootstrapInstalled
        if (bootstrapWasInstalled) {
            statusMessages.add("Bootstrap already installed at ${termuxRuntime.prefixDir}")
        } else {
            statusMessages.add("Downloading Termux bootstrap (~27MB, this may take a moment)...")
        }
        val bootstrapResult = termuxRuntime.ensureBootstrapInstalled()
        if (bootstrapResult.isFailure) {
            val error = bootstrapResult.exceptionOrNull()?.message ?: "Unknown error"
            statusMessages.add("FAILED: Bootstrap installation failed: $error")
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = statusMessages.joinToString("\n"),
                isError = true
            )
        }
        if (!bootstrapWasInstalled) {
            statusMessages.add("Bootstrap installed successfully.")
        }

        // Step 2: Install or health-check Python via apt. A stale marker must not
        // hide a partially installed interpreter after an interrupted dpkg run.
        val pythonWasInstalled = termuxRuntime.isPythonInstalled
        run {
            statusMessages.add("Installing Python via apt (this may take a few minutes)...")
            val pythonResult = termuxRuntime.installPython()
            if (pythonResult.isFailure) {
                val error = pythonResult.exceptionOrNull()?.message ?: "Unknown error"
                statusMessages.add("FAILED: Python installation failed: $error")
                return@withContext ToolResult(
                    toolCallId = toolCall.id,
                    content = statusMessages.joinToString("\n"),
                    isError = true
                )
            }
            statusMessages.add(
                if (pythonWasInstalled) "Python environment is healthy."
                else "Python installed successfully."
            )
        }

        // Verify python version
        val pyBin = termuxRuntime.binDir.let { bin ->
            listOf("python3", "python").firstOrNull { File(bin, it).exists() }
        }
        if (pyBin != null) {
            val versionResult = termuxRuntime.execute(
                command = arrayOf(File(termuxRuntime.binDir, pyBin).absolutePath, "--version"),
                timeoutSeconds = 10
            )
            if (versionResult.isSuccess) {
                statusMessages.add("Python version: ${versionResult.stdout.trim()}")
            }
        }

        // Verify pip
        val pipBin = termuxRuntime.binDir.let { bin ->
            listOf("pip3", "pip").firstOrNull { File(bin, it).exists() }
        }
        if (pipBin != null) {
            statusMessages.add("pip is available at ${termuxRuntime.binDir}/$pipBin")
        } else {
            statusMessages.add("WARNING: pip binary not found.")
        }

        // Step 3: Deploy sandbox.py
        ensureSandboxDeployed()
        statusMessages.add("Sandbox wrapper deployed.")

        // Step 4: Install default packages (if requested)
        if (installDefaultPackages) {
            statusMessages.add("Installing default utility packages: ${DEFAULT_PACKAGES.joinToString(", ")}...")
            val pipResult = termuxRuntime.pipInstall(DEFAULT_PACKAGES)
            if (pipResult.isSuccess) {
                statusMessages.add("Default packages installed successfully.")
            } else {
                statusMessages.add("WARNING: Some default packages may have failed: ${pipResult.stderr.take(200)}")
            }
        }

        statusMessages.add("\nSetup complete! You can now:")
        statusMessages.add("- execute_python: Run Python code")
        statusMessages.add("- execute_python_file: Run .py files directly")
        statusMessages.add("- install_python_package: Install any pip package at runtime")

        ToolResult(toolCallId = toolCall.id, content = statusMessages.joinToString("\n"))
    }

    /**
     * Get all skill script subdirectories that contain Python files.
     */
    fun getSkillScriptDirs(): List<File> {
        if (!skillScriptsDir.exists()) return emptyList()
        return skillScriptsDir.listFiles()
            ?.filter { it.isDirectory }
            ?.filter { dir ->
                dir.listFiles()?.any { it.extension == "py" } == true
            }
            ?: emptyList()
    }

    /**
     * Get the path to a specific skill's scripts directory.
     */
    fun getSkillScriptsPath(skillId: String): File {
        return File(skillScriptsDir, skillId)
    }

    /**
     * Ensure the skill scripts directory exists and return it.
     */
    fun ensureSkillScriptsDir(): File {
        skillScriptsDir.mkdirs()
        return skillScriptsDir
    }

    /**
     * Escape a string for use in JSON values.
     */
    private fun escapeJson(str: String): String {
        return str.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
    }
}
