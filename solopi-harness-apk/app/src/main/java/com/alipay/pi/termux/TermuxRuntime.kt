package com.alipay.pi.termux

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.system.Os
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Embedded Termux runtime environment for QwenPawAndroid.
 *
 * Migrates Termux's bootstrap mechanism to provide a self-contained Linux-like
 * environment within the app, enabling runtime pip install and native binary
 * execution without requiring an external Termux installation.
 *
 * Architecture:
 * - Downloads Termux bootstrap zip from GitHub releases (contains bash, apt, dpkg, coreutils)
 * - Extracts to app's private dataDir/tx/usr/ (our $PREFIX)
 * - Rewrites hardcoded Termux paths in symlinks, configs, and binaries
 * - Sets up SYMLINKS.txt entries and executable permissions
 * - Provides command execution via ProcessBuilder with proper environment variables
 * - After bootstrap init, `apt install python` can be run to get a full CPython + pip
 *
 * Path Rewriting Strategy:
 * Termux binaries have /data/data/com.termux/files/usr hardcoded as PREFIX.
 * We handle this in three layers:
 * 1. SYMLINKS.txt: Rewrite absolute symlink targets from Termux PREFIX to our PREFIX
 * 2. Config files: Patch apt/dpkg config files after extraction
 * 3. Binaries: In-place binary patching of the PREFIX string (same-length substitution
 *    with null-byte padding for shorter paths)
 * 4. Fallback: Create a compatibility symlink so /data/data/com.termux/files/usr
 *    resolves to our actual PREFIX (for any remaining hardcoded references)
 */
class TermuxRuntime(private val context: Context) {

    companion object {
        private const val TAG = "TermuxRuntime"

        private const val STORAGE_QUOTA_EXIT_CODE = 122
        private const val RUNTIME_ARTIFACT_MANIFEST_ASSET =
            "runtime/runtime-artifacts-v1.json"

        // Marker file to indicate bootstrap is fully installed
        private const val BOOTSTRAP_MARKER = ".termux-bootstrap-installed"

        // Marker for bundled runtime (includes Python + Node.js pre-installed)
        private const val BUNDLED_RUNTIME_MARKER = ".termux-bundled-runtime"

        // Python installation marker
        private const val PYTHON_INSTALLED_MARKER = ".termux-python-installed"

        // Node.js installation marker
        private const val NODEJS_INSTALLED_MARKER = ".termux-nodejs-installed"

        private const val APT_METHOD_LAUNCHER = "libsolopi_apt_method_launcher.so"

        // The hardcoded Termux PREFIX that binaries are compiled against.
        private const val TERMUX_ORIGINAL_PREFIX = "/data/data/com.termux/files/usr"

        // The hardcoded Termux HOME path
        private const val TERMUX_ORIGINAL_HOME = "/data/data/com.termux/files/home"

        // Placeholder strings used in pre-packaged runtime config files (text only).
        // These must be exactly the same byte length as the original paths they replace
        // so that text substitution works correctly.
        // NOTE: We do NOT do binary patching of placeholder strings in ELF binaries,
        // because (1) the actual app prefix may be longer than the placeholder,
        // and (2) null-padding can corrupt embedded JSON configs (e.g., node's
        // node.config.gypi). Instead, we only patch ELF RPATH to $ORIGIN/../lib
        // and rely on LD_LIBRARY_PATH + environment variables at runtime.
        // /data/data/com.termux/files/usr = 31 bytes
        private const val PREFIX_PLACEHOLDER = "__TERMUX_PREFIX_PLACEHOLDER____"
        // /data/data/com.termux/files/home = 32 bytes
        private const val HOME_PLACEHOLDER = "__TERMUX_HOME_PLACEHOLDER_______"

        // ELF locations that may contain hardcoded Termux paths, including
        // libtermux-exec.so which wraps nested execve calls on Android 10+.
        private val BINARY_PATCHABLE_PREFIXES = listOf("bin/", "lib/", "libexec/")
        private val REDIRECT_RESPONSE_CODES = setOf(301, 302, 303, 307, 308)
        private const val MAX_SYMLINK_MANIFEST_BYTES = 1024L * 1024L
    }

    /**
     * Canonical PREFIX path using /data/data/ instead of /data/user/0/.
     *
     * Android's context.filesDir may return /data/user/0/<pkg>/ which is a bind-mount
     * of /data/data/<pkg>/. However, many native binaries (apt, dpkg, bash) resolve
     * symlinks and see /data/data/, causing path mismatches. Always use /data/data/
     * to avoid these inconsistencies.
     */
    private val canonicalFilesDir: File
        get() {
            val raw = context.filesDir.absolutePath
            val canonical = if (raw.startsWith("/data/user/0/")) {
                File(raw.replaceFirst("/data/user/0/", "/data/data/"))
            } else {
                context.filesDir
            }
            return canonical
        }

    /**
     * Canonical app data directory. The short `tx` child is intentional: the resulting
     * PREFIX and HOME are byte-for-byte the same length as Termux's compiled paths.
     */
    private val canonicalDataDir: File
        get() {
            val raw = context.applicationInfo.dataDir
            return if (raw.startsWith("/data/user/0/")) {
                File(raw.replaceFirst("/data/user/0/", "/data/data/"))
            } else {
                File(raw)
            }
        }

    /** Our PREFIX directory: app private dataDir/tx/usr */
    val prefixDir: File
        get() = File(canonicalDataDir, "tx/usr")

    /** Our HOME directory: app private dataDir/tx/home */
    val homeDir: File
        get() = File(canonicalDataDir, "tx/home")

    /** Staging directory for bootstrap extraction */
    private val stagingDir: File
        get() = File(canonicalDataDir, "tx/usr-staging")

    /** Last known-good runtime retained during the observation window. */
    private val previousDir: File
        get() = File(canonicalDataDir, "tx/usr-previous")

    private val slotManager: RuntimeSlotManager
        get() = RuntimeSlotManager(prefixDir, stagingDir, previousDir)

    private val runtimeArtifactManifest: RuntimeArtifactManifest by lazy {
        val json = context.assets.open(RUNTIME_ARTIFACT_MANIFEST_ASSET)
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        RuntimeArtifactManifestParser.parse(json)
    }

    private fun requireFreeStorage(requiredBytes: Long, operation: String) {
        val availableBytes = StatFs(canonicalDataDir.absolutePath).availableBytes
        RuntimeStoragePolicy.requireAvailable(availableBytes, requiredBytes, operation)
    }

    /** Runtime location used before the Android 16 PREFIX fix. */
    private val legacyRuntimeDir: File
        get() = File(canonicalFilesDir, "termux")

    /** BIN directory under PREFIX */
    val binDir: File
        get() = File(prefixDir, "bin")

    /** LIB directory under PREFIX */
    val libDir: File
        get() = File(prefixDir, "lib")

    /** TMP directory under PREFIX */
    val tmpDir: File
        get() = File(prefixDir, "tmp")

    /** Whether the bootstrap has been fully installed (legacy or bundled) */
    val isBootstrapInstalled: Boolean
        get() = isRuntimeSlotHealthy(prefixDir)

    /** Whether the bundled runtime (bootstrap + Python + Node.js) is installed */
    val isBundledRuntimeInstalled: Boolean
        get() = File(prefixDir, BUNDLED_RUNTIME_MARKER).exists()

    /** Whether Python has been installed via pkg */
    val isPythonInstalled: Boolean
        get() = File(prefixDir, PYTHON_INSTALLED_MARKER).exists() &&
                (File(binDir, "python").exists() || File(binDir, "python3").exists())


    /** Whether Node.js has been installed via pkg */
    val isNodeInstalled: Boolean
        get() = File(prefixDir, NODEJS_INSTALLED_MARKER).exists() &&
                (File(binDir, "node").exists() || File(binDir, "node18").exists())

    /** Current installation state for UI observation */
    @Volatile
    var installState: InstallState = InstallState.Idle
        private set

    /** Get the device's ABI architecture for bootstrap selection */
    private fun getDeviceArch(): String {
        val deviceAbi = Build.SUPPORTED_ABIS.firstOrNull()
            ?: throw IllegalStateException("Device does not report a supported ABI")
        return when (deviceAbi) {
            "arm64-v8a" -> "aarch64"
            "x86_64" -> "x86_64"
            else -> throw IllegalStateException("Unsupported runtime ABI: $deviceAbi")
        }
    }

    private fun isRuntimeSlotHealthy(slot: File): Boolean {
        val hasMarker = File(slot, BOOTSTRAP_MARKER).isFile ||
            File(slot, BUNDLED_RUNTIME_MARKER).isFile
        return hasMarker &&
            File(slot, "bin/bash").isFile &&
            File(slot, "bin/apt").isFile &&
            File(slot, "lib/apt/methods/http").exists() &&
            File(slot, "lib/apt/methods/https").exists()
    }

    private fun recoverPreviousRuntimeIfNeeded(): Boolean {
        val recovered = slotManager.recoverPreviousIfActiveInvalid(::isRuntimeSlotHealthy)
        if (recovered) {
            Log.w(TAG, "Recovered previous runtime after detecting an incomplete active slot")
        }
        return recovered
    }

    private fun requireRuntimeDependencyAllowed(operation: String) {
        val usedBytes = RuntimeStoragePolicy.directorySize(prefixDir)
        if (RuntimeStoragePolicy.quotaState(
                usedBytes,
                RuntimeStoragePolicy.RUNTIME_HARD_QUOTA_BYTES
            ) == StorageQuotaState.WARNING
        ) {
            Log.w(TAG, "Termux runtime storage is above the 80% quota warning threshold")
        }
        RuntimeStoragePolicy.requireNewDependencyAllowed(
            usedBytes,
            RuntimeStoragePolicy.RUNTIME_HARD_QUOTA_BYTES,
            operation
        )
    }

    private fun requireNodeWorkspaceDependencyAllowed(workDir: File, operation: String) {
        val usedBytes = RuntimeStoragePolicy.directorySize(workDir)
        if (RuntimeStoragePolicy.quotaState(
                usedBytes,
                RuntimeStoragePolicy.NODE_WORKSPACE_HARD_QUOTA_BYTES
            ) == StorageQuotaState.WARNING
        ) {
            Log.w(TAG, "Node.js workspace is above the 80% quota warning threshold")
        }
        RuntimeStoragePolicy.requireNewDependencyAllowed(
            usedBytes,
            RuntimeStoragePolicy.NODE_WORKSPACE_HARD_QUOTA_BYTES,
            operation
        )
    }

    private fun runtimeHardQuotaError(): String? = RuntimeStoragePolicy.hardQuotaError(
        RuntimeStoragePolicy.directorySize(prefixDir),
        RuntimeStoragePolicy.RUNTIME_HARD_QUOTA_BYTES,
        "Termux runtime"
    )

    private fun nodeWorkspaceHardQuotaError(workDir: File): String? =
        RuntimeStoragePolicy.hardQuotaError(
            RuntimeStoragePolicy.directorySize(workDir),
            RuntimeStoragePolicy.NODE_WORKSPACE_HARD_QUOTA_BYTES,
            "Node.js workspace"
        )

    private fun pythonWorkspaceHardQuotaError(workDir: File): String? {
        val usedBytes = RuntimeStoragePolicy.directorySize(workDir)
        if (RuntimeStoragePolicy.quotaState(
                usedBytes,
                RuntimeStoragePolicy.PYTHON_WORKSPACE_HARD_QUOTA_BYTES
            ) != StorageQuotaState.NORMAL
        ) {
            Log.w(TAG, "Python workspace is above the 80% quota warning threshold")
        }
        return RuntimeStoragePolicy.hardQuotaError(
            usedBytes,
            RuntimeStoragePolicy.PYTHON_WORKSPACE_HARD_QUOTA_BYTES,
            "Python workspace"
        )
    }

    private fun ExecuteResult.requireWithinStorageQuota(): ExecuteResult {
        if (exitCode == STORAGE_QUOTA_EXIT_CODE) {
            throw IllegalStateException(stderr.ifBlank { "Storage quota exceeded" })
        }
        return this
    }

