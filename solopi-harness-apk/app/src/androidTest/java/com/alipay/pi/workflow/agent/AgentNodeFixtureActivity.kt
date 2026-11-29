package com.alipay.pi.workflow.agent

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Synthetic surface for device-only Agent node tests. */
class AgentNodeFixtureActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var targetContainer: LinearLayout
    private lateinit var target: Button

    private fun createTarget() = Button(this).apply {
        text = "fixture-button"
        contentDescription = "agent-fixture-click"
        setOnClickListener { status.text = "fixture-clicked" }
        setOnLongClickListener { status.text = "fixture-long-clicked"; true }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        status = TextView(this).apply { text = "fixture-not-clicked"; textSize = 22f }
        target = createTarget()
        targetContainer = LinearLayout(this)
        targetContainer.orientation = LinearLayout.VERTICAL
        targetContainer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        targetContainer.contentDescription = "agent-fixture-target-container"
        targetContainer.addView(target)
        val input = EditText(this).apply {
            contentDescription = "agent-fixture-input"
            showSoftInputOnFocus = false
            isSingleLine = true
        }
        val password = EditText(this).apply {
            contentDescription = "agent-fixture-password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText("fixture-secret-do-not-export")
            showSoftInputOnFocus = false
        }
        val overlap = FrameLayout(this).apply {
            val density = resources.displayMetrics.density
            val peerLayout = FrameLayout.LayoutParams((130 * density).toInt(), (70 * density).toInt())
            peerLayout.leftMargin = (100 * density).toInt()
            addView(Button(context).apply {
                text = "fixture-overlap-target"
                contentDescription = "agent-fixture-overlap-target"
                setOnClickListener { status.text = "fixture-overlap-clicked" }
            }, FrameLayout.LayoutParams((240 * density).toInt(), (70 * density).toInt()))
            addView(Button(context).apply {
                text = "fixture-overlap-peer"
                contentDescription = "agent-fixture-overlap-peer"
            }, peerLayout)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
            addView(targetContainer)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(password, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(overlap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra("changeUnrelated", false) == true) status.text = "fixture-unrelated-change"
        if (intent?.getBooleanExtra("replaceTarget", false) == true) {
            targetContainer.removeView(target)
            target = createTarget()
            targetContainer.addView(target)
        }
    }
}
