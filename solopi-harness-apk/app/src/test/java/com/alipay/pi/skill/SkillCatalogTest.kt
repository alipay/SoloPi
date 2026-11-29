package com.alipay.pi.skill

import com.alipay.pi.data.repository.CustomSkillDef
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class SkillCatalogTest {
    private class RegisteredSkill(override val id: String, private vararg val names: String) : Skill {
        override fun getToolDefinitions() = names.map {
            ToolDefinition(it, "Tool $it", JsonObject().apply { addProperty("type", "object") })
        }
        override suspend fun execute(toolCall: ToolCall) = ToolResult(toolCall.id, id)
    }

    private fun custom(id: String, name: String) = CustomSkill.fromDef(CustomSkillDef(id, id,
        toolsJson = """[{"name":"$name","parameters":{"type":"object"}}]"""))

    @Test
    fun discoveryAndDispatchShareSortedUniqueActiveDefinitions() {
        val a = RegisteredSkill("a", "z_tool")
        val b = RegisteredSkill("b", "a_tool")
        val catalog = SkillCatalog().withSkill(b).withSkill(a)
        assertEquals(listOf("a", "b"), catalog.skills.keys.toList())
        assertEquals(listOf("a_tool", "z_tool"), catalog.tools().map { it.name })
        assertSame(b, catalog.skillForTool("a_tool"))
        val disabled = catalog.withDisabled(setOf("b"))
        assertEquals(listOf("z_tool"), disabled.tools().map { it.name })
        assertNull(disabled.skillForTool("a_tool"))
        assertSame(b, catalog.skillForTool("a_tool"))
        assertSame(b, disabled.withDisabled(emptySet()).skillForTool("a_tool"))
    }

    @Test
    fun rejectsConflictsIncludingDisabledOwnersWithoutChangingOldSnapshot() {
        val original = RegisteredSkill("builtin", "reserved")
        val catalog = SkillCatalog().withSkill(original).withDisabled(setOf("builtin"))
        assertThrows(IllegalArgumentException::class.java) { catalog.withSkill(custom("other", "reserved")) }
        assertThrows(IllegalArgumentException::class.java) { catalog.withSkill(custom("builtin", "different")) }
        assertThrows(IllegalArgumentException::class.java) {
            catalog.withSkill(RegisteredSkill("repeated", "same", "same"))
        }
        assertSame(original, catalog.skills["builtin"])
        assertEquals(1, catalog.skills.size)
    }

    @Test
    fun customEditReplacesAllToolsAtOnceAndFailedEditPreservesPreviousVersion() {
        val first = custom("editable", "old_tool")
        val catalog = SkillCatalog().withSkill(RegisteredSkill("builtin", "reserved")).withSkill(first)
        assertThrows(IllegalArgumentException::class.java) { catalog.withSkill(custom("editable", "reserved")) }
        assertSame(first, catalog.skillForTool("old_tool"))
        val edited = custom("editable", "new_tool")
        val replaced = catalog.withSkill(edited)
        assertNull(replaced.skillForTool("old_tool"))
        assertSame(edited, replaced.skillForTool("new_tool"))
        assertSame(first, catalog.skillForTool("old_tool"))
    }

    @Test
    fun sameBuiltinTypeCanBeRefreshedAndReturnedSchemaCannotMutateSnapshot() {
        val catalog = SkillCatalog().withSkill(RegisteredSkill("mcp", "old"))
            .withSkill(RegisteredSkill("mcp", "new"))
        assertNull(catalog.skillForTool("old"))
        catalog.tools().single().parameters.addProperty("type", "changed")
        assertEquals("object", catalog.tools().single().parameters["type"].asString)
    }
}
