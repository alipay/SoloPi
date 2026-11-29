package com.alipay.pi.skill

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillScriptPathsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun resolvesOnlyExistingPythonFilesWithinSelectedSkill() {
        val root = temporary.newFolder("scripts")
        val owner = File(root, "owner").apply { mkdirs() }
        val nested = File(owner, "sub/task.py").apply { parentFile!!.mkdirs(); writeText("print('ok')") }
        assertEquals(nested.canonicalFile, SkillScriptPaths.resolve(root, "owner", "sub/task.py"))
        File(owner, "readme.txt").writeText("instructions")
        for (name in listOf("../other.py", "sub/../../other.py", nested.absolutePath, "readme.txt", "missing.py", "sub")) {
            assertThrows(IllegalArgumentException::class.java) { SkillScriptPaths.resolve(root, "owner", name) }
        }
        assertThrows(IllegalArgumentException::class.java) { SkillScriptPaths.resolve(root, "../owner", "task.py") }
    }

    @Test
    fun rejectsLinksToAnotherSkillAndDirectoriesRedirectedOutsideRoot() {
        val root = temporary.newFolder("scripts")
        val owner = File(root, "owner").apply { mkdirs() }
        val other = File(root, "other").apply { mkdirs() }
        val script = File(other, "task.py").apply { writeText("print('other')") }
        Files.createSymbolicLink(File(owner, "task.py").toPath(), script.toPath())
        assertThrows(IllegalArgumentException::class.java) { SkillScriptPaths.resolve(root, "owner", "task.py") }
        Files.createSymbolicLink(File(root, "redirected").toPath(), other.toPath())
        assertThrows(IllegalArgumentException::class.java) { SkillScriptPaths.resolve(root, "redirected", "task.py") }
    }
}
