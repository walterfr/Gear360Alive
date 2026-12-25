package com.simoneluconi.revive360.link

import android.content.Context
import android.net.Network
import com.simoneluconi.revive360.EventLog
import com.simoneluconi.revive360.media.MediaSaver
import com.simoneluconi.revive360.media.PhoneItem
import com.simoneluconi.revive360.media.PhoneMedia
import com.simoneluconi.revive360.protocol.Connector
import com.simoneluconi.revive360.protocol.FileKind
import com.simoneluconi.revive360.protocol.OscClient
import com.simoneluconi.revive360.protocol.OscStatus
import com.simoneluconi.revive360.protocol.StockClient
import com.simoneluconi.revive360.protocol.StockMediaItem
import com.simoneluconi.revive360.protocol.StockStatus
import com.simoneluconi.revive360.settings.AppSettings
import com.simoneluconi.revive360.ui.Features
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

enum class StockMode {
    IOS,
    OSC
}

sealed interface WifiLayerState {
    data object Disconnected : WifiLayerState
    data object Connecting : WifiLayerState
    data class Connected(val host: String, val frequencyMhz: Int = 0, val linkMbps: Int = 0) : WifiLayerState
    data class Lost(val atMillis: Long = System.currentTimeMillis()) : WifiLayerState
    data class Unavailable(val atMillis: Long = System.currentTimeMillis()) : WifiLayerState
}

sealed interface CameraHealthState {
    data object Unknown : CameraHealthState
    data class HealthyIos(val status: StockStatus, val atMillis: Long = System.currentTimeMillis()) : CameraHealthState
    data class HealthyOsc(val status: OscStatus, val atMillis: Long = System.currentTimeMillis()) : CameraHealthState
    data class Unresponsive(val lastError: String?, val atMillis: Long = System.currentTimeMillis()) : CameraHealthState
}

sealed interface SessionLayerState {
    data object Idle : SessionLayerState
    data object LivePreview : SessionLayerState
    data object CapturingPhoto : SessionLayerState
    data object MediaLibrary : SessionLayerState
}

data class StockCameraState(
    val mode: StockMode = StockMode.IOS,
    val wifi: WifiLayerState = WifiLayerState.Disconnected,
    val connectedAtMillis: Long? = null,
    val health: CameraHealthState = CameraHealthState.Unknown,
    val session: SessionLayerState = SessionLayerState.Idle,
    val lastDropReason: String? = null,
    /** The camera's files while its gallery is open; null when it is closed. */
    val media: List<StockMediaItem>? = null,
    val mediaLoading: Boolean = false,
    /** The title of the file being downloaded */
    val downloading: String? = null,
    val lastDownloaded: String? = null,
    val mediaError: String? = null,
    /** [PhoneItem.savedKey]s of the files already on the phone, read when the gallery opens */
    val saved: Set<String> = emptySet(),
)

/**
 * Single controller for cameras running stock firmware (SM-R210 / SM-C200).
 * Lives outside Compose UI lifecycle to preserve network link and session states.
 */
