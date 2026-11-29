package com.alipay.pi.skill.builtin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionWindowIdentityTest {
    @Test fun rejectsStaleOrAmbiguousActiveWindow() {
        assertTrue(permissionRootMatchesActiveWindow(7, listOf(7)))
        assertTrue(permissionRootMatchesActiveWindow(7, emptyList()))
        assertFalse(permissionRootMatchesActiveWindow(7, listOf(8)))
        assertFalse(permissionRootMatchesActiveWindow(7, listOf(7, 8)))
    }
}
