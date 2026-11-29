package com.alipay.pi.service.adb

import com.alipay.pi.service.accessibility.UiLocator
import org.junit.Assert.*
import org.junit.Test

class SystemPermissionTargetTest {
    private val id = "com.android.permissioncontroller:id/permission_allow_foreground_only_button"
    private val bounds = UiLocator.Rect(10, 20, 100, 90)
    private fun node(packageName: String = "com.google.android.permissioncontroller", resourceId: String = id,
                     rect: UiLocator.Rect = bounds, enabled: Boolean = true) =
        UiLocator.UiNode(packageName = packageName, fullResourceId = resourceId, bounds = rect, enabled = enabled)
    private fun root(vararg nodes: UiLocator.UiNode) = UiLocator.UiNode(children = nodes.toMutableList())

    @Test fun acceptsOnlyRecognizedSystemAllowButton() {
        assertEquals("com.google.android.permissioncontroller" to bounds, SystemPermissionTarget.find(root(node()), id, 200, 200))
        assertNull(SystemPermissionTarget.find(root(node(packageName = "example.app")), id, 200, 200))
        assertNull(SystemPermissionTarget.allowId("com.google.android.permissioncontroller", "com.android.permissioncontroller:id/permission_deny_button"))
        assertNull(SystemPermissionTarget.allowId("com.google.android.permissioncontroller", "com.android.permissioncontroller:id/permission_allow_one_time_button"))
        assertNull(SystemPermissionTarget.allowId("com.google.android.permissioncontroller", "example.app:id/permission_allow_button"))
        assertEquals("com.android.packageinstaller:id/permission_allow_button", SystemPermissionTarget.allowId(
            "com.google.android.packageinstaller", "com.android.packageinstaller:id/permission_allow_button"))
    }

    @Test fun rejectsAmbiguityAndInvalidBoundsAndDetectsChangedIdentity() {
        assertNull(SystemPermissionTarget.find(root(node(), node()), id, 200, 200))
        assertNull(SystemPermissionTarget.find(root(node(enabled = false)), id, 200, 200))
        assertNull(SystemPermissionTarget.find(root(node(rect = UiLocator.Rect(10, 20, 201, 90))), id, 200, 200))
        val original = SystemPermissionTarget.find(root(node()), id, 200, 200)
        assertNotEquals(original, SystemPermissionTarget.find(root(node(rect = UiLocator.Rect(11, 20, 100, 90))), id, 200, 200))
        assertNotEquals(original, SystemPermissionTarget.find(root(node(packageName = "com.android.permissioncontroller")), id, 200, 200))
    }
}
