package com.alipay.pi.debug

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/** Blank test-only surface for the local preparation gesture. */
class LivePreparationFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "请在此区域单指斜向滑动并抬起"
            textSize = 20f
            gravity = Gravity.CENTER
            setOnTouchListener { _, _ -> true }
        })
    }
}
