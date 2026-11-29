package com.alipay.pi.termux

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest

internal data class RuntimeArtifactManifest(
    val schemaVersion: Int,
    val manifestVersion: String,
    val allowedHosts: Set<String>,
    val artifacts: List<RuntimeArtifact>
) {
    fun requireArtifact(layer: String, abi: String, appVersionCode: Int): RuntimeArtifact {
        val artifact = artifacts.singleOrNull { it.layer == layer && it.abi == abi }
            ?: throw IllegalStateException("No unique $layer runtime artifact for ABI: $abi")
        check(appVersionCode >= artifact.minimumAppVersionCode) {
            "Runtime artifact ${artifact.id} requires app version code " +
                "${artifact.minimumAppVersionCode}, current=$appVersionCode"
        }
        return artifact
    }
}

internal data class RuntimeArtifact(
    val id: String,
    val layer: String,
    val version: String,
    val abi: String,
    val urls: List<String>,
    val compressedSizeBytes: Long,
    val maxDownloadSizeBytes: Long,
    val maxExpandedSizeBytes: Long,
    val sha256: String,
    val minimumAppVersionCode: Int
)

internal object RuntimeArtifactManifestParser {
    private val TOKEN = Regex("^[A-Za-z0-9][A-Za-z0-9._+\\-]{0,127}$")
    private val HOST = Regex("^[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$")
    private val SHA256 = Regex("^[0-9a-f]{64}$")
    private val INTEGER = Regex("^-?(?:0|[1-9][0-9]*)$")
    private val SUPPORTED_LAYERS = setOf("bootstrap", "python", "node")
    private val SUPPORTED_ABIS = setOf("aarch64", "arm", "i686", "x86_64")

    fun parse(json: String): RuntimeArtifactManifest {
        val root = runCatching { JsonParser.parseString(json).asJsonObject }
            .getOrElse { throw IllegalArgumentException("Invalid runtime artifact manifest JSON", it) }
        root.requireOnlyKeys("schemaVersion", "manifestVersion", "allowedHosts", "artifacts")

        val schemaVersion = root.requiredInt("schemaVersion")
        require(schemaVersion == 1) { "Unsupported runtime artifact manifest schema: $schemaVersion" }
        val manifestVersion = root.requiredString("manifestVersion")
        require(TOKEN.matches(manifestVersion)) { "Invalid runtime manifest version" }

        val allowedHosts = root.requiredArray("allowedHosts").map { element ->
            require(element.isJsonPrimitive && element.asJsonPrimitive.isString) {
                "Runtime artifact allowedHosts must contain strings"
            }
            element.asString.lowercase().also { host ->
                require(HOST.matches(host) && !host.contains("..")) {
                    "Invalid runtime artifact host: $host"
                }
            }
        }
        require(allowedHosts.isNotEmpty()) { "Runtime artifact allowedHosts must not be empty" }
        require(allowedHosts.distinct().size == allowedHosts.size) {
            "Runtime artifact allowedHosts must be unique"
        }
        val hostSet = allowedHosts.toSet()

        val artifacts = root.requiredArray("artifacts").mapIndexed { index, element ->
            require(element.isJsonObject) { "Runtime artifact at index $index must be an object" }
            parseArtifact(element.asJsonObject, hostSet)
        }
        require(artifacts.isNotEmpty()) { "Runtime artifact manifest must contain artifacts" }
        require(artifacts.map { it.id }.distinct().size == artifacts.size) {
            "Runtime artifact ids must be unique"
        }
        require(artifacts.map { "${it.layer}:${it.abi}" }.distinct().size == artifacts.size) {
            "Runtime artifact layer and ABI pairs must be unique"
        }
        return RuntimeArtifactManifest(schemaVersion, manifestVersion, hostSet, artifacts)
    }

    private fun parseArtifact(value: JsonObject, allowedHosts: Set<String>): RuntimeArtifact {
        value.requireOnlyKeys(
            "id",
            "layer",
            "version",
            "abi",
            "urls",
            "compressedSizeBytes",
            "maxDownloadSizeBytes",
            "maxExpandedSizeBytes",
            "sha256",
            "minimumAppVersionCode"
        )
        val id = value.requiredString("id")
        val layer = value.requiredString("layer")
        val version = value.requiredString("version")
        val abi = value.requiredString("abi")
        require(TOKEN.matches(id)) { "Invalid runtime artifact id: $id" }
        require(TOKEN.matches(version)) { "Invalid runtime artifact version for $id" }
        require(layer in SUPPORTED_LAYERS) { "Unsupported runtime artifact layer: $layer" }
        require(abi in SUPPORTED_ABIS) { "Unsupported runtime artifact ABI: $abi" }

        val urls = value.requiredArray("urls").map { element ->
            require(element.isJsonPrimitive && element.asJsonPrimitive.isString) {
                "Runtime artifact URLs must contain strings"
            }
            RuntimeArtifactTrust.requireAllowedUrl(element.asString, allowedHosts)
        }
        require(urls.isNotEmpty() && urls.distinct().size == urls.size) {
            "Runtime artifact URLs must be non-empty and unique for $id"
        }

        val compressedSizeBytes = value.requiredLong("compressedSizeBytes")
        val maxDownloadSizeBytes = value.requiredLong("maxDownloadSizeBytes")
        val maxExpandedSizeBytes = value.requiredLong("maxExpandedSizeBytes")
        require(compressedSizeBytes > 0L) { "Invalid compressed size for $id" }
        require(maxDownloadSizeBytes >= compressedSizeBytes) { "Download limit is smaller than $id" }
        require(maxExpandedSizeBytes >= compressedSizeBytes) { "Expanded limit is smaller than $id" }
        require(maxDownloadSizeBytes <= RuntimeStoragePolicy.RUNTIME_HARD_QUOTA_BYTES) {
            "Download limit exceeds runtime quota for $id"
        }
        require(maxExpandedSizeBytes <= RuntimeStoragePolicy.RUNTIME_HARD_QUOTA_BYTES) {
            "Expanded limit exceeds runtime quota for $id"
        }
        if (layer == "bootstrap") {
            require(maxDownloadSizeBytes <= RuntimeStoragePolicy.MAX_BOOTSTRAP_DOWNLOAD_BYTES) {
                "Bootstrap download limit exceeds policy for $id"
            }
        }

        val sha256 = value.requiredString("sha256")
        require(SHA256.matches(sha256)) { "Invalid SHA-256 for $id" }
        val minimumAppVersionCode = value.requiredInt("minimumAppVersionCode")
        require(minimumAppVersionCode > 0) { "Invalid minimum app version for $id" }
        return RuntimeArtifact(
            id = id,
            layer = layer,
            version = version,
            abi = abi,
            urls = urls,
            compressedSizeBytes = compressedSizeBytes,
            maxDownloadSizeBytes = maxDownloadSizeBytes,
            maxExpandedSizeBytes = maxExpandedSizeBytes,
            sha256 = sha256,
            minimumAppVersionCode = minimumAppVersionCode
        )
    }

