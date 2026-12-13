// SPDX-FileCopyrightText: 2026 ARMSX2 Contributors
// SPDX-License-Identifier: GPL-3.0+

package com.armsx2.remoteplay

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import com.armsx2.i18n.I18n
import kr.co.iefriends.pcsx2.NativeApp
import org.json.JSONObject
import org.webrtc.ArmsxVideoEncoderFactory
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private const val TAG = "RemotePlay"
private const val MAX_REMOTE_PLAYERS = 3 // P2, P3, P4 (+ Host as P1 = 4 players)
private const val CONNECT_TIMEOUT_MS = 60_000L
private const val ROUTER_SEARCH_MS = 6_000L
private const val WIFI_ANSWER_TIMEOUT_MS = 30_000L
private const val ASK_TIMEOUT_MS = 60_000L
private const val ASK_TELL_MS = 500L

/**
 * Hosting side with 4-player Multitap support: shares ONE game capture + audio pipeline
 * across up to 3 remote friends (slots 1..4) while Host plays as Player 1 (slot 0).
 */
object RemotePlayHost {
    enum class MultitapPreset(val slots: IntArray, val label: String) {
        PORT1_MULTITAP(intArrayOf(2, 3, 4), "4P Multitap (1-B, 1-C, 1-D)"),
        COOP_AND_TAP(intArrayOf(1, 2, 3), "Port 2 + Tap (2-A, 1-B, 1-C)"),
    }

    data class ConnectedPlayer(
        val id: Int,
        val name: String,
        val slot: Int,
        val playing: Boolean,
        val asking: Boolean,
    )

    sealed interface Status {
        data object Off : Status
        data class Waiting(val address: String?) : Status
        data class Inviting(val code: String? = null, val lobbyCode: String? = null) : Status
        data class Connecting(val viewer: String) : Status
        data class Asking(val viewer: String) : Status
        data class Playing(val viewer: String) : Status
        data class Failed(val message: String) : Status
    }

    class Notice(val name: String, val joined: Boolean)

    private val _status = mutableStateOf<Status>(Status.Off)
    val status: State<Status> get() = _status

    private val _players = mutableStateOf<List<ConnectedPlayer>>(emptyList())
    val players: State<List<ConnectedPlayer>> get() = _players

    private val _multitapPreset = mutableStateOf(MultitapPreset.PORT1_MULTITAP)
    val multitapPreset: State<MultitapPreset> get() = _multitapPreset

    private val _wifiAddress = mutableStateOf<String?>(null)
    val wifiAddress: State<String?> get() = _wifiAddress

    private val _notice = mutableStateOf<Notice?>(null)
    val notice: State<Notice?> get() = _notice

