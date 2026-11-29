package com.alipay.pi.service.accessibility

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class DuplicateScrollFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        val containers = LinearLayout(this)
        containers.orientation = LinearLayout.VERTICAL
        var group = 0
        while (group < 2) {
            val content = LinearLayout(this)
            content.orientation = LinearLayout.VERTICAL
            var index = 0
            while (index < 20) {
                val text = TextView(this)
                text.text = "Duplicate $group item $index"
                text.textSize = 18f
                content.addView(text, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (60 * density).toInt()))
                index++
            }
            val scroll = ScrollView(this)
            scroll.contentDescription = "duplicate-scroll"
            scroll.addView(content)
            containers.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (220 * density).toInt()))
            group++
        }
        setContentView(containers)
    }
}
