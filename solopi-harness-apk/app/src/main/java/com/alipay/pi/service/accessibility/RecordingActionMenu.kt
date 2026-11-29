package com.alipay.pi.service.accessibility

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Two-level action selector based on the SoloPi recording menu. */
internal class RecordingActionMenu(context: Context, groups: List<Group>, icons: Map<Int, Int>, onAction: (Int) -> Unit) : LinearLayout(context) {
    data class Group(val title: String, val icon: Int, val actions: List<Pair<String, Int>>)

    init {
        require(groups.isNotEmpty() && groups.all { it.actions.isNotEmpty() })
        orientation = HORIZONTAL
        val density = resources.displayMetrics.density
        val categories = ListView(context).apply { tag = "recording_action_groups"; divider = ColorDrawable(Color.LTGRAY); dividerHeight = 1 }
        val actions = ListView(context).apply { tag = "recording_action_items"; divider = ColorDrawable(Color.LTGRAY); dividerHeight = 1 }
        val adapter = object : android.widget.BaseAdapter() {
            var selected = 0
            override fun getCount() = groups.size
            override fun getItem(position: Int) = groups[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val group = groups[position]
                return LinearLayout(context).apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(0, (2 * density).toInt(), 0, (2 * density).toInt())
                    setBackgroundColor(if (position == selected) Color.rgb(216, 216, 216) else Color.TRANSPARENT)
                    addView(ImageView(context).apply { setImageResource(group.icon); contentDescription = null }, LayoutParams((26 * density).toInt(), (26 * density).toInt()))
                    addView(TextView(context).apply { text = group.title; textSize = 12f; setTextColor(Color.rgb(33, 33, 33)); gravity = Gravity.CENTER })
                }
            }
        }
        fun select(index: Int) {
            adapter.selected = index
            adapter.notifyDataSetChanged()
            val entries = groups[index].actions
            actions.adapter = object : android.widget.BaseAdapter() {
                override fun getCount() = entries.size
                override fun getItem(position: Int) = entries[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val entry = entries[position]
                    return LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding((16 * density).toInt(), (8 * density).toInt(), (16 * density).toInt(), (8 * density).toInt())
                        addView(TextView(context).apply { text = entry.first; textSize = 18f; setTextColor(Color.rgb(33, 33, 33)) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                        icons[entry.second]?.let { resource ->
                            addView(ImageView(context).apply { setImageResource(resource); contentDescription = null },
                                LayoutParams((24 * density).toInt(), (24 * density).toInt()).apply { marginStart = (8 * density).toInt() })
                        }
                    }
                }
            }
            actions.setOnItemClickListener { _, _, position, _ -> onAction(groups[index].actions[position].second) }
        }
        categories.adapter = adapter
        categories.setOnItemClickListener { _, _, position, _ -> select(position) }
        addView(categories, LayoutParams((50 * density).toInt(), LayoutParams.MATCH_PARENT))
        addView(View(context).apply { setBackgroundColor(Color.LTGRAY) }, LayoutParams(1, LayoutParams.MATCH_PARENT))
        addView(actions, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        minimumHeight = (260 * density).toInt()
        select(0)
    }
}
