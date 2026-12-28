package com.netvio.ui.player

import android.content.Context
import android.net.wifi.WifiManager
import com.netvio.data.tv.TvHandoffSanitizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class CastDevice(
    val id: String,
    val name: String,
    val location: String,
    val ipAddress: String,
    val deviceType: String = "DLNA / Smart TV",
    val controlUrl: String? = null,
    val isCompanionTv: Boolean = false,
    /** UPnP UDN from the device description; the stable dedup identity. */
    val udn: String? = null,
    /** RenderingControl endpoint for volume, when the renderer exposes one. */
    val renderingControlUrl: String? = null,
    val lastSeenMs: Long = 0L
) {
    /** Dedup key: UDN when known, else IP + description port. */
    val dedupKey: String
        get() = udn?.takeIf { it.isNotBlank() }?.let { "udn:$it" }
            ?: "ip:$ipAddress:${runCatching { URI(location).port }.getOrDefault(-1)}"
}

/** Live state of the active DLNA session, polled from the renderer. */
data class CastPlaybackState(
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Int? = null
)

object CastController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanGuard = AtomicBoolean(false)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .build()

    private val soapMediaType = "text/xml; charset=\"utf-8\"".toMediaType()

    private val _discoveredDevices = MutableStateFlow<List<CastDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<CastDevice>> = _discoveredDevices.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _scanError = MutableStateFlow<String?>(null)
    val scanError: StateFlow<String?> = _scanError.asStateFlow()

    private val _activeCastDevice = MutableStateFlow<CastDevice?>(null)
    val activeCastDevice: StateFlow<CastDevice?> = _activeCastDevice.asStateFlow()

    private val _castState = MutableStateFlow(CastPlaybackState())
    val castState: StateFlow<CastPlaybackState> = _castState.asStateFlow()

    private var pollJob: Job? = null

    /**
     * Scans local Wi-Fi network using SSDP (UPnP / DLNA Discovery).
     * Devices are published as soon as their SSDP reply arrives; the UPnP
     * description (friendly name, control URLs, UDN) is fetched off the
     * receive loop so a slow TV cannot block discovery of the others.
     * Devices are deduplicated by UDN (fallback IP+port) and entries not
     * seen in the latest scan expire, except the active cast target.
     */
    suspend fun scanDevices(context: Context) = withContext(Dispatchers.IO) {
        if (!scanGuard.compareAndSet(false, true)) return@withContext
        _isScanning.value = true
        _scanError.value = null

        var multicastLock: WifiManager.MulticastLock? = null
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("NetvioCastLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: SecurityException) {
            multicastLock = null
        } catch (_: Exception) {
            multicastLock = null
        }

        val scanStartedMs = System.currentTimeMillis()
        val seenKeys = mutableSetOf<String>()
        val descriptionJobs = mutableListOf<Job>()

        try {
            val group = InetAddress.getByName("239.255.255.250")
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 2200

                val searchTargets = listOf(
                    "urn:schemas-upnp-org:device:MediaRenderer:1",
                    "urn:schemas-upnp-org:service:AVTransport:1"
                )
                for (st in searchTargets) {
                    val query = "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 2\r\n" +
                        "ST: $st\r\n\r\n"
                    val bytes = query.toByteArray(Charsets.UTF_8)
                    socket.send(DatagramPacket(bytes, bytes.size, group, 1900))
                }

                val buffer = ByteArray(4096)
                val startTime = System.currentTimeMillis()

                while (System.currentTimeMillis() - startTime < 2800L) {
                    try {
                        val receivePacket = DatagramPacket(buffer, buffer.size)
                        socket.receive(receivePacket)
                        val response = String(receivePacket.data, 0, receivePacket.length, Charsets.UTF_8)
                        val ip = receivePacket.address?.hostAddress.orEmpty()
                        if (ip.isBlank()) continue

                        val location = response.lines()
                            .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim()
                            ?: "http://$ip"

                        val serverName = response.lines()
                            .firstOrNull { it.startsWith("SERVER:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim()
                            ?: "Smart TV ($ip)"

                        // USN carries the UDN: uuid:<udn>::urn:...
                        val usn = response.lines()
                            .firstOrNull { it.startsWith("USN:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim()
                        val udn = usn?.substringBefore("::")
                            ?.removePrefix("uuid:")?.takeIf { it.isNotBlank() }

                        val placeholder = CastDevice(
                            id = "${ip}::$location",
                            name = serverName,
                            location = location,
                            ipAddress = ip,
                            udn = udn,
                            lastSeenMs = System.currentTimeMillis()
                        )
                        val key = placeholder.dedupKey
                        if (!seenKeys.add(key)) {
                            // Same renderer answering both ST queries: just refresh.
                            touchDevice(key)
                            continue
                        }
                        upsertDevice(placeholder)

                        // Non-blocking description fetch.
                        descriptionJobs += scope.launch {
                            val desc = fetchUpnpDescription(location) ?: return@launch
                            val enriched = placeholder.copy(
                                name = desc.friendlyName?.ifBlank { null } ?: placeholder.name,
                                deviceType = if (desc.controlUrl != null) "DLNA Renderer" else "UPnP / Smart TV",
                                controlUrl = desc.controlUrl,
                                renderingControlUrl = desc.renderingControlUrl,
                                udn = desc.udn ?: placeholder.udn,
                                lastSeenMs = System.currentTimeMillis()
                            )
                            seenKeys.add(enriched.dedupKey)
                            upsertDevice(enriched, replaceKey = key)
                        }
                    } catch (_: SocketTimeoutException) {
                        break
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            _scanError.value = e.message ?: "Unable to scan local Wi-Fi network"
        } finally {
            try {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            } catch (_: Exception) {}
            _isScanning.value = false
            scanGuard.set(false)
        }

        // Stale expiry: drop devices this scan did not see (description
        // fetches may still land and re-add a live one). Keep the active
        // cast target even if it missed this scan.
        val activeKey = _activeCastDevice.value?.dedupKey
        _discoveredDevices.value = _discoveredDevices.value.filter { dev ->
            dev.dedupKey in seenKeys || dev.dedupKey == activeKey ||
                dev.lastSeenMs >= scanStartedMs
        }
    }

    private fun touchDevice(key: String) {
        _discoveredDevices.value = _discoveredDevices.value.map {
            if (it.dedupKey == key) it.copy(lastSeenMs = System.currentTimeMillis()) else it
        }
    }

    private fun upsertDevice(device: CastDevice, replaceKey: String? = null) {
        val current = _discoveredDevices.value
        val idx = current.indexOfFirst {
            it.dedupKey == device.dedupKey || (replaceKey != null && it.dedupKey == replaceKey)
        }
        _discoveredDevices.value = if (idx >= 0) {
            current.toMutableList().also { list ->
                val old = list[idx]
                list[idx] = device.copy(
                    // Never lose a resolved control URL to a later placeholder.
                    controlUrl = device.controlUrl ?: old.controlUrl,
                    renderingControlUrl = device.renderingControlUrl ?: old.renderingControlUrl,
                    udn = device.udn ?: old.udn
                )
            }
        } else {
            current + device
        }
    }

    internal data class UpnpDescription(
        val friendlyName: String?,
        val controlUrl: String?,
        val renderingControlUrl: String?,
        val udn: String?
    )

    private fun fetchUpnpDescription(locationUrl: String): UpnpDescription? {
        if (!locationUrl.startsWith("http://", ignoreCase = true) &&
            !locationUrl.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        return try {
            val req = Request.Builder().url(locationUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val xml = resp.body?.string().orEmpty()
                parseUpnpDeviceDescription(xml, locationUrl)
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseUpnpDeviceDescription(
        xml: String,
        locationUrl: String
    ): UpnpDescription {
        if (xml.isBlank()) return UpnpDescription(null, null, null, null)
        val friendlyName = Regex("(?is)<friendlyName>\\s*([^<]+?)\\s*</friendlyName>")
            .find(xml)?.groupValues?.get(1)?.let(::xmlUnescape)
        val udn = Regex("(?is)<UDN>\\s*(?:uuid:)?([^<]+?)\\s*</UDN>")
            .find(xml)?.groupValues?.get(1)?.trim()?.let(::xmlUnescape)

        var avTransportUrl: String? = null
        var renderingUrl: String? = null
        for (match in Regex("(?is)<service>(.*?)</service>").findAll(xml)) {
            val block = match.groupValues[1]
            val raw = Regex("(?is)<controlURL>\\s*([^<]+?)\\s*</controlURL>")
                .find(block)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
                ?: continue
            val resolved = runCatching { URI(locationUrl).resolve(xmlUnescape(raw)).toString() }
                .getOrNull() ?: continue
            when {
                block.contains("AVTransport", ignoreCase = true) && avTransportUrl == null ->
                    avTransportUrl = resolved
                block.contains("RenderingControl", ignoreCase = true) && renderingUrl == null ->
                    renderingUrl = resolved
            }
        }
        return UpnpDescription(friendlyName, avTransportUrl, renderingUrl, udn)
    }

    /**
     * Sends a stream URL to a discovered DLNA UPnP AVTransport renderer and
     * starts playback at [startPositionMs] (Seek REL_TIME after Play, retried
     * while the renderer buffers). [subtitleUrl] is advertised in the DIDL
     * metadata (sec:CaptionInfoEx + subtitle res) for renderers that support
     * external captions. Note: DLNA renderers fetch the URL themselves, so
     * custom stream [headers] cannot be forwarded without a local proxy;
     * header-protected streams may be rejected by the TV.
     */
    suspend fun castToDlnaDevice(
        device: CastDevice,
        streamUrl: String,
        title: String,
        startPositionMs: Long = 0L,
        subtitleUrl: String? = null,
        subtitleLabel: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (streamUrl.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Video source is not loaded yet"))
        }
        if (TvHandoffSanitizer.isLocalOnlyUrl(streamUrl)) {
            return@withContext Result.failure(
                IllegalStateException("Local proxy stream cannot be cast over DLNA — use the TV companion app instead")
            )
        }

        val desc = if (device.controlUrl.isNullOrBlank()) fetchUpnpDescription(device.location) else null
        val controlUrl = device.controlUrl?.takeIf { it.isNotBlank() }
            ?: desc?.controlUrl
            ?: return@withContext Result.failure(
                IOException("${device.name} did not expose a DLNA playback control endpoint")
            )
        val activeDevice = device.copy(
            controlUrl = controlUrl,
            renderingControlUrl = device.renderingControlUrl ?: desc?.renderingControlUrl,
            udn = device.udn ?: desc?.udn
        )

        val protocolInfo = when {
            streamUrl.contains(".m3u8", ignoreCase = true) -> "http-get:*:application/x-mpegURL:*"
            streamUrl.contains(".mpd", ignoreCase = true) -> "http-get:*:application/dash+xml:*"
            streamUrl.contains(".mkv", ignoreCase = true) -> "http-get:*:video/x-matroska:*"
            else -> "http-get:*:video/mp4:*"
        }
        val subUrl = subtitleUrl?.takeIf {
            it.isNotBlank() && !TvHandoffSanitizer.isLocalOnlyUrl(it)
        }
        val subMime = when {
            subUrl == null -> null
            subUrl.contains(".vtt", ignoreCase = true) -> "text/vtt"
            else -> "text/srt"
        }

        val didlMetadata = buildString {
            append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" ")
            append("xmlns:dc=\"http://purl.org/dc/elements/1.1/\" ")
            append("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" ")
            append("xmlns:sec=\"http://www.sec.co.kr/\" ")
            append("xmlns:pv=\"http://www.pv.com/pvns/\">")
            append("<item id=\"0\" parentID=\"-1\" restricted=\"1\">")
            append("<dc:title>${xmlEscape(title.ifBlank { "Netvio Stream" })}</dc:title>")
            append("<upnp:class>object.item.videoItem</upnp:class>")
            append("<res protocolInfo=\"$protocolInfo\">${xmlEscape(streamUrl)}</res>")
            if (subUrl != null && subMime != null) {
                // Samsung (sec:CaptionInfoEx) + generic subtitle res for LG/others.
                append("<sec:CaptionInfoEx sec:type=\"${if (subMime == "text/vtt") "vtt" else "srt"}\">")
                append(xmlEscape(subUrl))
                append("</sec:CaptionInfoEx>")
                append("<res protocolInfo=\"http-get:*:$subMime:*\">${xmlEscape(subUrl)}</res>")
                append("<pv:subtitleFileUri>${xmlEscape(subUrl)}</pv:subtitleFileUri>")
                if (!subtitleLabel.isNullOrBlank()) {
                    append("<pv:subtitleFileType>${xmlEscape(subtitleLabel)}</pv:subtitleFileType>")
                }
            }
            append("</item></DIDL-Lite>")
        }

        val setUriBody = soapEnvelope(
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<CurrentURI>${xmlEscape(streamUrl)}</CurrentURI>" +
                "<CurrentURIMetaData>${xmlEscape(didlMetadata)}</CurrentURIMetaData>"
        )
        val setRes = postSoapAction(
            controlUrl = controlUrl,
            action = "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
            bodyXml = setUriBody
        )
        if (setRes.isFailure) return@withContext setRes

        val playRes = postSoapAction(
            controlUrl = controlUrl,
            action = "urn:schemas-upnp-org:service:AVTransport:1#Play",
            bodyXml = soapEnvelope("Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
        )
        if (playRes.isFailure) return@withContext playRes

        _activeCastDevice.value = activeDevice
        _castState.value = CastPlaybackState(isPlaying = true, positionMs = startPositionMs)
        startPolling(activeDevice)

        // Start at the phone's current position. Renderers often reject Seek
        // until they have buffered, so retry a few times; failure to seek
        // does not fail the cast (it just plays from the start).
        if (startPositionMs > 3_000L) {
            scope.launch {
                repeat(4) { attempt ->
                    delay(if (attempt == 0) 800L else 1_500L)
                    if (_activeCastDevice.value?.dedupKey != activeDevice.dedupKey) return@launch
                    if (seekDlna(activeDevice, startPositionMs).isSuccess) return@launch
                }
            }
        }
        playRes
    }

    // ---- Remote controls -------------------------------------------------

    suspend fun pauseDlna(device: CastDevice? = _activeCastDevice.value): Result<Unit> {
        val target = device ?: return Result.failure(IOException("Not casting"))
        return avTransportAction(target, "Pause", "<InstanceID>0</InstanceID>").also {
            if (it.isSuccess) _castState.value = _castState.value.copy(isPlaying = false)
        }
    }

    suspend fun resumeDlna(device: CastDevice? = _activeCastDevice.value): Result<Unit> {
        val target = device ?: return Result.failure(IOException("Not casting"))
        return avTransportAction(target, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>").also {
            if (it.isSuccess) _castState.value = _castState.value.copy(isPlaying = true)
        }
    }

    suspend fun seekDlna(
        device: CastDevice,
        positionMs: Long
    ): Result<Unit> = avTransportAction(
        device, "Seek",
        "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>${formatRelTime(positionMs)}</Target>"
    ).also {
        if (it.isSuccess) _castState.value = _castState.value.copy(positionMs = positionMs)
    }

    /** Relative seek from the last polled renderer position. */
    suspend fun seekDlnaBy(deltaMs: Long): Result<Unit> {
        val device = _activeCastDevice.value
            ?: return Result.failure(IOException("Not casting"))
        val target = (_castState.value.positionMs + deltaMs).coerceAtLeast(0L)
        return seekDlna(device, target)
    }

    suspend fun setVolumeDlna(volumePercent: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val device = _activeCastDevice.value
            ?: return@withContext Result.failure(IOException("Not casting"))
        val rcUrl = device.renderingControlUrl?.takeIf { it.isNotBlank() }
            ?: fetchUpnpDescription(device.location)?.renderingControlUrl
            ?: return@withContext Result.failure(
                IOException("${device.name} does not expose volume control")
            )
        if (device.renderingControlUrl.isNullOrBlank()) {
            _activeCastDevice.value = device.copy(renderingControlUrl = rcUrl)
        }
        val clamped = volumePercent.coerceIn(0, 100)
        val body = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:SetVolume xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">
                  <InstanceID>0</InstanceID><Channel>Master</Channel>
                  <DesiredVolume>$clamped</DesiredVolume>
                </u:SetVolume>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        postSoapAction(
            controlUrl = rcUrl,
            action = "urn:schemas-upnp-org:service:RenderingControl:1#SetVolume",
            bodyXml = body
        ).also {
            if (it.isSuccess) _castState.value = _castState.value.copy(volume = clamped)
        }
    }

    /** Current renderer position in ms, or null when it cannot be read. */
    suspend fun getDlnaPositionMs(device: CastDevice): Long? = withContext(Dispatchers.IO) {
        val controlUrl = device.controlUrl?.takeIf { it.isNotBlank() } ?: return@withContext null
        val xml = postSoapForBody(
            controlUrl = controlUrl,
            action = "urn:schemas-upnp-org:service:AVTransport:1#GetPositionInfo",
            bodyXml = soapEnvelope("GetPositionInfo", "<InstanceID>0</InstanceID>")
        ) ?: return@withContext null
        parseRelTime(tagValue(xml, "RelTime"))
    }

    private fun startPolling(device: CastDevice) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && _activeCastDevice.value?.dedupKey == device.dedupKey) {
                delay(2_000L)
                val controlUrl = device.controlUrl ?: break
                val posXml = postSoapForBody(
                    controlUrl,
                    "urn:schemas-upnp-org:service:AVTransport:1#GetPositionInfo",
                    soapEnvelope("GetPositionInfo", "<InstanceID>0</InstanceID>")
                )
                val transportXml = postSoapForBody(
                    controlUrl,
                    "urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo",
                    soapEnvelope("GetTransportInfo", "<InstanceID>0</InstanceID>")
                )
                if (posXml == null && transportXml == null) continue
                val state = tagValue(transportXml.orEmpty(), "CurrentTransportState")
                _castState.value = _castState.value.copy(
                    isPlaying = when (state?.uppercase()) {
                        "PLAYING", "TRANSITIONING" -> true
                        "PAUSED_PLAYBACK", "STOPPED", "NO_MEDIA_PRESENT" -> false
                        else -> _castState.value.isPlaying
                    },
                    positionMs = parseRelTime(tagValue(posXml.orEmpty(), "RelTime"))
                        ?: _castState.value.positionMs,
                    durationMs = parseRelTime(tagValue(posXml.orEmpty(), "TrackDuration"))
                        ?: _castState.value.durationMs
                )
            }
        }
    }

    private suspend fun avTransportAction(
        device: CastDevice,
        actionName: String,
        innerXml: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val controlUrl = device.controlUrl?.takeIf { it.isNotBlank() }
            ?: return@withContext Result.failure(IOException("Not casting"))
        postSoapAction(
            controlUrl = controlUrl,
            action = "urn:schemas-upnp-org:service:AVTransport:1#$actionName",
            bodyXml = soapEnvelope(actionName, innerXml)
        )
    }

    suspend fun stopDlnaPlayback(device: CastDevice) = withContext(Dispatchers.IO) {
        val controlUrl = device.controlUrl?.takeIf { it.isNotBlank() } ?: return@withContext
        runCatching {
            postSoapAction(
                controlUrl = controlUrl,
                action = "urn:schemas-upnp-org:service:AVTransport:1#Stop",
                bodyXml = soapEnvelope("Stop", "<InstanceID>0</InstanceID>")
            )
        }
    }

    private fun soapEnvelope(actionName: String, innerXml: String): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
          <s:Body>
            <u:$actionName xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
              $innerXml
            </u:$actionName>
          </s:Body>
        </s:Envelope>
    """.trimIndent()

    private fun postSoapAction(controlUrl: String, action: String, bodyXml: String): Result<Unit> {
        return try {
            val req = Request.Builder()
                .url(controlUrl)
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .header("SOAPACTION", "\"$action\"")
                .post(bodyXml.toRequestBody(soapMediaType))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    Result.success(Unit)
                } else {
                    Result.failure(IOException("TV renderer returned HTTP ${resp.code}"))
                }
            }
        } catch (e: Exception) {
            Result.failure(IOException(e.message ?: "Failed to reach DLNA renderer", e))
        }
    }

    private fun postSoapForBody(controlUrl: String, action: String, bodyXml: String): String? {
        return try {
            val req = Request.Builder()
                .url(controlUrl)
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .header("SOAPACTION", "\"$action\"")
                .post(bodyXml.toRequestBody(soapMediaType))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun formatRelTime(positionMs: Long): String {
        val totalSec = (positionMs.coerceAtLeast(0L)) / 1000L
        return String.format(
            java.util.Locale.US, "%d:%02d:%02d",
            totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60
        )
    }

    internal fun parseRelTime(raw: String?): Long? {
        val v = raw?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("NOT_IMPLEMENTED") }
            ?: return null
        val parts = v.split(":")
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val secParts = parts[2].split(".")
        val s = secParts[0].toLongOrNull() ?: return null
        val ms = secParts.getOrNull(1)?.padEnd(3, '0')?.take(3)?.toLongOrNull() ?: 0L
        return ((h * 3600 + m * 60 + s) * 1000L) + ms
    }

    private fun tagValue(xml: String, tag: String): String? =
        Regex("(?is)<(?:[^:>]+:)?$tag>\\s*([^<]+?)\\s*</(?:[^:>]+:)?$tag>")
            .find(xml)?.groupValues?.get(1)?.let(::xmlUnescape)

    internal fun xmlEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun xmlUnescape(value: String): String = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")

    fun selectDevice(device: CastDevice?) {
        _activeCastDevice.value = device
        if (device == null) {
            pollJob?.cancel()
            _castState.value = CastPlaybackState()
        }
    }

    /**
     * Stops the renderer and reports its last position via [onResumePosition]
     * so local playback can resume where the TV left off.
     */
    fun disconnect(onResumePosition: ((Long) -> Unit)? = null) {
        val prev = _activeCastDevice.value
        val lastKnownPosition = _castState.value.positionMs
        _activeCastDevice.value = null
        pollJob?.cancel()
        _castState.value = CastPlaybackState()
        if (prev != null && !prev.controlUrl.isNullOrBlank()) {
            scope.launch {
                val pos = getDlnaPositionMs(prev) ?: lastKnownPosition
                stopDlnaPlayback(prev)
                if (pos > 0L) withContext(Dispatchers.Main) { onResumePosition?.invoke(pos) }
            }
        } else if (lastKnownPosition > 0L) {
            onResumePosition?.invoke(lastKnownPosition)
        }
    }
}
