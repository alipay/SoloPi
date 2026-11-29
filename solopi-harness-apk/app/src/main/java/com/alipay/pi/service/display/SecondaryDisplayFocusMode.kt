package com.alipay.pi.service.display

/** Chosen before a session starts; it cannot be changed on an existing display. */
enum class SecondaryDisplayFocusMode {
    /** Keep the primary display as the system's top-focused display. */
    ISOLATED,

    /** Permit the secondary display to take top focus, affecting primary input until focus returns. */
    ALLOW_TOP_FOCUS,
}

internal fun secondaryDisplayFlags(allowTopFocus: Boolean): Int {
    val trustedOwnFocus = 1 or (1 shl 3) or (1 shl 6) or (1 shl 7) or
        (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13) or (1 shl 14)
    return if (allowTopFocus) trustedOwnFocus else trustedOwnFocus or (1 shl 16)
}
