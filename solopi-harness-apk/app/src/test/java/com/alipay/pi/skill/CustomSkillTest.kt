package com.alipay.pi.skill

import com.alipay.pi.data.repository.CustomSkillDef
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CustomSkillTest {
    private fun instructions(id: String, scripts: String = "") = CustomSkill.fromDef(CustomSkillDef(
        id = id,
        displayName = "文档助手",
        description = "Process documents\n\n" + "Detailed body. ".repeat(200),
        source = "skillmd",
        scriptsDir = scripts,
        skillMdContent = "---\nname: documents\n---\nDetailed instructions: preserve formatting.",
        toolsJson = if (scripts.isEmpty()) "[]" else
            """[{"name":"execute_skill_script","parameters":{"type":"object"}}]"""
    ))

    @Test
    fun instructionOnlySkillsAreDiscoverableAndLoadFullBodyOnDemand() = runBlocking {
        val skill = instructions("documents")
        val tool = skill.getToolDefinitions().single()
        assertTrue(skill.isInstructionTool(tool.name))
        assertTrue(tool.description.length < 500)
        assertFalse(tool.description.contains("Detailed instructions"))
        val result = skill.execute(ToolCall("load", tool.name, JsonObject()))
        assertFalse(result.isError)
        assertTrue(result.content.contains("Detailed instructions: preserve formatting."))
        assertFalse(result.content.contains("name: documents"))
    }

    @Test
    fun legacyScriptSkillsHaveStableDistinctNamesAndRoundTrip() {
        val first = instructions("documents", "skill_documents")
        val second = instructions("other-documents", "skill_other")
        val names = first.getToolDefinitions().map { it.name }
        assertEquals(2, names.size)
        assertTrue(names.all { it.length <= 64 })
        assertFalse(names.contains("execute_skill_script"))
        assertTrue(first.isScriptTool(first.scriptToolName))
        assertFalse(first.isInstructionTool(first.scriptToolName))
        assertTrue(names.toSet().intersect(second.getToolDefinitions().map { it.name }.toSet()).isEmpty())
        assertEquals(names, CustomSkill.fromDef(first.toDef()).getToolDefinitions().map { it.name })
    }

    @Test
    fun arbitraryUserToolNamesDoNotGainInstructionPrivilege() {
        val user = CustomSkill.fromDef(CustomSkillDef("user", "User", toolsJson =
            """[{"name":"load_skill_fake","parameters":{"type":"object"}}]"""))
        assertFalse(user.isInstructionTool("load_skill_fake"))
        assertFalse(user.isScriptTool("execute_skill_script_fake"))
    }

    @Test
    fun editingPreservesImportedInstructionsScriptsAndCreationTime() {
        val original = CustomSkillDef("imported", "Imported", source = "skillmd",
            scriptsDir = "skill_imported", skillMdContent = "Imported instructions", createdAt = 123, updatedAt = 456)
        val edited = CustomSkill.fromDef(original).toDef().copy(displayName = "Edited", description = "New description")
        assertEquals(original.createdAt, edited.createdAt)
        assertEquals(original.skillMdContent, edited.skillMdContent)
        assertEquals(original.scriptsDir, edited.scriptsDir)
        assertEquals(original.source, edited.source)
        assertEquals(2, CustomSkill.fromDef(edited).getToolDefinitions().size)
    }

    @Test
    fun invalidToolDefinitionsFailInsteadOfBecomingAnEmptySuccessfulSkill() {
        for (tools in listOf("{}", "[{\"description\":\"missing name\"}]", "[{\"name\":\"bad name\"}]")) {
            assertThrows(Exception::class.java) {
                CustomSkill.fromDef(CustomSkillDef("bad", "Bad", toolsJson = tools))
            }
        }
    }
}