    fun clearNotice(shown: Notice) {
        if (_notice.value === shown) _notice.value = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var server: SignalingServer? = null
    private var advertiser: HostAdvertiser? = null
    private var broadcast: BroadcastPipeline? = null

    private val sessions = mutableListOf<HostSession>()
    private var pendingInvite: HostSession? = null
    private var inviteCode: String? = null
    private var inviteLobbyCode: String? = null
    private val askQueue = ArrayDeque<HostSession>()
    private var nextPlayerId = 1

    private val sessionAddresses = HashMap<HostSession, String>()
    private val declined = HashSet<String>()
    private var openedToAsk = false

    private val gameWatch = object : Runnable {
        override fun run() {
            if (RemotePlayCore.runningGame() == null) {
                stop()
                return
            }
            main.postDelayed(this, 1_000)
        }
    }

    fun startWifi(context: Context) {
        if (server != null) return
        val game = runningGame() ?: return
        val app = context.applicationContext
        appContext = app

        val listener = SignalingServer { socket -> main.post { onWifiViewer(socket) } }
        if (!listener.start()) {
            _status.value = Status.Failed(I18n.get("remoteplay.host.noNetwork"))
            return
        }
        server = listener
        advertiser = HostAdvertiser(app).also { it.register(Build.MODEL, listener.port, game) }
        _wifiAddress.value = address(app, listener.port)
        refreshState()
        watchGame()
    }

    fun createInvite(context: Context) {
        if (pendingInvite != null || sessions.size >= MAX_REMOTE_PLAYERS) return
        val game = runningGame() ?: return
        val app = context.applicationContext
        appContext = app

        val id = nextPlayerId++
        val slot = allocateSlot()
        lateinit var created: HostSession
        val link = LobbyHostLink(
            onCode = { code ->
                main.post {
                    if (pendingInvite === created) {
                        inviteLobbyCode = code
                        refreshState()
                    }
                }
            },
            onFallback = { pasted ->
                main.post {
                    if (pendingInvite === created) {
                        inviteCode = pasted
                        refreshState()
                    }
                }
            },
            onAnswer = { answer ->
                main.post {
                    if (created in sessions) acceptAnswer(created, answer)
                }
            },
            onExpired = {
                main.post {
                    if (created in sessions) sessionEnded(created, I18n.get("remoteplay.invite.expired"))
                }
            },
        )
        created = HostSession(
            id, slot, app, link, game, online = true,
            pipelineProvider = { ensureBroadcast(app) },
            onFinished = { ended, message -> main.post { sessionEnded(ended, message) } },
        )
        sessions.add(created)
        pendingInvite = created
        inviteCode = null
        inviteLobbyCode = null
        refreshState()
        watchGame()
        created.offer()
    }

    fun acceptReply(text: String): Boolean {
        val pending = pendingInvite ?: return false
        val message = RemotePlayProtocol.decodeCode(text) ?: return false
        if (message.optString("t") != "answer") return false
        acceptAnswer(pending, message)
        return true
    }

    private fun acceptAnswer(pending: HostSession, message: JSONObject) {
        if (message.optInt("v") != RemotePlayProtocol.VERSION) {
            sessionEnded(pending, I18n.get("remoteplay.bye.version"))
            return
        }
        pending.onSignal(message)
    }

    fun refuseLocalNetwork() {
        if (server != null || sessions.isNotEmpty()) return
        _status.value = Status.Failed(I18n.get("remoteplay.permission.host"))
    }

    fun setMultitapPreset(preset: MultitapPreset) {
        if (_multitapPreset.value == preset) return
        _multitapPreset.value = preset
        val active = sessions.toList()
        for ((index, session) in active.withIndex()) {
            preset.slots.getOrNull(index)?.let { session.reassignSlot(it) }
        }
        syncRemoteSlots()
        refreshState()
    }

    fun cyclePlayerSlot(playerId: Int) {
        val target = sessions.firstOrNull { it.id == playerId } ?: return
        val order = intArrayOf(2, 3, 4, 1)
        val idx = order.indexOf(target.padSlot).let { if (it < 0) 0 else (it + 1) % order.size }
        val newSlot = order[idx]
        val other = sessions.firstOrNull { it !== target && it.padSlot == newSlot }
        val oldSlot = target.padSlot
        target.reassignSlot(newSlot)
        other?.reassignSlot(oldSlot)
        syncRemoteSlots()
        refreshState()
    }

    fun kickPlayer(playerId: Int) {
        val target = sessions.firstOrNull { it.id == playerId } ?: return
        sessionEnded(target, null)
    }

    fun stop() {
        main.removeCallbacks(gameWatch)
        askQueue.clear()
        val copy = sessions.toList()
        sessions.clear()
        pendingInvite = null
        inviteCode = null
        inviteLobbyCode = null
        sessionAddresses.clear()
        copy.forEach { it.end("stopped") }
        broadcast?.stop(appContext)
        broadcast = null
        RemotePlayCore.hostRemoteSlots(emptySet())
        openedToAsk = false
        stopWifi()
        _players.value = emptyList()
        _status.value = Status.Off
    }

    private fun stopWifi() {
        advertiser?.unregister()
        advertiser = null
        server?.stop()
        server = null
        _wifiAddress.value = null
        declined.clear()
    }

    fun accept() {
        val asking = askQueue.removeFirstOrNull() ?: return
        if (asking in sessions) asking.approve()
        if (askQueue.isEmpty()) closeAskMenu()
        refreshState()
    }

    fun decline() {
        val asking = askQueue.removeFirstOrNull() ?: return
        sessionAddresses[asking]?.let(declined::add)
        asking.decline()
        if (askQueue.isEmpty()) closeAskMenu()
        refreshState()
    }

    internal fun ask(session: HostSession) {
        if (pendingInvite === session) {
            pendingInvite = null
            inviteCode = null
            inviteLobbyCode = null
        }
        if (session !in askQueue) askQueue.addLast(session)
        refreshState()
        if (!com.armsx2.ui.WindowImpl.overlayVisible.value) {
            com.armsx2.ui.InGameOverlay.open()
            openedToAsk = true
        }
    }

    internal fun onSessionStreaming(session: HostSession) {
        if (pendingInvite === session) {
            pendingInvite = null
            inviteCode = null
            inviteLobbyCode = null
        }
        syncRemoteSlots()
        refreshState()
    }

    private fun closeAskMenu() {
        if (!openedToAsk) return
        openedToAsk = false
        if (com.armsx2.ui.WindowImpl.overlayVisible.value) com.armsx2.ui.InGameOverlay.toggle()
    }

    private fun allocateSlot(): Int {
        val used = sessions.map { it.padSlot }.toSet()
        for (s in _multitapPreset.value.slots) if (s !in used) return s
        for (s in intArrayOf(2, 3, 4, 1)) if (s !in used) return s
        return 2
    }

    private fun syncRemoteSlots() {
        val activeSlots = sessions.filter { it.isStreaming }.map { it.padSlot }.toSet()
        RemotePlayCore.hostRemoteSlots(activeSlots)
    }

    private fun ensureBroadcast(context: Context): BroadcastPipeline {
        return broadcast ?: BroadcastPipeline(context).also { broadcast = it }
    }

    private fun runningGame(): String? {
        val game = RemotePlayCore.runningGame()
        if (game == null) _status.value = Status.Failed(I18n.get("remoteplay.host.noGame"))
        return game
    }

    private fun watchGame() {
        main.removeCallbacks(gameWatch)
        main.postDelayed(gameWatch, 1_000)
    }

    private fun address(context: Context, port: Int): String? {
        val ip = localIpv4(context) ?: return null
        return if (port == RemotePlayProtocol.PORT) ip else "$ip:$port"
    }

    private fun onWifiViewer(socket: Socket) {
        val app = appContext
        val game = RemotePlayCore.runningGame()
        val addr = socket.inetAddress?.hostAddress
        val turnedAway = addr != null && addr in declined
        if (sessions.size >= MAX_REMOTE_PLAYERS || server == null || app == null || game == null || turnedAway) {
            val reason = if (turnedAway) "denied" else "busy"
            runCatching { SignalingConnection(socket, {}, {}).also { it.start() }.sendAndClose(RemotePlayRtc.bye(reason)) }
                .onFailure { runCatching { socket.close() } }
            return
        }

        val id = nextPlayerId++
        val slot = allocateSlot()
        lateinit var created: HostSession
        val connection = try {
            SignalingConnection(
                socket,
                onMessage = { message -> main.post { if (created in sessions) created.onSignal(message) } },
                onClosed = { main.post { if (created in sessions) created.linkClosed() } },
            )
        } catch (_: IOException) {
            runCatching { socket.close() }
            return
        }
        created = HostSession(
            id, slot, app, TcpLink(connection), game, online = false,
            pipelineProvider = { ensureBroadcast(app) },
            onFinished = { ended, message -> main.post { sessionEnded(ended, message) } },
        )
        sessions.add(created)
        if (addr != null) sessionAddresses[created] = addr
        refreshState()
        created.expectAnswerWithin(WIFI_ANSWER_TIMEOUT_MS)
        connection.start()
    }

    private fun sessionEnded(ended: HostSession, message: String?) {
        if (ended !in sessions) return
        sessions.remove(ended)
        askQueue.remove(ended)
        sessionAddresses.remove(ended)
        if (pendingInvite === ended) {
            pendingInvite = null
            inviteCode = null
            inviteLobbyCode = null
        }
        if (ended.hadPlayer) _notice.value = Notice("${slotLabel(ended.padSlot)}: ${ended.playerName}", joined = false)
        ended.end("ended")

        if (sessions.none { it.isStreaming }) {
            broadcast?.stop(appContext)
            broadcast = null
        }
        syncRemoteSlots()
        if (askQueue.isEmpty()) openedToAsk = false

        if (message != null && sessions.isEmpty()) {
            _status.value = Status.Failed(message)
            _players.value = emptyList()
            main.removeCallbacks(gameWatch)
            stopWifi()
        } else {
            refreshState()
            if (server == null && sessions.isEmpty()) main.removeCallbacks(gameWatch)
        }
    }

    internal fun refreshState() {
        main.post {
            _players.value = sessions.map {
                ConnectedPlayer(
                    id = it.id,
                    name = it.playerName,
                    slot = it.padSlot,
                    playing = it.isStreaming,
                    asking = it === askQueue.firstOrNull(),
                )
            }
            val listener = server
            val asking = askQueue.firstOrNull()
            val playing = sessions.filter { it.isStreaming }
            _status.value = when {
                asking != null -> Status.Asking("${asking.playerName} (${slotLabel(asking.padSlot)})")
                pendingInvite != null -> Status.Inviting(inviteCode, inviteLobbyCode)
                playing.isNotEmpty() -> Status.Playing(playing.joinToString(", ") { "${slotLabel(it.padSlot)}: ${it.playerName}" })
                sessions.isNotEmpty() -> Status.Connecting(sessions.first().playerName)
                listener != null -> Status.Waiting(appContext?.let { address(it, listener.port) })
                else -> Status.Off
            }
        }
    }

    internal fun announce(notice: Notice) {
        main.post { _notice.value = notice }
    }

    internal fun slotLabel(slot: Int): String = when (slot) {
        0 -> "1-A"
        1 -> "2-A"
        2 -> "1-B"
        3 -> "1-C"
        4 -> "1-D"
        else -> "Slot ${slot + 1}"
    }
}

internal class StreamTarget(
    val lock: Any = Any(),
    @Volatile var active: Boolean = true,
    val observer: CapturerObserver,
    @Volatile var audioChannel: DataChannel? = null,
    @Volatile var opusAudio: Boolean = false,
)

/**
 * Single host-side video/audio capture loop fanned out to all active remote players.
 */
internal class BroadcastPipeline(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val targets = CopyOnWriteArrayList<StreamTarget>()
    private val wifi = RemotePlayWifi(context)
    private var wifiHeld = false

    @Volatile private var running = false
    @Volatile private var frames: RemotePlayFrames? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    private val peakHandGapMs = AtomicInteger()
    @Volatile private var framesHanded = 0
    private var lastHanded = -1
    private var lastCore: IntArray? = null
    private var lastEncoder: IntArray? = null

    private val hostStatsTick = object : Runnable {
        override fun run() {
            if (!running) return
            sendSharedStats()
            main.postDelayed(this, 1_000)
        }
    }

    fun attach(target: StreamTarget, textureInput: Boolean): Boolean {
        if (!running) {
            if (!NativeApp.remotePlayStart(RemotePlayProtocol.MAX_WIDTH, RemotePlayProtocol.MAX_HEIGHT)) {
                return false
            }
            running = true
            if (!wifiHeld) {
                wifi.hold()
                wifiHeld = true
            }
            videoThread = thread(name = "rp-video") {
                val pipeline = RemotePlayFrames(textureInput)
                frames = pipeline
                videoLoop(pipeline)
            }
            audioThread = thread(name = "rp-audio") { audioLoop() }
            main.postDelayed(hostStatsTick, 1_000)
        }
        target.observer.onCapturerStarted(true)
        targets.add(target)
        return true
    }

    fun detach(target: StreamTarget) {
        synchronized(target.lock) {
            target.active = false
        }
        targets.remove(target)
        runCatching { target.observer.onCapturerStopped() }
    }

    fun stop(appContext: Context?) {
        main.removeCallbacks(hostStatsTick)
        for (target in targets) {
            synchronized(target.lock) { target.active = false }
            runCatching { target.observer.onCapturerStopped() }
        }
        targets.clear()
        val wasRunning = running
        running = false
        if (wasRunning) NativeApp.remotePlayStop()
        if (wifiHeld) {
            wifi.release()
            wifiHeld = false
        }
        val vt = videoThread
        val at = audioThread
        videoThread = null
        audioThread = null
        thread(name = "rp-bcast-end", isDaemon = true) {
            vt?.join()
            at?.join()
            frames?.release()
            frames = null
        }
    }

    private fun videoLoop(pipeline: RemotePlayFrames) {
        var lastHandedAt = 0L
        while (running) {
            when (val next = pipeline.poll(50)) {
                is RemotePlayFrames.Poll.Frame -> {
                    for (target in targets) {
                        synchronized(target.lock) {
                            if (target.active) target.observer.onFrameCaptured(next.frame)
                        }
                    }
                    framesHanded++
                    next.frame.release()
                    val now = SystemClock.elapsedRealtime()
                    if (lastHandedAt != 0L) peakHandGapMs.accumulateAndGet((now - lastHandedAt).toInt()) { a, b -> maxOf(a, b) }
                    lastHandedAt = now
                }
                RemotePlayFrames.Poll.Stopped -> break
                RemotePlayFrames.Poll.Timeout -> Unit
            }
        }
    }

    private fun audioLoop() {
        val pcm = ByteBuffer.allocateDirect(RemotePlayProtocol.AUDIO_CHUNK_FRAMES * 4).order(ByteOrder.LITTLE_ENDIAN)
        var encoder: OpusEncoder? = null
        var rawSeq = 0
        var opusSeq = 0
        var previous: ByteArray? = null
        try {
            while (running) {
                val framesCount = NativeApp.remotePlayPollAudio(pcm, RemotePlayProtocol.AUDIO_CHUNK_FRAMES, 50)
                if (framesCount < 0) break
                if (framesCount == 0) continue

                val snapshot = targets.toTypedArray()
                if (snapshot.isEmpty()) continue

                val needRaw = snapshot.any { it.active && !it.opusAudio }
                val needOpus = snapshot.any { it.active && it.opusAudio }

                if (needRaw) {
                    val rawBuf = RemotePlayProtocol.encodeAudio(rawSeq++, pcm, framesCount)
                    for (t in snapshot) {
                        if (!t.active || t.opusAudio) continue
                        val ch = t.audioChannel ?: continue
                        if (ch.state() == DataChannel.State.OPEN && ch.bufferedAmount() <= 64 * 1024) {
                            ch.send(DataChannel.Buffer(rawBuf.duplicate(), true))
                        }
                    }
                }

                if (needOpus) {
                    if (encoder == null) encoder = OpusEncoder.create()
                    val opus = encoder
                    if (opus == null) {
                        val fallbackBuf = RemotePlayProtocol.encodeAudio(rawSeq++, pcm, framesCount)
                        for (t in snapshot) {
                            if (!t.active || !t.opusAudio) continue
                            val ch = t.audioChannel ?: continue
                            if (ch.state() == DataChannel.State.OPEN && ch.bufferedAmount() <= 64 * 1024) {
                                ch.send(DataChannel.Buffer(fallbackBuf.duplicate(), true))
                            }
                        }
                    } else {
                        try {
                            opus.encode(pcm, framesCount) { packet ->
                                val opusBuf = RemotePlayProtocol.encodeOpus(opusSeq++, packet, previous)
                                for (t in snapshot) {
                                    if (!t.active || !t.opusAudio) continue
                                    val ch = t.audioChannel ?: continue
                                    if (ch.state() == DataChannel.State.OPEN && ch.bufferedAmount() <= 64 * 1024) {
                                        ch.send(DataChannel.Buffer(opusBuf.duplicate(), true))
                                    }
                                }
                                previous = packet
                            }
                        } catch (e: RuntimeException) {
                            Log.w(TAG, "Opus encoder failed, falling back to uncompressed", e)
                            opus.release()
                            encoder = null
                        }
                    }
                }
            }
        } finally {
            encoder?.release()
        }
    }

    private fun sendSharedStats() {
        val core = IntArray(4)
        if (!NativeApp.remotePlayCounters(core)) return
        val encoder = ArmsxVideoEncoderFactory.encoderCounters()
        val peaks = ArmsxVideoEncoderFactory.takeEncoderPeaks()
        val handed = framesHanded
        val previousCore = lastCore
        val previousEncoder = lastEncoder
        val previousHanded = lastHanded
        lastCore = core
        lastEncoder = encoder
        lastHanded = handed
        if (previousCore == null || previousEncoder == null || previousHanded < 0) return

        fun coreDelta(index: Int) = core[index] - previousCore[index]
        fun encoderDelta(index: Int) = encoder[index] - previousEncoder[index]
        val link = WifiLink.read(context)
        val stats = RemotePlayProtocol.HostStats(
            gameFps = coreDelta(0),
            capturedFps = coreDelta(2),
            encodedFps = encoderDelta(1),
            droppedGpu = coreDelta(1),
            droppedLate = coreDelta(3),
            droppedEncoder = encoderDelta(2),
            droppedWebrtc = (handed - previousHanded - encoderDelta(0) - encoderDelta(2)).coerceAtLeast(0),
            peakEncodeMs = peaks[0],
            peakFrameKb = (peaks[1] + 1023) / 1024,
            encoder = ArmsxVideoEncoderFactory.encoderName(),
            wifiMhz = link?.frequencyMhz ?: 0,
            wifiTxMbps = link?.txMbps ?: 0,
            wifiRxMbps = link?.rxMbps ?: 0,
            wifiRssi = link?.rssiDbm ?: 0,
            captureGapMs = peakHandGapMs.getAndSet(0),
        )
        val pkt = RemotePlayProtocol.encodeHostStats(stats)
        for (target in targets) {
            val ch = target.audioChannel ?: continue
            if (target.active && ch.state() == DataChannel.State.OPEN) {
                ch.send(DataChannel.Buffer(pkt.duplicate(), true))
            }
        }
    }
}

internal class HostSession(
    val id: Int,
    @Volatile var padSlot: Int,
    private val context: Context,
    private val link: SignalLink,
    private val game: String,
    private val online: Boolean,
    private val pipelineProvider: () -> BroadcastPipeline,
    private val onFinished: (HostSession, String?) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val bitrate = if (online) RemotePlayProtocol.ONLINE_BITRATE else RemotePlayProtocol.WIFI_BITRATE

    @Volatile private var opusAudio = false
    private var viewer = "?"
    private val partyId = "rp-" + java.util.UUID.randomUUID()

    val playerName: String get() = viewer
    var hadPlayer = false
        private set
    val isStreaming: Boolean get() = streaming

    private var rtc: RemotePlayRtc.Factory? = null
    private var peer: PeerConnection? = null
    private var gather: GatherWait? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var inputChannel: DataChannel? = null
    @Volatile private var audioChannel: DataChannel? = null
    private var streamTarget: StreamTarget? = null
    private var attachedPipeline: BroadcastPipeline? = null

    @Volatile private var streaming = false
    private var offered = false
    private var answered = false
    private var connectedOnce = false
    @Volatile private var ended = false
    private var qos = false

    private val inputThread = HandlerThread("rp-input-$id", Process.THREAD_PRIORITY_AUDIO).apply { start() }
    private val input = Handler(inputThread.looper)
    private val upnp = if (online) RemotePlayUpnp() else null

    private var appliedPad = RemotePlayProtocol.PadState()
    private var lastPadSeq = 0
    private var hasPadSeq = false
    private var lastPadAt = 0L

    private val padWatch = object : Runnable {
        override fun run() {
            if (ended) return
            if (SystemClock.uptimeMillis() - lastPadAt > 1_000) applyPad(RemotePlayProtocol.PadState())
            input.postDelayed(this, 250)
        }
    }

    private val connectTimeout = Runnable {
        if (!connectedOnce) {
            rpLog("host[$id]: no connection ${CONNECT_TIMEOUT_MS / 1000} s after answer")
            finish(I18n.get("remoteplay.timeout.host"))
        }
    }

    private val answerTimeout = Runnable {
        if (!answered && !ended) finish(null)
    }

    fun expectAnswerWithin(ms: Long) {
        main.removeCallbacks(answerTimeout)
        main.postDelayed(answerTimeout, ms)
    }

    fun reassignSlot(newSlot: Int) {
        input.post {
            applyPad(RemotePlayProtocol.PadState())
            padSlot = newSlot
        }
    }

    private var asking = false
    private var approved = false
    private var byeReason: String? = null

    private val askTimeout = Runnable {
        if (asking && !ended) {
            byeReason = "noanswer"
            finish(null)
        }
    }

    private val askTell = object : Runnable {
        override fun run() {
            if (!asking || ended) return
            audioChannel?.takeIf { it.state() == DataChannel.State.OPEN }
                ?.send(DataChannel.Buffer(RemotePlayProtocol.encodeWaiting(), true))
            main.postDelayed(this, ASK_TELL_MS)
        }
    }

    private fun ask() {
        if (asking || approved || ended) return
        asking = true
        RemotePlayHost.ask(this)
        main.post(askTell)
        main.postDelayed(askTimeout, ASK_TIMEOUT_MS)
    }

    fun approve() {
        if (!asking || ended) return
        asking = false
        approved = true
        main.removeCallbacks(askTell)
        main.removeCallbacks(askTimeout)
        startStreaming()
    }

    fun decline() {
        if (ended) return
        asking = false
        byeReason = "denied"
        finish(null)
    }

    private var rumbleSent = -1
    private var rumbleSentAt = 0L
    private var rumbleSeq = 0
    private val rumbleTick = object : Runnable {
        override fun run() {
            if (ended || !streaming) return
            val paused = RemotePlayCore.isPaused()
            val packed = RemotePlayCore.remoteRumble(padSlot) or (if (paused) 1 shl 16 else 0)
            val now = SystemClock.uptimeMillis()
            val channel = audioChannel
            if ((packed != rumbleSent || now - rumbleSentAt >= 200) && channel?.state() == DataChannel.State.OPEN) {
                val packet = RemotePlayProtocol.encodeRumble(rumbleSeq++, (packed shr 8) and 0xff, packed and 0xff, paused)
                channel.send(DataChannel.Buffer(packet, true))
                rumbleSent = packed
                rumbleSentAt = now
            }
            main.postDelayed(this, 30)
        }
    }

    fun onSignal(message: JSONObject) {
        if (ended) return
        when (message.optString("t")) {
            "hello" -> {
                if (message.optInt("v") != RemotePlayProtocol.VERSION) {
                    link.close(RemotePlayRtc.bye("version"))
                    finish(null)
                    return
                }
                viewer = message.optString("name").ifBlank { "?" }.take(40)
                qos = message.optBoolean("qos")
                RemotePlayHost.refreshState()
                offer()
            }
            "answer" -> {
                val pc = peer ?: return
                if (answered) return
                answered = true
                viewer = message.optString("name").ifBlank { viewer }.take(40)
                opusAudio = online && message.optString("audio") == "opus"
                streamTarget?.opusAudio = opusAudio
                RemotePlayHost.refreshState()
                pc.setRemoteDescription(
                    SdpAdapter { error -> fail("answer: $error") },
                    SessionDescription(SessionDescription.Type.ANSWER, message.optString("sdp")),
                )
                main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
            }
            "bye" -> finish(null)
        }
    }

    fun linkClosed() {
        if (!connectedOnce) finish(null)
    }

    fun offer() {
        if (offered || ended) return
        offered = true

        upnp?.start()
        val created = RemotePlayRtc.createFactory(context).also { rtc = it }
        val factory = created.factory
        val wait = GatherWait(main, 4_000) {
            val description = peer?.localDescription ?: return@GatherWait
            val send = { sdp: String ->
                link.send(
                    RemotePlayRtc.sdpMessage("offer", sdp)
                        .put("v", RemotePlayProtocol.VERSION)
                        .put("at", System.currentTimeMillis())
                        .put("game", game.take(80))
                        .put("serial", RemotePlayCore.runningSerial())
                        .put("party", partyId)
                        .put("host", Build.MODEL),
                )
            }
            val router = upnp
            if (router == null) {
                send(description.description)
            } else {
                thread(name = "rp-upnp-offer", isDaemon = true) {
                    val sdp = router.addCandidates(description.description, ROUTER_SEARCH_MS)
                    main.post { if (!ended) send(sdp) }
                }
            }
        }
        gather = wait

        val pc = factory.createPeerConnection(RemotePlayRtc.configuration(dscp = qos), object : PeerObserverAdapter() {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) wait.gatheringComplete()
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                main.post { onConnectionState(newState) }
            }
        })
        if (pc == null) {
            fail("no peer connection")
            return
        }
        peer = pc
        pc.setBitrate(bitrate.min, bitrate.start, bitrate.max)

