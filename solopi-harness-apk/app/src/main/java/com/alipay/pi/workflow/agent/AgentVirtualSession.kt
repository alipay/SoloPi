package com.alipay.pi.workflow.agent

import android.content.Intent
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.service.display.SecondaryDisplaySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal interface AgentVirtualControl : AgentSessionResource {
    suspend fun create(): Boolean
    suspend fun launch(): Boolean
    fun capture(): AgentPageResult
    fun displayId(): Int? = null
    fun submit(action: AgentActionRequest, plan: AgentVirtualActionPlan, width: Int, height: Int,
               signature: String, completed: (Boolean) -> Unit): Boolean = false
    fun submitVisual(plan: AgentVirtualActionPlan, width: Int, height: Int,
                     signature: String, completed: (Boolean) -> Unit): Boolean = false
    fun submitVisualScroll(plan: AgentVirtualActionPlan, direction: String, width: Int, height: Int,
                           signature: String, completed: (Boolean) -> Unit): Boolean = false
}

internal fun interface AgentVirtualFactory { fun create(targetPackage: String): AgentVirtualControl }

/** Owns only the display created by this instance, including an unresolved failed creation. */
internal class AgentVirtualSession(private val manager: SecondaryDisplayManager, private val target: String) : AgentVirtualControl {
    private val owner = Any()
    private var session: SecondaryDisplaySession? = null

    override suspend fun create(): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        val result = manager.startForOwner(owner)
        session = result.getOrNull()
        session != null
    }

    override suspend fun launch(): Boolean {
        val display = session ?: return false
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(target)
        return display.startActivity(intent) == 0
    }

    override fun capture(): AgentPageResult {
        val display = session?.takeIf { it.valid } ?: return AgentPageResult(error = "virtual_screen_unavailable")
        return AccessibilityAgentPageSource(display.displayId, target).capture().also { result ->
            result.page?.addProperty("screenMode", "virtual")
            result.page?.addProperty("displayId", display.displayId)
        }
    }

    override fun displayId(): Int? = session?.takeIf { it.valid }?.displayId

    override fun submit(action: AgentActionRequest, plan: AgentVirtualActionPlan, width: Int, height: Int,
                        signature: String, completed: (Boolean) -> Unit): Boolean {
        val display = session?.takeIf { it.valid } ?: return false
        return AccessibilityAgentPageSource(display.displayId, target)
            .performVirtualGesture(action, plan, width, height, signature, completed)
    }

    override fun submitVisual(plan: AgentVirtualActionPlan, width: Int, height: Int,
                              signature: String, completed: (Boolean) -> Unit): Boolean {
        val display = session?.takeIf { it.valid } ?: return false
        return AccessibilityAgentPageSource(display.displayId, target)
            .performVirtualVisualClick(plan, width, height, signature, completed)
    }

    override fun submitVisualScroll(plan: AgentVirtualActionPlan, direction: String, width: Int, height: Int,
                                    signature: String, completed: (Boolean) -> Unit): Boolean {
        val display = session?.takeIf { it.valid } ?: return false
        return AccessibilityAgentPageSource(display.displayId, target)
            .performVirtualVisualScroll(plan, direction, width, height, signature, completed)
    }

    override suspend fun release(): Boolean = session?.release() ?: manager.cleanupPendingForOwner(owner)
    override fun taskRestorationStatus(): String = session?.taskRestorationStatus() ?: "unknown"
}
