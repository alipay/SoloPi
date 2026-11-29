package com.alipay.pi.skill

import android.content.Context
import android.util.Log
import com.alipay.pi.data.repository.CustomSkillDef
import com.alipay.pi.data.repository.SkillConfigRepository
import com.alipay.pi.data.repository.RunningConfigRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Registry for all available skills.
 * Supports enable/disable state and custom skill management.
 */
@Singleton
class SkillRegistry @Inject constructor(
    val skillConfigRepository: SkillConfigRepository,
    private val runningConfigRepository: RunningConfigRepository
) {
    companion object {
        private const val TAG = "SkillRegistry"
    }

    /** Application context, set externally when available (needed for SKILL.md skill execution) */
    var applicationContext: Context? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val catalogLock = Any()
    private val customMutationMutex = Mutex()
    @Volatile private var catalog = SkillCatalog()
    private var pendingCustomSkill: CustomSkill? = null

    private val _skillListFlow = MutableStateFlow<List<Skill>>(emptyList())
    val skillListFlow: StateFlow<List<Skill>> = _skillListFlow

    init {
        scope.launch {
            skillConfigRepository.disabledSkillIdsFlow.collect { disabledIds ->
                synchronized(catalogLock) {
                    catalog = catalog.withDisabled(disabledIds)
                    publishSkills()
                }
            }
        }
    }

    fun register(skill: Skill) {
        synchronized(catalogLock) {
            require(pendingCustomSkill?.id != skill.id) { "Skill '${skill.id}' is being saved" }
            val next = catalog.withSkill(skill)
            // A pending custom save reserves its tool names until persistence finishes.
            pendingCustomSkill?.let { next.withSkill(it) }
            catalog = next
            publishSkills()
        }
    }

    fun unregister(skillId: String) {
        synchronized(catalogLock) {
            require(pendingCustomSkill?.id != skillId) { "Skill '$skillId' is being saved" }
            catalog = catalog.withoutSkill(skillId)
            publishSkills()
        }
    }

    /** Get all tool definitions, excluding disabled skills */
    fun getAllToolDefinitions(includeSecondaryDisplay: Boolean = false): List<ToolDefinition> {
        return catalog.tools().filter { includeSecondaryDisplay ||
            (!com.alipay.pi.skill.builtin.SecondaryDisplayTools.isAlias(it.name) && !it.name.startsWith("secondary_wechat_") &&
                it.name != com.alipay.pi.skill.builtin.SecondaryTakeoverSkill.NAME) }
    }

    fun getSkillForTool(toolName: String): Skill? = catalog.skillForTool(toolName)

    fun getAllSkills(): List<Skill> = catalog.skills.values.toList()

    fun isSkillEnabled(skillId: String): Boolean = skillId !in catalog.disabledIds

    suspend fun setSkillEnabled(skillId: String, enabled: Boolean) {
        skillConfigRepository.setSkillEnabled(skillId, enabled)
    }

    fun getSkillById(skillId: String): Skill? = catalog.skills[skillId]

    /** Execute a tool call, respecting disabled state */
    suspend fun executeTool(toolCall: ToolCall): ToolResult = executeToolInternal(toolCall, false)

    /** Restricted to the private CLI service reached through the DUMP-protected receiver. */
    internal suspend fun executeProtectedScheme(toolCall: ToolCall): ToolResult = executeToolInternal(toolCall, true)

    private suspend fun executeToolInternal(toolCall: ToolCall, protectedScheme: Boolean): ToolResult {
        val skill = catalog.skillForTool(toolCall.name)
            ?: return ToolResult(toolCall.id, "Tool '${toolCall.name}' not found", isError = true)
        val approvalLevel = try {
            runningConfigRepository.runningConfigFlow.first().approvalLevel
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "STRICT"
        }
        val custom = skill as? CustomSkill
        // Code security: derive instruction/script privileges from the registered owner, never a name prefix.
        if (ToolApprovalPolicy.requiresApproval(approvalLevel, toolCall.name,
                instructionRead = custom?.isInstructionTool(toolCall.name) == true,
                scriptExecution = custom?.isScriptTool(toolCall.name) == true,
                namedScreenshot = (com.alipay.pi.skill.builtin.SecondaryDisplayTools.originalFor(toolCall.name) ?: toolCall.name) == "phone_screenshot" &&
                    toolCall.arguments.has("legacy_screenshot_name"))) {
            return ToolResult(
                toolCall.id,
                "APPROVAL_REQUIRED: tool '${toolCall.name}' is blocked by approval level $approvalLevel",
                isError = true
            )
        }
        if (catalog.skillForTool(toolCall.name) !== skill) {
            return ToolResult(toolCall.id, "Skill changed or was disabled before execution", isError = true)
        }
        com.alipay.pi.memory.currentChatMemoryTurn()?.observeTool(toolCall.name, skill.category == "mcp")
        return try {
            if (protectedScheme && skill is com.alipay.pi.skill.builtin.SoloPiWorkflowSkill &&
                toolCall.name == com.alipay.pi.skill.builtin.SoloPiWorkflowSkill.TOOL_NAME) {
                skill.executeProtected(toolCall)
            } else skill.execute(toolCall)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(toolCall.id, "Error: ${e.message}", isError = true)
        }
    }

    /** Load custom skills from SkillConfigRepository and register them */
    suspend fun loadCustomSkills() {
        customMutationMutex.withLock { loadCustomSkillsLocked() }
    }

    private suspend fun loadCustomSkillsLocked() {
        val customDefs = skillConfigRepository.getCustomSkills()
        for (def in customDefs) {
            try {
                val customSkill = createCustomSkill(def)
                register(customSkill)
                Log.d(TAG, "Loaded custom skill: ${def.id}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load custom skill: ${def.id}", e)
            }
        }
    }

    /** Save a custom skill definition and register it */
    suspend fun saveAndRegisterCustomSkill(def: CustomSkillDef) = customMutationMutex.withLock {
        val customSkill = createCustomSkill(def)
        synchronized(catalogLock) {
            catalog.withSkill(customSkill) // Validate before changing either persistence or dispatch.
            pendingCustomSkill = customSkill
        }
        try {
            skillConfigRepository.saveCustomSkill(def)
            synchronized(catalogLock) {
                catalog = catalog.withSkill(customSkill)
                publishSkills()
            }
        } finally {
            synchronized(catalogLock) { pendingCustomSkill = null }
        }
    }

    /** Delete a custom skill: unregister and remove from config */
    suspend fun deleteCustomSkill(skillId: String) = customMutationMutex.withLock {
        require(catalog.skills[skillId].let { it == null || it is CustomSkill }) {
            "Cannot delete an installed built-in or MCP skill as a custom skill"
        }
        skillConfigRepository.deleteCustomSkill(skillId)
        synchronized(catalogLock) {
            if (catalog.skills[skillId] is CustomSkill) {
                catalog = catalog.withoutSkill(skillId)
                publishSkills()
            }
        }
    }

    /** Load custom skills from ADB import directory. Returns number of imported skills. */
    suspend fun loadFromAdbImport(context: Context): Int {
        // Store context for custom skill execution
        applicationContext = context.applicationContext
        val imported = SkillLoader.loadFromAdbDirectory(context) { saveAndRegisterCustomSkill(it) }
        if (imported > 0) {
            Log.d(TAG, "Imported $imported skills from ADB")
        }
        return imported
    }

    private fun createCustomSkill(def: CustomSkillDef) = CustomSkill.fromDef(def, applicationContext) { executeTool(it) }

    /** Called while holding catalogLock so flow publication follows snapshot order. */
    private fun publishSkills() { _skillListFlow.update { catalog.skills.values.toList() } }
}
