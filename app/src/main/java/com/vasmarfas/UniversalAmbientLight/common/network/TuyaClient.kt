package com.vasmarfas.UniversalAmbientLight.common.network

import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Tuya lamps (Action/LSC, Smart Life, ...) over the local protocol, no cloud.
 *
 * A lamp is written `ip|deviceId|localKey|version` in the lamps list; the version is
 * optional (3.3 by default) and the localKey is the 16-character string shown by the
 * Tuya tools or 32 hex digits. Same protocol as tinytuya: TCP 6668, then
 *  - 3.3: frames 0x000055AA, JSON payload encrypted with AES-128-ECB;
 *  - 3.4: same frames, a session key negotiated at connect and an HMAC-SHA256 end;
 *  - 3.5: frames 0x00006699, AES-GCM.
 *
 * Tuya devices accept only a few commands per second; the pace [ZoneLampClient]
 * already imposes fits them.
 */
class TuyaClient(
    lampsSpec: String?,
    settings: LampSettings,
    /** Segments per side from the settings (`left,top,right`), used when the lamp does not say. */
    segmentsSpec: String? = null,
) : ZoneLampClient(lampsSpec, settings) {

    private enum class Version(val id: String) {
        V33("3.3"),
        V34("3.4"),
        V35("3.5");

        companion object {
            fun of(value: String): Version = entries.firstOrNull { it.id == value } ?: V33
        }
    }

    private class Session(
        val host: String,
        val deviceId: String,
        val version: Version,
        val localKey: ByteArray,
        /** Segments mode: the strip is painted segment by segment (DP 61), not one colour. */
        val segmentMode: Boolean,
        /** Segments per side: left, top, right. */
        val distribution: IntArray,
    ) {
        var socket: Socket? = null
        var input: InputStream? = null
        var output: OutputStream? = null
        var sequence = 1

        /** Last DP 61 payload sent (null = no segments sent since last off/unknown). */
        var lastSegments: String? = null

        /** True once we have actually sent a switch-off in this session. */
        var offSent: Boolean = false

        /** Key of the current session: localKey until the 3.4/3.5 handshake. */
        var sessionKey: ByteArray = localKey
        var localNonce: ByteArray = ByteArray(0)
        var remoteNonce: ByteArray = ByteArray(0)
    }

    private class Frame(val command: Int, val payload: ByteArray)

    /** A Tuya device answering the local discovery: no key comes back, only address, id and version. */
    data class DiscoveredDevice(val host: String, val deviceId: String, val version: String)

    private val mSessions = HashMap<String, Session>()

    /** RGB of every segment of the strip, kept between frames in segments mode. */
    private val mSegments = IntArray(SEGMENT_COUNT * 3)


    private var mLastSegmentSend = 0L

    /** Distribution from the settings, if the lamp spec does not carry its own. */
    private val mSegmentsSetting: IntArray? = runCatching {
        segmentsSpec?.takeIf { it.isNotBlank() }?.let { parseDistribution(it) }
    }.getOrNull()

    // Segments per side of the strip in use; the lamp spec can override the defaults
    private var mSegmentsLeft: IntRange = DEFAULT_SEGMENTS_LEFT
    private var mSegmentsTop: IntRange = DEFAULT_SEGMENTS_TOP
    private var mSegmentsRight: IntRange = DEFAULT_SEGMENTS_RIGHT

    init {
        start()
    }

    @Throws(IOException::class)
    override fun open() {
        for (lamp in mLampsByZone.values.flatten()) {
            val session = mSessions.getOrPut(lamp.entityId) { parseLamp(lamp.entityId) }
            if (session.socket == null) connect(session)
        }
        val segments = mSessions.values.firstOrNull { it.segmentMode } ?: return
        val distribution = segments.distribution
        mSegmentsLeft = 0 until distribution[0]
        mSegmentsTop = distribution[0] until distribution[0] + distribution[1]
        mSegmentsRight = (distribution[0] + distribution[1]) until
                (distribution[0] + distribution[1] + distribution[2])
    }

    @Throws(IOException::class)
    private fun connect(session: Session) {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(session.host, PORT), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            session.socket = socket
            session.input = socket.getInputStream()
            session.output = socket.getOutputStream()
            session.sequence = 1
            session.lastSegments = null
            session.offSent = false
            session.sessionKey = session.localKey
            if (session.version != Version.V33) negotiate(session)
        } catch (e: Exception) {
            // A half-open socket must not leak (or keep being reported open).
            runCatching { socket.close() }
            session.socket = null
            session.input = null
            session.output = null
            throw e
        }
    }

    /** Session key handshake of 3.4/3.5, as tinytuya does it. */
    @Throws(IOException::class)
    private fun negotiate(session: Session) {
        session.localNonce = ByteArray(NONCE_SIZE).also { RANDOM.nextBytes(it) }
        send(session, COMMAND_NEG_START, session.localNonce)
        val answer = receive(session)
            ?: throw IOException("Tuya session key negotiation failed")
        if (answer.command != COMMAND_NEG_RESP || answer.payload.size < NONCE_SIZE + HMAC_SIZE) {
            throw IOException("Tuya session key negotiation failed")
        }
        session.remoteNonce = answer.payload.copyOfRange(0, NONCE_SIZE)
        val expected = hmacSha256(session.localKey, session.localNonce)
        if (!expected.contentEquals(answer.payload.copyOfRange(NONCE_SIZE, NONCE_SIZE + HMAC_SIZE))) {
            throw IOException("Tuya session key HMAC check failed")
        }
        send(session, COMMAND_NEG_FINISH, hmacSha256(session.localKey, session.remoteNonce))
        val key = ByteArray(NONCE_SIZE) {
            (session.localNonce[it].toInt() xor session.remoteNonce[it].toInt()).toByte()
        }
        session.sessionKey = if (session.version == Version.V34) {
            aesEcb(Cipher.ENCRYPT_MODE, session.localKey, key, pad = false)
        } else {
            // 3.5 derives the key from AES-GCM with the client nonce as IV; the key is
            // the ciphertext part, without IV and tag
            val sealed = aesGcm(
                Cipher.ENCRYPT_MODE,
                session.localKey,
                session.localNonce.copyOfRange(0, GCM_IV_SIZE),
                key,
                null,
            )
            sealed.copyOfRange(0, NONCE_SIZE)
        }
    }

    @Throws(IOException::class)
    override fun sendColor(lamps: List<HomeAssistantLamp>, r: Int, g: Int, b: Int, brightness: Int?) {
        val (h, s, v) = rgbToHsv(r, g, b)
        val value = brightness?.let { it * 1000 / 255 }?.coerceIn(10, 1000) ?: v
        val color = hsvHex(h, s, value)
        for (lamp in lamps) {
            val session = mSessions[lamp.entityId] ?: continue
            if (session.segmentMode) {
                // Effects and single colours light every configured segment (segments
                // beyond the configured sides stay off in paintSegments)
                val factor = if (brightness != null) brightness / 255.0 else 1.0
                for (i in 0 until SEGMENT_COUNT) {
                    mSegments[i * 3] = (r * factor).toInt()
                    mSegments[i * 3 + 1] = (g * factor).toInt()
                    mSegments[i * 3 + 2] = (b * factor).toInt()
                }
                paintSegments(session)
                continue
            }
            val dps = JSONObject()
                .put(DP_SWITCH, true)
                .put(DP_MODE, MODE_COLOUR)
                .put(DP_COLOUR, color)
            sendDps(session, dps)
        }
    }

    @Throws(IOException::class)
    override fun sendOff(lamps: List<HomeAssistantLamp>) {
        for (lamp in lamps) {
            val session = mSessions[lamp.entityId] ?: continue
            // The strip firmware drops TCP sessions regularly: an explicit off must
            // reconnect first and be confirmed, not written into a dead socket.
            ensureConnected(session)
            if (session.segmentMode) {
                for (i in 0 until SEGMENT_COUNT) {
                    if (i !in segmentsOf(lamp.zone)) continue
                    mSegments[i * 3] = 0
                    mSegments[i * 3 + 1] = 0
                    mSegments[i * 3 + 2] = 0
                }
                // Explicit clear (standby/disconnect): always really send.
                session.offSent = false
                paintSegments(session)
                continue
            }
            try {
                sendDps(session, JSONObject().put(DP_SWITCH, false), requireResponse = true)
            } catch (e: IOException) {
                invalidateSession(session)
                throw e
            }
        }
    }

    override fun setImage(data: ByteArray, width: Int, height: Int, priority: Int, duration_ms: Int) {
        // The calibration dialog holds the strip while it shows its preview.
        // A paused (standby) output paints nothing either: super.setImage checks
        // that, but the segment path below would bypass it and keep the firmware
        // busy while the TV sleeps.
        if (previewActive || isPaused) return
        if (mSessions.values.none { it.segmentMode }) {
            super.setImage(data, width, height, priority, duration_ms)
            return
        }
        if (!isConnected()) return
        val now = SystemClock.elapsedRealtime()
        if (now - mLastSegmentSend < SEGMENT_INTERVAL_MS) return
        if (width <= 0 || height <= 0 || data.size < width * height * 3) return
        extractSegments(data, width, height)
        for (session in mSessions.values) {
            if (!session.segmentMode) continue
            paintSegments(session)
        }
        mLastSegmentSend = now
    }

    /**
     * Colours every segment from its own part of the screen edge: the strip runs
     * bottom-left up the left side, across the top and down the right side, so the
     * left segments follow the left edge from bottom to top, the top ones the top
     * edge from left to right, the right ones the right edge from top to bottom.
     */
    private fun extractSegments(data: ByteArray, width: Int, height: Int) {
        val bandW = (width / 8).coerceAtLeast(1)
        val bandH = (height / 8).coerceAtLeast(1)
        val leftCount = mSegmentsLeft.count()
        val topCount = mSegmentsTop.count()
        val rightCount = mSegmentsRight.count()
        for (i in 0 until SEGMENT_COUNT) {
            val index = i * 3
            val region: IntArray? = when {
                i < leftCount -> intArrayOf(
                    0, height - (i + 1) * height / leftCount,
                    bandW, height - i * height / leftCount,
                )
                i < leftCount + topCount -> {
                    val k = i - leftCount
                    intArrayOf(
                        k * width / topCount, 0,
                        (k + 1) * width / topCount, bandH,
                    )
                }
                i < leftCount + topCount + rightCount -> {
                    val k = i - leftCount - topCount
                    intArrayOf(
                        width - bandW, k * height / rightCount,
                        width, (k + 1) * height / rightCount,
                    )
                }
                else -> null
            }
            if (region == null) {
                // Beyond the strip
                mSegments[index] = 0
                mSegments[index + 1] = 0
                mSegments[index + 2] = 0
                continue
            }
            var r = 0L
            var g = 0L
            var b = 0L
            var count = 0L
            for (y in region[1] until region[3]) {
                var offset = (y * width + region[0]) * 3
                for (x in region[0] until region[2]) {
                    r += data[offset].toInt() and 0xFF
                    g += data[offset + 1].toInt() and 0xFF
                    b += data[offset + 2].toInt() and 0xFF
                    count++
                    offset += 3
                }
            }
            if (count == 0L) {
                mSegments[index] = 0
                mSegments[index + 1] = 0
                mSegments[index + 2] = 0
                continue
            }
            mSegments[index] = (r / count).toInt()
            mSegments[index + 1] = (g / count).toInt()
            mSegments[index + 2] = (b / count).toInt()
        }
    }

    /**
     * Paints the whole strip from [mSegments] through DP 61: header `00 03 00 14 00`,
     * then one HSV (H 0-360, S and V 0-1000, big-endian) per segment.
     */
    @Throws(IOException::class)
    private fun paintSegments(session: Session) {
        // A fully black (or below-dead-band) frame turns the whole strip off.
        // Segments beyond the configured sides are sent as zeros so the controller
        // turns them off (the strip is longer than the TV).
        val active = (mSegmentsLeft.count() + mSegmentsTop.count() + mSegmentsRight.count())
            .coerceIn(1, SEGMENT_COUNT)
        var lit = false
        for (i in 0 until active) {
            val base = i * 3
            val peak = maxOf(mSegments[base], mSegments[base + 1], mSegments[base + 2])
            if (peak * 1000 / 255 >= DIM_OFF_LEVEL) {
                lit = true
                break
            }
        }
        if (!lit) {
            // Once off, stay off: repeating DP 20=false on every frame (~2/s)
            // only wears the firmware. On a fresh/unknown connection (offSent false)
            // we still send off once: the physical strip may be on at power-on.
            if (!session.offSent || session.lastSegments != null) {
                try {
                    sendDps(session, JSONObject().put(DP_SWITCH, false), requireResponse = true)
                } catch (e: IOException) {
                    invalidateSession(session)
                    throw e
                }
                session.lastSegments = null
                session.offSent = true
            }
            return
        }
        val payload = ByteArray(SEGMENT_HEADER_SIZE + SEGMENT_COUNT * 6)
        payload[1] = SEGMENT_COMMAND_COMBINATION.toByte()
        payload[3] = SEGMENT_COUNT.toByte()
        for (i in 0 until SEGMENT_COUNT) {
            // The strip can be longer than the TV: segments beyond the configured
            // sides are sent as pure zeros, which the controller turns off. They
            // cannot be simply left out (they light up at power on and stay lit).
            if (i >= active) continue
            hsvBytes(
                mSegments[i * 3], mSegments[i * 3 + 1], mSegments[i * 3 + 2]
            ).copyInto(payload, SEGMENT_HEADER_SIZE + i * 6)
        }
        val value = java.util.Base64.getEncoder().encodeToString(payload)
        if (value == session.lastSegments) return
        sendDps(
            session,
            JSONObject()
                .put(DP_SWITCH, true)
                .put(DP_MODE, MODE_COLOUR)
                .put(DP_SEGMENTS, value)
        )
        session.lastSegments = value
        session.offSent = false
    }

    /** Paints the sides for the calibration preview: left red, top green, right blue. */
    @Throws(IOException::class)
    private fun paintSides(distribution: IntArray, focused: Int?) {
        val left = 0 until distribution[0]
        val top = distribution[0] until distribution[0] + distribution[1]
        val right = (distribution[0] + distribution[1]) until
                (distribution[0] + distribution[1] + distribution[2])
        for (i in 0 until SEGMENT_COUNT) {
            val r = if (i in left && (focused == null || focused == 0)) 255 else 0
            val g = if (i in top && (focused == null || focused == 1)) 255 else 0
            val b = if (i in right && (focused == null || focused == 2)) 255 else 0
            mSegments[i * 3] = r
            mSegments[i * 3 + 1] = g
            mSegments[i * 3 + 2] = b
        }
        for (session in mSessions.values) paintSegments(session)
    }

    private fun segmentsOf(zone: HomeAssistantZone): IntRange = when (zone) {
        HomeAssistantZone.LEFT, HomeAssistantZone.BOTTOM_LEFT -> mSegmentsLeft
        HomeAssistantZone.TOP, HomeAssistantZone.TOP_LEFT, HomeAssistantZone.TOP_RIGHT -> mSegmentsTop
        HomeAssistantZone.RIGHT, HomeAssistantZone.BOTTOM_RIGHT -> mSegmentsRight
        HomeAssistantZone.BOTTOM -> IntRange.EMPTY
        HomeAssistantZone.AVERAGE -> 0 until SEGMENT_COUNT
    }

    override fun close() {
        for (session in mSessions.values) {
            runCatching { session.socket?.close() }
            session.socket = null
            session.input = null
            session.output = null
        }
    }

    @Throws(IOException::class)
    private fun sendDps(session: Session, dps: JSONObject, requireResponse: Boolean = false) {
        val json = JSONObject()
            .put("protocol", 5)
            .put("t", System.currentTimeMillis() / 1000)
            .put("data", JSONObject().put("dps", dps))
        send(session, COMMAND_CONTROL, json.toString().toByteArray())
        // The device answers every command; drain the answer so the socket buffer
        // does not grow. A timeout here is not fatal. On a critical command (off)
        // a non-timeout receive error means the write went into a dead session:
        // surface it so the caller can reconnect and really deliver the command.
        val drained = runCatching { receive(session) }
        if (requireResponse) {
            val error = drained.exceptionOrNull()
            if (error != null && error !is SocketTimeoutException) {
                throw (error as? IOException) ?: IOException(error)
            }
        }
    }

    /** Reconnects a session whose socket is gone (critical commands must not be lost). */
    @Throws(IOException::class)
    private fun ensureConnected(session: Session) {
        if (session.socket == null || session.output == null) connect(session)
    }

    /** Forgets a dead session so the next attempt reconnects instead of reusing it. */
    private fun invalidateSession(session: Session) {
        runCatching { session.socket?.close() }
        session.socket = null
        session.input = null
        session.output = null
        session.lastSegments = null
        session.offSent = false
    }

    // ---------------------------------------------------------------- framing

    @Throws(IOException::class)
    private fun send(session: Session, command: Int, payload: ByteArray) {
        val output = session.output ?: throw IOException("Socket is closed")
        val header = command !in NO_PROTOCOL_HEADER_COMMANDS
        val frame = when (session.version) {
            Version.V33 -> {
                // 3.3: encrypt the payload, then prepend the version header in clear
                var data = aesEcb(Cipher.ENCRYPT_MODE, session.localKey, payload, pad = true)
                if (header) data = versionHeader(session.version) + data
                pack55AA(session, command, data, hmacKey = null)
            }
            Version.V34 -> {
                val plain = if (header) versionHeader(session.version) + payload else payload
                val data = aesEcb(Cipher.ENCRYPT_MODE, session.sessionKey, plain, pad = true)
                pack55AA(session, command, data, hmacKey = session.sessionKey)
            }
            Version.V35 -> {
                val plain = if (header) versionHeader(session.version) + payload else payload
                pack6699(session, command, plain)
            }
        }
        output.write(frame)
    }

    private fun pack55AA(
        session: Session,
        command: Int,
        payload: ByteArray,
        hmacKey: ByteArray?,
    ): ByteArray {
        val endSize = if (hmacKey != null) HMAC_SIZE else CRC_SIZE
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(PREFIX_55AA)
            out.writeInt(session.sequence++)
            out.writeInt(command)
            out.writeInt(payload.size + endSize + SUFFIX_SIZE)
            out.write(payload)
        }
        val data = buffer.toByteArray()
        val end = if (hmacKey != null) hmacSha256(hmacKey, data) else intBytes(crc32(data))
        return data + end + intBytes(SUFFIX_55AA)
    }

    private fun pack6699(session: Session, command: Int, plain: ByteArray): ByteArray =
        pack6699(session.sessionKey, session.sequence++, command, plain)

    @Throws(IOException::class)
    private fun receive(session: Session): Frame? {
        val input = session.input ?: throw IOException("Socket is closed")
        val prefix = ByteBuffer.wrap(readFully(input, 4)).int
        return when (prefix) {
            PREFIX_55AA -> receive55AA(session, input)
            PREFIX_6699 -> receive6699(session, input)
            else -> throw IOException("Not a Tuya frame: ${Integer.toHexString(prefix)}")
        }
    }

    @Throws(IOException::class)
    private fun receive55AA(session: Session, input: InputStream): Frame {
        val header = ByteBuffer.wrap(readFully(input, HEADER_55AA_SIZE - 4)).order(ByteOrder.BIG_ENDIAN)
        header.int // sequence
        val command = header.int
        val length = header.int
        if (length < 0 || length > MAX_FRAME_SIZE) {
            throw IOException("Tuya frame length out of range: $length")
        }
        val rest = readFully(input, length)
        val endSize = if (session.version == Version.V34) HMAC_SIZE else CRC_SIZE
        // rest = return code + payload + end + suffix
        val payloadSize = rest.size - RETCODE_SIZE - endSize - SUFFIX_SIZE
        if (payloadSize < 0) throw IOException("Tuya frame too short: ${rest.size}")
        val encrypted = rest.copyOfRange(RETCODE_SIZE, RETCODE_SIZE + payloadSize)
        val key = if (session.version == Version.V34) session.sessionKey else session.localKey
        val plain = runCatching { aesEcb(Cipher.DECRYPT_MODE, key, encrypted, pad = true) }
            .getOrDefault(ByteArray(0))
        return Frame(command, stripVersionHeader(plain))
    }

    @Throws(IOException::class)
    private fun receive6699(session: Session, input: InputStream): Frame {
        val headerRest = readFully(input, HEADER_6699_SIZE - 4)
        val header = ByteBuffer.allocate(HEADER_6699_SIZE).order(ByteOrder.BIG_ENDIAN)
            .putInt(PREFIX_6699)
            .put(headerRest)
            .array()
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        buffer.int // prefix
        buffer.short // unknown
        buffer.int // sequence
        val command = buffer.int
        val length = buffer.int
        if (length < 0 || length > MAX_FRAME_SIZE) {
            throw IOException("Tuya frame length out of range: $length")
        }
        // IV 12 + ciphertext + tag 16 + suffix 4
        val rest = readFully(input, length + 4)
        val sealedSize = rest.size - GCM_IV_SIZE - SUFFIX_SIZE
        if (sealedSize < GCM_TAG_SIZE) throw IOException("Tuya frame too short: ${rest.size}")
        val iv = rest.copyOfRange(0, GCM_IV_SIZE)
        val sealed = rest.copyOfRange(GCM_IV_SIZE, GCM_IV_SIZE + sealedSize)
        val plain = runCatching {
            aesGcm(
                Cipher.DECRYPT_MODE,
                session.sessionKey,
                iv,
                sealed,
                header.copyOfRange(4, HEADER_6699_SIZE),
            )
        }.getOrDefault(ByteArray(0))
        // The return code is part of the encrypted payload in 6699 frames
        val payload = if (plain.size >= RETCODE_SIZE) plain.copyOfRange(RETCODE_SIZE, plain.size)
        else plain
        return Frame(command, stripVersionHeader(payload))
    }

    /** 3.2+ prefixes the plaintext with "3.x" and 12 zero bytes. */
    private fun stripVersionHeader(payload: ByteArray): ByteArray {
        if (payload.size <= VERSION_HEADER_SIZE) return payload
        val version = payload.copyOfRange(0, 3).toString(Charsets.US_ASCII)
        if (!version.startsWith("3.")) return payload
        for (i in 3 until VERSION_HEADER_SIZE) {
            if (payload[i].toInt() != 0) return payload
        }
        return payload.copyOfRange(VERSION_HEADER_SIZE, payload.size)
    }

    @Throws(IOException::class)
    private fun readFully(input: InputStream, size: Int): ByteArray {
        if (size < 0 || size > MAX_FRAME_SIZE + RETCODE_SIZE + HMAC_SIZE + SUFFIX_SIZE) {
            throw IOException("Tuya read size out of range: $size")
        }
        val data = ByteArray(size)
        var read = 0
        while (read < size) {
            val count = input.read(data, read, size - read)
            if (count < 0) throw IOException("Connection closed")
            read += count
        }
        return data
    }

    // ---------------------------------------------------------------- crypto

    private fun versionHeader(version: Version): ByteArray =
        version.id.toByteArray() + ByteArray(VERSION_HEADER_SIZE - 3)

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

    private fun crc32(data: ByteArray): Int = CRC32().apply { update(data) }.value.toInt()

    // ---------------------------------------------------------------- lamps

    @Throws(IOException::class)
    private fun parseLamp(entityId: String): Session {
        val fields = entityId.split(SEPARATOR)
        if (fields.size < 3) {
            throw IOException("Tuya lamp must be written ip|deviceId|localKey[|version]: $entityId")
        }
        val version = fields.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { Version.of(it) } ?: Version.V33
        val mode = fields.getOrNull(4)?.trim().orEmpty()
        val segmentMode = mode.equals("segments", ignoreCase = true) ||
                mode.startsWith("segments:", ignoreCase = true)
        val distribution = if (mode.startsWith("segments:", ignoreCase = true)) {
            parseDistribution(mode.substringAfter(':'))
        } else {
            mSegmentsSetting ?: DEFAULT_DISTRIBUTION
        }
        return Session(
            fields[0].trim(), fields[1].trim(), version, parseKey(fields[2].trim()),
            segmentMode, distribution
        )
    }

    /**
     * `segments[:gauche,haut,droite]` - the number of segments per side, in strip order.
     * Without `:gauche,haut,droite` the settings distribution applies, then the
     * default 6,8,4 is used for lamps that do not say.
     */
    @Throws(IOException::class)
    private fun parseDistribution(value: String): IntArray {
        val counts = value.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (counts.size != 3 || counts.any { it < 1 } || counts.sum() > SEGMENT_COUNT) {
            throw IOException(
                "Segments per side must be left,top,right (each >= 1, sum <= $SEGMENT_COUNT): $value"
            )
        }
        return counts.toIntArray()
    }

    @Throws(IOException::class)
    private fun parseKey(value: String): ByteArray {
        if (value.length == 32 && value.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            return ByteArray(16) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        val raw = value.toByteArray()
        if (raw.size != 16) throw IOException("localKey must be 16 bytes")
        return raw
    }

    companion object {
        const val PORT = 6668

        private const val SEPARATOR = '|'
        private const val PREFIX_55AA = 0x000055AA
        private const val SUFFIX_55AA = 0x0000AA55
        private const val PREFIX_6699 = 0x00006699
        private const val SUFFIX_6699 = 0x00009966
        private const val HEADER_55AA_SIZE = 16
        // ">IHIII": prefix, unknown (short), sequence, command, length
        private const val HEADER_6699_SIZE = 18
        private const val RETCODE_SIZE = 4
        private const val CRC_SIZE = 4
        private const val HMAC_SIZE = 32
        private const val SUFFIX_SIZE = 4
        private const val NONCE_SIZE = 16
        private const val GCM_IV_SIZE = 12
        private const val GCM_TAG_SIZE = 16
        private const val VERSION_HEADER_SIZE = 15
        private const val CONNECT_TIMEOUT_MS = 3000
        private const val READ_TIMEOUT_MS = 500

        /** Largest frame accepted; a corrupt length must not allocate gigantic buffers. */
        private const val MAX_FRAME_SIZE = 1_048_576

        private const val COMMAND_NEG_START = 3
        private const val COMMAND_NEG_RESP = 4
        private const val COMMAND_NEG_FINISH = 5
        private const val COMMAND_CONTROL = 7
        private const val COMMAND_DEV_INFO = 0x25

        // Discovery broadcasts: plain JSON on 6666/6667, 6699 request on 7000
        private const val DISCOVERY_PORT = 6666
        private const val DISCOVERY_PORT_ENCRYPTED = 6667
        private const val DISCOVERY_PORT_APP = 7000
        private const val DISCOVERY_TIMEOUT_MS = 6000

        /** Commands sent without the "3.x" version header. */
        private val NO_PROTOCOL_HEADER_COMMANDS = setOf(
            0x0A, // DP_QUERY
            0x10, // DP_QUERY_NEW
            0x12, // UPDATEDPS
            9, // HEART_BEAT
            COMMAND_NEG_START,
            COMMAND_NEG_RESP,
            COMMAND_NEG_FINISH,
        )

        // Data points of the usual RGB lamps; check the model with tuya_dp_inspect.py
        private const val DP_SWITCH = "20"
        private const val DP_MODE = "21"
        private const val DP_COLOUR = "24"
        private const val DP_SEGMENTS = "61"
        private const val MODE_COLOUR = "colour"

        // Segments painting (DP 61): header 00 03 00 14 00, then one HSV per segment
        private const val SEGMENT_COUNT = 20
        private const val SEGMENT_HEADER_SIZE = 5
        private const val SEGMENT_COMMAND_COMBINATION = 3
        private const val SEGMENT_INTERVAL_MS = 500L

        /** How long a calibration preview holds the strip without being renewed. */
        private const val PREVIEW_HOLD_MS = 2500L

        /** Under this value the strip shows pink instead of dim colours, so it is turned off. */
        private const val DIM_OFF_LEVEL = 120

        // 20 segments over left / top / right, measured on the real strip: 6 left,
        // 8 top, 4 right (segments 18-19 are beyond the strip). There is no strip at
        // the bottom. A lamp can override them with `segments:gauche,haut,droite`.
        private val DEFAULT_SEGMENTS_LEFT = 0..5
        private val DEFAULT_SEGMENTS_TOP = 6..13
        private val DEFAULT_SEGMENTS_RIGHT = 14..17
        private val DEFAULT_DISTRIBUTION = intArrayOf(6, 8, 4)

        private val RANDOM = SecureRandom()

        private fun aesEcb(mode: Int, key: ByteArray, data: ByteArray, pad: Boolean): ByteArray {
            val transformation = if (pad) "AES/ECB/PKCS5Padding" else "AES/ECB/NoPadding"
            return Cipher.getInstance(transformation).run {
                init(mode, SecretKeySpec(key, "AES"))
                doFinal(data)
            }
        }

        private fun aesGcm(
            mode: Int,
            key: ByteArray,
            iv: ByteArray,
            data: ByteArray,
            aad: ByteArray?,
        ): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_SIZE * 8, iv))
            if (aad != null) updateAAD(aad)
            doFinal(data)
        }

        private fun pack6699(
            key: ByteArray,
            sequence: Int,
            command: Int,
            plain: ByteArray,
        ): ByteArray {
            val iv = ByteArray(GCM_IV_SIZE).also { RANDOM.nextBytes(it) }
            val header = ByteBuffer.allocate(HEADER_6699_SIZE).order(ByteOrder.BIG_ENDIAN)
                .putInt(PREFIX_6699)
                .putShort(0.toShort())
                .putInt(sequence)
                .putInt(command)
                .putInt(plain.size + GCM_IV_SIZE + GCM_TAG_SIZE)
                .array()
            val sealed = aesGcm(
                Cipher.ENCRYPT_MODE,
                key,
                iv,
                plain,
                header.copyOfRange(4, HEADER_6699_SIZE),
            )
            return header + iv + sealed + intBytes(SUFFIX_6699)
        }

        private fun intBytes(value: Int): ByteArray =
            ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value).array()

        /**
         * Set while the calibration dialog shows its preview: the running output then
         * stops painting so the preview is not overwritten twice a second. The hold
         * expires on its own, so a dialog that disappears without disposing it (app
         * sent to the background, process kept alive) never freezes the strip on the
         * preview.
         */
        @Volatile
        private var mPreviewUntil = 0L

        var previewActive: Boolean
            get() = SystemClock.elapsedRealtime() < mPreviewUntil
            set(value) {
                mPreviewUntil =
                    if (value) SystemClock.elapsedRealtime() + PREVIEW_HOLD_MS else 0L
            }

        private val DEFAULT_LAMP_SETTINGS = LampSettings(
            updateIntervalMs = 500,
            changeThreshold = 10,
            transitionMs = 0,
            brightnessMode = HomeAssistantClient.BRIGHTNESS_MODE_SCREEN,
            brightnessMax = 255,
            darkOffEnabled = false,
            darkThreshold = 10,
            // An ambilight strip must go dark on standby/clear (not hold last color).
            turnOffLights = true,
        )

        /**
         * Lights the sides of a lamp for the calibration dialog: left red, top green,
         * right blue. [focused] restricts the preview to one side (0 left, 1 top,
         * 2 right). [lampEntityId] is a lamp as stored in the settings, the address,
         * device id and key are taken from it.
         */
        @Throws(IOException::class)
        fun preview(lampEntityId: String, distribution: IntArray, focused: Int? = null) {
            val fields = lampEntityId.split(SEPARATOR)
            if (fields.size < 3 || distribution.size != 3) return
            val version = fields.getOrNull(3)?.trim()?.takeIf { it.startsWith("3.") } ?: "3.3"
            // Carry the distribution being previewed in the spec, so the client's
            // side ranges (and the number of segments it addresses) match it instead
            // of falling back to the default 6/8/4.
            val spec = "${fields[0].trim()}|${fields[1].trim()}|${fields[2].trim()}|$version" +
                    "|segments:${distribution.joinToString(",")}"
            val client = TuyaClient("$spec\tAVERAGE\tpreview", DEFAULT_LAMP_SETTINGS)
            try {
                client.paintSides(distribution, focused)
            } finally {
                client.disconnect()
            }
        }

        /**
         * Tuya devices on the local network: the classic broadcast on 6666/6667 and the
         * 0x25 request on 7000 for 3.5 devices. The answers carry the address, device id
         * and protocol version - never the local key, which stays on the Tuya account.
         */
        @Throws(IOException::class)
        fun discover(timeoutMs: Int = DISCOVERY_TIMEOUT_MS): List<DiscoveredDevice> {
            val found = LinkedHashMap<String, DiscoveredDevice>()
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 300
                val broadcast = InetAddress.getByName("255.255.255.255")
                val request = JSONObject()
                    .put("gwId", "")
                    .put("devId", "")
                    .put("uid", "")
                    .put("t", System.currentTimeMillis() / 1000)
                    .toString().toByteArray()
                val encrypted = aesEcb(
                    Cipher.ENCRYPT_MODE, discoveryKey(), request, pad = true
                )
                for (port in intArrayOf(DISCOVERY_PORT, DISCOVERY_PORT_ENCRYPTED)) {
                    socket.send(DatagramPacket(encrypted, encrypted.size, broadcast, port))
                }
                val info = JSONObject()
                    .put("from", "app")
                    .put("ip", localAddress())
                    .toString().toByteArray()
                val frame = pack6699(discoveryKey(), 1, COMMAND_DEV_INFO, info)
                socket.send(
                    DatagramPacket(frame, frame.size, broadcast, DISCOVERY_PORT_APP)
                )

                val deadline = SystemClock.elapsedRealtime() + timeoutMs
                val buffer = ByteArray(2048)
                while (SystemClock.elapsedRealtime() < deadline) {
                    val reply = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(reply)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val json = decodeDiscovery(reply.data.copyOfRange(0, reply.length))
                        ?: continue
                    val deviceId = json.optString("gwId").ifEmpty { json.optString("devId") }
                    val host = json.optString("ip")
                        .ifEmpty { reply.address.hostAddress.orEmpty() }
                    if (host.isEmpty()) continue
                    found[deviceId.ifEmpty { host }] = DiscoveredDevice(
                        host,
                        deviceId,
                        json.optString("version").removePrefix("v"),
                    )
                }
            }
            return found.values.toList()
        }

        private fun discoveryKey(): ByteArray =
            MessageDigest.getInstance("MD5").digest("yGAdlopoPVldABfn".toByteArray())

        /** Reply of a discovery broadcast: a 55AA frame, a 6699 frame or bare encrypted JSON. */
        private fun decodeDiscovery(data: ByteArray): JSONObject? {
            if (data.size < 8) return null
            val prefix = ByteBuffer.wrap(data, 0, 4).int
            if (prefix == PREFIX_55AA) {
                if (data.size < HEADER_55AA_SIZE) return null
                val length = ByteBuffer.wrap(data, 12, 4).int
                if (data.size < HEADER_55AA_SIZE + length) return null
                val payload = data.copyOfRange(
                    HEADER_55AA_SIZE + RETCODE_SIZE,
                    HEADER_55AA_SIZE + length - CRC_SIZE - SUFFIX_SIZE
                )
                jsonOf(payload)?.let { return it }
                return runCatching {
                    jsonOf(aesEcb(Cipher.DECRYPT_MODE, discoveryKey(), payload, pad = true))
                }.getOrNull()
            }
            if (prefix == PREFIX_6699) {
                if (data.size < HEADER_6699_SIZE) return null
                val header = data.copyOfRange(0, HEADER_6699_SIZE)
                val length = ByteBuffer.wrap(header, 14, 4).int
                val end = minOf(data.size, HEADER_6699_SIZE + length + 4)
                val rest = data.copyOfRange(HEADER_6699_SIZE, end)
                if (rest.size < GCM_IV_SIZE + GCM_TAG_SIZE + SUFFIX_SIZE) return null
                val iv = rest.copyOfRange(0, GCM_IV_SIZE)
                val sealed = rest.copyOfRange(
                    GCM_IV_SIZE, rest.size - SUFFIX_SIZE
                )
                val plain = runCatching {
                    aesGcm(
                        Cipher.DECRYPT_MODE, discoveryKey(), iv, sealed,
                        header.copyOfRange(4, HEADER_6699_SIZE)
                    )
                }.getOrNull() ?: return null
                val payload = if (plain.size > RETCODE_SIZE &&
                    plain[0] != '{'.code.toByte()
                ) plain.copyOfRange(RETCODE_SIZE, plain.size) else plain
                return jsonOf(payload)
            }
            return runCatching {
                jsonOf(aesEcb(Cipher.DECRYPT_MODE, discoveryKey(), data, pad = true))
            }.getOrNull()
        }

        private fun jsonOf(bytes: ByteArray): JSONObject? =
            runCatching { JSONObject(String(bytes, Charsets.UTF_8).trimEnd('\u0000')) }
                .getOrNull()

        private fun localAddress(): String = runCatching {
            DatagramSocket().use { socket ->
                socket.connect(InetAddress.getByName("8.8.8.8"), 53)
                socket.localAddress.hostAddress
            }
        }.getOrDefault("0.0.0.0")

        /** RGB 0..255 to H 0..360, S and V 0..1000, the scale Tuya uses in DP 24. */
        private fun rgbToHsv(r: Int, g: Int, b: Int): Triple<Int, Int, Int> {
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val delta = max - min
            val rawHue = when {
                delta == 0 -> 0
                max == r -> 60 * (g - b) / delta
                max == g -> 120 + 60 * (b - r) / delta
                else -> 240 + 60 * (r - g) / delta
            }
            val h = if (rawHue < 0) rawHue + 360 else rawHue
            val s = if (max == 0) 0 else delta * 1000 / max
            val v = max * 1000 / 255
            return Triple(h, s, v)
        }

        private fun hsvHex(h: Int, s: Int, v: Int): String =
            "%04x%04x%04x".format(
                h.coerceIn(0, 360),
                s.coerceIn(0, 1000),
                v.coerceIn(0, 1000),
            )

        /** H 0-360 and S, V 0-1000 as 6 big-endian bytes, the scale of DP 61. */
        private fun hsvBytes(r: Int, g: Int, b: Int): ByteArray {
            val (h, s, rawV) = rgbToHsv(r, g, b)
            // Cheap strips drift to pink at very low levels before turning off:
            // below the dead band the segment is all zeros, which the controller
            // turns off (V=1 would be shown as the hue at full brightness on
            // firmwares that ignore V).
            if (rawV < DIM_OFF_LEVEL) return ByteArray(6)
            return byteArrayOf(
                (h shr 8).toByte(), h.toByte(),
                (s shr 8).toByte(), s.toByte(),
                (rawV shr 8).toByte(), rawV.toByte(),
            )
        }
    }
}
