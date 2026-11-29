package com.alipay.pi.testing

import android.content.Context
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.AdbResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

data class NetworkRestrictionState(
    val active: Boolean = false,
    val restorePending: Boolean = false,
    val targetPackage: String? = null,
    val durationSeconds: Int? = null,
    val startedAtMs: Long? = null,
    val endsAtMs: Long? = null,
    val stoppedAtMs: Long? = null,
    val stopReason: String? = null,
    val originalWifiEnabled: Boolean? = null,
    val originalMobileDataEnabled: Boolean? = null,
    val wifiDisabled: Boolean = false,
    val mobileDataDisabled: Boolean = false,
    val restoreScheduled: Boolean = false,
    val verificationStatus: String? = null,
    val scope: String = "device_global",
    val error: String? = null
)

internal data class NetworkRestoreSnapshot(
    val targetPackage: String,
    val durationSeconds: Int,
    val startedAtMs: Long,
    val endsAtMs: Long,
    val wifiEnabled: Boolean?,
    val mobileDataEnabled: Boolean?,
    val restoreToken: String
)

internal interface NetworkRestrictionStore {
    fun load(): NetworkRestoreSnapshot?
    fun save(snapshot: NetworkRestoreSnapshot): Boolean
    fun clear(): Boolean
}

internal interface NetworkRestrictionCommandRunner {
    val isConnected: Boolean
    suspend fun execute(command: String): String
}

internal object NetworkRestrictionStopPolicy {
    fun effectiveReason(state: NetworkRestrictionState, requestedReason: String): String =
        state.stopReason?.takeIf { !state.active } ?: requestedReason

    fun serviceDestroyReason(state: NetworkRestrictionState): String =
        state.stopReason ?: "service_destroyed"
}

internal class SharedPreferencesNetworkRestrictionStore(context: Context, name: String = PREFERENCES) : NetworkRestrictionStore {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun load(): NetworkRestoreSnapshot? {
        if (!preferences.getBoolean(KEY_ACTIVE, false)) return null
        val targetPackage = preferences.getString(KEY_TARGET_PACKAGE, null)?.takeIf { it.isNotBlank() }
            ?: error("Network recovery record is incomplete")
        val token = preferences.getString(KEY_RESTORE_TOKEN, null)?.takeIf { it.isNotBlank() }
            ?: error("Network recovery record is incomplete")
        val wifi = preferences.nullableBoolean(KEY_WIFI_KNOWN, KEY_WIFI_ENABLED)
        val mobile = preferences.nullableBoolean(KEY_DATA_KNOWN, KEY_DATA_ENABLED)
        check(wifi == true || mobile == true) { "Network recovery record has no restorable transport" }
        return NetworkRestoreSnapshot(
            targetPackage = targetPackage,
            durationSeconds = preferences.getInt(KEY_DURATION_SECONDS, 0),
            startedAtMs = preferences.getLong(KEY_STARTED_AT_MS, 0L),
            endsAtMs = preferences.getLong(KEY_ENDS_AT_MS, 0L),
            wifiEnabled = wifi,
            mobileDataEnabled = mobile,
            restoreToken = token
        )
    }

    override fun save(snapshot: NetworkRestoreSnapshot): Boolean = preferences.edit()
        .putBoolean(KEY_ACTIVE, true)
        .putString(KEY_TARGET_PACKAGE, snapshot.targetPackage)
        .putInt(KEY_DURATION_SECONDS, snapshot.durationSeconds)
        .putLong(KEY_STARTED_AT_MS, snapshot.startedAtMs)
        .putLong(KEY_ENDS_AT_MS, snapshot.endsAtMs)
        .putString(KEY_RESTORE_TOKEN, snapshot.restoreToken)
        .applyNullableBoolean(KEY_WIFI_KNOWN, KEY_WIFI_ENABLED, snapshot.wifiEnabled)
        .applyNullableBoolean(KEY_DATA_KNOWN, KEY_DATA_ENABLED, snapshot.mobileDataEnabled)
        .commit()

    override fun clear(): Boolean = preferences.edit().clear().commit()

    private fun android.content.SharedPreferences.Editor.applyNullableBoolean(
        knownKey: String,
        valueKey: String,
        value: Boolean?
    ) = apply {
        putBoolean(knownKey, value != null)
        if (value != null) putBoolean(valueKey, value) else remove(valueKey)
    }

    private fun android.content.SharedPreferences.nullableBoolean(knownKey: String, valueKey: String): Boolean? {
        if (!getBoolean(knownKey, false)) return null
        check(contains(valueKey)) { "Network recovery record is incomplete" }
        return getBoolean(valueKey, false)
    }

