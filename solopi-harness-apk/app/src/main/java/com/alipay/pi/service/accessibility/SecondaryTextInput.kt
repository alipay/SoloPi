package com.alipay.pi.service.accessibility

import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal enum class SecondaryTextInputResult { VERIFIED, NO_EDITABLE_FOCUS, PRE_INPUT_REJECTED, NOT_CONFIRMED }

private fun inputRejected(stage: String): SecondaryTextInputResult {
    Log.d("SecondaryTextInput", "Input rejected before dispatch: $stage")
    return SecondaryTextInputResult.PRE_INPUT_REJECTED
}

private fun inputNotConfirmed(stage: String): SecondaryTextInputResult {
    Log.d("SecondaryTextInput", "Input not confirmed: $stage")
    return SecondaryTextInputResult.NOT_CONFIRMED
}

private fun focusedInputCandidate(
    focus: AccessibilityNodeInfo,
    windowId: Int,
    packageName: String,
): InputCandidate<AccessibilityNodeInfo> {
    val state = FocusedInputState(focus.isFocused, focus.isEditable, focus.isEnabled, focus.isVisibleToUser,
        focus.isPassword, focus.windowId == windowId, focus.packageName?.toString() == packageName)
    if ((focus.isEditable || focus.isPassword) && !SecondaryTextInputPolicy.eligible(state)) return InputCandidate.Unsafe
    return uniqueInputCandidate(
        root = AccessibilityNodeInfo.obtain(focus),
        children = { parent, remaining ->
            if (parent.childCount > remaining) return@uniqueInputCandidate null
            val result = mutableListOf<AccessibilityNodeInfo>()
            var complete = false
            try {
                for (index in 0 until parent.childCount) {
                    val child = parent.getChild(index) ?: return@uniqueInputCandidate null
                    result.add(child)
                }
                complete = true
                result
            } finally {
                if (!complete) result.forEach { @Suppress("DEPRECATION") it.recycle() }
            }
        },
        eligible = { node ->
            SecondaryTextInputPolicy.eligible(FocusedInputState(
                node.isFocused, node.isEditable, node.isEnabled, node.isVisibleToUser, node.isPassword,
                node.windowId == windowId, node.packageName?.toString() == packageName,
            ))
        },
        release = { @Suppress("DEPRECATION") it.recycle() },
        unsafe = { node -> SecondaryTextInputPolicy.unsafe(FocusedInputState(
            node.isFocused, node.isEditable, node.isEnabled, node.isVisibleToUser, node.isPassword,
            node.windowId == windowId, node.packageName?.toString() == packageName,
        )) },
    )
}

private fun sameFocusedInput(
    service: AccessibilityCoreService,
    displayId: Int,
    windowId: Int,
    packageName: String,
    originalFocus: AccessibilityNodeInfo,
    originalNode: AccessibilityNodeInfo,
): Boolean {
    val root = service.getActiveWindowRoot(displayId) ?: return false
    try {
        if (root.windowId != windowId || root.packageName?.toString() != packageName) return false
        val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            if (!focus.isFocused || focus != originalFocus) return false
            val node = (focusedInputCandidate(focus, windowId, packageName) as? InputCandidate.Found)?.node ?: return false
            try { return node == originalNode }
            finally { @Suppress("DEPRECATION") node.recycle() }
        } finally { @Suppress("DEPRECATION") focus.recycle() }
    } finally { @Suppress("DEPRECATION") root.recycle() }
}

