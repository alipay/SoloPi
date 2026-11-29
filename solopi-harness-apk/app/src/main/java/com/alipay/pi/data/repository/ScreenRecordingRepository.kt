package com.alipay.pi.data.repository

import android.content.Context
import android.os.Environment
import android.os.SystemClock
import com.alipay.pi.data.model.ScreenRecordingAnalysis
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingSession
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class ScreenRecordingRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val gson: Gson
) {
    private val mutex = Mutex()
    private val metadataDir = File(context.filesDir, "screen_recordings").apply { mkdirs() }
    private val indexFile = File(metadataDir, "index.json")
    private val videoDir = (
        context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?.let { File(it, "screen-recordings") }
            ?: File(metadataDir, "videos")
        ).apply { mkdirs() }

    private val sessions = MutableStateFlow(recoverInterrupted(loadSessions()))
    val sessionsFlow: StateFlow<List<ScreenRecordingSession>> = sessions.asStateFlow()

    init {
        if (sessions.value.any { it.status == ScreenRecordingStatus.INTERRUPTED && it.endedAtMs != null }) {
            runCatching { persist(sessions.value) }
        }
    }

    fun getSession(id: String): ScreenRecordingSession? = sessions.value.firstOrNull { it.id == id }

    fun activeSession(): ScreenRecordingSession? = sessions.value.firstOrNull { it.status.isActive() }

    suspend fun reserve(
        config: ScreenRecordingConfig,
        id: String = UUID.randomUUID().toString()
    ): ScreenRecordingSession = mutate { current ->
        require(ID_PATTERN.matches(id)) { "Invalid recording id" }
        check(current.none { it.status.isActive() }) { "Another screen recording is already active" }
        check(current.none { it.id == id }) { "Recording id already exists" }
        val session = ScreenRecordingSession(id = id, config = config.validated())
        listOf(session) + current
    }.first { it.id == id }

    suspend fun markRecording(
        id: String,
        videoFile: File,
        width: Int,
        height: Int,
        startedAtMs: Long,
        startedElapsedRealtimeMs: Long
    ): ScreenRecordingSession = updateRequired(id) { session ->
        check(session.status == ScreenRecordingStatus.STARTING) {
            "Recording permission was not claimed by this session"
        }
        session.copy(
            status = ScreenRecordingStatus.RECORDING,
            startedAtMs = startedAtMs,
            startedElapsedRealtimeMs = startedElapsedRealtimeMs,
            width = width,
            height = height,
            videoPath = requireManagedPath(videoFile).absolutePath,
            errorCode = null,
            errorMessage = null
        )
    }

    /** Consume a pending consent exactly once, atomically with timeout/denial. */
    suspend fun claimPermission(id: String): Boolean {
        var claimed = false
        mutate { current -> current.map { session ->
            if (session.id == id && session.status == ScreenRecordingStatus.PENDING_PERMISSION) {
                claimed = true
                session.copy(status = ScreenRecordingStatus.STARTING)
            } else session
        } }
        return claimed
    }

    /** A late timeout or denial must not invalidate an already claimed projection. */
    suspend fun failPending(id: String, code: String, message: String): Boolean {
        var failed = false
        mutate { current -> current.map { session ->
            if (session.id == id && session.status == ScreenRecordingStatus.PENDING_PERMISSION) {
                failed = true
                session.copy(status = ScreenRecordingStatus.FAILED, endedAtMs = System.currentTimeMillis(),
                    stopReason = code, errorCode = code, errorMessage = message)
            } else session
        } }
        return failed
    }

    suspend fun cancelPending(id: String): Boolean {
        var cancelled = false
        mutate { current -> current.map { session ->
            if (session.id == id && session.status == ScreenRecordingStatus.PENDING_PERMISSION) {
                cancelled = true
                session.copy(status = ScreenRecordingStatus.CANCELLED, endedAtMs = System.currentTimeMillis(),
                    stopReason = "cancelled_before_start")
            } else session
        } }
        return cancelled
    }

    suspend fun markAction(
        id: String,
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
        replaceExisting: Boolean = true
    ): ScreenRecordingSession =
        updateRequired(id) { session ->
            check(session.status == ScreenRecordingStatus.RECORDING) { "Screen recording is not active" }
            if (session.actionOffsetMs != null && !replaceExisting) return@updateRequired session
            val started = session.startedElapsedRealtimeMs ?: error("Recording start time is unavailable")
            session.copy(actionOffsetMs = (elapsedRealtimeMs - started).coerceAtLeast(0L))
        }

    suspend fun markFailed(id: String, code: String, message: String): ScreenRecordingSession =
        updateRequired(id) { session ->
            if (!session.status.isActive()) return@updateRequired session
            session.copy(
                status = ScreenRecordingStatus.FAILED,
                endedAtMs = System.currentTimeMillis(),
                stopReason = code,
                errorCode = code,
                errorMessage = message
            )
        }

    suspend fun finish(
        id: String,
        status: ScreenRecordingStatus,
        stopReason: String,
        durationMs: Long,
        videoFile: File?,
        errorCode: String? = null,
        errorMessage: String? = null
    ): ScreenRecordingSession {
        require(status == ScreenRecordingStatus.COMPLETED || status == ScreenRecordingStatus.FAILED ||
            status == ScreenRecordingStatus.INTERRUPTED) { "Recording terminal status is invalid" }
        val managed = videoFile?.takeIf { it.isFile }?.let(::requireManagedPath)
        val size = managed?.length()?.takeIf { it > 0L }
        val digest = managed?.takeIf { size != null }?.let(::sha256)
        val effectiveStatus = if (status == ScreenRecordingStatus.COMPLETED && size == null) {
            ScreenRecordingStatus.FAILED
        } else {
            status
        }
        return updateRequired(id) { session ->
            session.copy(
                status = effectiveStatus,
                endedAtMs = System.currentTimeMillis(),
                durationMs = durationMs.coerceAtLeast(0L),
                videoPath = managed?.absolutePath ?: session.videoPath,
                videoSizeBytes = size,
                videoSha256 = digest,
                stopReason = stopReason,
                errorCode = if (effectiveStatus == ScreenRecordingStatus.FAILED && size == null) {
                    errorCode ?: "empty_artifact"
                } else {
                    errorCode
                },
                errorMessage = if (effectiveStatus == ScreenRecordingStatus.FAILED && size == null) {
                    errorMessage ?: "Screen recording produced no playable artifact"
                } else {
                    errorMessage
                }
            )
        }
    }

    suspend fun saveAnalysis(id: String, analysis: ScreenRecordingAnalysis): ScreenRecordingSession =
        updateRequired(id) { it.copy(analysis = analysis) }

    suspend fun delete(id: String) {
        mutex.withLock {
            val session = sessions.value.firstOrNull { it.id == id } ?: return
            check(!session.status.isActive()) { "Active screen recording cannot be deleted" }
            managedVideoFile(session)?.delete()
            val updated = sessions.value.filterNot { it.id == id }
            withContext(Dispatchers.IO) { persist(updated) }
            sessions.value = updated
        }
    }

    fun createVideoFile(id: String): File {
        require(ID_PATTERN.matches(id)) { "Invalid recording id" }
        videoDir.mkdirs()
        return requireManagedPath(File(videoDir, "recording-$id.mp4"))
    }

    fun managedVideoFile(session: ScreenRecordingSession): File? {
        val path = session.videoPath ?: return null
        return runCatching { requireManagedPath(File(path)) }.getOrNull()?.takeIf { it.isFile }
    }

    fun exportSessionJson(id: String): String? = getSession(id)?.let { gson.toJson(it) }

    private suspend fun updateRequired(
        id: String,
        transform: (ScreenRecordingSession) -> ScreenRecordingSession
    ): ScreenRecordingSession {
        val updated = mutate { current ->
            check(current.any { it.id == id }) { "Screen recording not found" }
            current.map { if (it.id == id) transform(it) else it }
        }
        return updated.first { it.id == id }
    }

    private suspend fun mutate(
        transform: (List<ScreenRecordingSession>) -> List<ScreenRecordingSession>
    ): List<ScreenRecordingSession> = mutex.withLock {
        val updated = transform(sessions.value).sortedByDescending { it.createdAtMs }
        withContext(Dispatchers.IO) { persist(updated) }
        sessions.value = updated
        updated
    }

    private fun loadSessions(): List<ScreenRecordingSession> {
        if (!indexFile.isFile) return emptyList()
        return runCatching {
            val type = object : TypeToken<List<ScreenRecordingSession>>() {}.type
            gson.fromJson<List<ScreenRecordingSession>>(indexFile.readText(), type).orEmpty()
        }.getOrElse { emptyList() }
    }

    private fun recoverInterrupted(current: List<ScreenRecordingSession>): List<ScreenRecordingSession> {
        val now = System.currentTimeMillis()
        return current.map { session ->
            if (!session.status.isActive()) session else session.copy(
                status = ScreenRecordingStatus.INTERRUPTED,
                endedAtMs = now,
                stopReason = "controller_restarted",
                errorCode = "controller_restarted",
                errorMessage = "Controller process restarted before recording reached a terminal state"
            )
        }.sortedByDescending { it.createdAtMs }
    }

    private fun persist(value: List<ScreenRecordingSession>) {
        metadataDir.mkdirs()
        val temporary = File(metadataDir, "index.json.tmp")
        temporary.writeText(gson.toJson(value))
        try {
            Files.move(
                temporary.toPath(),
                indexFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: Exception) {
            Files.move(temporary.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun requireManagedPath(file: File): File {
        val root = videoDir.canonicalFile
        val candidate = file.canonicalFile
        require(candidate.path.startsWith(root.path + File.separator)) { "Recording path is outside app storage" }
        return candidate
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun ScreenRecordingStatus.isActive(): Boolean =
        this == ScreenRecordingStatus.PENDING_PERMISSION || this == ScreenRecordingStatus.STARTING || this == ScreenRecordingStatus.RECORDING

    companion object {
        private val ID_PATTERN = Regex("^[A-Za-z0-9._-]{1,120}$")
    }
}