    private companion object {
        const val PREFERENCES = "network_restriction_restore"
        const val KEY_ACTIVE = "active"
        const val KEY_TARGET_PACKAGE = "target_package"
        const val KEY_DURATION_SECONDS = "duration_seconds"
        const val KEY_STARTED_AT_MS = "started_at_ms"
        const val KEY_ENDS_AT_MS = "ends_at_ms"
        const val KEY_WIFI_KNOWN = "wifi_known"
        const val KEY_WIFI_ENABLED = "wifi_enabled"
        const val KEY_DATA_KNOWN = "data_known"
        const val KEY_DATA_ENABLED = "data_enabled"
        const val KEY_RESTORE_TOKEN = "restore_token"
    }
}

private class AdbNetworkRestrictionCommandRunner(
    private val adbManager: AdbManager
) : NetworkRestrictionCommandRunner {
    override val isConnected: Boolean
        get() = adbManager.isLocalConnected

    override suspend fun execute(command: String): String {
        suspend fun executeOnLocalConnection(): AdbResult =
            adbManager.withStableConnection(localOnly = true) { adbManager.executeShell(command) }
                ?: AdbResult.Error("Local ADB is not connected")
        val first = executeOnLocalConnection()
        if (first is AdbResult.Success) return first.output
        val firstError = (first as AdbResult.Error).message
        if (!adbManager.reconnectLastEndpoint()) error(firstError)
        return when (val retried = executeOnLocalConnection()) {
            is AdbResult.Success -> retried.output
            is AdbResult.Error -> error(retried.message)
        }
    }
}

