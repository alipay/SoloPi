package com.alipay.pi.ui.chat

import com.alipay.pi.data.model.SoloPiSettings
import com.alipay.pi.service.display.SecondaryDisplayFocusMode

internal fun chatSecondaryDisplayFocusMode(settings: SoloPiSettings, directWechatSend: Boolean = false): SecondaryDisplayFocusMode? = when {
    !settings.secondaryDisplayControlEnabled -> null
    directWechatSend || settings.secondaryDisplayInteractiveFocusEnabled -> SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS
    else -> SecondaryDisplayFocusMode.ISOLATED
}
