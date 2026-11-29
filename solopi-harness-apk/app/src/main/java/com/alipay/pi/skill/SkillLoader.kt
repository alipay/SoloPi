package com.alipay.pi.skill

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.alipay.pi.data.repository.CustomSkillDef
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * Loads custom skill definitions from ADB import directories.
 *
 * Supports two import formats:
 *
 * 1. **JSON format** (legacy):
 *    adb push skill.json /sdcard/Android/data/com.alipay.pi/files/skills/
 *    Single JSON file with id, displayName, description, tools.
 *
 * 2. **SKILL.md format** (PC-compatible):
 *    adb push -r pdf-zh/ /sdcard/Android/data/com.alipay.pi/files/skills/
 *    Directory containing SKILL.md + optional scripts/ folder.
 *    SKILL.md has YAML frontmatter (name, description, metadata) + Markdown body.
 *    scripts/ folder contains Python scripts that can be executed via execute_python_file.
 *
 * The SKILL.md frontmatter format:
 * ```
 * ---
 * name: pdf
 * description: PDF processing skill
 * metadata:
 *   builtin_skill_version: "1.1"
 * ---
 * Skill body content...
 * ```
 */
object SkillLoader {
    private const val TAG = "SkillLoader"
    private const val SKILLS_IMPORT_DIR = "skills_import"
    private const val SKILL_SCRIPTS_DIR = "skill_scripts"

    private val gson = Gson()

