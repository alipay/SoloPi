package com.alipay.pi.service.accessibility

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** Disposable screen for checking synchronization across a real Activity transition. */
class LiveNavigationNextActivity : Activity() {
    private var count = 0
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val label = TextView(this)
        label.textSize = 24f
        label.text = "Next page taps: 0"
        label.setOnClickListener { count++; label.text = "Next page taps: $count" }
        setContentView(label)
    }
}