@Singleton
class NetworkRestrictionController internal constructor(
    private val store: NetworkRestrictionStore,
    private val commandRunner: NetworkRestrictionCommandRunner
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        adbManager: AdbManager
    ) : this(
        SharedPreferencesNetworkRestrictionStore(context),
        AdbNetworkRestrictionCommandRunner(adbManager)
    )

    private val mutex = Mutex()
    private var pendingRecoverySnapshot: NetworkRestoreSnapshot? = null
    private val _state = MutableStateFlow(runCatching { store.load() }.fold(
        onSuccess = { it?.toState() ?: NetworkRestrictionState() },
        onFailure = { NetworkRestrictionState(restorePending = true, error = "Network recovery record is unavailable") }
    ))
    val state: StateFlow<NetworkRestrictionState> = _state.asStateFlow()

    suspend fun start(targetPackage: String, durationSeconds: Int): NetworkRestrictionState {
        require(PACKAGE_NAME.matches(targetPackage)) { "Invalid target package" }
        require(durationSeconds in 1..MAX_DURATION_SECONDS) {
            "duration_seconds must be between 1 and $MAX_DURATION_SECONDS"
        }
        mutex.lock()
        try {
            val pending = store.load() ?: pendingRecoverySnapshot
            if (!commandRunner.isConnected) return publishFailure(targetPackage, "Local ADB is not connected", restorePending = pending != null)
            pending?.let { previous ->
                val restored = restore(previous)
                if (!restored) return publishFailure(targetPackage, "Previous network state could not be restored", restorePending = true)
            }

            val wifiEnabled = readEnabled(WIFI_SETTING)
            val mobileDataEnabled = readEnabled(MOBILE_DATA_SETTING)
            if (wifiEnabled == null || mobileDataEnabled == null) {
                return publishFailure(targetPackage, "Network transport state could not be determined")
            }
            if (wifiEnabled != true && mobileDataEnabled != true) {
                return publishFailure(targetPackage, "No enabled Wi-Fi or mobile-data transport was detected")
            }

            val now = System.currentTimeMillis()
            val snapshot = NetworkRestoreSnapshot(
                targetPackage = targetPackage,
                durationSeconds = durationSeconds,
                startedAtMs = now,
                endsAtMs = now + durationSeconds * 1_000L,
                wifiEnabled = wifiEnabled,
                mobileDataEnabled = mobileDataEnabled,
                restoreToken = UUID.randomUUID().toString()
            )
            check(store.save(snapshot)) { "Unable to persist network restoration state" }

            return try {
                scheduleRestore(snapshot)
                val disableCommands = buildList {
                    if (wifiEnabled == true) add("svc wifi disable")
                    if (mobileDataEnabled == true) add("svc data disable")
                }.joinToString("; ")
                val disableResult = runCatching { runCommand(disableCommands) }
                if (disableResult.isFailure && commandRunner.isConnected) {
                    throw disableResult.exceptionOrNull() ?: IllegalStateException("Network disable failed")
                }
                val verificationStatus = if (!commandRunner.isConnected) {
                    "management_connection_closed_after_disable"
                } else runCatching {
                    val wifiDisabled = wifiEnabled != true || awaitEnabled(WIFI_SETTING, false)
                    val mobileDisabled = mobileDataEnabled != true || awaitEnabled(MOBILE_DATA_SETTING, false)
                    check(wifiDisabled && mobileDisabled) { "Network transports did not reach the disabled state" }
                    "verified_disabled"
                }.getOrElse { verificationError ->
                    if (!commandRunner.isConnected) "management_connection_closed_after_disable"
                    else throw verificationError
                }
                NetworkRestrictionState(
                    active = true,
                    targetPackage = targetPackage,
                    durationSeconds = durationSeconds,
                    startedAtMs = snapshot.startedAtMs,
                    endsAtMs = snapshot.endsAtMs,
                    originalWifiEnabled = wifiEnabled,
                    originalMobileDataEnabled = mobileDataEnabled,
                    wifiDisabled = wifiEnabled == true,
                    mobileDataDisabled = mobileDataEnabled == true,
                    restoreScheduled = true,
                    verificationStatus = verificationStatus
                ).also { _state.value = it }
            } catch (error: Exception) {
                val restored = restore(snapshot)
                publishFailure(
                    targetPackage,
                    buildString {
                        append(error.message ?: "Network restriction failed")
                        if (!restored) append("; restoration remains pending")
                    },
                    restorePending = !restored
                )
            }
        } catch (error: Exception) {
            return publishFailure(
                targetPackage,
                error.message ?: "Network restriction failed",
                restorePending = pendingRecoverySnapshot != null || runCatching { store.load() }
                    .fold(onSuccess = { it != null }, onFailure = { true })
            )
        } finally {
            mutex.unlock()
        }
    }

    suspend fun stop(reason: String = "manual"): NetworkRestrictionState {
        mutex.lock()
        try {
            val snapshot = try { store.load() } catch (_: Exception) {
                pendingRecoverySnapshot ?: return _state.value.copy(
                    restorePending = true, error = "Network recovery record is unavailable"
                ).also { _state.value = it }
            } ?: pendingRecoverySnapshot
            val current = _state.value
            val effectiveReason = NetworkRestrictionStopPolicy.effectiveReason(current, reason)
            if (snapshot == null) {
                return current.copy(
                    active = false,
                    restorePending = false,
                    endsAtMs = null,
                    stoppedAtMs = current.stoppedAtMs ?: System.currentTimeMillis(),
                    stopReason = effectiveReason
                )
                    .also { _state.value = it }
            }
            val restored = restore(snapshot)
            return current.copy(
                active = false,
                restorePending = !restored,
                endsAtMs = null,
                stoppedAtMs = System.currentTimeMillis(),
                stopReason = effectiveReason,
                wifiDisabled = if (restored) false else current.wifiDisabled,
                mobileDataDisabled = if (restored) false else current.mobileDataDisabled,
                restoreScheduled = if (restored) false else current.restoreScheduled,
                verificationStatus = if (restored) "verified_restored" else current.verificationStatus,
                error = if (restored) null else "Network restoration failed; retry is pending"
            ).also { _state.value = it }
        } finally {
            mutex.unlock()
        }
    }

    suspend fun recoverIfNeeded(): NetworkRestrictionState {
        mutex.lock()
        try {
            val snapshot = (try { store.load() } catch (_: Exception) {
                pendingRecoverySnapshot ?: return _state.value.copy(
                    restorePending = true, error = "Network recovery record is unavailable"
                ).also { _state.value = it }
            }) ?: pendingRecoverySnapshot ?: return _state.value
            val current = _state.value
            val now = System.currentTimeMillis()
            if (current.active && !current.restorePending && now < snapshot.endsAtMs) {
                return current
            }
            if (!commandRunner.isConnected) {
                return current.copy(restorePending = true, error = "Waiting for ADB to restore network")
                    .also { _state.value = it }
            }
            val restored = restore(snapshot)
            val reason = current.stopReason ?: if (now >= snapshot.endsAtMs) {
                "duration_elapsed"
            } else {
                "process_recovery"
            }
            return current.copy(
                active = false,
                restorePending = !restored,
                endsAtMs = null,
                stoppedAtMs = System.currentTimeMillis(),
                stopReason = reason,
                wifiDisabled = if (restored) false else current.wifiDisabled,
                mobileDataDisabled = if (restored) false else current.mobileDataDisabled,
                restoreScheduled = if (restored) false else current.restoreScheduled,
                verificationStatus = if (restored) "verified_restored" else current.verificationStatus,
                error = if (restored) null else "Network restoration failed; retry is pending"
            ).also { _state.value = it }
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun restore(snapshot: NetworkRestoreSnapshot): Boolean {
        if (!commandRunner.isConnected) return false
        var success = true
        if (snapshot.wifiEnabled == true) {
            success = runCatching {
                runCommand("svc wifi enable")
                check(awaitEnabled(WIFI_SETTING, true)) { "Wi-Fi restore timed out" }
            }.isSuccess && success
        }
        if (snapshot.mobileDataEnabled == true) {
            success = runCatching {
                runCommand("svc data enable")
                check(awaitEnabled(MOBILE_DATA_SETTING, true)) { "Mobile-data restore timed out" }
            }.isSuccess && success
        }
        if (success) {
            val tokenRemoved = try {
                runCommand("rm -f $RESTORE_TOKEN_FILE")
                true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!tokenRemoved) {
                pendingRecoverySnapshot = snapshot
                return false
            }
            if (runCatching { store.clear() }.getOrDefault(false)) {
                pendingRecoverySnapshot = null
            } else {
                pendingRecoverySnapshot = snapshot
                return false
            }
        }
        return success
    }

    private suspend fun scheduleRestore(snapshot: NetworkRestoreSnapshot) {
        val restoreCommands = buildList {
            if (snapshot.wifiEnabled == true) add("svc wifi enable")
            if (snapshot.mobileDataEnabled == true) add("svc data enable")
        }.joinToString("; ")
        require(restoreCommands.isNotEmpty()) { "No network transport needs restoration" }
        val token = snapshot.restoreToken
        runCommand("echo $token > $RESTORE_TOKEN_FILE")
        runCommand(
            "nohup sh -c 'end=\$((\$(date +%s) + ${snapshot.durationSeconds})); " +
                "while [ \"\$(date +%s)\" -lt \"\$end\" ]; do " +
                "if ! dumpsys activity services $SERVICE_COMPONENT | grep -q ServiceRecord; then break; fi; " +
                "sleep 1; done; " +
                "if [ \"\$(cat $RESTORE_TOKEN_FILE 2>/dev/null)\" = \"$token\" ]; then " +
                "$restoreCommands; rm -f $RESTORE_TOKEN_FILE; fi' " +
                "</dev/null >/dev/null 2>&1 &"
        )
    }

    private suspend fun runCommand(command: String): String = commandRunner.execute(command)

    private suspend fun readEnabled(setting: String): Boolean? {
        val output = runCommand("settings get global $setting").trim().lowercase()
        return when (output) {
            "1", "true", "enabled" -> true
            "0", "false", "disabled" -> false
            else -> null
        }
    }

    private suspend fun awaitEnabled(setting: String, expected: Boolean): Boolean {
        repeat(STATE_POLL_ATTEMPTS) {
            if (readEnabled(setting) == expected) return true
            delay(STATE_POLL_INTERVAL_MS)
        }
        return false
    }

    private fun NetworkRestoreSnapshot.toState() = NetworkRestrictionState(
        active = true,
        restorePending = true,
        targetPackage = targetPackage,
        durationSeconds = durationSeconds,
        startedAtMs = startedAtMs,
        endsAtMs = endsAtMs,
        originalWifiEnabled = wifiEnabled,
        originalMobileDataEnabled = mobileDataEnabled,
        wifiDisabled = wifiEnabled == true,
        mobileDataDisabled = mobileDataEnabled == true,
        restoreScheduled = true,
        verificationStatus = "process_restarted",
        error = "Controller restarted before network restoration"
    )

    private fun publishFailure(
        targetPackage: String,
        message: String,
        restorePending: Boolean = false
    ) = NetworkRestrictionState(
        targetPackage = targetPackage,
        stoppedAtMs = System.currentTimeMillis(),
        stopReason = "start_failed",
        restorePending = restorePending,
        error = message
    ).also { _state.value = it }

    companion object {
        const val MAX_DURATION_SECONDS = 1_800
        private const val WIFI_SETTING = "wifi_on"
        private const val MOBILE_DATA_SETTING = "mobile_data"
        private const val STATE_POLL_ATTEMPTS = 20
        private const val STATE_POLL_INTERVAL_MS = 250L
        private const val RESTORE_TOKEN_FILE = "/data/local/tmp/solopi-ai-network-restore-token"
        private const val SERVICE_COMPONENT = "com.alipay.pi/.testing.NetworkRestrictionService"
        private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
