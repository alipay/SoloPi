package com.alipay.pi.skill

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.alipay.pi.data.repository.CustomSkillDef
import kotlinx.coroutines.CancellationException
import java.io.File
import java.security.MessageDigest

/**
 * A user-defined skill loaded from JSON or SKILL.md configuration.
 *
 * Two execution modes:
 * 1. **JSON-imported / user-created skills**: Define tool definitions and use the description
 *    as LLM prompt context. When a tool is called, the description + tool call info is
 *    returned as context for the LLM.
 *
 * 2. **SKILL.md-imported skills**: The SKILL.md body serves as the prompt/instruction context.
 *    If the skill has scripts, an `execute_skill_script` tool is registered that resolves
 *    to an `execute_python_file` call with the correct script path. The SKILL.md body
 *    provides the LLM with instructions on how to use the scripts.
 */
class CustomSkill(
    override val id: String,
    override val displayName: String,
    override val description: String,
    override val category: String = "custom",
    override val isEditable: Boolean = true,
    override val isDeletable: Boolean = true,
    private val toolDefs: List<ToolDefinition>,
    private val skillMdContent: String = "",
    private val scriptsDir: String = "",
    private val source: String = "json",
    private val context: Context? = null,
    private val executeRegisteredTool: (suspend (ToolCall) -> ToolResult)? = null,
    private val createdAt: Long = System.currentTimeMillis(),
    private val updatedAt: Long = System.currentTimeMillis()
) : Skill {

    internal val instructionToolName = "load_skill_${toolSuffix(id)}"
    internal val scriptToolName = "execute_skill_script_${toolSuffix(id)}"
    private val hasInstructions = source == "skillmd" || skillMdContent.isNotBlank()

    internal fun isInstructionTool(name: String) = hasInstructions && name == instructionToolName
    internal fun isScriptTool(name: String) = hasInstructions && scriptsDir.isNotBlank() && name == scriptToolName

    companion object {
        private const val TAG = "CustomSkill"
        private val gson = Gson()

        /** Create a CustomSkill from a CustomSkillDef */
        fun fromDef(
            def: CustomSkillDef,
            context: Context? = null,
            executeRegisteredTool: (suspend (ToolCall) -> ToolResult)? = null
        ): CustomSkill {
            val toolDefs = parseToolDefinitions(def.toolsJson)
            return CustomSkill(
                id = def.id,
                displayName = def.displayName,
                description = def.description,
                toolDefs = toolDefs,
                skillMdContent = def.skillMdContent,
                scriptsDir = def.scriptsDir,
                source = def.source,
                context = context,
                executeRegisteredTool = executeRegisteredTool,
                createdAt = def.createdAt,
                updatedAt = def.updatedAt
            )
        }

        /** Parse JSON array of tool definitions */
        private fun parseToolDefinitions(toolsJson: String): List<ToolDefinition> {
            val array = JsonParser.parseString(toolsJson).asJsonArray
            return array.map { element ->
                val obj = element.asJsonObject
                val name = obj.get("name")?.asString
                require(!name.isNullOrBlank() && Regex("[A-Za-z0-9_-]{1,64}").matches(name)) {
                    "Custom skill tool requires a valid name (1-64 letters, digits, '_' or '-')"
                }
                val description = obj.get("description")?.asString ?: ""
                val parameters = obj.get("parameters")?.asJsonObject
                    ?: JsonObject().apply { addProperty("type", "object") }
                ToolDefinition(name, description, parameters)
            }
        }

        private fun toolSuffix(id: String) = MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
    }

    override fun getToolDefinitions(): List<ToolDefinition> {
        if (!hasInstructions) return toolDefs
        val definitions = toolDefs.filterNot {
            it.name == "execute_skill_script" || it.name == scriptToolName || it.name == instructionToolName
        }.toMutableList()
        val summary = description.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }
            .orEmpty().take(300)
        definitions += ToolDefinition(
            instructionToolName,
            "Load full instructions for skill '$displayName'. Call before using this skill. $summary",
            JsonObject().apply { addProperty("type", "object"); add("properties", JsonObject()) }
        )
        if (scriptsDir.isNotBlank()) {
            val parameters = JsonObject().apply {
                addProperty("type", "object")
                add("properties", JsonObject().apply {
                    add("script_name", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Relative .py path listed in this skill's loaded instructions")
                    })
                    add("args", JsonObject().apply {
                        addProperty("type", "array")
                        add("items", JsonObject().apply { addProperty("type", "string") })
                    })
                })
                add("required", gson.toJsonTree(listOf("script_name")))
            }
            definitions += ToolDefinition(scriptToolName,
                "Execute a Python script belonging to '$displayName'. First load $instructionToolName.", parameters)
        }
        return definitions
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        if (getToolDefinitions().none { it.name == toolCall.name }) {
            return ToolResult(toolCall.id, "Tool is not available in this skill", isError = true)
        }
        if (isScriptTool(toolCall.name)) {
            if (context == null) return ToolResult(toolCall.id, "Skill context is unavailable", isError = true)
            return executeSkillScript(toolCall)
        }

        // For all other cases: return prompt context for the LLM
        val promptContext = buildPromptContext(toolCall)
        return ToolResult(toolCall.id, promptContext)
    }

    /**
     * Execute a skill script by resolving the script_name to a full path
     * and delegating to the PythonSkill's execute_python_file.
     */
    private suspend fun executeSkillScript(toolCall: ToolCall): ToolResult {
        val scriptName = toolCall.arguments.get("script_name")?.asString
            ?: return ToolResult(
                toolCall.id,
                "Missing 'script_name' parameter. Available scripts are in the skill's scripts directory.",
                isError = true
            )

        // Resolve script path
        val scriptFile = try {
            SkillScriptPaths.resolve(File(context!!.filesDir, "skill_scripts"), scriptsDir, scriptName)
        } catch (e: IllegalArgumentException) {
            return ToolResult(toolCall.id, e.message ?: "Invalid script path", isError = true)
        }
        return executePythonFile(toolCall, scriptFile)
    }

    /**
     * Execute a Python script file using the sandbox's exec_file capability.
     * Delegate through the registry so Python's approval and enabled state still apply.
     */
    private suspend fun executePythonFile(
        toolCall: ToolCall,
        scriptFile: File
    ): ToolResult {
        return try {
            // Parse optional args
            val argsList = mutableListOf<String>()
            val argsElement = toolCall.arguments.get("args")
            if (argsElement != null && argsElement.isJsonArray) {
                argsList.addAll(argsElement.asJsonArray.map { it.asString })
            }

            val executor = executeRegisteredTool
                ?: return ToolResult(toolCall.id, "Registered Python tool is unavailable", isError = true)

            // Build a synthetic tool call for execute_python_file
            val executeArgs = JsonObject().apply {
                addProperty("file_path", scriptFile.absolutePath)
                if (argsList.isNotEmpty()) {
                    add("args", gson.toJsonTree(argsList))
                }
                addProperty("timeout", 120) // 2 minutes for skill scripts
            }

            val executeCall = ToolCall(
                id = toolCall.id,
                name = "execute_python_file",
                arguments = executeArgs
            )

            // Code security: preserve the registered Python tool's disabled state and approval gate.
            executor(executeCall)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to execute skill script: ${scriptFile.name}", e)
            ToolResult(
                toolCall.id,
                "Script execution error: ${e.javaClass.simpleName}: ${e.message}",
                isError = true
            )
        }
    }

    /**
     * Build the prompt context returned to the LLM when a custom skill tool is called.
     * For SKILL.md-imported skills, includes the full SKILL.md body as instructions.
     * For JSON-imported skills, uses the description as prompt context.
     */
    private fun buildPromptContext(toolCall: ToolCall): String {
        val sb = StringBuilder()

        // If this is a SKILL.md skill with scripts, provide the full instructions
        if (hasInstructions && skillMdContent.isNotEmpty()) {
            sb.appendLine("## Skill: $displayName")
            sb.appendLine()

            // Include the SKILL.md body (without frontmatter) as instructions
            val body = extractSkillMdBody(skillMdContent)
            if (body.isNotEmpty()) {
                sb.appendLine(body)
            }

            // Add script paths info if available
            if (scriptsDir.isNotEmpty() && context != null) {
                val scriptsBaseDir = SkillScriptPaths.directory(File(context.filesDir, "skill_scripts"), scriptsDir)
                if (scriptsBaseDir.exists()) {
                    sb.appendLine()
                    sb.appendLine("---")
                    sb.appendLine("**Available scripts directory**: `${scriptsBaseDir.absolutePath}`")
                    sb.appendLine("Use `$scriptToolName` with a relative script_name and optional args.")
                    sb.appendLine()

                    // List available scripts
                    val scripts = listPythonScripts(scriptsBaseDir)
                    if (scripts.isNotEmpty()) {
                        sb.appendLine("**Available Python scripts**:")
                        scripts.forEach { script ->
                            sb.appendLine("- `${script.relativePath}`")
                        }
                    }
                }
            }

            sb.appendLine()
            sb.appendLine("---")
            sb.appendLine("Tool call: ${toolCall.name}")
            sb.appendLine("Arguments: ${toolCall.arguments}")
        } else {
            // JSON-imported or user-created skills: description serves as prompt context
            if (description.isNotBlank()) {
                sb.appendLine(description)
                sb.appendLine()
            }
            sb.appendLine("Tool call: ${toolCall.name}")
            sb.appendLine("Arguments: ${toolCall.arguments}")
        }

        return sb.toString()
    }

    /**
     * Extract the body content from a SKILL.md (strip YAML frontmatter).
     */
    private fun extractSkillMdBody(content: String): String {
        val trimmed = content.trimStart()
        if (!trimmed.startsWith("---")) return content

        val afterFirst = trimmed.substring(3)
        val secondDelimiter = afterFirst.indexOf("\n---")
        if (secondDelimiter == -1) return content

        return afterFirst.substring(secondDelimiter + 4).trim()
    }

    /**
     * Recursively list all .py files in a directory.
     */
    private fun listPythonScripts(dir: File, basePath: String = "", root: File = dir.canonicalFile): List<ScriptInfo> {
        val result = mutableListOf<ScriptInfo>()
        if (!dir.exists() || !dir.isDirectory) return result

        dir.listFiles()?.forEach { file ->
            if (file.canonicalFile != file.absoluteFile || !file.canonicalPath.startsWith(root.path + File.separator)) return@forEach
            val relativePath = if (basePath.isEmpty()) file.name else "$basePath/${file.name}"
            if (file.isDirectory) {
                result.addAll(listPythonScripts(file, relativePath, root))
            } else if (file.extension == "py") {
                result.add(ScriptInfo(file.name, relativePath, file.absolutePath))
            }
        }
        return result
    }

    /** Info about a Python script file */
    private data class ScriptInfo(
        val name: String,
        val relativePath: String,
        val absolutePath: String
    )

    /** Convert to CustomSkillDef for persistence */
    fun toDef(): CustomSkillDef {
        val toolMaps = toolDefs.map { def ->
            mapOf(
                "name" to def.name,
                "description" to def.description,
                "parameters" to def.parameters
            )
        }
        val toolsJson = gson.toJson(toolMaps)
        return CustomSkillDef(
            id = id,
            displayName = displayName,
            description = description,
            toolsJson = toolsJson,
            skillMdContent = skillMdContent,
            scriptsDir = scriptsDir,
            source = source,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }
}