    private fun JsonObject.requireOnlyKeys(vararg allowed: String) {
        val unknown = keySet() - allowed.toSet()
        require(unknown.isEmpty()) { "Unknown runtime manifest fields: ${unknown.sorted()}" }
    }

    private fun JsonObject.requiredString(name: String): String {
        val value = get(name)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) {
            "Runtime manifest field '$name' must be a string"
        }
        return value.asString.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("Runtime manifest field '$name' must not be blank")
    }

    private fun JsonObject.requiredLong(name: String): Long {
        val value = get(name)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
            "Runtime manifest field '$name' must be a number"
        }
        require(INTEGER.matches(value.asString)) {
            "Runtime manifest field '$name' must be an integer"
        }
        return runCatching { value.asLong }
            .getOrElse { throw IllegalArgumentException("Runtime manifest field '$name' is invalid", it) }
    }

    private fun JsonObject.requiredInt(name: String): Int {
        val number = requiredLong(name)
        require(number in Int.MIN_VALUE..Int.MAX_VALUE) { "Runtime manifest field '$name' is out of range" }
        return number.toInt()
    }

    private fun JsonObject.requiredArray(name: String): JsonArray {
        val value = get(name)
        require(value != null && value.isJsonArray) { "Runtime manifest field '$name' must be an array" }
        return value.asJsonArray
    }
}

internal object RuntimeArtifactTrust {
    const val MAX_REDIRECTS = 5

    fun requireAllowedUrl(rawUrl: String, allowedHosts: Set<String>): String {
        val uri = runCatching { URI(rawUrl) }
            .getOrElse { throw IllegalArgumentException("Invalid runtime artifact URL", it) }
        require(uri.scheme.equals("https", ignoreCase = true)) {
            "Runtime artifact URL must use HTTPS"
        }
        require(uri.rawUserInfo == null && uri.rawFragment == null) {
            "Runtime artifact URL must not contain userinfo or fragment"
        }
        require(uri.port == -1 || uri.port == 443) { "Runtime artifact URL uses an unsupported port" }
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("Runtime artifact URL has no host")
        require(host in allowedHosts) { "Runtime artifact URL host is not allowed: $host" }
        require(!uri.rawPath.isNullOrBlank()) { "Runtime artifact URL path must not be empty" }
        return uri.toASCIIString()
    }

    fun resolveRedirect(
        currentUrl: String,
        location: String,
        allowedHosts: Set<String>,
        redirectCount: Int
    ): String {
        require(redirectCount in 1..MAX_REDIRECTS) { "Runtime artifact redirect limit exceeded" }
        val resolved = runCatching { URI(currentUrl).resolve(location) }
            .getOrElse { throw IllegalArgumentException("Invalid runtime artifact redirect", it) }
        return requireAllowedUrl(resolved.toASCIIString(), allowedHosts)
    }

    fun resolveArchiveEntry(root: File, entryName: String): File {
        require(entryName.isNotBlank()) { "Runtime archive entry name must not be blank" }
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val target = rootPath.resolve(entryName).normalize()
        require(target.startsWith(rootPath) && target != rootPath) {
            "Runtime archive entry escapes staging: $entryName"
        }
        return target.toFile()
    }

    fun addExpandedBytes(totalBytes: Long, nextBytes: Long, limitBytes: Long): Long {
        require(totalBytes >= 0L && nextBytes >= 0L && limitBytes > 0L) {
            "Invalid runtime archive size accounting"
        }
        require(Long.MAX_VALUE - totalBytes >= nextBytes) {
            "Runtime archive size accounting overflow"
        }
        val projected = totalBytes + nextBytes
        require(projected <= limitBytes) { "Runtime archive exceeds expanded size limit" }
        return projected
    }

    fun requireArtifactFile(file: File, artifact: RuntimeArtifact) {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw SecurityException("Runtime artifact is not a regular file: ${file.name}")
        }
        if (file.length() != artifact.compressedSizeBytes) {
            throw SecurityException(
                "Runtime artifact size mismatch: expected=${artifact.compressedSizeBytes}, " +
                    "actual=${file.length()}"
            )
        }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        val checksum = digest.digest().joinToString(separator = "") { byte ->
            "%02x".format(byte.toInt() and 0xff)
        }
        if (checksum != artifact.sha256) {
            throw SecurityException(
                "Runtime artifact checksum mismatch: expected=${artifact.sha256}, actual=$checksum"
            )
        }
    }
}
