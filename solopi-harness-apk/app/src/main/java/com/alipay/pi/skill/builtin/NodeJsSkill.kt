package com.alipay.pi.skill.builtin

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.termux.TermuxRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Built-in skill: Node.js/JavaScript execution via embedded TermuxRuntime.
 *
 * Exposes four tools:
 * - execute_javascript: Run JavaScript code with Node.js
 * - run_npm_command: Execute an npm command
 * - install_node_package: Install an npm package
 * - setup_nodejs_environment: Initialize the Termux environment (bootstrap + Node.js + npm)
 *
 * Uses the embedded TermuxRuntime (ProcessBuilder-based) instead of external Termux app.
 */
class NodeJsSkill(private val context: Context) : Skill {

    companion object {
        private const val TAG = "NodeJsSkill"
        private const val WORK_DIR_NAME = "nodejs_workspace"
    }

    override val id = "builtin_nodejs"
    override val displayName = "Node.js 执行器"
    override val description = "在嵌入式 Termux 环境中执行 JavaScript 代码，运行 npm 白名单命令，安装 npm 包。需先调用 setup 初始化 Node.js 环境。"
    override val category = "builtin"

    /** Termux runtime for all Node.js execution */
    private val termuxRuntime: TermuxRuntime by lazy { TermuxRuntime(context) }

    private val gson = Gson()

    /** Shared work directory for script files and output */
    private val workDir: File by lazy {
        File(context.filesDir, WORK_DIR_NAME).also { it.mkdirs() }
    }

