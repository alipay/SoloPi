package com.alipay.pi.ui.settings

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.alipay.pi.R
import com.alipay.pi.ui.navigation.applyWorkspaceInsets
import com.alipay.pi.databinding.ActivitySkillListBinding
import com.alipay.pi.skill.CustomSkill
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.SkillLoader
import com.alipay.pi.skill.SkillRegistry
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class SkillListActivity : AppCompatActivity() {

    @Inject lateinit var skillRegistry: SkillRegistry
    private lateinit var binding: ActivitySkillListBinding

    companion object {
        const val REQUEST_EDIT_SKILL = 1001
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySkillListBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyWorkspaceInsets()

        binding.toolbarSkillList.setNavigationOnClickListener { finish() }
        binding.fabAddSkill.setOnClickListener {
            startActivity(Intent(this, SkillEditActivity::class.java))
        }
        binding.btnImportSkill.setOnClickListener {
            importSkillsFromAdb()
        }

        observeSkills()
    }

    override fun onResume() {
        super.onResume()
        // Refresh list when returning from edit
    }

    private fun observeSkills() {
        lifecycleScope.launch {
            skillRegistry.skillListFlow.collect { skills ->
                renderSkillList(skills)
            }
        }
    }

    private fun renderSkillList(skills: List<Skill>) {
        val container = binding.skillListContainer
        container.removeAllViews()

        if (skills.isEmpty()) {
            val emptyText = TextView(this).apply {
                text = getString(R.string.skill_empty_list)
                setPadding(0, 48, 0, 48)
                textSize = 14f
                gravity = Gravity.CENTER
            }
            container.addView(emptyText)
            return
        }

        // Group skills by category
        val grouped = skills.groupBy { it.category }
        val categoryOrder = listOf("builtin", "mcp", "custom")
        val categoryNames = mapOf(
            "builtin" to getString(R.string.skill_category_builtin),
            "mcp" to getString(R.string.skill_category_mcp),
            "custom" to getString(R.string.skill_category_custom)
        )

        for (category in categoryOrder) {
            val categorySkills = grouped[category] ?: continue

            // Category header
            val header = TextView(this).apply {
                text = categoryNames[category] ?: category
                textSize = 12f
                setTextColor(getColor(android.R.color.darker_gray))
                setPadding(0, 24, 0, 8)
            }
            container.addView(header)

            for (skill in categorySkills) {
                container.addView(createSkillCard(skill))
            }
        }

        // Handle unknown categories
        for ((category, categorySkills) in grouped) {
            if (category in categoryOrder) continue
            val header = TextView(this).apply {
                text = category
                textSize = 12f
                setTextColor(getColor(android.R.color.darker_gray))
                setPadding(0, 24, 0, 8)
            }
            container.addView(header)
            for (skill in categorySkills) {
                container.addView(createSkillCard(skill))
            }
        }
    }

    /**
     * Create a card-style skill item with edit/delete buttons embedded
     * in the top-right corner of each card.
     */
    private fun createSkillCard(skill: Skill): View {
        // Card container with rounded corners and elevation
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 8
                bottomMargin = 8
            }
            val density = resources.displayMetrics.density
            cardElevation = 0f
            radius = 14 * density
            strokeWidth = density.toInt().coerceAtLeast(1)
            strokeColor = com.google.android.material.color.MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorOutlineVariant)
        }

        // Inner vertical layout
        val innerLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 12, 16, 12)
        }

        // === Top row: title + action buttons (edit/delete) ===
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Title on the left
        val titleText = TextView(this).apply {
            text = if (skill.displayName != skill.id) {
                "${skill.displayName} (${skill.id})"
            } else {
                skill.id
            }
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        topRow.addView(titleText)

        // Edit/delete buttons on the right (inside the card)
        // Edit icon button — ImageButton with no background, only ripple
        if (skill.isEditable) {
            val editBtn = android.widget.ImageButton(this).apply {
                setImageResource(R.drawable.ic_edit)
                val size = (36 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginStart = 4
                    gravity = Gravity.CENTER_VERTICAL
                }
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                val padding = (9 * resources.displayMetrics.density).toInt()
                setPadding(padding, padding, padding, padding)
                background = android.util.TypedValue().also {
                    context.theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
                }.let { getDrawable(it.resourceId) }
                // Tint with colorPrimary to match "Import from ADB" button
                val primaryColor = android.util.TypedValue().also {
                    context.theme.resolveAttribute(com.google.android.material.R.attr.colorPrimary, it, true)
                }.resourceId
                setColorFilter(getColor(primaryColor), android.graphics.PorterDuff.Mode.SRC_IN)
                contentDescription = getString(R.string.skill_edit)
                setOnClickListener {
                    val intent = Intent(this@SkillListActivity, SkillEditActivity::class.java)
                    intent.putExtra(SkillEditActivity.EXTRA_SKILL_ID, skill.id)
                    startActivityForResult(intent, REQUEST_EDIT_SKILL)
                }
            }
            topRow.addView(editBtn)
        }

        // Delete icon button — ImageButton with no background, only ripple
        if (skill.isDeletable) {
            val deleteBtn = android.widget.ImageButton(this).apply {
                setImageResource(R.drawable.ic_delete)
                val size = (36 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginStart = 4
                    gravity = Gravity.CENTER_VERTICAL
                }
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                val padding = (9 * resources.displayMetrics.density).toInt()
                setPadding(padding, padding, padding, padding)
                background = android.util.TypedValue().also {
                    context.theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
                }.let { getDrawable(it.resourceId) }
                // Tint with colorPrimary to match "Import from ADB" button
                val primaryColor = android.util.TypedValue().also {
                    context.theme.resolveAttribute(com.google.android.material.R.attr.colorPrimary, it, true)
                }.resourceId
                setColorFilter(getColor(primaryColor), android.graphics.PorterDuff.Mode.SRC_IN)
                contentDescription = getString(R.string.skill_delete)
                setOnClickListener {
                    confirmDeleteSkill(skill)
                }
            }
            topRow.addView(deleteBtn)
        }

        // Enable/disable switch (always shown on top-right, after edit/delete)
        val switch = MaterialSwitch(this).apply {
            isChecked = skillRegistry.isSkillEnabled(skill.id)
            setOnCheckedChangeListener { _, isChecked ->
                lifecycleScope.launch {
                    skillRegistry.setSkillEnabled(skill.id, isChecked)
                }
            }
        }
        topRow.addView(switch)

        innerLayout.addView(topRow)

        // === Description ===
        if (skill.description.isNotBlank()) {
            val descText = TextView(this).apply {
                text = skill.description
                textSize = 12f
                setTextColor(getColor(android.R.color.darker_gray))
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, 4, 0, 0)
            }
            innerLayout.addView(descText)
        }

        // === Tool chips ===
        val tools = skill.getToolDefinitions()
        if (tools.isNotEmpty()) {
            val toolsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 6, 0, 0)
            }
            val displayTools = tools.take(3)
            for (tool in displayTools) {
                val chip = Chip(this).apply {
                    text = tool.name
                    isClickable = false
                    isCheckable = false
                    textSize = 10f
                    setEnsureMinTouchTargetSize(false)
                    chipMinHeight = 24f
                }
                toolsRow.addView(chip)
            }
            if (tools.size > 3) {
                val moreText = TextView(this).apply {
                    text = " +${tools.size - 3}"
                    textSize = 11f
                    setTextColor(getColor(android.R.color.darker_gray))
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(4, 0, 0, 0)
                }
                toolsRow.addView(moreText)
            }
            innerLayout.addView(toolsRow)
        }

        card.addView(innerLayout)
        return card
    }

    private fun confirmDeleteSkill(skill: Skill) {
        val isManaged = skill !is com.alipay.pi.skill.CustomSkill
        val message = if (isManaged) {
            getString(R.string.skill_disable_confirm_message, skill.displayName)
        } else {
            getString(R.string.skill_delete_confirm_message, skill.displayName)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.skill_delete_confirm_title))
            .setMessage(message)
            .setPositiveButton(getString(R.string.skill_delete)) { _, _ ->
                lifecycleScope.launch {
                    if (isManaged) {
                        // Built-in and MCP registrations remain owned by their provider.
                        skillRegistry.setSkillEnabled(skill.id, false)
                    } else {
                        skillRegistry.deleteCustomSkill(skill.id)
                    }
                }
            }
            .setNegativeButton(getString(android.R.string.cancel), null)
            .show()
    }

    private fun importSkillsFromAdb() {
        lifecycleScope.launch {
            val count = skillRegistry.loadFromAdbImport(this@SkillListActivity)
            if (count > 0) {
                MaterialAlertDialogBuilder(this@SkillListActivity)
                    .setTitle(getString(R.string.skill_import_success))
                    .setMessage(getString(R.string.skill_import_count, count))
                    .setPositiveButton(getString(android.R.string.ok), null)
                    .show()
            } else {
                // Show instructions
                val importPath = SkillLoader.getImportPath(this@SkillListActivity)
                val externalPath = SkillLoader.getExternalImportPath(this@SkillListActivity)
                MaterialAlertDialogBuilder(this@SkillListActivity)
                    .setTitle(getString(R.string.skill_import_none))
                    .setMessage(getString(R.string.skill_import_instructions, importPath, externalPath))
                    .setPositiveButton(getString(android.R.string.ok), null)
                    .show()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_EDIT_SKILL && resultCode == RESULT_OK) {
            // Skills will be refreshed automatically via Flow
        }
    }
}