        val source = factory.createVideoSource(false).also { videoSource = it }
        val track = factory.createVideoTrack("game", source).also { videoTrack = it }
        val transceiver = pc.addTransceiver(
            track,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("armsx2")),
        )
        RemotePlayRtc.restrictCodecs(factory, transceiver)

        fun lossy() = DataChannel.Init().apply {
            ordered = false
            maxRetransmits = 0
        }
        inputChannel = pc.createDataChannel(RemotePlayProtocol.CHANNEL_INPUT, lossy())?.also { channel ->
            channel.registerObserver(MessageObserver { buffer -> onInputPacket(buffer.data) })
        }
        audioChannel = pc.createDataChannel(RemotePlayProtocol.CHANNEL_AUDIO, lossy())

        pc.createOffer(object : SdpAdapter({ error -> fail("offer: $error") }) {
            override fun onCreateSuccess(description: SessionDescription) {
                pc.setLocalDescription(object : SdpAdapter({ error -> fail("local: $error") }) {
                    override fun onSetSuccess() = wait.localDescriptionSet()
                }, description)
            }
        }, MediaConstraints())
    }

    private fun onConnectionState(state: PeerConnection.PeerConnectionState) {
        if (ended) return
        when (state) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                connectedOnce = true
                main.removeCallbacks(connectTimeout)
                if (approved) startStreaming() else ask()
            }
            PeerConnection.PeerConnectionState.FAILED -> if (connectedOnce) finish(null)
            PeerConnection.PeerConnectionState.CLOSED -> finish(null)
            else -> Unit
        }
    }

    private fun startStreaming() {
        if (streaming || ended) return
        val pc = peer ?: return
        val source = videoSource ?: return
        val target = StreamTarget(
            observer = source.capturerObserver,
            audioChannel = audioChannel,
            opusAudio = opusAudio,
        )
        val pipeline = pipelineProvider()
        if (!pipeline.attach(target, rtc?.textureInput == true)) {
            fail("capture did not start")
            return
        }
        streamTarget = target
        attachedPipeline = pipeline
        streaming = true

        pc.senders.firstOrNull { it.track()?.kind() == "video" }?.let { sender ->
            val parameters = sender.parameters
            parameters.degradationPreference = RtpParameters.DegradationPreference.DISABLED
            parameters.encodings.forEach {
                it.maxBitrateBps = bitrate.max
                it.maxFramerate = 60
            }
            sender.setParameters(parameters)
        }

        hadPlayer = true
        RemotePlayHost.onSessionStreaming(this)
        RemotePlayHost.announce(RemotePlayHost.Notice("${RemotePlayHost.slotLabel(padSlot)}: $viewer", joined = true))
        input.post { lastPadAt = SystemClock.uptimeMillis() }
        input.postDelayed(padWatch, 250)
        main.post(rumbleTick)
        RemotePlayRtc.prioritizeStreamThreads()
    }

    private fun onInputPacket(data: ByteBuffer) {
        if (RemotePlayProtocol.isBye(data)) {
            main.post { finish(null) }
            return
        }
        val (seq, pad) = RemotePlayProtocol.decodePad(data) ?: return
        input.post {
            if (ended || !streaming) return@post
            if (hasPadSeq && seq - lastPadSeq <= 0) return@post
            hasPadSeq = true
            lastPadSeq = seq
            lastPadAt = SystemClock.uptimeMillis()
            applyPad(pad)
        }
    }

    private fun applyPad(pad: RemotePlayProtocol.PadState) {
        val old = appliedPad
        if (pad == old) return
        val port = padSlot
        val changed = pad.buttons xor old.buttons
        for (bit in RemotePlayProtocol.PAD_KEYCODES.indices) {
            val mask = 1 shl bit
            if (changed and mask != 0) {
                RemotePlayCore.setPadButton(port, RemotePlayProtocol.PAD_KEYCODES[bit], 0, pad.buttons and mask != 0)
            }
        }
        if (pad.l2 != old.l2) RemotePlayCore.setPadButton(port, KeyEvent.KEYCODE_BUTTON_L2, pad.l2 * 32767 / 255, pad.l2 > 0)
        if (pad.r2 != old.r2) RemotePlayCore.setPadButton(port, KeyEvent.KEYCODE_BUTTON_R2, pad.r2 * 32767 / 255, pad.r2 > 0)
        if (pad.lx != old.lx || pad.ly != old.ly) RemotePlayCore.setStick(port, true, pad.lx, pad.ly)
        if (pad.rx != old.rx || pad.ry != old.ry) RemotePlayCore.setStick(port, false, pad.rx, pad.ry)
        appliedPad = pad
    }

    private fun fail(reason: String) {
        Log.w(TAG, "host[$id] failed: $reason")
        main.post { finish(I18n.get("remoteplay.host.failed")) }
    }

    private fun finish(message: String?) {
        if (ended) return
        onFinished(this, message)
    }

    fun end(reason: String) {
        if (ended) return
        ended = true
        input.removeCallbacksAndMessages(null)
        main.removeCallbacks(connectTimeout)
        main.removeCallbacks(answerTimeout)
        main.removeCallbacks(rumbleTick)
        main.removeCallbacks(askTell)
        main.removeCallbacks(askTimeout)
        asking = false
        gather?.cancel()

        streaming = false
        streamTarget?.let { attachedPipeline?.detach(it) }
        streamTarget = null
        attachedPipeline = null
        inputThread.quitSafely()
        upnp?.close()

        val why = byeReason ?: reason
        audioChannel?.takeIf { it.state() == DataChannel.State.OPEN }?.let { channel ->
            val bye = RemotePlayProtocol.byeCode(why)
            repeat(3) { channel.send(DataChannel.Buffer(RemotePlayProtocol.encodeBye(bye), true)) }
        }
        link.close(RemotePlayRtc.bye(why))

        val pc = peer
        val inputCh = inputChannel
        val audioCh = audioChannel
        val track = videoTrack
        val source = videoSource
        val factory = rtc
        peer = null
        audioChannel = null
        inputChannel = null
        videoTrack = null
        videoSource = null
        rtc = null

        thread(name = "rp-end-$id", isDaemon = true) {
            runCatching { inputThread.join(200) }
            applyPad(RemotePlayProtocol.PadState())
            runCatching { pc?.close() }
            runCatching { inputCh?.unregisterObserver() }
            runCatching { inputCh?.dispose() }
            runCatching { audioCh?.dispose() }
            runCatching { pc?.dispose() }
            runCatching { track?.dispose() }
            runCatching { source?.dispose() }
            runCatching { factory?.dispose() }
        }
    }
}