class StockCameraController(
    context: Context,
    private val settings: AppSettings,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {
    private val appContext = context.applicationContext
    private val network = CameraNetwork(appContext)

    private val _state = MutableStateFlow(StockCameraState())
    val state: StateFlow<StockCameraState> = _state.asStateFlow()

    private var pollJob: Job? = null
    private var activeNetwork: Network? = null
    private var releaseJob: Job? = null
    private var renewJob: Job? = null

    /**
     * The camera's event subscription for as long as the link is up ("Connect to iOS" only): renewed,
     * never ended with UNSUBSCRIBE, which turns the camera's Wi-Fi off (docs/PLANO.md, section 13).
     */
    @Volatile var cameraSession: StockClient.Session? = null
        private set
    /** Changes whenever the gallery is dismissed: a listing still on its way is then not shown. */
    private val mediaRequest = AtomicInteger()
    /** One request to the camera's media server at a time: thumbnails, downloads and the session's end. */
    private val mediaLane = Mutex()
    private val thumbnails = ConcurrentHashMap<String, ByteArray>()
    /** The titles of the camera's last listing: a file outside them is new. */
    @Volatile private var listedTitles: Set<String> = emptySet()

    var stockClient: StockClient? = null
        private set
    var oscClient: OscClient? = null
        private set

    private fun setupClients(network: Network?, host: String, mode: StockMode) {
        if (network != null) activeNetwork = network
        val net = activeNetwork ?: return
        val connector = Connector { url -> net.openConnection(url) as HttpURLConnection }
        closeCameraSession()
        if (mode == StockMode.OSC) {
            oscClient = OscClient(host, connector = connector)
            stockClient = null
        } else {
            val client = StockClient(
                host,
                connector,
                openSocket = { net.socketFactory.createSocket() }
            )
            stockClient = client
            oscClient = null
            openCameraSession(client)
        }
    }

    /** Subscribes once for the whole link, then renews; a failed renewal subscribes again. */
    private fun openCameraSession(client: StockClient) {
        scope.launch {
            try {
                lateinit var session: StockClient.Session
                session = withContext(Dispatchers.IO) { client.openSession { onCaptureRequest(client, session) } }
                if (stockClient !== client) {
                    // The link changed meanwhile: not kept, and not UNSUBSCRIBEd either
                    session.close()
                    return@launch
                }
                cameraSession = session
                EventLog.log("Stock session: subscribed")
                renewJob?.cancel()
                renewJob = scope.launch {
                    while (isActive) {
                        delay(StockClient.RENEW_EVERY_MS)
                        try {
                            withContext(Dispatchers.IO) { session.renew() }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            EventLog.log("Stock session: renewal failed (${e.message}), subscribing again")
                            if (cameraSession === session && stockClient === client) {
                                closeCameraSession()
                                openCameraSession(client)
                            }
                            return@launch
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                EventLog.log("Stock session: subscription failed (${e.message})")
            }
        }
    }

    /** Stops renewing and answering events. No UNSUBSCRIBE: the camera lets it lapse, its Wi-Fi stays on. */
    private fun closeCameraSession() {
        renewJob?.cancel()
        renewJob = null
        cameraSession?.close()
        cameraSession = null
    }

    fun setMode(mode: StockMode) {
        if (_state.value.mode == mode) return
        closeMedia()
        _state.update { it.copy(mode = mode, health = CameraHealthState.Unknown) }
        val currentWifi = _state.value.wifi
        if (currentWifi is WifiLayerState.Connected) {
            setupClients(null, currentWifi.host, mode)
            startPolling()
        }
    }

    fun connect() {
        val currentMode = _state.value.mode
        val activeCode = if (currentMode == StockMode.OSC) {
            settings.oscPassphrase.orEmpty()
        } else {
            settings.stockPassphrase.orEmpty()
        }
        val activeSsid = settings.stockSsid(currentMode.name)
        val activeBssid = settings.stockBssid(currentMode.name)

        disconnectInternal(keepMode = true)
        _state.update {
            it.copy(
                wifi = WifiLayerState.Connecting,
                health = CameraHealthState.Unknown,
                session = SessionLayerState.Idle
            )
        }

        network.requestStock(activeCode, activeSsid, activeBssid, object : CameraNetwork.Listener {
            override fun onAvailable(network: Network, host: String) {
                activeNetwork = network
                _state.update {
                    it.copy(
                        wifi = WifiLayerState.Connected(host = host),
                        connectedAtMillis = System.currentTimeMillis(),
                        health = CameraHealthState.Unknown,
                        lastDropReason = null
                    )
                }
                // Detect which service is actually answering on the camera
                detectAndApplyCameraMode(network, host)
            }

            override fun onSsid(ssid: String, bssid: String?) {
                val detectedMode = if (ssid.endsWith(OSC_SUFFIX, ignoreCase = true)) StockMode.OSC else StockMode.IOS
                if (ssid.startsWith(StockClient.SSID_PREFIX) &&
                    (settings.stockSsid(detectedMode.name) != ssid || settings.stockBssid(detectedMode.name) != bssid)
                ) {
                    settings.setStockNetwork(detectedMode.name, ssid, bssid)
                    EventLog.log("StockCameraController: saved the $detectedMode network (BSSID ${if (bssid != null) "known" else "hidden"})")
                }
                if (_state.value.mode != detectedMode) {
                    EventLog.log("StockCameraController: detected $detectedMode from SSID $ssid")
                    setMode(detectedMode)
                }
            }

            override fun onLost() {
                val now = System.currentTimeMillis()
                EventLog.log("StockCameraController: Wi-Fi onLost at $now")
                stopPolling()
                closeCameraSession()
                abandonMedia()
                stockClient = null
                oscClient = null
                activeNetwork = null
                _state.update {
                    it.copy(
                        wifi = WifiLayerState.Lost(now),
                        connectedAtMillis = null,
                        lastDropReason = "Wi-Fi connection lost"
                    )
                }
            }

            override fun onUnavailable() {
                val now = System.currentTimeMillis()
                EventLog.log("StockCameraController: Wi-Fi onUnavailable at $now")
                stopPolling()
                closeCameraSession()
                abandonMedia()
                stockClient = null
                oscClient = null
                activeNetwork = null
                _state.update {
                    it.copy(
                        wifi = WifiLayerState.Unavailable(now),
                        connectedAtMillis = null,
                        lastDropReason = "Wi-Fi unavailable or canceled"
                    )
                }
            }

            override fun onLink(frequencyMhz: Int, linkMbps: Int) {
                _state.update { current ->
                    val wifi = current.wifi
                    if (wifi is WifiLayerState.Connected) {
                        current.copy(wifi = wifi.copy(frequencyMhz = frequencyMhz, linkMbps = linkMbps))
                    } else {
                        current
                    }
                }
            }
        })
    }

    /**
     * Inspects camera ports directly (port 80 for OSC vs port 7676 for iOS UPnP/SOAP)
     * so that the app instantly knows whether the camera is in Street View or Connect to iOS mode,
     * even if Android didn't reveal the SSID name.
     */
    private fun detectAndApplyCameraMode(network: Network, host: String) {
        scope.launch(Dispatchers.IO) {
            val isOscOpen = testPort(network, host, 80, timeoutMs = 700)
            val isSoapOpen = testPort(network, host, 7676, timeoutMs = 700)
            val detected = when {
                isOscOpen && !isSoapOpen -> StockMode.OSC
                isSoapOpen && !isOscOpen -> StockMode.IOS
                else -> _state.value.mode
            }
            EventLog.log("StockCameraController: Port probe (80=$isOscOpen, 7676=$isSoapOpen) -> mode=$detected")
            withContext(Dispatchers.Main) {
                if (_state.value.mode != detected) {
                    _state.update { it.copy(mode = detected) }
                }
                setupClients(network, host, detected)
                startPolling()
            }
        }
    }

    private fun testPort(network: Network, host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            val socket = network.socketFactory.createSocket()
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.close()
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Leaves the camera's Wi-Fi. The camera then turns its "Connect to iOS" off: its menu starts it again.
     */
    fun disconnect() {
        disconnectInternal(keepMode = false)
    }

    private fun disconnectInternal(keepMode: Boolean) {
        stopPolling()
        closeCameraSession()
        abandonMedia()
        activeNetwork = null
        network.release()
        stockClient = null
        oscClient = null
        _state.update {
            it.copy(
                wifi = WifiLayerState.Disconnected,
                connectedAtMillis = null,
                health = CameraHealthState.Unknown,
                session = SessionLayerState.Idle
            )
        }
    }

    // ---- the camera's gallery (Media List mode) ----

    /** Lists the camera's files, inside the link's session. Only from idle. */
    fun openMedia() {
        val client = stockClient ?: return
        val session = cameraSession
        if (session == null) {
            _state.update { it.copy(mediaError = "the camera session is not ready yet") }
            return
        }
        val current = _state.value
        if (current.session !is SessionLayerState.Idle || current.mediaLoading) return
        setSessionState(SessionLayerState.MediaLibrary)
        _state.update { it.copy(mediaLoading = true, mediaError = null, lastDownloaded = null) }
        val request = mediaRequest.incrementAndGet()
        scope.launch {
            try {
                val items = mediaLane.withLock { withContext(Dispatchers.IO) { client.browseMedia(session) } }
                if (request != mediaRequest.get() || stockClient !== client) {
                    // Dismissed while listing (screen left, mode changed, link gone): not shown
                    EventLog.log("Stock gallery: dismissed while listing")
                    endListing()
                    return@launch
                }
                val saved = withContext(Dispatchers.IO) {
                    runCatching { PhoneMedia.list(appContext).map { PhoneItem.savedKey(it.name) }.toSet() }
                        .getOrDefault(emptySet())
                }
                listedTitles = items.map { it.title }.toSet()
                _state.update { it.copy(media = items, mediaLoading = false, saved = saved) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                EventLog.log("Stock gallery failed: ${e.message}")
                if (request == mediaRequest.get()) {
                    _state.update { it.copy(mediaLoading = false, mediaError = e.message ?: e.javaClass.simpleName) }
                }
                endListing()
            }
        }
    }

    /** Out of the gallery state after a listing that showed nothing. */
    private fun endListing() {
        if (_state.value.session is SessionLayerState.MediaLibrary) setSessionState(SessionLayerState.Idle)
    }

    /**
     * Closes the gallery on the phone. The camera stays in Media List mode, in the same session: opening
     * it again only lists. A download in progress finishes.
     */
    fun closeMedia() {
        takeMedia()
        endListing()
    }

    /** Saves one of the camera's files to the phone. One at a time, and never a file already there. */
    fun download(item: StockMediaItem) {
        val client = stockClient ?: return
        val current = _state.value
        if (current.media == null || current.downloading != null || PhoneItem.savedKey(item.title) in current.saved) return
        scope.launch { saveToPhone(client, item) }
    }

    /** Downloads [item] into the phone's gallery folder, reporting progress and errors in the state. */
    private suspend fun saveToPhone(client: StockClient, item: StockMediaItem) {
        _state.update { it.copy(downloading = item.title, mediaError = null, lastDownloaded = null) }
        // Not the file's own name: that text comes from the camera
        val tmp = File(appContext.cacheDir, "stock_dl_${System.nanoTime()}")
        var downloadedBytes = 0L
        var downloadMs = 0L
        var publishMs = 0L
        try {
            mediaLane.withLock {
                withContext(Dispatchers.IO) {
                    val downloadStarted = System.nanoTime()
                    client.download(item.mediaUrl, tmp)
                    downloadMs = (System.nanoTime() - downloadStarted) / 1_000_000L
                    downloadedBytes = tmp.length()
                    val publishStarted = System.nanoTime()
                    MediaSaver.publish(
                        appContext,
                        item.title,
                        item.kind,
                        if (item.kind == FileKind.VIDEO) "video/mp4" else "image/jpeg",
                        System.currentTimeMillis() / 1000L,
                        tmp,
                    )
                    publishMs = (System.nanoTime() - publishStarted) / 1_000_000L
                }
            }
            EventLog.log("Stock gallery: saved ${item.title} bytes=$downloadedBytes download=${downloadMs}ms publish=${publishMs}ms")
            _state.update { it.copy(lastDownloaded = item.title, saved = it.saved + PhoneItem.savedKey(item.title)) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            EventLog.log("Stock gallery: ${item.title} failed: ${e.message}")
            _state.update { it.copy(mediaError = e.message ?: e.javaClass.simpleName) }
        } finally {
            tmp.delete()
            _state.update { it.copy(downloading = null) }
        }
    }

    /**
     * Companion mode, behind [Features.EXPERIMENTAL]: the camera's button pressed while it is in Media
     * List mode. Answered once, as the official app; once the camera has taken the photo, the gallery
     * is entered again (changeToML) and each new file is saved to the phone. Tested from the PC on
     * 2026-12-05 and on the tablet on 2026-12-08 (two photos; docs/PLANO.md, section 13).
     */
    private fun onCaptureRequest(client: StockClient, session: StockClient.Session) {
        if (!Features.EXPERIMENTAL) {
            EventLog.log("Stock companion: camera button not answered (EXPERIMENTAL off)")
            return
        }
        scope.launch {
            try {
                // ponytail: waits behind a download in progress; the camera's patience for the answer is unknown
                val started = mediaLane.withLock { withContext(Dispatchers.IO) { client.answerShutter(session) } }
                EventLog.log("Stock companion: button answered, started=$started")
                if (!started) return@launch
                delay(COMPANION_SETTLE_MS)
                if (cameraSession !== session || stockClient !== client) return@launch
                val items = mediaLane.withLock {
                    withContext(Dispatchers.IO) {
                        // Reading the status before the new Media List entry is what arms the camera's button
                        // again: without it, the next photo is taken with no event (2026-12-05, ten in a row with it)
                        client.status()
                        Thread.sleep(COMPANION_STATUS_SETTLE_MS)
                        client.browseMedia(session)
                    }
                }
                val fresh = items.filter { it.title !in listedTitles }
                listedTitles = items.map { it.title }.toSet()
                if (_state.value.media != null) _state.update { it.copy(media = items) }
                EventLog.log("Stock companion: new files ${fresh.map { it.title }}")
                if (fresh.isEmpty()) {
                    _state.update { it.copy(mediaError = "the camera's new photo is not listed yet: open the gallery again") }
                }
                for (item in fresh) {
                    if (PhoneItem.savedKey(item.title) !in _state.value.saved) saveToPhone(client, item)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                EventLog.log("Stock companion failed: ${e.message}")
                _state.update { it.copy(mediaError = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    /** A file's small picture, fetched once and one at a time; null when there is none. */
    suspend fun thumbnail(item: StockMediaItem): ByteArray? {
        val url = item.thumbUrl ?: return null
        thumbnails[url]?.let { return it }
        return mediaLane.withLock {
            val client = stockClient
            if (_state.value.media == null || client == null) return@withLock null
            thumbnails[url] ?: withContext(Dispatchers.IO) { client.fetchThumbnail(url) }?.also { thumbnails[url] = it }
        }
    }

    /** The gallery out of the state. */
    private fun takeMedia() {
        mediaRequest.incrementAndGet()
        thumbnails.clear()
        _state.update { it.copy(media = null, mediaLoading = false, mediaError = null, lastDownloaded = null, saved = emptySet()) }
    }

    /** The link is gone or going. */
    private fun abandonMedia() {
        takeMedia()
        if (_state.value.session is SessionLayerState.MediaLibrary) {
            _state.update { it.copy(session = SessionLayerState.Idle) }
        }
    }

    // ---- app in the background ----

    /**
     * Lets the camera's Wi-Fi go a while after the app leaves the screen, unless something is in use.
     * Leaving the network makes the camera turn its "Connect to iOS" off (2026-11-14), hence minutes.
     */
    fun onBackground() {
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(BACKGROUND_RELEASE_MS)
            val current = _state.value
            val unused = current.session is SessionLayerState.Idle
            if (current.wifi !is WifiLayerState.Disconnected && unused && current.downloading == null) {
                EventLog.log("In the background: releasing the stock camera link")
                disconnect()
            }
        }
    }

    fun onForeground() {
        releaseJob?.cancel()
        releaseJob = null
    }

    fun setSessionState(session: SessionLayerState) {
        _state.update { it.copy(session = session) }
        if (session is SessionLayerState.LivePreview || session is SessionLayerState.CapturingPhoto || session is SessionLayerState.MediaLibrary) {
            stopPolling()
        } else if (session is SessionLayerState.Idle && _state.value.wifi is WifiLayerState.Connected) {
            startPolling()
        }
    }

    private fun startPolling() {
        stopPolling()
        pollJob = scope.launch {
            while (isActive) {
                val currentState = _state.value
                if (currentState.session !is SessionLayerState.Idle) {
                    delay(5_000L)
                    continue
                }
                when (currentState.mode) {
                    StockMode.IOS -> {
                        val client = stockClient
                        if (client != null) {
                            try {
                                val s = withContext(Dispatchers.IO) { client.status() }
                                _state.update { it.copy(health = CameraHealthState.HealthyIos(s)) }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                EventLog.log("StockCameraController poll iOS error: ${e.message}")
                                _state.update {
                                    it.copy(health = CameraHealthState.Unresponsive(e.message))
                                }
                            }
                        }
                    }
                    StockMode.OSC -> {
                        val client = oscClient
                        if (client != null) {
                            try {
                                val s = withContext(Dispatchers.IO) { client.status() }
                                _state.update { it.copy(health = CameraHealthState.HealthyOsc(s)) }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                EventLog.log("StockCameraController poll OSC error: ${e.message}")
                                _state.update {
                                    it.copy(health = CameraHealthState.Unresponsive(e.message))
                                }
                            }
                        }
                    }
                }
                delay(20_000L)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    fun release() {
        disconnect()
    }

    companion object {
        private const val BACKGROUND_RELEASE_MS = 5 * 60_000L
        /** After Start, before entering the gallery again: the photo is written meanwhile (8 s, as tested) */
        private const val COMPANION_SETTLE_MS = 8_000L
        /** Between the status and changeToML, as tested */
        private const val COMPANION_STATUS_SETTLE_MS = 2_000L
        private const val OSC_SUFFIX = ".OSC"
        const val AUTO_OFF_WARN_MINUTES = 3
        private val AUTO_OFF_REGEX = Regex("""^\s*(\d+)\s*(?:min(?:ute)?s?)?\s*$""", RegexOption.IGNORE_CASE)

        fun parseAutoPowerOffMinutes(raw: String?): Int? {
            val match = raw?.let { AUTO_OFF_REGEX.matchEntire(it) } ?: return null
            return match.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
        }

        fun autoPowerOffMinutesRemaining(
            connectedAtMillis: Long?,
            autoPowerOffRaw: String?,
            nowMillis: Long,
        ): Int? {
            if (connectedAtMillis == null) return null
            val minutes = parseAutoPowerOffMinutes(autoPowerOffRaw) ?: return null
            val elapsedMs = (nowMillis - connectedAtMillis).coerceAtLeast(0L)
            val remainingMs = (minutes * 60_000L) - elapsedMs
            return if (remainingMs <= 0L) 0 else ((remainingMs + 59_999L) / 60_000L).toInt()
        }
    }
}