    private fun ExecuteResult.enforcePostExecutionQuota(quotaError: String?): ExecuteResult {
        if (quotaError == null || exitCode == STORAGE_QUOTA_EXIT_CODE) return this
        return ExecuteResult(
            stdout = stdout,
            stderr = listOf(stderr, quotaError).filter { it.isNotBlank() }.joinToString("\n"),
            exitCode = STORAGE_QUOTA_EXIT_CODE
        )
    }

    /**
     * Install the runtime environment, preferring the pre-packaged bundled runtime
     * (which includes Python + Node.js) over the network-downloaded bootstrap.
     *
     * Priority:
     * 1. If bundled runtime already installed → return success
     * 2. If bundled runtime asset exists in APK → extract and configure it
     * 3. Fallback: download bootstrap from network (legacy path)
     */
    suspend fun ensureRuntimeInstalled(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { recoverPreviousRuntimeIfNeeded() }
            .onFailure { return@withContext Result.failure(it) }
        if (isBundledRuntimeInstalled) {
            Log.d(TAG, "Bundled runtime already installed at $prefixDir")
            return@withContext refreshInstalledRuntimeConfiguration()
        }
        if (isBootstrapInstalled) {
            Log.d(TAG, "Bootstrap already installed at $prefixDir (legacy)")
            return@withContext refreshInstalledRuntimeConfiguration()
        }

        // Try bundled runtime first
        val arch = getDeviceArch()
        val assetName = "runtime-$arch.tar.xz"
        val hasBundledAsset = try {
            context.assets.list("")?.contains(assetName) == true
        } catch (e: Exception) {
            false
        }

        if (hasBundledAsset) {
            try {
                requireFreeStorage(
                    RuntimeStoragePolicy.PYTHON_REQUIRED_BYTES,
                    "bundled runtime extraction"
                )
                installState = InstallState.Extracting
                Log.i(TAG, "Extracting bundled runtime from assets: $assetName")
                extractBundledRuntime(assetName)
                installState = InstallState.Installed
                Log.i(TAG, "Bundled runtime installed successfully at $prefixDir")
                return@withContext Result.success(Unit)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to extract bundled runtime, falling back to network download", e)
                // Fall through to legacy download path
            }
        }

        // Fallback: legacy bootstrap download
        ensureBootstrapInstalled()
    }

    /**
     * Extract the pre-packaged runtime from APK assets.
     * The archive contains usr/ and home/ directories with placeholder paths
     * that are replaced with the actual app prefix at extraction time.
     */
    private fun extractBundledRuntime(assetName: String) {
        val ourPrefix = prefixDir.absolutePath
        val ourHome = homeDir.absolutePath

        // Clean up any previous installation
        prefixDir.deleteRecursively()
        homeDir.deleteRecursively()
        prefixDir.parentFile?.mkdirs()
        homeDir.mkdirs()

        // Extract tar.xz from assets using a temp file
        val tempArchive = File(context.cacheDir, "runtime-extract.tar.xz")
        try {
            context.assets.open(assetName).use { input ->
                FileOutputStream(tempArchive).use { output ->
                    input.copyTo(output)
                }
            }

            // Extract using tar command (available on Android)
            val process = ProcessBuilder("tar", "-xJf", tempArchive.absolutePath)
                .directory(prefixDir.parentFile)
                .redirectErrorStream(true)
                .start()
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                val output = process.inputStream.bufferedReader().readText()
                throw RuntimeException("tar extraction failed (exit $exitCode): $output")
            }
            Log.i(TAG, "Extracted bundled runtime archive")
        } finally {
            tempArchive.delete()
        }

        // Replace placeholder and compiled Termux paths with actual paths.
        replacePlaceholders(prefixDir, ourPrefix, ourHome)
        rewriteConfigPaths(prefixDir)
        rewriteBinaryPaths(prefixDir)
        configureAptMethodLaunchers()

        // Set executable permissions on binaries
        setExecutablePermissions(prefixDir)

        // Create essential directories
        File(prefixDir, "tmp").mkdirs()
        File(prefixDir, "var/log/apt").mkdirs()

        // Create CA certificate bundle
        val tlsDir = File(prefixDir, "etc/tls")
        tlsDir.mkdirs()
        createCaBundle(File(tlsDir, "ca-bundle.crt"))

        // Create compatibility symlinks (best-effort)
        createCompatSymlinks()

        // Write profile script (overwrites placeholder version with real paths)
        writeProfileScript()

        // Mark as installed
        File(prefixDir, BUNDLED_RUNTIME_MARKER).writeText(
            "arch=${getDeviceArch()}\ntimestamp=${System.currentTimeMillis()}\n"
        )
        // Also create bootstrap marker for backward compatibility
        File(prefixDir, BOOTSTRAP_MARKER).writeText(
            "source=bundled\narch=${getDeviceArch()}\ntimestamp=${System.currentTimeMillis()}\n"
        )

