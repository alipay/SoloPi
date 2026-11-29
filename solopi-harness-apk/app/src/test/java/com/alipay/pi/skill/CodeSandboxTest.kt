package com.alipay.pi.skill

import com.alipay.pi.skill.builtin.CodeSandbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeSandboxTest {
    @Test
    fun `npm dependency install and cleanup commands are allowed`() {
        assertEquals("install lodash", CodeSandbox.validateNpmCommand("install lodash"))
        assertEquals("uninstall lodash", CodeSandbox.validateNpmCommand("uninstall lodash"))
        assertEquals("remove lodash", CodeSandbox.validateNpmCommand("remove lodash"))
    }

    @Test
    fun `npm arbitrary execution remains blocked`() {
        assertNull(CodeSandbox.validateNpmCommand("exec sh"))
    }
}
