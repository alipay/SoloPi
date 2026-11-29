package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.ToolResult
import com.alipay.pi.ui.chat.VisibleWechatRowsResult
import com.alipay.pi.ui.chat.VisibleWechatObservationStage
import com.alipay.pi.ui.chat.VisibleWechatCropFailure
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** Coordinates in this diagnostic result do not authorize an action or prove identity. */
internal fun visibleWechatObservationResponse(id: String, observation: VisibleWechatRowsResult,
                                              failureStage: VisibleWechatObservationStage? = null,
                                              cropFailure: VisibleWechatCropFailure? = null,
                                              failureRow: Int? = null): ToolResult {
    val json = JsonObject()
    when (observation) {
        VisibleWechatRowsResult.Unavailable -> {
            json.addProperty("success", false)
            json.addProperty("status", "visible_candidates_unavailable")
            json.addProperty("message", "列表结构无法可靠识别。请用 secondary_screenshot 查看完整最近会话列表后再决定是否搜索。")
            if (failureStage != null) json.addProperty("failure_stage", failureStage.name.lowercase())
            if (failureStage == VisibleWechatObservationStage.CROP_RESOLUTION && cropFailure != null) {
                json.addProperty("failure_detail", cropFailure.name.lowercase())
                if (failureRow != null && failureRow in 1..12) json.addProperty("failure_row", failureRow)
            }
        }
        VisibleWechatRowsResult.Ambiguous -> {
            json.addProperty("success", false)
            json.addProperty("status", "visible_candidates_ambiguous")
            json.addProperty("message", "当前可见候选不唯一。")
        }
        is VisibleWechatRowsResult.Candidates -> {
            json.addProperty("success", true)
            json.addProperty("status", if (observation.rows.isEmpty()) "no_visible_candidate" else "visible_candidate")
            if (observation.rows.isEmpty()) {
                json.addProperty("message", "OCR 未找到匹配项。请用 secondary_screenshot 查看完整最近会话列表后再决定是否搜索。")
            }
            json.addProperty("contact_verified", false)
            json.addProperty("send_authorized", false)
            json.addProperty("warning", "仅为本帧可见 OCR 候选；标题文字框不是可点击行区域，不证明联系人身份、私聊类型或屏外唯一性，不提供发送授权。画面变化后坐标失效。")
            json.add("candidates", JsonArray().apply { observation.rows.forEach { row -> add(JsonObject().apply {
                addProperty("name", row.title)
                add("title_bounds", JsonArray().apply { add(row.titleBounds.left); add(row.titleBounds.top); add(row.titleBounds.right); add(row.titleBounds.bottom) })
            }) } })
        }
    }
    return ToolResult(id, json.toString(), isError = observation !is VisibleWechatRowsResult.Candidates)
}
