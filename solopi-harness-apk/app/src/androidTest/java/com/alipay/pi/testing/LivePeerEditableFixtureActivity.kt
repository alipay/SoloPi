package com.alipay.pi.testing

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout

class LivePeerEditableFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        val button = Button(this)
        button.text = "Synthetic action"
        if (intent.getBooleanExtra("focus_button", false)) button.isFocusableInTouchMode = true
        layout.addView(button)
        if (intent.getBooleanExtra("editable", false)) {
            val input = EditText(this)
            input.hint = "Synthetic input"
            if (intent.getBooleanExtra("password", false)) input.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            layout.addView(input)
        }
        setContentView(layout)
        if (intent.getBooleanExtra("focus_button", false)) button.requestFocus()
    }
}