    /**
     * Load skill definitions from the ADB import directory.
     * Handles both JSON files and SKILL.md directory formats.
     *
     * @return Number of skills successfully imported
     */
    suspend fun loadFromAdbDirectory(
        context: Context,
        importSkill: suspend (CustomSkillDef) -> Unit
    ): Int {
        val importDir = File(context.filesDir, SKILLS_IMPORT_DIR)
        if (!importDir.exists()) {
            Log.d(TAG, "Import directory does not exist: ${importDir.absolutePath}")
            return 0
        }

        var importedCount = 0

        // 1. Process JSON files (legacy format)
        val jsonFiles = importDir.listFiles { file ->
            file.extension == "json"
        } ?: emptyArray()

        for (file in jsonFiles) {
            try {
                val def = parseSkillFile(file)
                if (def != null) {
                    importSkill(def)
                    importedCount++
                    Log.d(TAG, "Imported JSON skill from file: ${file.name}")
                    // Move processed file
                    val processedDir = File(importDir, "processed")
                    if (!processedDir.exists()) processedDir.mkdirs()
                    file.renameTo(File(processedDir, file.name))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to import skill from file: ${file.name}", e)
            }
        }

        // 2. Process SKILL.md directories (PC-compatible format)
        val skillMdDirs = importDir.listFiles { file ->
            file.isDirectory && File(file, "SKILL.md").exists()
        } ?: emptyArray()

        for (dir in skillMdDirs) {
            try {
                val def = parseSkillMdDirectory(dir, context)
                if (def != null) {
                    importSkill(def)
                    importedCount++
                    Log.d(TAG, "Imported SKILL.md skill from directory: ${dir.name}")
                    // Move processed directory
                    val processedDir = File(importDir, "processed")
                    if (!processedDir.exists()) processedDir.mkdirs()
                    dir.renameTo(File(processedDir, dir.name))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to import SKILL.md skill from directory: ${dir.name}", e)
            }
        }

        return importedCount
    }

    /**
     * Also check the external storage /sdcard/ path for skills.
     * Supports both JSON files and SKILL.md directories.
     */
    suspend fun loadFromExternalDirectory(
        context: Context,
        importSkill: suspend (CustomSkillDef) -> Unit
    ): Int {
        val externalDir = File(
            context.getExternalFilesDir(null),
            "skills"
        )
        if (!externalDir.exists()) {
            Log.d(TAG, "External skills directory does not exist")
            return 0
        }

        var importedCount = 0

        // JSON files
        val jsonFiles = externalDir.listFiles { file ->
            file.extension == "json"
        } ?: emptyArray()

        for (file in jsonFiles) {
            try {
                val def = parseSkillFile(file)
                if (def != null) {
                    importSkill(def)
                    importedCount++
                    Log.d(TAG, "Imported JSON skill from external file: ${file.name}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to import skill from external file: ${file.name}", e)
            }
        }

        // SKILL.md directories
        val skillMdDirs = externalDir.listFiles { file ->
            file.isDirectory && File(file, "SKILL.md").exists()
        } ?: emptyArray()

        for (dir in skillMdDirs) {
            try {
                val def = parseSkillMdDirectory(dir, context)
                if (def != null) {
                    importSkill(def)
                    importedCount++
                    Log.d(TAG, "Imported SKILL.md skill from external directory: ${dir.name}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to import SKILL.md skill from external directory: ${dir.name}", e)
            }
        }

        return importedCount
    }

    /**
     * Parse a SKILL.md directory into a CustomSkillDef.
     *
     * Expected structure:
     *   dir/
     *     SKILL.md       - Required: YAML frontmatter + Markdown body
     *     scripts/        - Optional: Python scripts directory
     *       *.py
     *     references/     - Optional: Reference files (not copied, just noted)
     */
    private fun parseSkillMdDirectory(dir: File, context: Context): CustomSkillDef? {
        val skillMdFile = File(dir, "SKILL.md")
        if (!skillMdFile.exists()) {
            Log.w(TAG, "No SKILL.md found in directory: ${dir.name}")
            return null
        }

        try {
            val content = skillMdFile.readText(Charsets.UTF_8)
            val (frontmatter, body) = parseSkillMd(content)

            // Extract name/id from frontmatter
            val name = frontmatter?.get("name")?.asString ?: dir.name
            // Clean the ID: replace non-alphanumeric with underscore, lowercase
            val skillId = "skill_${name.replace(Regex("[^a-zA-Z0-9_-]"), "_").lowercase()}"

            val description = frontmatter?.get("description")?.asString ?: ""
            val skillBody = body.trim()

            // Check if scripts directory exists
            val scriptsDir = File(dir, "scripts")
            var scriptsDirName = ""
            val hasScripts = scriptsDir.exists() && scriptsDir.isDirectory &&
                scriptsDir.listFiles()?.any { it.extension == "py" } == true

            if (hasScripts) {
                // Copy scripts to internal skill_scripts directory
                val destScriptsDir = File(context.filesDir, "$SKILL_SCRIPTS_DIR/$skillId")
                copyDirectory(scriptsDir, destScriptsDir)
                scriptsDirName = skillId
                Log.d(TAG, "Copied scripts for skill '$skillId' to ${destScriptsDir.absolutePath}")
            }

            // Build tool definitions based on whether the skill has scripts
            val toolsJson = if (hasScripts) {
                // Generate execute_python_file tool for script-based skills
                buildScriptToolsJson(scriptsDir)
            } else {
                // Pure instruction skill: no tools, just prompt context
                "[]"
            }

            // For SKILL.md skills: the body content serves as LLM prompt context.
            // Merge frontmatter description + body into the description field so
            // both the UI card and the LLM have meaningful context.
            val fullDescription = if (description.isNotBlank() && skillBody.isNotBlank()) {
                "$description\n\n$skillBody"
            } else if (skillBody.isNotBlank()) {
                skillBody
            } else {
                description
            }

            return CustomSkillDef(
                id = skillId,
                displayName = name,
                description = fullDescription,
                toolsJson = toolsJson,
                skillMdContent = content,
                scriptsDir = scriptsDirName,
                source = "skillmd"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse SKILL.md in directory: ${dir.name}", e)
            return null
        }
    }

    /**
     * Parse SKILL.md content into frontmatter (JsonObject) and body (String).
     *
     * SKILL.md format:
     * ```
     * ---
     * name: pdf
     * description: ...
     * metadata:
     *   builtin_skill_version: "1.1"
     * ---
     * Markdown body content...
     * ```
     */
    private fun parseSkillMd(content: String): Pair<JsonObject?, String> {
        // Check for YAML frontmatter delimiter
        val trimmed = content.trimStart()
        if (!trimmed.startsWith("---")) {
            // No frontmatter, treat entire content as body
            return Pair(null, content)
        }

        // Find the closing ---
        val firstDelimiter = trimmed.indexOf("---")
        if (firstDelimiter == -1) return Pair(null, content)

        val afterFirst = trimmed.substring(firstDelimiter + 3)
        val secondDelimiter = afterFirst.indexOf("\n---")
        if (secondDelimiter == -1) return Pair(null, content)

        val yamlContent = afterFirst.substring(0, secondDelimiter).trim()
        val body = afterFirst.substring(secondDelimiter + 4).trim()

        // Simple YAML parsing for the frontmatter (handle basic key-value and nested metadata)
        val frontmatter = parseSimpleYaml(yamlContent)
        return Pair(frontmatter, body)
    }

    /**
     * Simple YAML parser for SKILL.md frontmatter.
     * Handles basic key-value pairs and single-level nested objects.
     * Not a full YAML parser - just enough for SKILL.md format.
     */
    private fun parseSimpleYaml(yaml: String): JsonObject {
        val result = JsonObject()
        val lines = yaml.lines()
        var currentKey: String? = null
        val nestedObject = JsonObject()

        for (line in lines) {
            val trimmedLine = line.trimStart()
            if (trimmedLine.isEmpty() || trimmedLine.startsWith("#")) continue

            // Check for nested key (indented)
            if (line.startsWith("  ") || line.startsWith("\t")) {
                // Nested property under currentKey
                val nestedKeyValue = trimmedLine.split(":", limit = 2)
                if (nestedKeyValue.size == 2 && currentKey != null) {
                    val nestedKey = nestedKeyValue[0].trim()
                    val nestedValue = nestedKeyValue[1].trim().removeSurrounding("\"")
                    nestedObject.addProperty(nestedKey, nestedValue)
                }
                continue
            }

            // Save previous nested object if exists
            if (currentKey != null && nestedObject.size() > 0) {
                result.add(currentKey, nestedObject.deepCopy())
                nestedObject.entrySet().clear()
            }

            // Top-level key-value
            val parts = trimmedLine.split(":", limit = 2)
            if (parts.size == 2) {
                currentKey = parts[0].trim()
                val value = parts[1].trim().removeSurrounding("\"")
                if (value.isNotEmpty()) {
                    result.addProperty(currentKey, value)
                    currentKey = null  // Reset - no nesting needed
                }
                // If value is empty, it might be a nested object (like "metadata:")
            }
        }

        // Save last nested object if exists
        if (currentKey != null && nestedObject.size() > 0) {
            result.add(currentKey, nestedObject)
        }

        return result
    }

    /**
     * Build tool definitions JSON for a script-based skill.
     * Generates an execute_python_file tool that references the skill's scripts.
     */
    private fun buildScriptToolsJson(scriptsDir: File): String {
        val pyFiles = scriptsDir.listFiles()
            ?.filter { it.extension == "py" }
            ?.map { it.name }
            ?: emptyList()

        val toolDefs = mutableListOf<Map<String, Any>>()

        // Main tool: execute skill script
        val mainTool = mapOf(
            "name" to "execute_skill_script",
            "description" to "Execute a Python script from this skill's scripts directory. " +
                "Available scripts: ${pyFiles.joinToString(", ")}. " +
                "Use execute_python_file with the script path and arguments.",
            "parameters" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "script_name" to mapOf(
                        "type" to "string",
                        "description" to "Name of the Python script to run (e.g., '${pyFiles.firstOrNull() ?: "script.py"}'). Available: ${pyFiles.joinToString(", ")}"
                    ),
                    "args" to mapOf(
                        "type" to "array",
                        "items" to mapOf("type" to "string"),
                        "description" to "Command-line arguments to pass to the script"
                    )
                ),
                "required" to listOf("script_name")
            )
        )
        toolDefs.add(mainTool)

        return gson.toJson(toolDefs)
    }

    /**
     * Copy a directory recursively.
     */
    private fun copyDirectory(source: File, destination: File) {
        if (!destination.exists()) destination.mkdirs()

        source.listFiles()?.forEach { file ->
            val destFile = File(destination, file.name)
            if (file.isDirectory) {
                copyDirectory(file, destFile)
            } else {
                file.copyTo(destFile, overwrite = true)
            }
        }
    }

    /**
     * Parse a single skill JSON file into a CustomSkillDef.
     */
    private fun parseSkillFile(file: File): CustomSkillDef? {
        return try {
            val json = file.readText(Charsets.UTF_8)
            parseSkillJson(json)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read skill file: ${file.absolutePath}", e)
            null
        }
    }

    /**
     * Parse skill JSON string into a CustomSkillDef.
     * Supports both flat format (with "tools" array) and CustomSkillDef format (with "toolsJson").
     */
    fun parseSkillJson(json: String): CustomSkillDef? {
        return try {
            val obj = JsonParser.parseString(json).asJsonObject

            val id = obj.get("id")?.asString ?: return null
            val displayName = obj.get("displayName")?.asString
                ?: obj.get("name")?.asString
                ?: id
            val description = obj.get("description")?.asString ?: ""
            // Legacy: merge promptTemplate into description if present
            val promptTemplate = obj.get("promptTemplate")?.asString ?: ""
            val mergedDescription = if (description.isNotBlank() && promptTemplate.isNotBlank()) {
                "$description\n\n$promptTemplate"
            } else if (promptTemplate.isNotBlank()) {
                promptTemplate
            } else {
                description
            }

            // Support both "tools" (array of objects) and "toolsJson" (string) formats
            val toolsJson = if (obj.has("tools") && obj.get("tools").isJsonArray) {
                gson.toJson(obj.get("tools"))
            } else if (obj.has("toolsJson")) {
                obj.get("toolsJson").asString
            } else {
                "[]"
            }

            CustomSkillDef(
                id = id,
                displayName = displayName,
                description = mergedDescription,
                toolsJson = toolsJson,
                source = "json"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse skill JSON", e)
            null
        }
    }

    /**
     * Ensure the import directories exist.
     */
    fun ensureImportDirs(context: Context) {
        val internalDir = File(context.filesDir, SKILLS_IMPORT_DIR)
        if (!internalDir.exists()) internalDir.mkdirs()

        val externalDir = File(context.getExternalFilesDir(null), "skills")
        if (!externalDir.exists()) externalDir.mkdirs()

        // Ensure skill_scripts directory exists
        val skillScriptsDir = File(context.filesDir, SKILL_SCRIPTS_DIR)
        if (!skillScriptsDir.exists()) skillScriptsDir.mkdirs()
    }

    /**
     * Get the import directory path for ADB instructions.
     */
    fun getImportPath(context: Context): String {
        return File(context.filesDir, SKILLS_IMPORT_DIR).absolutePath
    }

    /**
     * Get the external import directory path.
     */
    fun getExternalImportPath(context: Context): String {
        return File(context.getExternalFilesDir(null), "skills").absolutePath
    }

    /**
     * Get the path to a skill's scripts directory.
     * Used by CustomSkill to find script files at runtime.
     */
    fun getSkillScriptsPath(context: Context, scriptsDir: String): File {
        return File(context.filesDir, "$SKILL_SCRIPTS_DIR/$scriptsDir")
    }
}
