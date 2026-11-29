package com.alipay.pi.workflow.agent

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentScreenshotPathTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun cacheDirectorySymlinkProducesProviderRelativePath() {
        val root = temp.newFolder("real-cache")
        val artifact = File(root, "harness_exports/agent/session/observation.png")
        artifact.parentFile!!.mkdirs(); artifact.writeText("fixture")
        val alias = File(temp.root, "cache-alias")
        try { Files.createSymbolicLink(alias.toPath(), root.toPath()) }
        catch (failure: Exception) { assumeNoException(failure) }
        assertEquals("harness_exports/agent/session/observation.png", screenshotRelativePath(alias, artifact))
    }

    @Test fun screenshotOutsideCacheIsRejected() {
        val root = temp.newFolder("cache")
        val unrelated = temp.newFile("unrelated.png")
        assertThrows(IllegalArgumentException::class.java) { screenshotRelativePath(root, unrelated) }
    }
}
