package com.alipay.pi.testing

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.adb.AdbManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class LiveControlPhase { IDLE, STARTING, PREPARING, RUNNING, STOPPING, STOPPED, FAILED }
internal enum class LiveControlStart { STARTED, TARGET_UNAVAILABLE, INVALID_PEERS, ACCESSIBILITY_UNAVAILABLE, BUSY, RELEASE_UNCONFIRMED }
data class LiveControlState(
    val phase: LiveControlPhase = LiveControlPhase.IDLE,
    val targetPackage: String? = null,
    val peerCount: Int = 0,
    val error: String? = null,
    val releaseConfirmed: Boolean? = null
)

/** Owns one Android-only live-control session; raw events and peer addresses are not persisted. */
@Singleton
internal class LiveControlCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val adb: AdbManager,
    private val gate: TestOperationGate,
    private val peerFactory: LiveInputPeerFactory
) {
    private class Session(val target: String, val endpoints: List<AdbEndpoint>) {
        val stopped = AtomicBoolean(false)
        val armed = AtomicBoolean(false)
        val prepared = CompletableDeferred<Unit>()
        val lock = Any()
        val peers = mutableListOf<LiveInputPeer>()
        val events = Channel<LiveTouchParser.Event>(64)
        val multiEvents = Channel<Pair<LiveMultiTouchFrameParser.Frame, List<LiveMultiPointerTracker.Event>>>(64)
        val multiPeers = mutableListOf<LiveMultiInputPeer>()
        var multiStream: LiveMultiTouchEventStream? = null
        var multiFanout: LiveMultiTouchFanout? = null
        var multiIngress: LiveMultiIngress? = null
        var multiIngressTimer: ScheduledExecutorService? = null
        var stream: LiveTouchEventStream? = null
        var fanout: LiveTouchFanout? = null
        var activityProbe: LiveActivityProbe? = null
        var consumer: Job? = null
        var monitor: Job? = null
        var startup: Job? = null
        @Volatile var activeSinceUptimeMs = Long.MAX_VALUE
        @Volatile var touchInProgress = false
        @Volatile var releaseMarkerWritten = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preferences = context.getSharedPreferences("live_control", Context.MODE_PRIVATE)
    private val lock = Any()
    private var current: Session? = null
    private val mutableState = MutableStateFlow(if (preferences.getBoolean("release_unconfirmed", false))
        LiveControlState(phase = LiveControlPhase.FAILED, error = "release_unconfirmed", releaseConfirmed = false) else LiveControlState())
    val state: StateFlow<LiveControlState> = mutableState.asStateFlow()

    /** Starts asynchronously and reports why a rejected request cannot begin. */
    fun start(targetPackage: String, endpoints: List<AdbEndpoint>): LiveControlStart {
        val packageName = targetPackage.trim()
        if (packageName == context.packageName || context.packageManager.getLaunchIntentForPackage(packageName) == null) return LiveControlStart.TARGET_UNAVAILABLE
        if (endpoints.size !in 1..8 || endpoints.distinct().size != endpoints.size ||
            endpoints.any { it.host.equals("localhost", true) || it.host == "127.0.0.1" || it.host == "::1" }) return LiveControlStart.INVALID_PEERS
        if (!AccessibilityCoreService.isRunning()) return LiveControlStart.ACCESSIBILITY_UNAVAILABLE
        synchronized(lock) {
            if (mutableState.value.releaseConfirmed == false) return LiveControlStart.RELEASE_UNCONFIRMED
            if (current != null || !gate.tryStartLiveControl()) return LiveControlStart.BUSY
            val session = Session(packageName, endpoints)
            current = session
            mutableState.value = LiveControlState(LiveControlPhase.STARTING, packageName, endpoints.size)
            session.startup = scope.launch { runSession(session) }
        }
        return LiveControlStart.STARTED
    }

    fun stop() {
        val session = synchronized(lock) { current } ?: return
        finish(session, null)
    }

    fun acknowledgeReleaseChecked() {
        synchronized(lock) {
            if (current == null && mutableState.value.releaseConfirmed == false) {
                if (preferences.edit().remove("release_unconfirmed").commit()) {
                    mutableState.value = mutableState.value.copy(releaseConfirmed = null)
                }
            }
        }
    }

    fun onAccessibilityDisconnected() {
        val session = synchronized(lock) { current } ?: return
        finish(session, "accessibility_unavailable")
    }

    fun onAccessibilityEvent(event: AccessibilityEvent) {
        val session = synchronized(lock) { current } ?: return
        if (session.stopped.get() || event.eventTime < session.activeSinceUptimeMs) return
        val changed = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        if (!changed) return
        if (session.touchInProgress) finish(session, "window_changed")
        else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.packageName?.toString() == context.packageName) finish(session, null)
    }

    private suspend fun runSession(session: Session) {
        var stage = "touch_device_unavailable"
        try {
            val input = (RawTouchDeviceProbe.discover(adb) as? RawTouchDeviceDiscovery.Result.Found)?.device
                ?: error("touch_device_unavailable")
            checkRunning(session)
            stage = "display_unavailable"
            val display = sourceDisplay() ?: error("display_unavailable")
            stage = "touch_device_unavailable"
            val mapping = RawTouchCoordinateProbe.discover(adb, input, display.width, display.height, display.rotation)
                ?: error("touch_mapping_unavailable")
            check(sourceDisplay() == display) { "display_changed" }
            stage = "peer_connect_failed"
            val multi = input.protocol == RawTouchDeviceDiscovery.Protocol.TYPE_B
            val endpoints = session.endpoints.map(::resolveRemote)
            require(endpoints.map { it.host }.distinct().size == endpoints.size) { "Duplicate peer device" }
            for (endpoint in endpoints) {
                if (multi) {
                    val peer = peerFactory.connectMulti(endpoint, session.target)
                    synchronized(session.lock) {
                        if (session.stopped.get()) { peer.close(); throw CancellationException("Session stopped") }
                        session.multiPeers += peer
                    }
                } else {
                    val peer = peerFactory.connect(endpoint, session.target)
                    synchronized(session.lock) {
                        if (session.stopped.get()) { peer.close(); throw CancellationException("Session stopped") }
                        session.peers += peer
                    }
                }
            }
            stage = "activity_probe_failed"
            val activityProbe = LiveActivityProbe.open(context, adb, session.target)
            synchronized(session.lock) {
                if (session.stopped.get()) { activityProbe.close(); throw CancellationException("Session stopped") }
                session.activityProbe = activityProbe
            }
            checkRunning(session)
            val fanout = if (!multi) LiveTouchFanout(display, session.peers.toList()) { finish(session, "peer_failed") } else null
            val multiFanout = if (multi) LiveMultiTouchFanout(display, session.multiPeers.toList()) { finish(session, "peer_failed") } else null
            synchronized(session.lock) {
                if (session.stopped.get()) { fanout?.close(); multiFanout?.close(); throw CancellationException("Session stopped") }
                session.fanout = fanout
                session.multiFanout = multiFanout
            }
            synchronized(session.lock) {
                if (session.stopped.get()) throw CancellationException("Session stopped")
                check(preferences.edit().putBoolean("release_unconfirmed", true).commit()) { "Cannot persist release state" }
                session.releaseMarkerWritten = true
            }
            checkRunning(session)
            val naturalWidth = if (display.rotation % 2 == 0) display.width else display.height
            val naturalHeight = if (display.rotation % 2 == 0) display.height else display.width
            stage = "touch_stream_failed"
            if (multi) {
                val ingress = LiveMultiIngress { frame, event ->
                    if (session.stopped.get() || !session.armed.get()) false else {
                        session.multiEvents.trySend(frame to listOf(event)).isSuccess.also { accepted ->
                            if (!accepted) Log.w("LiveControl", "Multi-touch input queue unavailable")
                        }
                    }
                }
                val timer = Executors.newSingleThreadScheduledExecutor { task ->
                    Thread(task, "live-multi-ingress-timer").apply { isDaemon = true }
                }
                synchronized(session.lock) {
                    if (session.stopped.get()) { ingress.close(); timer.shutdownNow(); throw CancellationException("Session stopped") }
                    session.multiIngress = ingress
                    session.multiIngressTimer = timer
                }
                timer.scheduleAtFixedRate({
                    if (session.armed.get() && !session.stopped.get() && !ingress.flush()) finish(session, "touch_stream_failed")
                }, 50, 50, TimeUnit.MILLISECONDS)
                val stream = LiveMultiTouchEventStream.open(adb, input, naturalWidth, naturalHeight, display.rotation, mapping,
                    { session.prepared.complete(Unit); true },
                    { frame, events ->
                        if (!session.armed.get()) {
                            Log.w("LiveControl", "Multi-touch input arrived before session was armed")
                            false
                        } else ingress.offer(frame, events)
                    },
                    {
                        val kind = synchronized(session.lock) { session.multiStream?.failureKind }
                        Log.w("LiveControl", "Multi-touch stream failed: ${kind ?: "startup"}")
                        finish(session, "touch_stream_failed")
                    })
                synchronized(session.lock) {
                    if (session.stopped.get()) { stream.close(); throw CancellationException("Session stopped") }
                    session.multiStream = stream
                }
            } else {
                val stream = LiveTouchEventStream.open(adb, input, naturalWidth, naturalHeight, display.rotation, mapping,
                    { event ->
                        if (event == LiveTouchParser.Event.Prepared) { session.prepared.complete(Unit); true }
                        else session.armed.get() && session.events.trySend(event).isSuccess
                    }, { finish(session, "touch_stream_failed") }, requirePreparation = true)
                synchronized(session.lock) {
                    if (session.stopped.get()) { stream.close(); throw CancellationException("Session stopped") }
                    session.stream = stream
                }
            }
            synchronized(lock) {
                if (current === session && !session.stopped.get()) mutableState.value = mutableState.value.copy(phase = LiveControlPhase.PREPARING)
            }
            stage = "preparation_failed"
            check(withTimeoutOrNull(60_000L) { session.prepared.await(); true } == true) { "Preparation timed out" }
            checkRunning(session)
            check(sourceDisplay() == display && activePackage() == context.packageName) { "Preparation window changed" }
            stage = "target_unconfirmed"
            withContext(Dispatchers.Main) { launchTarget(session) }
            var observed = false
            repeat(40) {
                checkRunning(session)
                if (!observed && activePackage() == session.target) observed = true
                if (!observed) delay(100)
            }
            check(observed) { "target_unconfirmed" }
            checkRunning(session)
            check(activePackage() == session.target && sourceDisplay() == display) { "Target changed before synchronization" }
            session.consumer = scope.launch {
                if (multiFanout != null) consumeMulti(session, display, multiFanout, activityProbe)
                else consume(session, display, requireNotNull(fanout), activityProbe)
            }
            session.monitor = scope.launch {
                while (isActive && !session.stopped.get()) {
                    delay(2_000)
                    if (session.stopped.get()) break
                    val found = RawTouchDeviceProbe.discover(adb) as? RawTouchDeviceDiscovery.Result.Found
                    val currentMapping = if (found?.device == input) RawTouchCoordinateProbe.discover(adb, input, display.width, display.height, display.rotation) else null
                    if (found?.device != input || currentMapping != mapping || sourceDisplay() != display || activePackage() != session.target || !(multiFanout?.ping() ?: requireNotNull(fanout).ping())) {
                        finish(session, "session_unavailable")
                        break
                    }
                }
            }
            synchronized(lock) {
                if (current === session && !session.stopped.get()) {
                    session.armed.set(true)
                    session.activeSinceUptimeMs = SystemClock.uptimeMillis()
                    mutableState.value = mutableState.value.copy(phase = LiveControlPhase.RUNNING)
                }
            }
        } catch (_: CancellationException) {
            if (!session.stopped.get()) finish(session, "start_cancelled")
        } catch (error: Exception) {
            Log.w("LiveControl", "Startup failed at $stage (${error.javaClass.simpleName})")
            finish(session, stage)
        }
    }

    private suspend fun consume(session: Session, display: LiveInputSession.Display, fanout: LiveTouchFanout, activityProbe: LiveActivityProbe) {
        var previous: RawTouchParser.Point? = null
        var gestureEpoch: Long? = null
        try {
            for (event in session.events) {
                if (session.stopped.get()) return
                val service = AccessibilityCoreService.instance ?: error("accessibility")
                val epoch = service.windowEpoch.get()
                val (point, time) = when (event) {
                    is LiveTouchParser.Event.Down -> RawTouchParser.Point(event.x, event.y) to event.timeMs
                    is LiveTouchParser.Event.Move -> RawTouchParser.Point(event.x, event.y) to event.timeMs
                    is LiveTouchParser.Event.Up -> RawTouchParser.Point(event.x, event.y) to event.timeMs
                    LiveTouchParser.Event.Prepared -> error("unexpected preparation")
                    LiveTouchParser.Event.Failure -> error("touch")
                }
                if (event is LiveTouchParser.Event.Down) { check(previous == null); gestureEpoch = epoch }
                else check(previous != null && gestureEpoch == epoch)
                check(service.lastWindowChangeUptimeMs < time && sourceDisplay() == display)
                check(RawTouchWindowSafety.permits(service, session.target, listOfNotNull(previous, point)))
                if (event is LiveTouchParser.Event.Down) {
                    val activity = activityProbe.current() ?: error("primary activity unavailable")
                    check(fanout.checkActivity(activity))
                }
                check(service.windowEpoch.get() == epoch && AccessibilityCoreService.instance === service)
                check(!session.stopped.get() && sourceDisplay() == display)
                if (event is LiveTouchParser.Event.Down) session.touchInProgress = true
                check(fanout.offer(event))
                previous = if (event is LiveTouchParser.Event.Up) null else point
                if (event is LiveTouchParser.Event.Up) { gestureEpoch = null; session.touchInProgress = false }
            }
        } catch (_: CancellationException) {
            throw CancellationException("Live control stopped")
        } catch (_: Exception) { finish(session, "unsafe_or_changed_window") }
    }

    private suspend fun consumeMulti(session: Session, display: LiveInputSession.Display, fanout: LiveMultiTouchFanout, activityProbe: LiveActivityProbe) {
        val timing = LiveMultiTiming()
        try {
            var service: AccessibilityCoreService? = null
            val forward: (LiveMultiPointerTracker.Event) -> Boolean = { event ->
                if (event.action == LiveMultiPointerTracker.Action.MOVE) timing.mark(LiveMultiTiming.Stage.GUARDED_MOVE)
                if (event.action == LiveMultiPointerTracker.Action.DOWN) session.touchInProgress = true
                val accepted = fanout.offer(event)
                if (accepted && event.action == LiveMultiPointerTracker.Action.UP) session.touchInProgress = false
                accepted
            }
            val guard = LiveMultiFrameGuard(
                { points -> timing.measure(LiveMultiTiming.Stage.SOURCE_GUARD) {
                    service?.let { RawTouchWindowSafety.permits(it, session.target, points) } == true
                } },
                { activityProbe.current()?.let { fanout.checkActivity(it) } == true },
                forward
            )
            while (!session.stopped.get()) {
                val received = session.multiEvents.receiveCatching()
                val frameAndEvents = received.getOrNull() ?: return
                val (frame, events) = frameAndEvents
                val currentService = AccessibilityCoreService.instance ?: error("accessibility")
                service = currentService
                val epoch = currentService.windowEpoch.get()
                check(guard.accept(frame, events, epoch, currentService.lastWindowChangeUptimeMs) {
                    !session.stopped.get() && AccessibilityCoreService.instance === currentService &&
                        currentService.windowEpoch.get() == epoch && sourceDisplay() == display
                })
            }
        } catch (_: CancellationException) {
            throw CancellationException("Live control stopped")
        } catch (_: Exception) { finish(session, "unsafe_or_changed_window") } finally { timing.report() }
    }

    private fun finish(session: Session, error: String?) {
        synchronized(lock) {
            if (!session.stopped.compareAndSet(false, true)) return
            if (current === session) mutableState.value = mutableState.value.copy(phase = LiveControlPhase.STOPPING)
        }
        if (error != null) Log.w("LiveControl", "Session stopped: $error")
        session.prepared.cancel()
        scope.launch {
            session.startup?.let { startup -> startup.cancel(); startup.join() }
            val stream: LiveTouchEventStream?
            val fanout: LiveTouchFanout?
            val multiStream: LiveMultiTouchEventStream?
            val multiFanout: LiveMultiTouchFanout?
            val multiIngress: LiveMultiIngress?
            val multiIngressTimer: ScheduledExecutorService?
            val multiPeers: List<LiveMultiInputPeer>
            val peers: List<LiveInputPeer>
            val activityProbe: LiveActivityProbe?
            synchronized(session.lock) { stream = session.stream; fanout = session.fanout; multiStream = session.multiStream; multiFanout = session.multiFanout; multiIngress = session.multiIngress; multiIngressTimer = session.multiIngressTimer; multiPeers = session.multiPeers.toList(); peers = session.peers.toList(); activityProbe = session.activityProbe }
            stream?.close()
            multiStream?.close()
            multiIngressTimer?.shutdownNow()
            multiIngress?.close()
            activityProbe?.close()
            session.events.close()
            session.multiEvents.close()
            session.monitor?.cancel()
            session.consumer?.cancel()
            var released = when {
                multiFanout != null -> if (error == null || !session.armed.get()) multiFanout.stopAndWait(5_000) else multiFanout.cancelAndWait(5_000)
                fanout != null -> if (error == null || !session.armed.get()) fanout.stopAndWait(5_000) else fanout.cancelAndWait(5_000)
                else -> { peers.forEach { it.close() }; multiPeers.forEach { it.close() }; true }
            }
            if (released && session.releaseMarkerWritten && !preferences.edit().remove("release_unconfirmed").commit()) released = false
            synchronized(lock) {
                if (current === session) {
                    current = null
                    gate.finishLiveControl()
                    mutableState.value = LiveControlState(if (error == null && released) LiveControlPhase.STOPPED else LiveControlPhase.FAILED,
                        session.target, session.endpoints.size, error ?: if (released) null else "release_unconfirmed", released)
                }
            }
        }
    }

    private fun launchTarget(session: Session) = synchronized(lock) {
        checkRunning(session)
        check(current === session) { "Session replaced" }
        val intent = context.packageManager.getLaunchIntentForPackage(session.target) ?: error("target_unavailable")
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun checkRunning(session: Session) { if (session.stopped.get()) throw CancellationException("Session stopped") }
    private fun resolveRemote(endpoint: AdbEndpoint): AdbEndpoint {
        val addresses = InetAddress.getAllByName(endpoint.host).distinctBy { it.hostAddress }
        require(addresses.size == 1) { "Ambiguous peer address" }
        val address = addresses.single()
        require(!address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isMulticastAddress) { "Invalid peer address" }
        val local = NetworkInterface.getNetworkInterfaces()?.toList()?.flatMap { it.inetAddresses.toList() }
            ?: error("Local network addresses unavailable")
        require(local.none { it == address }) { "A device cannot mirror to itself" }
        return AdbEndpoint(address.hostAddress ?: error("Peer address unavailable"), endpoint.port)
    }
    private fun activePackage(): String? {
        val root = AccessibilityCoreService.instance?.rootInActiveWindow ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }
    private fun sourceDisplay(): LiveInputSession.Display? {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(display::getRealMetrics)
        return LiveInputSession.Display(metrics.widthPixels, metrics.heightPixels, display.rotation)
    }
}
