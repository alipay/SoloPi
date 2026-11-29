package com.alipay.pi.service.display

internal enum class ClipboardObservation { OURS, EMPTY, OTHER, UNREADABLE }
internal enum class ClipboardRestoreAction { RESTORE, CLEAR, LEAVE, UNCONFIRMED }

internal fun secondaryClipboardRestoreAction(priorEmpty: Boolean, current: ClipboardObservation): ClipboardRestoreAction =
    when (current) {
        ClipboardObservation.OURS -> if (priorEmpty) ClipboardRestoreAction.CLEAR else ClipboardRestoreAction.RESTORE
        ClipboardObservation.EMPTY, ClipboardObservation.OTHER -> ClipboardRestoreAction.LEAVE
        ClipboardObservation.UNREADABLE -> ClipboardRestoreAction.UNCONFIRMED
    }
