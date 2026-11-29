package com.alipay.pi.skill

import java.io.File

internal object SkillScriptPaths {
    fun directory(root: File, skillDirectory: String): File {
        require(Regex("[A-Za-z0-9_-]+").matches(skillDirectory)) { "Invalid skill scripts directory" }
        val scriptsRoot = root.canonicalFile
        val base = File(scriptsRoot, skillDirectory).canonicalFile
        // Code security: neither the imported directory nor the selected script may escape its owner.
        require(base.parentFile == scriptsRoot) { "Skill scripts directory escapes its root" }
        require(base.name == skillDirectory) { "Skill scripts directory is redirected" }
        return base
    }

    fun resolve(root: File, skillDirectory: String, scriptName: String): File {
        require(scriptName.isNotBlank() && !File(scriptName).isAbsolute &&
            scriptName.split('/', '\\').none { it == ".." || it == "." }) { "Invalid relative script path" }
        val base = directory(root, skillDirectory)
        val script = File(base, scriptName).canonicalFile
        require(script.path.startsWith(base.path + File.separator)) { "Script path escapes its skill directory" }
        require(script.isFile && script.extension == "py") { "Python script not found in this skill" }
        return script
    }
}