        Log.i(TAG, "Bundled runtime configured at $prefixDir")
    }

    /**
     * Replace placeholder paths in extracted text/config files with actual app paths.
     *
     * The pre-packaged runtime uses placeholder strings in text config files:
     * - __TERMUX_PREFIX_PLACEHOLDER____ (31 bytes) → actual prefix path
     * - __TERMUX_HOME_PLACEHOLDER_______ (32 bytes) → actual home path
     *
     * IMPORTANT: We do NOT patch placeholder strings in ELF binaries because:
     * 1. The actual app prefix (e.g., /data/data/com.alipay.pi/files/termux/usr = 41 bytes)
     *    may be longer than the placeholder (31 bytes), making in-place replacement impossible.
     * 2. Null-padding shorter replacements corrupts embedded JSON configs (e.g., node's
     *    node.config.gypi), causing SyntaxError: Bad control character in string literal.
     *
     * Instead, ELF binaries get their RPATH patched to $ORIGIN/../lib at build time,
     * and at runtime we set LD_LIBRARY_PATH and other environment variables to resolve paths.
     */
    private fun replacePlaceholders(prefix: File, ourPrefix: String, ourHome: String) {
        var textFilesPatched = 0

        prefix.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach

            try {
                // Only process text/config files (skip ELF binaries)
                val name = file.name
                val isConfigFile = name.endsWith(".conf") || name.endsWith(".cfg") ||
                    name.endsWith(".list") || name.endsWith(".sources") ||
                    name.endsWith(".sh") || name.endsWith(".profile") ||
                    name.endsWith(".bashrc") || name.endsWith(".dpkg") ||
                    name == "apt.conf" || name == "dpkg.cfg" || name == "sources.list" ||
                    name == "profile"
                if (!isConfigFile) return@forEach

                val content = file.readText(Charsets.UTF_8)
                if (!content.contains(PREFIX_PLACEHOLDER) && !content.contains(HOME_PLACEHOLDER)) {
                    return@forEach
                }

                val newContent = content
                    .replace(PREFIX_PLACEHOLDER, ourPrefix)
                    .replace(HOME_PLACEHOLDER, ourHome)
                file.writeText(newContent, Charsets.UTF_8)
                textFilesPatched++
            } catch (e: Exception) {
                Log.d(TAG, "Skipped placeholder replacement for ${file.name}: ${e.message}")
            }
        }

        Log.i(TAG, "Placeholder replacement: $textFilesPatched text/config files patched")
    }

    /**
     * Install the Termux bootstrap if not already installed.
     * Downloads the bootstrap zip and extracts it to our PREFIX directory,
     * then rewrites all hardcoded Termux paths to our paths.
     */
    suspend fun ensureBootstrapInstalled(force: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        if (!force) {
            runCatching { recoverPreviousRuntimeIfNeeded() }
                .onFailure { return@withContext Result.failure(it) }
        }
        if (!force && isBootstrapInstalled) {
            Log.d(TAG, "Bootstrap already installed at $prefixDir")
            return@withContext refreshInstalledRuntimeConfiguration()
        }

        try {
            installState = InstallState.Downloading
            val arch = getDeviceArch()
            val manifest = runtimeArtifactManifest
            val artifact = manifest.requireArtifact(
                layer = "bootstrap",
                abi = arch,
                appVersionCode = com.alipay.pi.BuildConfig.VERSION_CODE
            )
            Log.i(TAG, "Installing Termux bootstrap for architecture: $arch")
            requireFreeStorage(
                RuntimeStoragePolicy.BOOTSTRAP_REQUIRED_BYTES,
                "Termux bootstrap installation"
            )

            // Runtimes created by older builds used a PREFIX that was too long for safe
            // in-place ELF rewriting. Code workspaces live elsewhere and are preserved.
            if (legacyRuntimeDir.exists()) {
                Log.i(TAG, "Removing incompatible legacy runtime at $legacyRuntimeDir")
                legacyRuntimeDir.deleteRecursively()
            }

            // Download bootstrap zip to file (avoids holding the ~27MB archive in memory)
            val zipFile = downloadBootstrap(artifact, manifest.allowedHosts)

            installState = InstallState.Extracting

            // Clean up any previous failed installation
            slotManager.clearStaging()

            // Create directories
            stagingDir.mkdirs()
            prefixDir.parentFile?.mkdirs()
            homeDir.mkdirs()

            // Extract zip to staging directory (stream from file, not memory)
            extractBootstrapZip(
                zipFile,
                stagingDir,
                prefixDir,
                artifact.maxExpandedSizeBytes
            )

            // Set executable permissions
            setExecutablePermissions(stagingDir)

            slotManager.activate {
                configureAndValidateActiveBootstrap(artifact, manifest.manifestVersion)
            }

            // Clean up temp download file
            val partialZipFile = File(context.filesDir, "bootstrap-download-$arch.zip.part")
            if (zipFile.absolutePath == partialZipFile.absolutePath) {
                zipFile.delete()
            }

            installState = InstallState.Installed
            Log.i(TAG, "Termux bootstrap installed successfully at $prefixDir")
            Result.success(Unit)
        } catch (e: Exception) {
            installState = InstallState.Failed(e.message ?: "Unknown error")
            Log.e(TAG, "Failed to install Termux bootstrap", e)
            Result.failure(e)
        }
    }

    private fun configureAndValidateActiveBootstrap(
        artifact: RuntimeArtifact,
        manifestVersion: String
    ) {
        File(prefixDir, "tmp").mkdirs()
        File(prefixDir, "var/log").mkdirs()
        File(prefixDir, "etc").mkdirs()

        rewriteConfigPaths(prefixDir)
        rewriteBinaryPaths(prefixDir)
        configureAptMethodLaunchers()
        writeProfileScript()
        writeAptConfig()

        val tlsDir = File(prefixDir, "etc/tls")
        tlsDir.mkdirs()
        createCaBundle(File(tlsDir, "ca-bundle.crt"))
        createCompatSymlinks()

        check(File(binDir, "bash").isFile) { "Activated runtime is missing bash" }
        check(File(binDir, "apt").isFile) { "Activated runtime is missing apt" }
        check(File(prefixDir, "lib/apt/methods/http").exists()) {
            "Activated runtime is missing the HTTP apt method"
        }
        check(File(prefixDir, "lib/apt/methods/https").exists()) {
            "Activated runtime is missing the HTTPS apt method"
        }
        writeBootstrapMarker(artifact, manifestVersion)
    }

    private fun writeBootstrapMarker(artifact: RuntimeArtifact, manifestVersion: String) {
        val now = System.currentTimeMillis()
        writeMarker(
            File(prefixDir, BOOTSTRAP_MARKER),
            linkedMapOf(
                "source" to "network",
                "runtimeManifestVersion" to manifestVersion,
                "runtimeArtifactId" to artifact.id,
                "runtimeArtifactVersion" to artifact.version,
                "arch" to artifact.abi,
                "appVersionName" to com.alipay.pi.BuildConfig.VERSION_NAME,
                "appVersionCode" to com.alipay.pi.BuildConfig.VERSION_CODE.toString(),
                "bootstrapCompressedSizeBytes" to artifact.compressedSizeBytes.toString(),
                "bootstrapSha256" to artifact.sha256,
                "activatedAt" to now.toString(),
                "lastHealthAt" to now.toString()
            )
        )
    }

    private fun refreshRuntimeMarkerHealth() {
        val marker = File(prefixDir, BOOTSTRAP_MARKER)
        if (!marker.isFile) return
        val values = readMarker(marker)
        values["appVersionName"] = com.alipay.pi.BuildConfig.VERSION_NAME
        values["appVersionCode"] = com.alipay.pi.BuildConfig.VERSION_CODE.toString()
        values["lastHealthAt"] = System.currentTimeMillis().toString()
        writeMarker(marker, values)
    }

    private fun maybePrunePreviousRuntime() {
        if (!previousDir.exists()) return
        val activatedAt = readMarker(File(prefixDir, BOOTSTRAP_MARKER))["activatedAt"]
            ?.toLongOrNull() ?: return
        if (System.currentTimeMillis() - activatedAt >= RuntimeStoragePolicy.PREVIOUS_SLOT_OBSERVATION_MS) {
            slotManager.prunePrevious()
            Log.i(TAG, "Removed previous runtime after the observation window")
        }
    }

    private fun readMarker(marker: File): LinkedHashMap<String, String> {
        val values = linkedMapOf<String, String>()
        if (!marker.isFile) return values
        marker.readLines().forEach { line ->
            val separator = line.indexOf('=')
            if (separator > 0) {
                values[line.substring(0, separator)] = line.substring(separator + 1)
            }
        }
        return values
    }

    private fun writeMarker(marker: File, values: Map<String, String>) {
        marker.writeText(
            values.entries.joinToString(separator = "\n", postfix = "\n") { (key, value) ->
                "$key=${value.replace('\n', ' ').replace('\r', ' ')}"
            }
        )
    }

    /**
     * Download the bootstrap zip for the given architecture with SHA-256 verification.
     * Prioritizes loading from local file if available (for offline install or testing).
     */
    private fun downloadBootstrap(
        artifact: RuntimeArtifact,
        allowedHosts: Set<String>
    ): File {
        // 优先从本地文件加载（用于离线安装或测试）
        val localPaths = listOf(
            File(context.filesDir, "bootstrap-${artifact.abi}.zip"),
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "bootstrap-${artifact.abi}.zip"
            ),
            File("/sdcard/Download/bootstrap-${artifact.abi}.zip")
        )
        for (localFile in localPaths) {
            try {
                if (localFile.isFile) {
                    Log.i(TAG, "Loading bootstrap from local file: ${localFile.absolutePath}")
                    if (runCatching {
                            RuntimeArtifactTrust.requireArtifactFile(localFile, artifact)
                        }.isSuccess
                    ) {
                        Log.i(TAG, "Local bootstrap checksum verified (${localFile.length()} bytes)")
                        return localFile
                    } else {
                        Log.w(TAG, "Local bootstrap does not match the runtime manifest")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cannot access local bootstrap at ${localFile.absolutePath}: ${e.message}, skipping")
            }
        }

        val partialZipFile = File(context.filesDir, "bootstrap-download-${artifact.abi}.zip.part")
        if (partialZipFile.length() > artifact.compressedSizeBytes ||
            partialZipFile.length() > artifact.maxDownloadSizeBytes
        ) {
            partialZipFile.delete()
        }
        if (partialZipFile.isFile && partialZipFile.length() == artifact.compressedSizeBytes) {
            if (runCatching {
                    RuntimeArtifactTrust.requireArtifactFile(partialZipFile, artifact)
                }.isSuccess
            ) {
                Log.i(TAG, "Reusing completed bootstrap partial (${partialZipFile.length()} bytes)")
                return partialZipFile
            }
            partialZipFile.delete()
        }

        var lastError: Exception? = null
        for (url in artifact.urls) {
            try {
                val requestedOffset = partialZipFile.length()
                Log.i(TAG, "Downloading bootstrap from: $url (offset=$requestedOffset)")
                val connection = openArtifactConnection(url, allowedHosts, requestedOffset)

                try {
                    val responseCode = connection.responseCode
                    val writeMode = RuntimeStoragePolicy.downloadWriteMode(
                        responseCode,
                        requestedOffset,
                        connection.getHeaderField("Content-Range")
                    )
                    val responseBytes = connection.contentLengthLong.coerceAtLeast(0L)
                    val projectedBytes = if (writeMode == DownloadWriteMode.APPEND) {
                        RuntimeArtifactTrust.addExpandedBytes(
                            requestedOffset,
                            responseBytes,
                            artifact.maxDownloadSizeBytes
                        )
                    } else {
                        responseBytes
                    }
                    if (projectedBytes > artifact.compressedSizeBytes) {
                        partialZipFile.delete()
                        throw SecurityException("Bootstrap download exceeds the manifest size")
                    }

                    FileOutputStream(partialZipFile, writeMode == DownloadWriteMode.APPEND).use { output ->
                        connection.inputStream.use { input ->
                            val buffer = ByteArray(8192)
                            var totalBytes = if (writeMode == DownloadWriteMode.APPEND) requestedOffset else 0L
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                totalBytes = RuntimeArtifactTrust.addExpandedBytes(
                                    totalBytes,
                                    read.toLong(),
                                    artifact.maxDownloadSizeBytes
                                )
                                if (totalBytes > artifact.compressedSizeBytes) {
                                    throw SecurityException("Bootstrap download exceeds the manifest size")
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }

                    val fileSize = partialZipFile.length()
                    if (fileSize != artifact.compressedSizeBytes) {
                        partialZipFile.delete()
                        throw SecurityException(
                            "Bootstrap size mismatch for ${artifact.abi}: " +
                                "expected=${artifact.compressedSizeBytes}, actual=$fileSize"
                        )
                    }
                    try {
                        RuntimeArtifactTrust.requireArtifactFile(partialZipFile, artifact)
                    } catch (e: SecurityException) {
                        partialZipFile.delete()
                        throw e
                    }

                    Log.i(TAG, "Bootstrap downloaded successfully ($fileSize bytes), checksum verified")
                    return partialZipFile
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to download bootstrap from $url: ${e.message}")
                if (e is SecurityException || e is IllegalArgumentException ||
                    e.message?.startsWith("Unexpected bootstrap download response") == true
                ) {
                    partialZipFile.delete()
                }
                lastError = e
            }
        }

        throw lastError
            ?: IllegalStateException("Failed to download bootstrap for ${artifact.abi} from all mirrors")
    }

    private fun openArtifactConnection(
        rawUrl: String,
        allowedHosts: Set<String>,
        requestedOffset: Long
    ): HttpURLConnection {
        var currentUrl = RuntimeArtifactTrust.requireAllowedUrl(rawUrl, allowedHosts)
        var redirectCount = 0
        while (true) {
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = 30_000
            connection.readTimeout = 180_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (requestedOffset > 0L) {
                connection.setRequestProperty("Range", "bytes=$requestedOffset-")
            }

            val responseCode = try {
                connection.responseCode
            } catch (e: Exception) {
                connection.disconnect()
                throw e
            }
            if (responseCode !in REDIRECT_RESPONSE_CODES) return connection

            val location = connection.getHeaderField("Location")
                ?: run {
                    connection.disconnect()
                    throw SecurityException("Runtime artifact redirect is missing Location")
                }
            connection.disconnect()
            redirectCount += 1
            currentUrl = RuntimeArtifactTrust.resolveRedirect(
                currentUrl,
                location,
                allowedHosts,
                redirectCount
            )
        }
    }

    /**
     * Extract the bootstrap zip to the staging directory.
     * Processes SYMLINKS.txt specially - creates symlinks with rewritten paths.
     */
    private fun extractBootstrapZip(
        zipFile: File,
        stagingDir: File,
        finalPrefixDir: File,
        maxExpandedSizeBytes: Long
    ) {
        val symlinks = mutableListOf<Pair<String, String>>() // (target, linkPath)
        val ourPrefix = finalPrefixDir.absolutePath
        var expandedBytes = 0L

        ZipInputStream(zipFile.inputStream()).use { zipInput ->
            var entry = zipInput.nextEntry
            while (entry != null) {
                RuntimeArtifactTrust.resolveArchiveEntry(stagingDir, entry.name)
                if (entry.name == "SYMLINKS.txt") {
                    // Parse symlink entries: target<-linkname (U+2190 left arrow)
                    val symlinkManifest = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var symlinkManifestBytes = 0L
                    var read: Int
                    while (zipInput.read(buffer).also { read = it } != -1) {
                        expandedBytes = RuntimeArtifactTrust.addExpandedBytes(
                            expandedBytes,
                            read.toLong(),
                            maxExpandedSizeBytes
                        )
                        symlinkManifestBytes = RuntimeArtifactTrust.addExpandedBytes(
                            symlinkManifestBytes,
                            read.toLong(),
                            MAX_SYMLINK_MANIFEST_BYTES
                        )
                        symlinkManifest.write(buffer, 0, read)
                    }
                    symlinkManifest.toString(Charsets.UTF_8.name()).lineSequence().forEach { line ->
                        val parts = line.split("\u2190")
                        if (parts.size == 2) {
                            var target = parts[0].trim()
                            val linkName = parts[1].trim()

                            // Rewrite absolute symlink targets pointing to Termux's PREFIX
                            if (target.startsWith(TERMUX_ORIGINAL_PREFIX)) {
                                val relativePart = target.substring(TERMUX_ORIGINAL_PREFIX.length)
                                target = ourPrefix + relativePart
                                Log.d(TAG, "Rewrote symlink target: ${parts[0].trim()} -> $target")
                            }

                            val linkPath = RuntimeArtifactTrust.resolveArchiveEntry(
                                stagingDir,
                                linkName
                            ).absolutePath
                            symlinks.add(Pair(target, linkPath))

                            // Ensure parent directory exists
                            File(linkPath).parentFile?.mkdirs()
                        }
                    }
                } else {
                    val targetFile = RuntimeArtifactTrust.resolveArchiveEntry(stagingDir, entry.name)
                    if (entry.isDirectory) {
                        targetFile.mkdirs()
                        val buffer = ByteArray(8192)
                        var read: Int
                        while (zipInput.read(buffer).also { read = it } != -1) {
                            expandedBytes = RuntimeArtifactTrust.addExpandedBytes(
                                expandedBytes,
                                read.toLong(),
                                maxExpandedSizeBytes
                            )
                        }
                    } else {
                        targetFile.parentFile?.mkdirs()
                        FileOutputStream(targetFile).use { out ->
                            val buffer = ByteArray(8096)
                            var read: Int
                            while (zipInput.read(buffer).also { read = it } != -1) {
                                expandedBytes = RuntimeArtifactTrust.addExpandedBytes(
                                    expandedBytes,
                                    read.toLong(),
                                    maxExpandedSizeBytes
                                )
                                out.write(buffer, 0, read)
                            }
                        }
                    }
                }
                entry = zipInput.nextEntry
            }
        }

        // Create symlinks
        for ((target, linkPath) in symlinks) {
            try {
                val linkFile = File(linkPath)
                if (linkFile.exists()) linkFile.delete()
                Os.symlink(target, linkPath)
                Log.d(TAG, "Created symlink: $linkPath -> $target")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to create symlink: $linkPath -> $target: ${e.message}")
            }
        }

        Log.i(TAG, "Extracted bootstrap zip, created ${symlinks.size} symlinks")
    }

    /**
     * Rewrite hardcoded Termux paths in configuration files and shell scripts.
     * Patches apt sources.list, dpkg config, and other text configs in etc/ and var/.
     * Also fixes shebangs in bin/ scripts that reference the old Termux path.
     */
    private fun rewriteConfigPaths(prefix: File) {
        val ourPrefix = prefix.absolutePath
        val ourHome = prefix.parentFile?.resolve("home")?.absolutePath
            ?: File(prefix.parentFile, "home").absolutePath

        Log.i(TAG, "Rewriting config paths from $TERMUX_ORIGINAL_PREFIX to $ourPrefix")

        // Walk through etc/ directory and patch text config files
        val etcDir = File(prefix, "etc")
        if (etcDir.exists()) {
            etcDir.walkTopDown().forEach { file ->
                if (file.isFile && isTextFile(file)) {
                    try {
                        patchFilePaths(file, ourPrefix, ourHome)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to patch config file ${file.absolutePath}: ${e.message}")
                    }
                }
            }
        }

        // Also patch var/ directory (dpkg status files, etc.)
        val varDir = File(prefix, "var")
        if (varDir.exists()) {
            varDir.walkTopDown().forEach { file ->
                if (file.isFile && isTextFile(file)) {
                    try {
                        patchFilePaths(file, ourPrefix, ourHome)
                    } catch (e: Exception) {
                        Log.d(TAG, "Skipped patching ${file.absolutePath}: ${e.message}")
                    }
                }
            }
        }

        // Fix shebangs in bin/ scripts (e.g., apt-key has #!/data/data/com.termux/files/usr/bin/sh)
        val binDir = File(prefix, "bin")
        if (binDir.exists()) {
            binDir.listFiles()?.forEach { binFile ->
                if (binFile.isFile) {
                    try {
                        val bytes = binFile.readBytes()
                        if (bytes.size > 2 && bytes[0] == '#'.code.toByte() && bytes[1] == '!'.code.toByte()) {
                            val content = bytes.toString(Charsets.UTF_8)
                            if (content.contains(TERMUX_ORIGINAL_PREFIX)) {
                                val patched = content.replace(TERMUX_ORIGINAL_PREFIX, ourPrefix)
                                binFile.writeText(patched, Charsets.UTF_8)
                                Log.d(TAG, "Fixed shebang in ${binFile.name} during bootstrap")
                            }
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "Skipped shebang fix for ${binFile.name}: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * Rewrite hardcoded Termux paths in ELF binaries using in-place binary patching.
     *
     * Replaces the string /data/data/com.termux/files/usr with our PREFIX path.
     * The replacement must have exactly the same byte length. Null padding a shorter
     * prefix would terminate C strings before suffixes such as `/lib`, while a longer
     * prefix would overwrite adjacent ELF data.
     */
    private fun rewriteBinaryPaths(prefix: File) {
        val ourPrefix = prefix.absolutePath
        val originalBytes = TERMUX_ORIGINAL_PREFIX.toByteArray(Charsets.UTF_8)
        val replacementBytes = ourPrefix.toByteArray(Charsets.UTF_8)

        if (replacementBytes.size != originalBytes.size) {
            throw IllegalStateException(
                "Embedded Termux PREFIX must be ${originalBytes.size} bytes, " +
                    "but $ourPrefix is ${replacementBytes.size} bytes"
            )
        }

        var patchedCount = 0
        var skippedCount = 0

        prefix.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val relativePath = file.relativeTo(prefix).path
            if (!BINARY_PATCHABLE_PREFIXES.any { relativePath.startsWith(it) }) return@forEach
            if (!isElfFile(file)) return@forEach

            try {
                val bytes = file.readBytes()
                if (patchBytes(bytes, originalBytes, replacementBytes)) {
                    file.writeBytes(bytes)
                    patchedCount++
                }
            } catch (e: Exception) {
                skippedCount++
                Log.d(TAG, "Skipped binary patching for ${file.name}: ${e.message}")
            }
        }

        Log.i(TAG, "Binary path patching: $patchedCount patched, $skippedCount skipped")
    }

    /**
     * Patch bytes in a byte array, replacing occurrences of target with replacement.
     * Returns true if any replacements were made. Both arrays must be same length.
     */
    private fun patchBytes(data: ByteArray, target: ByteArray, replacement: ByteArray): Boolean {
        if (target.size != replacement.size) return false
        var patched = false
        var i = 0
        while (i <= data.size - target.size) {
            var match = true
            for (j in target.indices) {
                if (data[i + j] != target[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                System.arraycopy(replacement, 0, data, i, replacement.size)
                patched = true
                i += target.size
            } else {
                i++
            }
        }
        return patched
    }

    /**
     * Patch a text config file, replacing Termux's hardcoded paths with our paths.
     */
    private fun patchFilePaths(file: File, ourPrefix: String, ourHome: String) {
        val content = file.readText(Charsets.UTF_8)
        if (!content.contains(TERMUX_ORIGINAL_PREFIX) && !content.contains(TERMUX_ORIGINAL_HOME)) {
            return
        }
        val patched = content
            .replace(TERMUX_ORIGINAL_PREFIX, ourPrefix)
            .replace(TERMUX_ORIGINAL_HOME, ourHome)
        file.writeText(patched, Charsets.UTF_8)
        Log.d(TAG, "Patched paths in ${file.name}")
    }

    /**
     * Heuristic to determine if a file is a text file worth patching.
     */
    private fun isTextFile(file: File): Boolean {
        val name = file.name.lowercase()
        val textExtensions = setOf(
            "conf", "cfg", "list", "sources", "txt", "sh", "bash", "profile",
            "cmake", "desktop", "mime", "xml", "json"
        )
        if (textExtensions.any { name.endsWith(".$it") || name == it }) return true
        if (name == "sources.list" || name.startsWith("apt.") || name.startsWith("dpkg.")) return true

        // For files in etc/ or var/lib/dpkg/, check for null bytes
        val path = file.absolutePath
        if (path.contains("/etc/") || path.contains("/var/lib/dpkg/") ||
            path.contains("/var/lib/apt/")) {
            try {
                val bytes = file.readBytes().take(minOf(512, file.length().toInt())).toByteArray()
                return !bytes.contains(0)
            } catch (e: Exception) {
                return false
            }
        }
        return false
    }

    /**
     * Set executable permissions on binaries and scripts.
     */
    private fun setExecutablePermissions(dir: File) {
        val executablePrefixes = listOf("bin/", "libexec/", "lib/apt/apt-helper", "lib/apt/methods")

        fun setPermissionsRecursive(file: File) {
            if (file.isDirectory) {
                file.listFiles()?.forEach { setPermissionsRecursive(it) }
            } else {
                val relativePath = file.relativeTo(dir).path
                if (executablePrefixes.any { relativePath.startsWith(it) }) {
                    try {
                        Os.chmod(file.absolutePath, 448) // 0700 octal = rwx------
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to chmod ${file.absolutePath}: ${e.message}")
                    }
                }
            }
        }

        setPermissionsRecursive(dir)
    }

    /**
     * Create compatibility symlinks so that hardcoded Termux paths resolve to our PREFIX.
     * Best-effort: will fail on non-rooted devices (expected).
     */
    private fun createCompatSymlinks() {
        try {
            val compatDir = File(TERMUX_ORIGINAL_PREFIX).parentFile // /data/data/com.termux/files
            compatDir?.mkdirs()
            val ourPrefix = prefixDir.absolutePath
            val ourHome = homeDir.absolutePath

            val usrLink = File(TERMUX_ORIGINAL_PREFIX)
            val homeLink = File(TERMUX_ORIGINAL_HOME)

            if (!usrLink.exists()) {
                Os.symlink(ourPrefix, TERMUX_ORIGINAL_PREFIX)
                Log.i(TAG, "Created compat symlink: $TERMUX_ORIGINAL_PREFIX -> $ourPrefix")
            }
            if (!homeLink.exists()) {
                Os.symlink(ourHome, TERMUX_ORIGINAL_HOME)
                Log.i(TAG, "Created compat symlink: $TERMUX_ORIGINAL_HOME -> $ourHome")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not create compatibility symlinks at Termux paths " +
                "(expected on non-rooted devices): ${e.message}")
            Log.i(TAG, "Relying on binary patching and environment variables for path resolution")
        }
    }

    /**
     * Creates apt method entry points that resolve to an APK-installed PIE executable.
     * Package-manager native directories are executable on Android 16, while app-data
     * files are not. The launcher accepts only known method names and invokes the
     * matching real method through the system linker.
     */
    private fun configureAptMethodLaunchers() {
        val realMethodsDir = File(prefixDir, "lib/apt/methods")
        val launcher = File(context.applicationInfo.nativeLibraryDir, APT_METHOD_LAUNCHER)
        if (!launcher.isFile || !launcher.canExecute()) {
            throw IllegalStateException("APT method launcher is missing or not executable: $launcher")
        }

        val allowedMethods = setOf("copy", "file", "gpgv", "http", "https", "rsh", "ssh", "store")
        val availableMethods = realMethodsDir.listFiles()
            ?.map { it.name }
            ?.filter { it in allowedMethods }
            ?.toSet()
            .orEmpty()
        if ("http" !in availableMethods || "https" !in availableMethods) {
            throw IllegalStateException("Termux bootstrap is missing required HTTP(S) apt methods")
        }

        val launchersDir = File(prefixDir, "lib/apt/method-launchers")
        launchersDir.deleteRecursively()
        launchersDir.mkdirs()
        availableMethods.forEach { method ->
            Os.symlink(launcher.absolutePath, File(launchersDir, method).absolutePath)
        }
        Os.symlink(launcher.absolutePath, File(launchersDir, "apt-key").absolutePath)
        Os.symlink(launcher.absolutePath, File(launchersDir, "dpkg").absolutePath)
        Os.symlink(launcher.absolutePath, File(launchersDir, "dpkg-deb").absolutePath)
        Os.symlink(launcher.absolutePath, File(launchersDir, "dpkg-split").absolutePath)
        Os.symlink(launcher.absolutePath, File(launchersDir, "rm").absolutePath)
        Os.symlink(launcher.absolutePath, File(launchersDir, "tar").absolutePath)
        Log.i(TAG, "Configured ${availableMethods.size + 6} apt process launchers via $launcher")
    }

    /** Re-applies relocatable configuration after an APK update without redownloading packages. */
    private fun refreshInstalledRuntimeConfiguration(): Result<Unit> = runCatching {
        rewriteConfigPaths(prefixDir)
        rewriteBinaryPaths(prefixDir)
        setExecutablePermissions(prefixDir)
        configureAptMethodLaunchers()
        writeProfileScript()
        writeAptConfig()

        val caBundle = File(prefixDir, "etc/tls/ca-bundle.crt")
        if (!caBundle.isFile || caBundle.length() == 0L) {
            caBundle.parentFile?.mkdirs()
            createCaBundle(caBundle)
        }
        check(isRuntimeSlotHealthy(prefixDir)) { "Installed runtime failed the minimum health check" }
        refreshRuntimeMarkerHealth()
        maybePrunePreviousRuntime()
        Log.i(TAG, "Refreshed installed runtime configuration at $prefixDir")
        Unit
    }.onFailure { error ->
        Log.e(TAG, "Failed to refresh installed runtime configuration", error)
    }

    /**
     * Write apt/dpkg configuration files for our PREFIX path.
     *
     * Critical: apt binary has hardcoded paths for methods dir, apt-key, gpgv, etc.
     * We must override all of these via apt.conf, otherwise apt fails with
     * "Unable to read /data/data/com.termux/files/usr/etc/apt/apt.conf.d/" etc.
     *
     * Also critical: dpkg binary has a hardcoded admindir and installs packages
     * to a nested wrong path ($PREFIX/data/data/com.termux/files/usr/).
     * We use DPkg::Options to pass --root and --admindir overrides.
     */
    private fun writeAptConfig() {
        val etcDir = File(prefixDir, "etc")
        val aptDir = File(etcDir, "apt")
        aptDir.mkdirs()
        val aptConfDir = File(aptDir, "apt.conf.d")
        aptConfDir.mkdirs()

        val ourPrefix = prefixDir.absolutePath

        // CA certificate bundle path
        val caBundlePath = File(ourPrefix, "etc/tls/ca-bundle.crt").absolutePath

        // Write apt.conf with comprehensive path overrides
        val aptConf = File(aptDir, "apt.conf")
        aptConf.writeText("""
            # QwenPawAndroid APT Configuration
            # All paths must be explicitly overridden because the apt binary
            # has hardcoded /data/data/com.termux/files/usr references.
            Dir "$ourPrefix";
            Dir::Etc "$ourPrefix/etc/apt";
            Dir::State "$ourPrefix/var/lib/apt";
            Dir::Cache "$ourPrefix/var/cache/apt";
            Dir::Log "$ourPrefix/var/log/apt";
            Dir::Tmp "$ourPrefix/tmp";
            Dir::Bin::Methods "$ourPrefix/lib/apt/method-launchers";
            Dir::Bin::dpkg "$ourPrefix/lib/apt/method-launchers/dpkg";
            Dir::Bin::apt "$ourPrefix/bin/apt";
            Dir::Bin::apt-key "$ourPrefix/lib/apt/method-launchers/apt-key";
            Dir::Bin::gpgv "$ourPrefix/bin/gpgv";
            DPkg::Path "$ourPrefix/lib/apt/method-launchers:$ourPrefix/bin";
            DPkg::Options:: "--root=$ourPrefix";
            DPkg::Options:: "--admindir=$ourPrefix/var/lib/dpkg";
            DPkg::Options:: "--force-script-chrootless";
            Acquire::https::CaInfo "$caBundlePath";
            Acquire::http::CaInfo "$caBundlePath";
        """.trimIndent() + "\n")
        Log.d(TAG, "Wrote apt.conf with comprehensive path overrides")

        // Write sources.list if it doesn't exist or has hardcoded paths
        val sourcesList = File(aptDir, "sources.list")
        if (!sourcesList.exists()) {
            sourcesList.writeText(
                "# Termux package repository\n" +
                "deb https://packages.termux.dev/apt/termux-main/ stable main\n"
            )
            Log.d(TAG, "Wrote sources.list")
        } else if (sourcesList.readText().contains(TERMUX_ORIGINAL_PREFIX)) {
            val patched = sourcesList.readText().replace(TERMUX_ORIGINAL_PREFIX, ourPrefix)
            sourcesList.writeText(patched)
            Log.d(TAG, "Patched sources.list paths")
        }

        // Ensure dpkg directory structure exists
        val dpkgDir = File(etcDir, "dpkg")
        dpkgDir.mkdirs()

        val dpkgCfg = File(dpkgDir, "dpkg.cfg")
        if (!dpkgCfg.exists()) {
            dpkgCfg.writeText("""
                # QwenPawAndroid DPKG Configuration
                admindir $ourPrefix/var/lib/dpkg
            """.trimIndent() + "\n")
            Log.d(TAG, "Wrote dpkg.cfg with our PREFIX")
        }

        // Create required apt/dpkg directories
        File(prefixDir, "var/lib/apt/lists").mkdirs()
        File(prefixDir, "var/lib/apt/lists/partial").mkdirs()
        File(prefixDir, "var/cache/apt").mkdirs()
        File(prefixDir, "var/cache/apt/archives").mkdirs()
        File(prefixDir, "var/cache/apt/archives/partial").mkdirs()
        File(prefixDir, "var/lib/dpkg").mkdirs()
        File(prefixDir, "var/lib/dpkg/updates").mkdirs()
        File(prefixDir, "var/log/apt").mkdirs()

        // Create dpkg status/available files if they don't exist
        val dpkgStatus = File(prefixDir, "var/lib/dpkg/status")
        if (!dpkgStatus.exists()) dpkgStatus.writeText("")
        val dpkgAvailable = File(prefixDir, "var/lib/dpkg/available")
        if (!dpkgAvailable.exists()) dpkgAvailable.writeText("")

        // Create lock files
        File(prefixDir, "var/lib/dpkg/lock").apply {
            parentFile?.mkdirs()
            if (!exists()) createNewFile()
        }
        File(prefixDir, "var/lib/apt/lists/lock").apply {
            parentFile?.mkdirs()
            if (!exists()) createNewFile()
        }
    }

    /**
     * Write a profile script that sets up the environment for interactive shells.
     */
    private fun writeProfileScript() {
        val etcDir = File(prefixDir, "etc")
        etcDir.mkdirs()

        val profileContent = """
            # QwenPawAndroid Termux Environment Profile
            export PREFIX=${prefixDir.absolutePath}
            export HOME=${homeDir.absolutePath}
            export TMPDIR=${tmpDir.absolutePath}
            export PATH=${prefixDir.absolutePath}/lib/apt/method-launchers:${binDir.absolutePath}:${'$'}PATH
            export LD_LIBRARY_PATH=${libDir.absolutePath}
            export LANG=en_US.UTF-8
            # termux-exec: intercepts file operations to remap /data/data/com.termux paths
            if [ -f "${libDir.absolutePath}/libtermux-exec.so" ]; then
                export LD_PRELOAD=${libDir.absolutePath}/libtermux-exec.so
                export TERMUX_ANDROID10=1
            fi
        """.trimIndent()

        File(etcDir, "profile").writeText(profileContent)
    }

    /**
     * Build the environment variables map for command execution.
     */
    fun buildEnvironment(): Map<String, String> {
        val aptConfPath = File(prefixDir, "etc/apt/apt.conf").absolutePath
        val termuxExecLib = File(libDir, "libtermux-exec.so")
        val env = mutableMapOf(
            "HOME" to homeDir.absolutePath,
            "PREFIX" to prefixDir.absolutePath,
            "TMPDIR" to tmpDir.absolutePath,
            "PATH" to "${prefixDir.absolutePath}/lib/apt/method-launchers:${binDir.absolutePath}:/system/bin:/system/xbin",
            "LD_LIBRARY_PATH" to libDir.absolutePath,
            "LANG" to "en_US.UTF-8",
            "TERM" to "xterm-256color",
            "ANDROID_ROOT" to "/system",
            "ANDROID_DATA" to "/data",
            // Critical: apt binary has hardcoded /data/data/com.termux/files/usr paths
            // for apt.conf.d, sources.list, methods, etc. Without APT_CONFIG env var,
            // apt cannot find its configuration and fails.
            "APT_CONFIG" to aptConfPath,
        )
        // LD_PRELOAD libtermux-exec.so intercepts open/execve/access/stat syscalls
        // to remap /data/data/com.termux/files paths to our actual PREFIX.
        // TERMUX_ANDROID10=1 enables the realpath-based path remapping logic.
        // This is essential for apt/dpkg to work correctly with non-Termux package names.
        if (termuxExecLib.exists()) {
            env["LD_PRELOAD"] = termuxExecLib.absolutePath
            env["TERMUX_ANDROID10"] = "1"
            Log.d(TAG, "Enabled termux-exec LD_PRELOAD for path remapping")
        }
        val inheritVars = listOf("EXTERNAL_STORAGE", "SHELL", "USER")
        for (key in inheritVars) {
            System.getenv(key)?.let { env[key] = it }
        }
        return env
    }

    /**
     * Execute a command in the Termux environment using ProcessBuilder.
     */
    suspend fun execute(
        command: Array<String>,
        workDir: File? = null,
        timeoutSeconds: Int = 120,
        extraEnv: Map<String, String> = emptyMap(),
        quotaCheck: (() -> String?)? = null
    ): ExecuteResult = withContext(Dispatchers.IO) {
        if (!isBootstrapInstalled) {
            return@withContext ExecuteResult(
                stdout = "",
                stderr = "Termux bootstrap is not installed. Call ensureBootstrapInstalled() first.",
                exitCode = -1
            )
        }

        val env = buildEnvironment().toMutableMap()
        env.putAll(extraEnv)

        val resolvedCommand = command.toMutableList()
        val executable = resolvedCommand[0]
        val executableFile = File(binDir, executable)
        if (executableFile.exists()) {
            resolvedCommand[0] = executableFile.absolutePath
        }

        // Android's untrusted_app SELinux domain blocks direct exec() of ELF binaries
        // from /data/data. Work around by using /system/bin/linker64 as the entry point,
        // which is allowed since it resides on a system partition.
        // Note: LD_LIBRARY_PATH is critical for the linker to find shared libraries,
        // since Termux binaries have RPATH pointing to /data/data/com.termux/files/usr/lib
        // which doesn't exist on our app. With bundled runtime + placeholder replacement,
        // RPATH is changed to $ORIGIN/../lib, but LD_LIBRARY_PATH serves as a fallback.
        val linkerFile = File("/system/bin/linker64")
        val commandFile = File(resolvedCommand[0])
        if (linkerFile.exists() && commandFile.absolutePath.startsWith(prefixDir.absolutePath)) {
            val interpreter = readTermuxShebangInterpreter(commandFile)
            when {
                interpreter != null -> {
                    val args = resolvedCommand.drop(1)
                    resolvedCommand.clear()
                    resolvedCommand += linkerFile.absolutePath
                    resolvedCommand += interpreter
                    resolvedCommand += commandFile.absolutePath
                    resolvedCommand += args
                    Log.d(TAG, "Using linker64 + shebang interpreter for ${commandFile.name}")
                }
                isElfFile(commandFile) -> {
                    resolvedCommand.add(0, commandFile.absolutePath)
                    resolvedCommand[0] = linkerFile.absolutePath
                    Log.d(TAG, "Using linker64 wrapper for SELinux compatibility")
                }
            }
        }

        val processBuilder = ProcessBuilder(resolvedCommand)
            .directory(workDir ?: homeDir)
            .redirectErrorStream(false)

        val pbEnv = processBuilder.environment()
        pbEnv.clear()
        pbEnv.putAll(env)

        Log.d(TAG, "Executing: ${resolvedCommand.joinToString(" ")}")
        Log.d(TAG, "Environment: PATH=${env["PATH"]}, PREFIX=${env["PREFIX"]}")

        val initialQuotaError = runCatching { quotaCheck?.invoke() }
            .getOrElse { "Unable to verify storage quota: ${it.message}" }
        if (initialQuotaError != null) {
            return@withContext ExecuteResult(
                stdout = "",
                stderr = initialQuotaError,
                exitCode = STORAGE_QUOTA_EXIT_CODE
            )
        }

        val process: Process
        try {
            process = processBuilder.start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start process: ${e.message}", e)
            return@withContext ExecuteResult(
                stdout = "",
                stderr = "Failed to start process: ${e.message}",
                exitCode = -1
            )
        }

        val stdoutBuilder = StringBuilder()
        val stderrBuilder = StringBuilder()

        val stdoutThread = Thread {
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        stdoutBuilder.appendLine(line)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error reading stdout: ${e.message}")
            }
        }

        val stderrThread = Thread {
            try {
                BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        stderrBuilder.appendLine(line)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error reading stderr: ${e.message}")
            }
        }

        stdoutThread.start()
        stderrThread.start()

        val finished = try {
            val timeoutMs = timeoutSeconds * 1000L
            val startTime = System.currentTimeMillis()
            var nextQuotaCheckAt = startTime + 1000L
            while (process.isAlive) {
                val now = System.currentTimeMillis()
                if (now - startTime > timeoutMs) {
                    process.destroyForcibly()
                    stdoutThread.interrupt()
                    stderrThread.interrupt()
                    return@withContext ExecuteResult(
                        stdout = truncateOutput(stdoutBuilder.toString()),
                        stderr = "Command timed out after $timeoutSeconds seconds",
                        exitCode = 124
                    )
                }
                if (quotaCheck != null && now >= nextQuotaCheckAt) {
                    val quotaError = runCatching { quotaCheck() }
                        .getOrElse { "Unable to verify storage quota: ${it.message}" }
                    if (quotaError != null) {
                        process.destroyForcibly()
                        stdoutThread.interrupt()
                        stderrThread.interrupt()
                        return@withContext ExecuteResult(
                            stdout = truncateOutput(stdoutBuilder.toString()),
                            stderr = quotaError,
                            exitCode = STORAGE_QUOTA_EXIT_CODE
                        )
                    }
                    nextQuotaCheckAt = now + 1000L
                }
                Thread.sleep(100)
            }
            true
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            false
        }

        stdoutThread.join(5000)
        stderrThread.join(5000)

        val exitCode = if (finished) process.exitValue() else -1
        val stdout = truncateOutput(stdoutBuilder.toString())
        val stderr = truncateOutput(stderrBuilder.toString())

        Log.d(TAG, "Process exited with code $exitCode")
        if (stderr.isNotBlank()) {
            Log.d(TAG, "stderr: ${stderr.take(500)}")
        }

        ExecuteResult(stdout = stdout, stderr = stderr, exitCode = exitCode)
    }

    private fun isElfFile(file: File): Boolean = try {
        file.inputStream().use { input ->
            val magic = ByteArray(4)
            input.read(magic) == magic.size &&
                magic[0] == 0x7f.toByte() && magic[1] == 'E'.code.toByte() &&
                magic[2] == 'L'.code.toByte() && magic[3] == 'F'.code.toByte()
        }
    } catch (_: Exception) {
        false
    }

    private fun readTermuxShebangInterpreter(file: File): String? {
        return try {
            val firstLine = file.bufferedReader().use { it.readLine() } ?: return null
            if (!firstLine.startsWith("#!")) return null
            val parts = firstLine.removePrefix("#!").trim().split(Regex("\\s+"))
            val interpreter = parts.firstOrNull() ?: return null
            when {
                interpreter.endsWith("/env") && parts.size > 1 -> {
                    File(binDir, parts[1]).takeIf { it.exists() }?.absolutePath
                }
                interpreter.startsWith(prefixDir.absolutePath) ||
                    interpreter.startsWith("/data/data/${context.packageName}/") -> interpreter
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Execute a command using bash as the shell.
     */
    suspend fun executeWithShell(
        commandString: String,
        workDir: File? = null,
        timeoutSeconds: Int = 120,
        extraEnv: Map<String, String> = emptyMap()
    ): ExecuteResult {
        return execute(
            command = arrayOf(File(binDir, "bash").absolutePath, "-c", commandString),
            workDir = workDir,
            timeoutSeconds = timeoutSeconds,
            extraEnv = extraEnv
        )
    }

    /**
     * Install Python via pkg/apt in the Termux environment.
     */
    suspend fun installPython(): Result<Unit> = withContext(Dispatchers.IO) {
        if (isPythonInstalled) {
            val pythonBin = findPythonBinary()
            val healthResult = pythonBin?.let { verifyPythonEnvironment(it) }
            if (healthResult?.isSuccess == true) {
                Log.d(TAG, "Python already installed and healthy")
                return@withContext Result.success(Unit)
            }
            Log.w(
                TAG,
                "Python marker exists but the environment is incomplete; repairing: " +
                    (healthResult?.stderr ?: "interpreter missing").take(500)
            )
            File(prefixDir, PYTHON_INSTALLED_MARKER).delete()
        }

        val marker = File(prefixDir, PYTHON_INSTALLED_MARKER)
        if (marker.exists()) {
            Log.w(TAG, "Removing stale Python marker because no interpreter binary was found")
            marker.delete()
        }

        if (!isBootstrapInstalled) {
            return@withContext Result.failure(
                IllegalStateException("Bootstrap must be installed first")
            )
        }

        runCatching {
            requireFreeStorage(RuntimeStoragePolicy.PYTHON_REQUIRED_BYTES, "Python installation")
            requireRuntimeDependencyAllowed("Python installation")
        }.onFailure { return@withContext Result.failure(it) }

        // If bundled runtime is installed, Python should already be present
        if (isBundledRuntimeInstalled) {
            val pythonBin = findPythonBinary()
            if (pythonBin != null) {
                Log.i(TAG, "Python included in bundled runtime: $pythonBin")
                File(prefixDir, PYTHON_INSTALLED_MARKER).writeText(
                    "source=bundled\ntimestamp=${System.currentTimeMillis()}\n"
                )
                return@withContext Result.success(Unit)
            }
        }

        try {
            installState = InstallState.InstallingPython

            Log.i(TAG, "Updating apt package lists...")
            val aptUpdateResult = execute(
                command = arrayOf(File(binDir, "apt").absolutePath, "update"),
                timeoutSeconds = 120,
                quotaCheck = ::runtimeHardQuotaError
            ).requireWithinStorageQuota()
            if (aptUpdateResult.exitCode != 0) {
                Log.w(TAG, "apt update had issues (non-fatal): ${aptUpdateResult.stderr.take(500)}")
            }

            Log.i(TAG, "Installing python package via apt...")
            val pythonPackages = arrayOf(
                "install", "-y", "--reinstall", "libexpat", "openssl", "python"
            )
            var aptInstallResult = execute(
                command = arrayOf(
                    File(binDir, "apt").absolutePath,
                ) + pythonPackages,
                timeoutSeconds = 300,
                quotaCheck = ::runtimeHardQuotaError
            ).requireWithinStorageQuota()

            // Fix dpkg's nested path issue and shebangs after package installation
            postInstallFixup()

            if (aptInstallResult.exitCode != 0) {
                Log.w(TAG, "apt install python had issues, attempting dpkg fixup")
                fixDpkgMaintainerScripts()
                execute(
                    command = arrayOf(
                        File(binDir, "dpkg").absolutePath,
                        "--admindir=${File(prefixDir, "var/lib/dpkg").absolutePath}",
                        "--force-script-chrootless",
                        "--configure", "-a"
                    ),
                    timeoutSeconds = 120,
                    quotaCheck = ::runtimeHardQuotaError
                ).requireWithinStorageQuota()
                postInstallFixup()

                Log.i(TAG, "Retrying openssl and python installation after dpkg fixup")
                aptInstallResult = execute(
                    command = arrayOf(File(binDir, "apt").absolutePath) + pythonPackages,
                    timeoutSeconds = 300,
                    quotaCheck = ::runtimeHardQuotaError
                ).requireWithinStorageQuota()
                postInstallFixup()
            }

            if (!File(binDir, "pip").exists() && !File(binDir, "pip3").exists()) {
                Log.i(TAG, "Installing pip package via apt...")
                execute(
                    command = arrayOf(File(binDir, "apt").absolutePath, "install", "-y", "python-pip"),
                    timeoutSeconds = 180,
                    quotaCheck = ::runtimeHardQuotaError
                ).requireWithinStorageQuota()

                // Fix again after pip installation
                postInstallFixup()
            }

            val pythonBin = findPythonBinary()
            if (pythonBin == null) {
                val message = "Python binary missing after apt install " +
                    "(exit=${aptInstallResult.exitCode}): " +
                    (aptInstallResult.stderr.ifBlank { aptInstallResult.stdout }).take(1000)
                installState = InstallState.Failed(message)
                return@withContext Result.failure(RuntimeException(message))
            }
            var verifyResult = verifyPythonEnvironment(pythonBin)
            if (!verifyResult.isSuccess && verifyResult.stderr.contains("libexpat.so")) {
                Log.w(TAG, "Python is missing libexpat; extracting its verified apt payload")
                val extractResult = downloadAndExtractPackagePayload("libexpat")
                if (!extractResult.isSuccess) {
                    Log.w(TAG, "libexpat payload extraction failed: ${extractResult.stderr.take(500)}")
                }
                postInstallFixup()
                verifyResult = verifyPythonEnvironment(pythonBin)
            }
            if (!verifyResult.isSuccess) {
                val message = "Python verification failed (exit=${verifyResult.exitCode}): " +
                    verifyResult.stderr.take(1000)
                installState = InstallState.Failed(message)
                return@withContext Result.failure(RuntimeException(message))
            }
            Log.i(TAG, "Python installation verify: ${verifyResult.stdout.trim()}")

            cleanupPackageCaches()
            runtimeHardQuotaError()?.let { throw IllegalStateException(it) }

            marker.writeText(
                "timestamp=${System.currentTimeMillis()}\n"
            )

            installState = InstallState.Installed
            Result.success(Unit)
        } catch (e: Exception) {
            installState = InstallState.Failed(e.message ?: "Python install failed")
            Log.e(TAG, "Failed to install Python", e)
            Result.failure(e)
        }
    }

    private suspend fun verifyPythonEnvironment(pythonBin: String): ExecuteResult = execute(
        command = arrayOf(
            pythonBin,
            "-c",
            "import pip, pyexpat, ssl, sys; " +
                "print(sys.version.split()[0], ssl.OPENSSL_VERSION, pyexpat.EXPAT_VERSION)"
        ),
        timeoutSeconds = 10,
        extraEnv = mapOf("PYTHONPATH" to "")
    )

    /**
     * Downloads a package through apt's signed index and extracts only its payload.
     * This avoids maintainer-script execution when Android marks app-data as noexec.
     */
    private suspend fun downloadAndExtractPackagePayload(packageName: String): ExecuteResult {
        require(packageName.matches(Regex("[a-z0-9+.-]+"))) { "Invalid package name" }
        val archiveDir = File(prefixDir, "var/cache/apt/archives").apply { mkdirs() }
        archiveDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("${packageName}_") && it.name.endsWith(".deb") }
            ?.forEach { it.delete() }

        val downloadResult = execute(
            command = arrayOf(File(binDir, "apt").absolutePath, "download", packageName),
            workDir = archiveDir,
            timeoutSeconds = 180,
            quotaCheck = ::runtimeHardQuotaError
        ).requireWithinStorageQuota()
        if (!downloadResult.isSuccess) return downloadResult

        val archive = archiveDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("${packageName}_") && it.name.endsWith(".deb") }
            ?.maxByOrNull { it.lastModified() }
            ?: return ExecuteResult(
                stdout = downloadResult.stdout,
                stderr = "apt download completed without a $packageName archive",
                exitCode = -1
            )
        return execute(
            command = arrayOf(
                File(binDir, "dpkg-deb").absolutePath,
                "-x", archive.absolutePath, prefixDir.absolutePath
            ),
            timeoutSeconds = 120,
            quotaCheck = ::runtimeHardQuotaError
        ).requireWithinStorageQuota()
    }

    /**
     * Fix issues after apt/dpkg package installation.
     *
     * dpkg binary has a hardcoded --admindir pointing to /data/data/com.termux/files/usr/var/lib/dpkg
     * and installs package files to a nested wrong path: $PREFIX/data/data/com.termux/files/usr/
     * instead of $PREFIX/. This method:
     * 1. Copies files from the wrong nested path to the correct location
     * 2. Fixes shebangs in installed scripts (e.g., pip3 points to old Termux python path)
     * 3. Fixes shebangs in dpkg maintainer scripts (preinst, postinst, prerm, postrm)
     * 4. Creates the CA certificate bundle for SSL/TLS
     */
    suspend fun postInstallFixup(): Result<Unit> = withContext(Dispatchers.IO) {
        val ourPrefix = prefixDir.absolutePath
        val nestedWrongPath = File(prefixDir, TERMUX_ORIGINAL_PREFIX.removePrefix("/"))

        if (nestedWrongPath.exists() && nestedWrongPath.isDirectory) {
            Log.i(TAG, "Found dpkg nested path at $nestedWrongPath, fixing...")

            // Copy files from nested wrong path to correct PREFIX
            var copiedCount = 0
            nestedWrongPath.walkTopDown().forEach { srcFile ->
                if (srcFile.isFile) {
                    val relativePath = srcFile.relativeTo(nestedWrongPath).path
                    val destFile = File(prefixDir, relativePath)
                    try {
                        destFile.parentFile?.mkdirs()
                        srcFile.copyTo(destFile, overwrite = true)
                        // Preserve executable permission
                        if (srcFile.canExecute()) {
                            destFile.setExecutable(true)
                        }
                        copiedCount++
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to copy $relativePath: ${e.message}")
                    }
                }
            }
            Log.i(TAG, "Copied $copiedCount files from nested dpkg path to correct location")

            // Clean up the nested wrong directory
            try {
                nestedWrongPath.deleteRecursively()
                Log.i(TAG, "Cleaned up nested dpkg path")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clean up nested dpkg path: ${e.message}")
            }
        }

        // Fix shebangs in bin/ scripts that still reference old Termux paths
        val binDir = File(ourPrefix, "bin")
        if (binDir.exists()) {
            binDir.listFiles()?.forEach { binFile ->
                if (binFile.isFile) {
                    try {
                        val bytes = binFile.readBytes()
                        // Check if file starts with a shebang and contains old Termux path
                        if (bytes.size > 2 && bytes[0] == '#'.code.toByte() && bytes[1] == '!'.code.toByte()) {
                            val content = bytes.toString(Charsets.UTF_8)
                            if (content.contains(TERMUX_ORIGINAL_PREFIX)) {
                                val patched = content.replace(TERMUX_ORIGINAL_PREFIX, ourPrefix)
                                binFile.writeText(patched, Charsets.UTF_8)
                                Log.d(TAG, "Fixed shebang in ${binFile.name}")
                            }
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "Skipped shebang fix for ${binFile.name}: ${e.message}")
                    }
                }
            }
        }

        // npm packages expose bin/npm and bin/npx as symlinks into node_modules.
        // Copying a nested dpkg tree can dereference those links, which breaks their
        // relative requires once the scripts are relocated into PREFIX/bin.
        mapOf(
            "npm" to "lib/node_modules/npm/bin/npm-cli.js",
            "npx" to "lib/node_modules/npm/bin/npx-cli.js"
        ).forEach { (command, targetPath) ->
            val target = File(prefixDir, targetPath)
            if (target.exists()) {
                val link = File(binDir, command)
                try {
                    if (!link.delete()) {
                        try {
                            java.nio.file.Files.deleteIfExists(link.toPath())
                        } catch (_: Exception) {
                            // Missing links are expected on first installation.
                        }
                    }
                    Os.symlink(target.absolutePath, link.absolutePath)
                    Log.d(TAG, "Restored $command symlink to ${target.absolutePath}")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to restore $command symlink: ${e.message}")
                }
            }
        }

        // Fix shebangs in dpkg maintainer scripts (preinst, postinst, prerm, postrm)
        // These scripts are extracted from .deb packages and reference the old Termux path
        // in their shebangs (e.g., #!/data/data/com.termux/files/usr/bin/sh)
        val dpkgInfoDir = File(ourPrefix, "var/lib/dpkg/info")
        if (dpkgInfoDir.exists()) {
            val maintainerScriptExts = listOf(".preinst", ".postinst", ".prerm", ".postrm")
            dpkgInfoDir.listFiles()?.forEach { scriptFile ->
                if (scriptFile.isFile && maintainerScriptExts.any { scriptFile.name.endsWith(it) }) {
                    try {
                        val bytes = scriptFile.readBytes()
                        if (bytes.size > 2 && bytes[0] == '#'.code.toByte() && bytes[1] == '!'.code.toByte()) {
                            val content = bytes.toString(Charsets.UTF_8)
                            if (content.contains(TERMUX_ORIGINAL_PREFIX)) {
                                val patched = content.replace(TERMUX_ORIGINAL_PREFIX, ourPrefix)
                                scriptFile.writeText(patched, Charsets.UTF_8)
                                Log.d(TAG, "Fixed shebang in dpkg script: ${scriptFile.name}")
                            }
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "Skipped shebang fix for dpkg script ${scriptFile.name}: ${e.message}")
                    }
                }
            }
        }

        // Fix dpkg's tmp.ci maintainer scripts (used during package installation)
        val dpkgTmpCiDir = File(ourPrefix, "var/lib/dpkg/tmp.ci")
        if (dpkgTmpCiDir.exists()) {
            val maintainerScriptExts = listOf("preinst", "postinst", "prerm", "postrm")
            dpkgTmpCiDir.listFiles()?.forEach { scriptFile ->
                if (scriptFile.isFile && maintainerScriptExts.contains(scriptFile.name)) {
                    try {
                        val content = scriptFile.readText(Charsets.UTF_8)
                        if (content.contains(TERMUX_ORIGINAL_PREFIX)) {
                            val patched = content.replace(TERMUX_ORIGINAL_PREFIX, ourPrefix)
                            scriptFile.writeText(patched, Charsets.UTF_8)
                            Log.d(TAG, "Fixed shebang in dpkg tmp.ci script: ${scriptFile.name}")
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "Skipped shebang fix for dpkg tmp.ci script ${scriptFile.name}: ${e.message}")
                    }
                }
            }
        }

        // Create CA certificate bundle for HTTPS
        val tlsDir = File(ourPrefix, "etc/tls")
        tlsDir.mkdirs()
        val caBundle = File(tlsDir, "ca-bundle.crt")
        if (!caBundle.exists() || caBundle.length() == 0L) {
            createCaBundle(caBundle)
        }

        Result.success(Unit)
    }

    /**
     * Fix dpkg maintainer scripts that reference the old Termux PREFIX in their shebangs.
     *
     * When apt installs packages from the Termux repository, the .deb packages contain
     * maintainer scripts (preinst, postinst, prerm, postrm) with shebangs pointing to
     * /data/data/com.termux/files/usr/bin/sh. Since we can't create that path on non-rooted
     * devices, we must rewrite these shebangs to point to our actual PREFIX.
     *
     * This method should be called after apt install encounters errors, before retrying
     * dpkg --configure -a.
     */
    private fun fixDpkgMaintainerScripts() {
        val ourPrefix = prefixDir.absolutePath
        val dpkgInfoDir = File(ourPrefix, "var/lib/dpkg/info")
        if (dpkgInfoDir.exists()) {
            val maintainerScriptExts = listOf(".preinst", ".postinst", ".prerm", ".postrm")
            var fixedCount = 0
            dpkgInfoDir.listFiles()?.forEach { scriptFile ->
                if (scriptFile.isFile && maintainerScriptExts.any { scriptFile.name.endsWith(it) }) {
                    try {
                        val content = scriptFile.readText(Charsets.UTF_8)
                        if (content.contains(TERMUX_ORIGINAL_PREFIX)) {
                            val patched = content.replace(TERMUX_ORIGINAL_PREFIX, ourPrefix)
                            scriptFile.writeText(patched, Charsets.UTF_8)
                            fixedCount++
                            Log.d(TAG, "Fixed shebang in dpkg maintainer script: ${scriptFile.name}")
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "Skipped dpkg maintainer script ${scriptFile.name}: ${e.message}")
                    }
                }
            }
            Log.i(TAG, "Fixed $fixedCount dpkg maintainer scripts with old Termux paths")
        }
    }

    /**
     * Create a CA certificate bundle by merging Termux's cert.pem with
     * Android system CA certificates.
     */
    private fun createCaBundle(outputFile: File) {
        try {
            val bundleContent = StringBuilder()

            // Include Termux's cert.pem if it exists
            val certPem = File(prefixDir, "etc/tls/cert.pem")
            if (certPem.exists()) {
                bundleContent.append(certPem.readText())
                bundleContent.append("\n")
                Log.d(TAG, "Included Termux cert.pem in CA bundle")
            }

            // Merge Android system CA certificates
            val systemCertsDir = File("/system/etc/security/cacerts")
            if (systemCertsDir.exists()) {
                var count = 0
                systemCertsDir.listFiles()?.forEach { certFile ->
                    if (certFile.isFile && certFile.name.endsWith(".0")) {
                        try {
                            bundleContent.append(certFile.readText())
                            bundleContent.append("\n")
                            count++
                        } catch (e: Exception) {
                            // Skip unreadable certs
                        }
                    }
                }
                Log.d(TAG, "Included $count Android system CA certificates in bundle")
            }

            if (bundleContent.isNotEmpty()) {
                outputFile.writeText(bundleContent.toString())
                Log.i(TAG, "Created CA bundle at ${outputFile.absolutePath} (${outputFile.length()} bytes)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to create CA bundle: ${e.message}")
        }
    }

    private suspend fun cleanupPackageCaches() {
        val aptBin = File(binDir, "apt")
        if (aptBin.isFile) {
            val cleanResult = execute(
                command = arrayOf(aptBin.absolutePath, "clean"),
                timeoutSeconds = 30
            )
            if (!cleanResult.isSuccess) {
                Log.w(TAG, "apt cache cleanup failed: ${cleanResult.stderr.take(300)}")
            }
        }
        File(prefixDir, "var/cache/apt/archives").listFiles()
            ?.filter { it.isFile && it.name.endsWith(".deb") }
            ?.forEach { it.delete() }
        File(homeDir, ".cache/pip").deleteRecursively()
    }

    suspend fun pipInstall(packages: List<String>): ExecuteResult {
        val pipBin = findPipBinary() ?: return ExecuteResult(
            stdout = "", stderr = "pip is not installed. Install Python first via installPython().",
            exitCode = -1
        )
        try {
            requireFreeStorage(RuntimeStoragePolicy.PACKAGE_INSTALL_REQUIRED_BYTES, "pip package installation")
            requireRuntimeDependencyAllowed("pip package installation")
        } catch (error: IllegalStateException) {
            return ExecuteResult(stdout = "", stderr = error.message.orEmpty(), exitCode = -1)
        }
        return execute(
            command = arrayOf(pipBin, "install", "--no-cache-dir") + packages,
            timeoutSeconds = 300,
            extraEnv = mapOf("PYTHONPATH" to ""),
            quotaCheck = ::runtimeHardQuotaError
        ).enforcePostExecutionQuota(runtimeHardQuotaError())
    }

    suspend fun pipUninstall(packages: List<String>): ExecuteResult {
        val pipBin = findPipBinary() ?: return ExecuteResult(
            stdout = "", stderr = "pip is not installed.", exitCode = -1
        )
        return execute(
            command = arrayOf(pipBin, "uninstall", "-y") + packages,
            timeoutSeconds = 120,
            extraEnv = mapOf("PYTHONPATH" to "")
        )
    }

    suspend fun pipList(): ExecuteResult {
        val pipBin = findPipBinary() ?: return ExecuteResult(
            stdout = "", stderr = "pip is not installed.", exitCode = -1
        )
        return execute(
            command = arrayOf(pipBin, "list", "--format=columns"),
            timeoutSeconds = 30,
            extraEnv = mapOf("PYTHONPATH" to "")
        )
    }

    suspend fun executePythonScript(
        scriptPath: String, args: List<String> = emptyList(),
        timeoutSeconds: Int = 60, extraEnv: Map<String, String> = emptyMap()
    ): ExecuteResult {
        val pythonBin = findPythonBinary() ?: return ExecuteResult(
            stdout = "", stderr = "Python is not installed in Termux environment.", exitCode = -1
        )
        return execute(
            command = arrayOf(pythonBin, scriptPath) + args.toTypedArray(),
            timeoutSeconds = timeoutSeconds,
            extraEnv = mapOf("PYTHONPATH" to "") + extraEnv
        )
    }

    suspend fun executePythonCode(
        code: String,
        timeoutSeconds: Int = 30,
        extraEnv: Map<String, String> = emptyMap(),
        workspaceQuotaRoot: File? = null
    ): ExecuteResult {
        val pythonBin = findPythonBinary() ?: return ExecuteResult(
            stdout = "", stderr = "Python is not installed in Termux environment.", exitCode = -1
        )
        val quotaCheck = {
            val workspaceError = workspaceQuotaRoot?.let(::pythonWorkspaceHardQuotaError)
            workspaceError ?: runtimeHardQuotaError()
        }
        return execute(
            command = arrayOf(pythonBin, "-c", code),
            timeoutSeconds = timeoutSeconds,
            extraEnv = mapOf("PYTHONPATH" to "") + extraEnv,
            quotaCheck = quotaCheck
        ).enforcePostExecutionQuota(quotaCheck())
    }


    /**
     * Install Node.js via apt in the Termux environment.
     */
    suspend fun installNodeJs(): Result<Unit> = withContext(Dispatchers.IO) {
        if (isNodeInstalled) {
            Log.d(TAG, "Node.js already installed")
            return@withContext Result.success(Unit)
        }

        if (!isBootstrapInstalled) {
            return@withContext Result.failure(
                IllegalStateException("Bootstrap must be installed first")
            )
        }

        runCatching {
            requireFreeStorage(RuntimeStoragePolicy.NODE_REQUIRED_BYTES, "Node.js installation")
            requireRuntimeDependencyAllowed("Node.js installation")
        }.onFailure { return@withContext Result.failure(it) }

        // If bundled runtime is installed, Node.js should already be present
        if (isBundledRuntimeInstalled) {
            val nodeBin = findNodeBinary()
            if (nodeBin != null) {
                Log.i(TAG, "Node.js included in bundled runtime: $nodeBin")
                File(prefixDir, NODEJS_INSTALLED_MARKER).writeText(
                    "source=bundled\ntimestamp=${System.currentTimeMillis()}\n"
                )
                return@withContext Result.success(Unit)
            }
        }

        try {
            installState = InstallState.InstallingNodeJs

            Log.i(TAG, "Updating apt package lists...")
            val aptUpdateResult = execute(
                command = arrayOf(File(binDir, "apt").absolutePath, "update"),
                timeoutSeconds = 120,
                quotaCheck = ::runtimeHardQuotaError
            ).requireWithinStorageQuota()
            if (aptUpdateResult.exitCode != 0) {
                Log.w(TAG, "apt update had issues (non-fatal): ${aptUpdateResult.stderr.take(500)}")
            }

            Log.i(TAG, "Installing nodejs package via apt...")
            val nodePackages = arrayOf("install", "-y", "--reinstall", "libc++", "nodejs")
            var aptInstallResult = execute(
                command = arrayOf(File(binDir, "apt").absolutePath) + nodePackages,
                timeoutSeconds = 300,
                quotaCheck = ::runtimeHardQuotaError
            ).requireWithinStorageQuota()

            // Fix dpkg's nested path issue and shebangs after package installation.
            // This must run even if apt install partially fails, because dpkg may
            // have unpacked files to the wrong nested path and maintainer scripts
            // may have failed due to shebang issues.
            postInstallFixup()

            // If apt install failed, fix dpkg maintainer script shebangs and
            // retry dpkg --configure -a to complete the installation
            if (aptInstallResult.exitCode != 0) {
                Log.w(TAG, "apt install had issues, attempting dpkg configure fixup: ${aptInstallResult.stderr.take(500)}")
                fixDpkgMaintainerScripts()
                val dpkgConfigureResult = execute(
                    command = arrayOf(
                        File(binDir, "dpkg").absolutePath,
                        "--admindir=${File(prefixDir, "var/lib/dpkg").absolutePath}",
                        "--force-script-chrootless",
                        "--configure", "-a"
                    ),
                    timeoutSeconds = 120,
                    quotaCheck = ::runtimeHardQuotaError
                ).requireWithinStorageQuota()
                Log.i(TAG, "dpkg --configure -a result: exit=${dpkgConfigureResult.exitCode}")
                postInstallFixup()

                Log.i(TAG, "Retrying nodejs installation after dpkg fixup")
                aptInstallResult = execute(
                    command = arrayOf(File(binDir, "apt").absolutePath) + nodePackages,
                    timeoutSeconds = 300,
                    quotaCheck = ::runtimeHardQuotaError
                ).requireWithinStorageQuota()
                postInstallFixup()
            }

            if (findNodeBinary() == null) {
                val archiveDir = File(prefixDir, "var/cache/apt/archives")
                val nodeArchive = archiveDir.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("nodejs_") && it.name.endsWith(".deb") }
                    ?.maxByOrNull { it.lastModified() }
                if (nodeArchive != null) {
                    Log.w(TAG, "Falling back to direct nodejs payload extraction: ${nodeArchive.name}")
                    val extractResult = execute(
                        command = arrayOf(
                            File(binDir, "dpkg-deb").absolutePath,
                            "-x", nodeArchive.absolutePath, prefixDir.absolutePath
                        ),
                        timeoutSeconds = 120,
                        quotaCheck = ::runtimeHardQuotaError
                    ).requireWithinStorageQuota()
                    postInstallFixup()
                    if (!extractResult.isSuccess) {
                        Log.w(TAG, "Direct nodejs extraction failed: ${extractResult.stderr.take(500)}")
                    }
                }
            }

            if (findNodeBinary() == null) {
                return@withContext Result.failure(
                    RuntimeException("Failed to install nodejs: ${aptInstallResult.stderr}")
                )
            }

            // Verify installation
            val nodeBin = findNodeBinary()
            if (nodeBin != null) {
                val verifyResult = execute(
                    command = arrayOf(nodeBin, "--version"),
                    timeoutSeconds = 10
                )
                if (!verifyResult.isSuccess) {
                    return@withContext Result.failure(
                        RuntimeException(
                            "Node.js verification failed (exit=${verifyResult.exitCode}): " +
                                verifyResult.stderr.take(1000)
                        )
                    )
                }
                Log.i(TAG, "Node.js installation verify: ${verifyResult.stdout.trim()}")
            }

            val npmBin = findNpmBinary()
                ?: return@withContext Result.failure(
                    RuntimeException("npm binary missing after nodejs installation")
                )
            val npmVerifyResult = execute(
                command = arrayOf(npmBin, "--version"),
                timeoutSeconds = 10
            )
            if (!npmVerifyResult.isSuccess) {
                return@withContext Result.failure(
                    RuntimeException(
                        "npm verification failed (exit=${npmVerifyResult.exitCode}): " +
                            npmVerifyResult.stderr.take(1000)
                    )
                )
            }
            Log.i(TAG, "npm installation verify: ${npmVerifyResult.stdout.trim()}")

            cleanupPackageCaches()
            runtimeHardQuotaError()?.let { throw IllegalStateException(it) }

            File(prefixDir, NODEJS_INSTALLED_MARKER).writeText(
                "timestamp=${System.currentTimeMillis()}\n"
            )

            installState = InstallState.Installed
            Result.success(Unit)
        } catch (e: Exception) {
            installState = InstallState.Failed(e.message ?: "Node.js install failed")
            Log.e(TAG, "Failed to install Node.js", e)
            Result.failure(e)
        }
    }

    /**
     * Find the node binary in the Termux environment.
     */
    fun findNodeBinary(): String? {
        for (name in listOf("node", "node18")) {
            val file = File(binDir, name)
            if (file.exists()) return file.absolutePath
        }
        return null
    }

    /**
     * Find the npm binary in the Termux environment.
     */
    fun findNpmBinary(): String? {
        for (name in listOf("npm")) {
            val file = File(binDir, name)
            if (file.exists()) return file.absolutePath
        }
        return null
    }

    /**
     * Install npm packages.
     */
    suspend fun npmInstall(packages: List<String>, workDir: File? = null): ExecuteResult {
        return npmCommand(listOf("install") + packages, workDir, timeoutSeconds = 300)
    }

    suspend fun npmCommand(
        arguments: List<String>,
        workDir: File? = null,
        timeoutSeconds: Int = 120
    ): ExecuteResult {
        val npmBin = findNpmBinary() ?: return ExecuteResult(
            stdout = "", stderr = "npm is not installed. Install Node.js first via installNodeJs().",
            exitCode = -1
        )
        val effectiveWorkDir = workDir ?: homeDir
        if (arguments.firstOrNull()?.lowercase() != "install") {
            return execute(
                command = arrayOf(npmBin) + arguments.toTypedArray(),
                workDir = effectiveWorkDir,
                timeoutSeconds = timeoutSeconds
            )
        }
        try {
            requireFreeStorage(RuntimeStoragePolicy.PACKAGE_INSTALL_REQUIRED_BYTES, "npm package installation")
            requireNodeWorkspaceDependencyAllowed(effectiveWorkDir, "npm package installation")
            requireRuntimeDependencyAllowed("npm package installation")
        } catch (error: IllegalStateException) {
            return ExecuteResult(stdout = "", stderr = error.message.orEmpty(), exitCode = -1)
        }
        val cacheDir = File(context.cacheDir, "npm-install-cache-${System.nanoTime()}")
        val installArguments = buildList {
            addAll(arguments)
            if ("--no-audit" !in arguments) add("--no-audit")
            if ("--no-fund" !in arguments) add("--no-fund")
        }
        return try {
            execute(
                command = arrayOf(npmBin) + installArguments.toTypedArray(),
                workDir = effectiveWorkDir,
                timeoutSeconds = timeoutSeconds,
                extraEnv = mapOf("npm_config_cache" to cacheDir.absolutePath),
                quotaCheck = {
                    nodeWorkspaceHardQuotaError(effectiveWorkDir) ?: runtimeHardQuotaError()
                }
            ).enforcePostExecutionQuota(
                nodeWorkspaceHardQuotaError(effectiveWorkDir) ?: runtimeHardQuotaError()
            )
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    /**
     * Execute JavaScript code via node -e.
     */
    suspend fun executeNodeCode(code: String, timeoutSeconds: Int = 30): ExecuteResult {
        val nodeBin = findNodeBinary() ?: return ExecuteResult(
            stdout = "", stderr = "Node.js is not installed in Termux environment.", exitCode = -1
        )
        return execute(
            command = arrayOf(nodeBin, "-e", code),
            timeoutSeconds = timeoutSeconds
        )
    }

    /**
     * Execute a Node.js script file.
     */
    suspend fun executeNodeScript(
        scriptPath: String, args: List<String> = emptyList(),
        timeoutSeconds: Int = 60
    ): ExecuteResult {
        val nodeBin = findNodeBinary() ?: return ExecuteResult(
            stdout = "", stderr = "Node.js is not installed in Termux environment.", exitCode = -1
        )
        return execute(
            command = arrayOf(nodeBin, scriptPath) + args.toTypedArray(),
            timeoutSeconds = timeoutSeconds
        )
    }

    private fun findPythonBinary(): String? {
        for (name in listOf("python3", "python")) {
            val file = File(binDir, name)
            if (file.exists()) return file.absolutePath
        }
        return null
    }

    private fun findPipBinary(): String? {
        for (name in listOf("pip3", "pip")) {
            val file = File(binDir, name)
            if (file.exists()) return file.absolutePath
        }
        return null
    }

    private fun truncateOutput(output: String, maxBytes: Int = 50 * 1024): String {
        val bytes = output.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= maxBytes) {
            output
        } else {
            bytes.copyOf(maxBytes).toString(Charsets.UTF_8) +
                "\n... [truncated at $maxBytes bytes]"
        }
    }

    suspend fun reinstallBootstrap(): Result<Unit> = withContext(Dispatchers.IO) {
        Log.i(TAG, "Force reinstalling Termux bootstrap...")
        slotManager.clearStaging()
        File(context.filesDir, "termux").deleteRecursively()
        ensureBootstrapInstalled(force = true)
    }

    fun getDiskUsage(): String {
        val prefixSize = RuntimeStoragePolicy.directorySize(prefixDir)
        val homeSize = RuntimeStoragePolicy.directorySize(homeDir)
        val previousSize = RuntimeStoragePolicy.directorySize(previousDir)
        return """
            Termux Environment Disk Usage:
            PREFIX ($prefixDir): ${prefixSize / 1024 / 1024} MB
            HOME ($homeDir): ${homeSize / 1024 / 1024} MB
            PREVIOUS ($previousDir): ${previousSize / 1024 / 1024} MB
            Runtime quota: ${RuntimeStoragePolicy.quotaState(prefixSize, RuntimeStoragePolicy.RUNTIME_HARD_QUOTA_BYTES)}
            Total: ${(prefixSize + homeSize + previousSize) / 1024 / 1024} MB
        """.trimIndent()
    }

    data class ExecuteResult(
        val stdout: String,
        val stderr: String,
        val exitCode: Int
    ) {
        val isSuccess: Boolean get() = exitCode == 0

        fun toJson(): String {
            val escapedStdout = stdout
                .replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
            val escapedStderr = stderr
                .replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
            val status = when {
                exitCode == 124 -> "timeout"
                exitCode != 0 -> "error"
                else -> "success"
            }
            return """{"status":"$status","exit_code":$exitCode,"stdout":"$escapedStdout","stderr":"$escapedStderr"}"""
        }
    }

    sealed class InstallState {
        object Idle : InstallState()
        object Downloading : InstallState()
        object Extracting : InstallState()
        object Installed : InstallState()
        object InstallingPython : InstallState()
        object InstallingNodeJs : InstallState()
        data class Failed(val message: String) : InstallState()
    }
}