/** Sets text only on an editable node focused on the requested display. */
internal suspend fun setSecondaryFocusedText(displayId: Int, text: String, expectedPoint: android.graphics.Point? = null): SecondaryTextInputResult =
    withContext(Dispatchers.Main.immediate) {
        val service = AccessibilityCoreService.instance ?: return@withContext inputRejected("service_unavailable")
        val root = service.getActiveWindowRoot(displayId) ?: return@withContext inputRejected("root_unavailable")
        try {
            val windowId = root.windowId
            val packageName = root.packageName?.toString()?.takeIf { it.isNotBlank() }
                ?: return@withContext inputRejected("package_unavailable")
            val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focus == null) {
                return@withContext when (val candidate = focusedInputCandidate(root, windowId, packageName)) {
                    InputCandidate.Missing -> SecondaryTextInputResult.NO_EDITABLE_FOCUS
                    InputCandidate.Unsafe -> inputRejected("root_candidate_unsafe")
                    is InputCandidate.Found -> {
                        @Suppress("DEPRECATION") candidate.node.recycle()
                        inputRejected("focus_lookup_missing_candidate_found")
                    }
                }
            }
            try {
                val sameWindow = focus.windowId == windowId
                val samePackage = focus.packageName?.toString() == packageName
                if (!focus.isFocused || !sameWindow || !samePackage) {
                    Log.d("SecondaryTextInput", "Focus mismatch: focused=${focus.isFocused} sameWindow=$sameWindow samePackage=$samePackage password=${focus.isPassword}")
                    val candidate = focusedInputCandidate(root, windowId, packageName)
                    val mayTryUnseen = SecondaryTextInputPolicy.canTryUnseenAfterUnfocusedLookup(
                        expectedPoint != null,
                        FocusedInputState(focus.isFocused, focus.isEditable, focus.isEnabled, focus.isVisibleToUser,
                            focus.isPassword, sameWindow, samePackage),
                        candidate,
                    )
                    val targetState = when (candidate) {
                        InputCandidate.Missing -> "missing"
                        InputCandidate.Unsafe -> "unsafe_or_incomplete"
                        is InputCandidate.Found -> {
                            @Suppress("DEPRECATION") candidate.node.recycle()
                            "focused_editable"
                        }
                    }
                    Log.d("SecondaryTextInput", "Target tree candidate: $targetState")
                    if (mayTryUnseen) {
                        Log.d("SecondaryTextInput", "No focused editable before input; trying coordinate input")
                        return@withContext SecondaryTextInputResult.NO_EDITABLE_FOCUS
                    }
                    return@withContext inputRejected("focus_mismatch")
                }
                val node = when (val candidate = focusedInputCandidate(focus, windowId, packageName)) {
                    is InputCandidate.Found -> candidate.node
                    InputCandidate.Missing -> return@withContext SecondaryTextInputResult.NO_EDITABLE_FOCUS
                    InputCandidate.Unsafe -> return@withContext inputRejected("focused_candidate_unsafe")
                }
                try {
                    if (expectedPoint != null && !android.graphics.Rect().also(node::getBoundsInScreen)
                            .contains(expectedPoint.x, expectedPoint.y)) {
                        return@withContext inputRejected("point_outside_editable")
                    }
                    if (!sameFocusedInput(service, displayId, windowId, packageName, focus, node)) {
                        return@withContext inputRejected("focus_changed_before_set")
                    }
                    val arguments = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    if (!runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments) }.getOrDefault(false)) {
                        return@withContext inputNotConfirmed("set_text_rejected_or_failed")
                    }
                    repeat(10) {
                        delay(100)
                        if (!focus.refresh() || !focus.isFocused || !node.refresh() || !SecondaryTextInputPolicy.eligible(FocusedInputState(
                                node.isFocused, node.isEditable, node.isEnabled, node.isVisibleToUser, node.isPassword,
                                node.windowId == windowId, node.packageName?.toString() == packageName))) {
                            return@withContext inputNotConfirmed("node_invalid_after_set")
                        }
                        if (!sameFocusedInput(service, displayId, windowId, packageName, focus, node)) {
                            return@withContext inputNotConfirmed("focus_changed_after_set")
                        }
                        if (SecondaryTextInputPolicy.verified(text, node.text, node.isShowingHintText)) {
                            return@withContext SecondaryTextInputResult.VERIFIED
                        }
                    }
                    inputNotConfirmed("text_mismatch_after_set")
                } finally {
                    @Suppress("DEPRECATION") node.recycle()
                }
            } finally {
                @Suppress("DEPRECATION") focus.recycle()
            }
        } finally {
            @Suppress("DEPRECATION") root.recycle()
        }
    }
