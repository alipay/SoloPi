package com.alipay.pi.ui.settings

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.alipay.pi.R
import com.alipay.pi.ui.navigation.applyWorkspaceInsets
import com.alipay.pi.data.repository.CustomSkillDef
import com.alipay.pi.skill.SkillRegistry
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class SkillEditActivity : AppCompatActivity() {

    @Inject lateinit var skillRegistry: SkillRegistry

    private lateinit var etId: TextInputEditText
    private lateinit var etDisplayName: TextInputEditText
    private lateinit var etDescription: TextInputEditText
    private lateinit var etToolsJson: TextInputEditText

    private var editingSkillId: String? = null
    private var isNewSkill: Boolean = true

    companion object {
        const val EXTRA_SKILL_ID = "skill_id"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        editingSkillId = intent.getStringExtra(EXTRA_SKILL_ID)
        isNewSkill = editingSkillId == null

        // Build layout programmatically
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.workspace_surface_low))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Toolbar
        val toolbar = MaterialToolbar(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (64 * resources.displayMetrics.density).toInt()
            )
            title = if (isNewSkill) getString(R.string.skill_add) else getString(R.string.skill_edit)
            setTitleTextAppearance(this@SkillEditActivity, com.google.android.material.R.style.TextAppearance_Material3_TitleLarge)
            setBackgroundColor(getColor(R.color.workspace_surface))
            val upIcon = android.util.TypedValue()
            if (theme.resolveAttribute(androidx.appcompat.R.attr.homeAsUpIndicator, upIcon, true) && upIcon.resourceId != 0) {
                setNavigationIcon(upIcon.resourceId)
            } else {
                setNavigationIcon(android.R.drawable.ic_menu_revert)
            }
            setNavigationContentDescription(R.string.common_back)
            setNavigationOnClickListener { finish() }
        }
        rootLayout.addView(toolbar)

        // Scroll container
        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val formContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // ID field
        val tilId = TextInputLayout(this).apply {
            hint = getString(R.string.skill_field_id)
            isHintEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 16 }
        }
        etId = TextInputEditText(tilId.context).apply {
            isEnabled = isNewSkill
        }
        tilId.addView(etId)
        formContainer.addView(tilId)

        // Display name field
        val tilDisplayName = TextInputLayout(this).apply {
            hint = getString(R.string.skill_field_display_name)
            isHintEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 16 }
        }
        etDisplayName = TextInputEditText(tilDisplayName.context)
        tilDisplayName.addView(etDisplayName)
        formContainer.addView(tilDisplayName)

        // Description field (also serves as LLM prompt context)
        val tilDescription = TextInputLayout(this).apply {
            hint = getString(R.string.skill_field_description)
            isHintEnabled = true
            helperText = getString(R.string.skill_field_description_helper)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 16 }
        }
        etDescription = TextInputEditText(tilDescription.context).apply {
            minLines = 4
        }
        tilDescription.addView(etDescription)
        formContainer.addView(tilDescription)

        // Tools JSON field
        val tilToolsJson = TextInputLayout(this).apply {
            hint = getString(R.string.skill_field_tools_json)
            isHintEnabled = true
            helperText = getString(R.string.skill_field_tools_json_helper)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 16 }
        }
        etToolsJson = TextInputEditText(tilToolsJson.context).apply {
            minLines = 4
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        tilToolsJson.addView(etToolsJson)
        formContainer.addView(tilToolsJson)

        // Save button
        val saveBtn = MaterialButton(this).apply {
            text = getString(R.string.save)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { saveSkill() }
        }
        formContainer.addView(saveBtn)

        scrollView.addView(formContainer)
        rootLayout.addView(scrollView)

        setContentView(rootLayout)
        rootLayout.applyWorkspaceInsets()

        // Load existing skill data if editing
        if (!isNewSkill) {
            loadSkillForEditing(editingSkillId!!)
        }
    }

    private fun loadSkillForEditing(skillId: String) {
        val skill = skillRegistry.getSkillById(skillId) ?: return
        etId.setText(skill.id)
        etDisplayName.setText(skill.displayName)
        etDescription.setText(skill.description)

        // Load tools JSON from CustomSkillDef
        lifecycleScope.launch {
            val customSkills = skillRegistry.skillConfigRepository.getCustomSkills()
            val def = customSkills.find { it.id == skillId }
            if (def != null) {
                etToolsJson.setText(def.toolsJson)
            } else {
                // Fallback: generate tools JSON from tool definitions
                val tools = skill.getToolDefinitions()
                val toolMaps = tools.map { t ->
                    mapOf(
                        "name" to t.name,
                        "description" to t.description,
                        "parameters" to t.parameters
                    )
                }
                val toolsJson = Gson().toJson(toolMaps)
                etToolsJson.setText(toolsJson)
            }
        }
    }

    private fun saveSkill() {
        val id = etId.text?.toString()?.trim() ?: ""
        val displayName = etDisplayName.text?.toString()?.trim() ?: ""
        val description = etDescription.text?.toString()?.trim() ?: ""
        val toolsJson = etToolsJson.text?.toString()?.trim() ?: "[]"

        // Validate
        if (id.isBlank()) {
            Toast.makeText(this, getString(R.string.skill_field_id_required), Toast.LENGTH_SHORT).show()
            return
        }

        if (displayName.isBlank()) {
            Toast.makeText(this, getString(R.string.skill_field_display_name_required), Toast.LENGTH_SHORT).show()
            return
        }

        // Validate tools JSON format
        try {
            val element = JsonParser.parseString(toolsJson)
            if (!element.isJsonArray) {
                Toast.makeText(this, getString(R.string.skill_field_tools_json_invalid), Toast.LENGTH_SHORT).show()
                return
            }
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.skill_field_tools_json_invalid), Toast.LENGTH_SHORT).show()
            return
        }

        // Check for ID conflict when creating new skill
        if (isNewSkill && skillRegistry.getSkillById(id) != null) {
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.skill_id_conflict_title))
                .setMessage(getString(R.string.skill_id_conflict_message, id))
                .setPositiveButton(getString(R.string.skill_overwrite)) { _, _ ->
                    doSave(id, displayName, description, toolsJson)
                }
                .setNegativeButton(getString(android.R.string.cancel), null)
                .show()
            return
        }

        doSave(id, displayName, description, toolsJson)
    }

    private fun doSave(id: String, displayName: String, description: String, toolsJson: String) {
        val existing = (skillRegistry.getSkillById(id) as? com.alipay.pi.skill.CustomSkill)?.toDef()
        val def = (existing ?: CustomSkillDef(id = id, displayName = displayName)).copy(
            id = id,
            displayName = displayName,
            description = description,
            toolsJson = toolsJson,
            updatedAt = System.currentTimeMillis()
        )

        lifecycleScope.launch {
            try {
                skillRegistry.saveAndRegisterCustomSkill(def)
                Toast.makeText(this@SkillEditActivity, getString(R.string.skill_saved), Toast.LENGTH_SHORT).show()
                setResult(RESULT_OK)
                finish()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(this@SkillEditActivity,
                    getString(R.string.test_case_save_failed, e.message ?: e.javaClass.simpleName),
                    Toast.LENGTH_LONG).show()
            }
        }
    }
}
