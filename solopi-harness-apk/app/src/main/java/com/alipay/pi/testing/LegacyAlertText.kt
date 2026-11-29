package com.alipay.pi.testing

/** Exact text dictionary used by SoloPi's HANDLE_ALERT action. */
internal object LegacyAlertText {
    private val labels = setOf(
        "打开", "打开应用", "同意并安装", "下一步", "允许", "始终允许", "总是允许", "仅在使用中允许",
        "仅在使用该应用时允许", "安装", "重新安装", "继续安装", "继续安装旧版本", "我已充分了解该风险，继续安装",
        "允许本次安装", "同意", "立即切换", "好", "好的", "确认", "确定", "完成", "验证", "忽略",
        "稍候再说", "下次再说", "稍后再说", "以后再说", "稍后提醒", "知道了", "我知道了", "朕知道了",
        "我知道啦", "立即删除", "清除", "跳过", "立即清理", "忽略风险"
    )

    fun matches(text: String?): Boolean = text != null && text in labels
}
