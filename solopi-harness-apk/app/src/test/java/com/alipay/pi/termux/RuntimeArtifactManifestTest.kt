package com.alipay.pi.termux

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RuntimeArtifactManifestTest {
    @Test
    fun `packaged manifest contains the supported immutable artifacts`() {
        val manifest = RuntimeArtifactManifestParser.parse(packagedManifestFile().readText())

        assertEquals(1, manifest.schemaVersion)
        assertEquals(2, manifest.artifacts.size)
        assertEquals(
            26_958_995L,
            manifest.requireArtifact("bootstrap", "aarch64", 1).compressedSizeBytes
        )
        assertEquals(
            "61b02fdc03ea4f5d9da8d8cf018013fdc6659e6da6cbf44e9b24d1c623580b89",
            manifest.requireArtifact("bootstrap", "x86_64", 1).sha256
        )
    }

    @Test
    fun `missing ABI fails closed`() {
        val manifest = RuntimeArtifactManifestParser.parse(VALID_MANIFEST)

        assertThrows(IllegalStateException::class.java) {
            manifest.requireArtifact("bootstrap", "x86_64", 1)
        }
    }

    @Test
    fun `minimum app version is enforced`() {
        val manifest = parseModified { root ->
            artifact(root).addProperty("minimumAppVersionCode", 2)
        }

        assertThrows(IllegalStateException::class.java) {
            manifest.requireArtifact("bootstrap", "aarch64", 1)
        }
        manifest.requireArtifact("bootstrap", "aarch64", 2)
    }

    @Test
    fun `duplicate layer and ABI pair is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            parseModified { root ->
                val duplicate = artifact(root).deepCopy()
                duplicate.addProperty("id", "duplicate-bootstrap")
                root.getAsJsonArray("artifacts").add(duplicate)
            }
        }
    }

    @Test
    fun `unknown manifest fields are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            parseModified { root -> root.addProperty("networkOverride", true) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseModified { root -> artifact(root).addProperty("signature", "remote") }
        }
    }

    @Test
    fun `artifact URLs enforce HTTPS origin and shape`() {
        val invalidUrls = listOf(
            "http://example.com/bootstrap.zip",
            "https://user@example.com/bootstrap.zip",
            "https://example.com/bootstrap.zip#fragment",
            "https://other.example/bootstrap.zip",
            "https://example.com:444/bootstrap.zip",
            "https://example.com"
        )

        invalidUrls.forEach { invalidUrl ->
            assertThrows(IllegalArgumentException::class.java) {
                parseModified { root ->
                    artifact(root).add(
                        "urls",
                        JsonArray().apply { add(invalidUrl) }
                    )
                }
            }
        }
    }

    @Test
    fun `allowed hosts must be valid unique names`() {
        listOf(
            listOf("example.com", "example.com"),
            listOf("bad..example.com"),
            emptyList()
        ).forEach { hosts ->
            assertThrows(IllegalArgumentException::class.java) {
                parseModified { root ->
                    root.add(
                        "allowedHosts",
                        JsonArray().apply { hosts.forEach(::add) }
                    )
                }
            }
        }
    }

    @Test
    fun `artifact sizes checksum and minimum version are validated`() {
        val invalidMutations: List<(JsonObject) -> Unit> = listOf(
            { it.addProperty("compressedSizeBytes", 0) },
            { it.addProperty("compressedSizeBytes", 4.5) },
            { it.addProperty("maxDownloadSizeBytes", 3) },
            { it.addProperty("maxExpandedSizeBytes", 3) },
            { it.addProperty("maxDownloadSizeBytes", RuntimeStoragePolicy.RUNTIME_HARD_QUOTA_BYTES + 1) },
            { it.addProperty("sha256", "ABC") },
            { it.addProperty("minimumAppVersionCode", 0) }
        )

        invalidMutations.forEach { mutate ->
            assertThrows(IllegalArgumentException::class.java) {
                parseModified { root -> mutate(artifact(root)) }
            }
        }
    }

    @Test
    fun `relative and allowlisted redirects are accepted`() {
        val allowedHosts = setOf("example.com", "cdn.example.com")

        assertEquals(
            "https://example.com/releases/bootstrap.zip",
            RuntimeArtifactTrust.resolveRedirect(
                "https://example.com/old/bootstrap.zip",
                "/releases/bootstrap.zip",
                allowedHosts,
                1
            )
        )
        assertEquals(
            "https://cdn.example.com/bootstrap.zip",
            RuntimeArtifactTrust.resolveRedirect(
                "https://example.com/bootstrap.zip",
                "https://cdn.example.com/bootstrap.zip",
                allowedHosts,
                RuntimeArtifactTrust.MAX_REDIRECTS
            )
        )
    }

    @Test
    fun `redirects outside the trust boundary are rejected`() {
        val allowedHosts = setOf("example.com")
        val invalidLocations = listOf(
            "http://example.com/bootstrap.zip",
            "https://other.example/bootstrap.zip",
            "https://user@example.com/bootstrap.zip",
            "https://example.com/bootstrap.zip#fragment"
        )

        invalidLocations.forEach { location ->
            assertThrows(IllegalArgumentException::class.java) {
                RuntimeArtifactTrust.resolveRedirect(
                    "https://example.com/bootstrap.zip",
                    location,
                    allowedHosts,
                    1
                )
            }
        }
    }

    @Test
    fun `redirect count is bounded`() {
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeArtifactTrust.resolveRedirect(
                "https://example.com/bootstrap.zip",
                "/next.zip",
                setOf("example.com"),
                RuntimeArtifactTrust.MAX_REDIRECTS + 1
            )
        }
    }

    @Test
    fun `archive entries stay inside staging`() {
        val root = Files.createTempDirectory("runtime-archive").toFile()
        try {
            assertEquals(
                File(root, "bin/bash").toPath().normalize(),
                RuntimeArtifactTrust.resolveArchiveEntry(root, "bin/bash").toPath().normalize()
            )
            listOf("", ".", "../escape", "bin/../../escape", "/absolute/path").forEach { entry ->
                assertThrows(IllegalArgumentException::class.java) {
                    RuntimeArtifactTrust.resolveArchiveEntry(root, entry)
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `expanded archive accounting rejects overflow and limit breaches`() {
        assertEquals(10L, RuntimeArtifactTrust.addExpandedBytes(6L, 4L, 10L))
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeArtifactTrust.addExpandedBytes(6L, 5L, 10L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeArtifactTrust.addExpandedBytes(Long.MAX_VALUE - 1L, 2L, Long.MAX_VALUE)
        }
    }

    @Test
    fun `artifact file requires exact size and checksum`() {
        val directory = Files.createTempDirectory("runtime-artifact").toFile()
        try {
            val file = File(directory, "bootstrap.zip").apply { writeText("test") }
            val artifact = RuntimeArtifactManifestParser.parse(VALID_MANIFEST)
                .requireArtifact("bootstrap", "aarch64", 1)

            RuntimeArtifactTrust.requireArtifactFile(file, artifact)

            file.writeText("tests")
            assertThrows(SecurityException::class.java) {
                RuntimeArtifactTrust.requireArtifactFile(file, artifact)
            }

            file.writeText("test")
            assertThrows(SecurityException::class.java) {
                RuntimeArtifactTrust.requireArtifactFile(
                    file,
                    artifact.copy(sha256 = "0".repeat(64))
                )
            }

            val target = File(directory, "target.zip").apply { writeText("test") }
            val link = File(directory, "linked-bootstrap.zip")
            Files.createSymbolicLink(link.toPath(), target.toPath())
            assertThrows(SecurityException::class.java) {
                RuntimeArtifactTrust.requireArtifactFile(link, artifact)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun packagedManifestFile(): File {
        return listOf(
            File("app/src/main/assets/runtime/runtime-artifacts-v1.json"),
            File("src/main/assets/runtime/runtime-artifacts-v1.json")
        ).firstOrNull { it.isFile }
            ?: error("Packaged runtime artifact manifest was not found")
    }

    private fun parseModified(mutate: (JsonObject) -> Unit): RuntimeArtifactManifest {
        val root = JsonParser.parseString(VALID_MANIFEST).asJsonObject
        mutate(root)
        return RuntimeArtifactManifestParser.parse(root.toString())
    }

    private fun artifact(root: JsonObject): JsonObject =
        root.getAsJsonArray("artifacts")[0].asJsonObject

    companion object {
        private val VALID_MANIFEST =
            """
            {
              "schemaVersion": 1,
              "manifestVersion": "test-v1",
              "allowedHosts": ["example.com"],
              "artifacts": [
                {
                  "id": "bootstrap-aarch64",
                  "layer": "bootstrap",
                  "version": "test-1",
                  "abi": "aarch64",
                  "urls": ["https://example.com/bootstrap.zip"],
                  "compressedSizeBytes": 4,
                  "maxDownloadSizeBytes": 8,
                  "maxExpandedSizeBytes": 16,
                  "sha256": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
                  "minimumAppVersionCode": 1
                }
              ]
            }
            """.trimIndent()
    }
}