    override fun getToolDefinitions(): List<ToolDefinition> {
        val executeParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("code", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "要执行的 JavaScript/Node.js 源代码")
                })
                add("timeout", JsonObject().apply {
                    addProperty("type", "integer")
                    addProperty("description", "执行超时时间（秒），默认 30，最大 120")
                })
            })
            add("required", gson.toJsonTree(listOf("code")))
        }

        val npmParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("command", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description",
                        "要运行的 npm 命令（如 'install express'、'run build'、'list'）。仅允许白名单子命令：install, run, list, info, init, version, view, outdated, audit, pack, root, prefix, bin"
                    )
                })
                add("args", JsonObject().apply {
                    addProperty("type", "array")
                    addProperty("description", "npm 命令的额外参数")
                    add("items", JsonObject().apply { addProperty("type", "string") })
                })
            })
            add("required", gson.toJsonTree(listOf("command")))
        }

        val installParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("package_name", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "要安装的 npm 包名（如 'express'、'lodash'）")
                })
                add("version", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "可选版本号（如 '4.18.0'、'^4.0.0'）")
                })
            })
            add("required", gson.toJsonTree(listOf("package_name")))
        }

        val setupParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject())
        }

        return listOf(
            ToolDefinition(
                name = "execute_javascript",
                description = "使用 Node.js 在内嵌 Termux 环境中执行 JavaScript 代码。需先调用 setup_nodejs_environment。输出捕获 stdout 和 stderr，默认超时 30 秒。",
                parameters = executeParams
            ),
            ToolDefinition(
                name = "run_npm_command",
                description = "在内嵌 Termux 环境中运行 npm 命令。出于安全考虑，仅允许白名单子命令。需先调用 setup_nodejs_environment。",
                parameters = npmParams
            ),
            ToolDefinition(
                name = "install_node_package",
                description = "在内嵌 Termux 环境中安装 npm 包。安装后可在后续 execute_javascript 调用中使用。需先调用 setup_nodejs_environment。",
                parameters = installParams
            ),
            ToolDefinition(
                name = "setup_nodejs_environment",
                description = "初始化 Node.js 环境。下载 Termux bootstrap（约 27MB），然后通过 apt 安装 Node.js（含 npm）。在任何 JavaScript 执行或 npm 命令之前必须调用。重复调用会刷新运行时配置。",
                parameters = setupParams
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        return when (toolCall.name) {
            "execute_javascript" -> executeJavaScript(toolCall)
            "run_npm_command" -> runNpmCommand(toolCall)
            "install_node_package" -> installNodePackage(toolCall)
            "setup_nodejs_environment" -> setupEnvironment(toolCall)
            else -> ToolResult(toolCall.id, "Unknown tool: ${toolCall.name}", isError = true)
        }
    }

    /**
     * Execute JavaScript code via embedded Termux Node.js.
     */
    private suspend fun executeJavaScript(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val code = toolCall.arguments.get("code")?.asString
            ?: return@withContext ToolResult(toolCall.id, "Missing 'code' parameter", isError = true)

        val timeout = CodeSandbox.clampTimeout(
            toolCall.arguments.get("timeout")?.asInt
        )

        if (!termuxRuntime.isNodeInstalled) {
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "Node.js environment is not set up. Call setup_nodejs_environment first.",
                isError = true
            )
        }

        // Write code to a temporary script file with timeout wrapper
        val scriptFile = File(workDir, "script_${System.currentTimeMillis()}.js")

        return@withContext try {
            // Wrap code with timeout
            val wrappedCode = """
                const timeout = $timeout * 1000;
                const timer = setTimeout(() => {
                    console.error('Execution timed out after $timeout seconds');
                    process.exit(124);
                }, timeout);
                
                try {
                    $code
                } catch (err) {
                    console.error(err.stack || err.message);
                    process.exit(1);
                } finally {
                    clearTimeout(timer);
                }
            """.trimIndent()

            scriptFile.writeText(wrappedCode)

            // Execute via TermuxRuntime
            val result = termuxRuntime.executeNodeScript(
                scriptPath = scriptFile.absolutePath,
                timeoutSeconds = timeout + 5
            )

            val content = if (result.isSuccess) {
                CodeSandbox.truncateOutput(result.stdout)
            } else {
                result.toJson()
            }

            ToolResult(toolCallId = toolCall.id, content = content, isError = !result.isSuccess)
        } catch (e: Exception) {
            Log.e(TAG, "JavaScript execution failed", e)
            ToolResult(
                toolCallId = toolCall.id,
                content = CodeSandbox.buildResultJson(
                    stdout = "",
                    stderr = "Execution error: ${e.message}",
                    exitCode = 1
                ),
                isError = true
            )
        } finally {
            scriptFile.delete()
        }
    }

    /**
     * Run an npm command via embedded Termux.
     */
    private suspend fun runNpmCommand(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val command = toolCall.arguments.get("command")?.asString
            ?: return@withContext ToolResult(toolCall.id, "Missing 'command' parameter", isError = true)

        // Validate npm command against whitelist
        val validatedCommand = CodeSandbox.validateNpmCommand(command)
            ?: return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "npm command not allowed: '$command'. " +
                    "Whitelisted subcommands: ${CodeSandbox.NPM_COMMAND_WHITELIST.joinToString(", ")}",
                isError = true
            )

        if (!termuxRuntime.isNodeInstalled) {
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "Node.js environment is not set up. Call setup_nodejs_environment first.",
                isError = true
            )
        }

        // Parse additional args
        val extraArgs = (toolCall.arguments.get("args") as? JsonArray)
            ?.mapNotNull { it.asString }
            ?: emptyList()

        val allArgs = validatedCommand.split("\\s+".toRegex()) + extraArgs

        return@withContext try {
            val result = termuxRuntime.npmCommand(
                arguments = allArgs,
                workDir = workDir,
                timeoutSeconds = CodeSandbox.MAX_TIMEOUT_SECONDS
            )

            val content = if (result.isSuccess) {
                CodeSandbox.truncateOutput(result.stdout)
            } else {
                result.toJson()
            }

            ToolResult(toolCallId = toolCall.id, content = content, isError = !result.isSuccess)
        } catch (e: Exception) {
            Log.e(TAG, "npm command failed", e)
            ToolResult(
                toolCallId = toolCall.id,
                content = "npm command failed: ${e.message}",
                isError = true
            )
        }
    }

    /**
     * Install an npm package via embedded Termux.
     */
    private suspend fun installNodePackage(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val packageName = toolCall.arguments.get("package_name")?.asString
            ?: return@withContext ToolResult(toolCall.id, "Missing 'package_name' parameter", isError = true)

        val version = toolCall.arguments.get("version")?.asString

        if (!termuxRuntime.isNodeInstalled) {
            return@withContext ToolResult(
                toolCallId = toolCall.id,
                content = "Node.js environment is not set up. Call setup_nodejs_environment first.",
                isError = true
            )
        }

        val spec = if (version != null) "${packageName}@${version}" else packageName

        return@withContext try {
            val result = termuxRuntime.npmInstall(listOf(spec), workDir)

            val content = if (result.isSuccess) {
                Log.d(TAG, "Package installed: $spec")
                "npm install output:\n${CodeSandbox.truncateOutput(result.stdout)}"
            } else {
                result.toJson()
            }

            ToolResult(toolCallId = toolCall.id, content = content, isError = !result.isSuccess)
        } catch (e: Exception) {
            Log.e(TAG, "npm install failed", e)
            ToolResult(
                toolCallId = toolCall.id,
                content = "Failed to install package '$packageName': ${e.message}",
                isError = true
            )
        }
    }

    /**
     * Set up the Termux environment: bootstrap + Node.js + npm.
     */
    private suspend fun setupEnvironment(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val statusMessages = mutableListOf<String>()
        statusMessages.add("Setting up Node.js environment...")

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

        // Step 2: Install Node.js via apt
        if (termuxRuntime.isNodeInstalled) {
            statusMessages.add("Node.js already installed.")
        } else {
            statusMessages.add("Installing Node.js via apt (this may take a few minutes)...")
            val nodeResult = termuxRuntime.installNodeJs()
            if (nodeResult.isFailure) {
                val error = nodeResult.exceptionOrNull()?.message ?: "Unknown error"
                statusMessages.add("FAILED: Node.js installation failed: $error")
                return@withContext ToolResult(
                    toolCallId = toolCall.id,
                    content = statusMessages.joinToString("\n"),
                    isError = true
                )
            }
            statusMessages.add("Node.js installed successfully.")
        }

        // Verify node version
        val nodeBin = termuxRuntime.findNodeBinary()
        if (nodeBin != null) {
            val versionResult = termuxRuntime.execute(
                command = arrayOf(nodeBin, "--version"),
                timeoutSeconds = 10
            )
            if (versionResult.isSuccess) {
                statusMessages.add("Node.js version: ${versionResult.stdout.trim()}")
            }
        }

        // Verify npm
        val npmBin = termuxRuntime.findNpmBinary()
        if (npmBin != null) {
            val npmVersionResult = termuxRuntime.execute(
                command = arrayOf(npmBin, "--version"),
                timeoutSeconds = 10
            )
            if (npmVersionResult.isSuccess) {
                statusMessages.add("npm version: ${npmVersionResult.stdout.trim()}")
            }
        } else {
            statusMessages.add("WARNING: npm binary not found.")
        }

        statusMessages.add("\nSetup complete! You can now:")
        statusMessages.add("- execute_javascript: Run JavaScript code")
        statusMessages.add("- run_npm_command: Run npm commands")
        statusMessages.add("- install_node_package: Install npm packages")

        ToolResult(toolCallId = toolCall.id, content = statusMessages.joinToString("\n"))
    }
}
