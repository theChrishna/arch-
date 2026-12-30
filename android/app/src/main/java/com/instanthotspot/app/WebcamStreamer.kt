package com.instanthotspot.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.instanthotspot.ble.BleCrypto
import com.instanthotspot.ble.BlePairingStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Isolated encrypted Camera2 -> hardware H.264 TCP streamer for Mac webcam + OBS Virtual Camera.
 *
 * Security:
 * - Separate HKDF-SHA256 derived AES-256-GCM key ("IH-WEBCAM-KEY-V1") from existing pairing key.
 * - Fresh 12-byte nonce and strictly increasing seq per TCP frame.
 * - Off by default; only runs while the user taps Start Webcam.
 * - NEVER logs frame bytes, keys, or nonces.
 */
class WebcamStreamer(context: Context) {
    private val appCtx = context.applicationContext
    private val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val pairingStore = BlePairingStore(appCtx)
    private val cameraManager = appCtx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val secureRandom = SecureRandom()
    private val aadPrefix = "IH-WEBCAM-V1".toByteArray(Charsets.UTF_8)

    private val _isStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _status = MutableStateFlow("Ready")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _statsText = MutableStateFlow("—")
    val statsText: StateFlow<String> = _statsText.asStateFlow()

    private val running = AtomicBoolean(false)
    private val seq = AtomicLong(0L)

    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var senderThread: Thread? = null
    private var drainThread: Thread? = null

    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var captureSession: CameraCaptureSession? = null
    @Volatile private var encoder: MediaCodec? = null
    @Volatile private var encoderSurface: Surface? = null
    @Volatile private var previewSurface: Surface? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var cachedConfigBytes: ByteArray = ByteArray(0)
    @Volatile private var currentWidth = 1280
    @Volatile private var currentHeight = 720
    @Volatile private var currentFps = 30
    @Volatile private var currentRotation = 0
    @Volatile private var activePreviewTexture: SurfaceTexture? = null
    @Volatile private var activeDisplayRotation = 0

    private var sendQueue = ArrayBlockingQueue<OutboundFrame>(MAX_QUEUED_FRAMES)

    private sealed class OutboundFrame(val dropSafe: Boolean) {
        class Raw(val payload: ByteArray, val isKeyframe: Boolean) : OutboundFrame(!isKeyframe)
        object Stop : OutboundFrame(false)
    }

    fun loadSavedHost(): String = prefs.getString(KEY_HOST, "")
        ?.takeIf { it.isNotBlank() }
        ?: appCtx.getSharedPreferences("ih_remote_input", Context.MODE_PRIVATE)
            .getString("mac_host", "").orEmpty()

    fun loadSavedPort(): Int = prefs.getInt(KEY_PORT, DEFAULT_PORT)

    fun saveEndpoint(host: String, port: Int) {
        prefs.edit()
            .putString(KEY_HOST, host.trim())
            .putInt(KEY_PORT, port)
            .apply()
    }

    fun setPreviewTexture(texture: SurfaceTexture?) {
        activePreviewTexture = texture
    }

    @SuppressLint("MissingPermission")
    fun start(
        host: String,
        port: Int,
        useFrontCamera: Boolean,
        fullHd: Boolean,
        displayRotationDegrees: Int,
    ) {
        if (running.getAndSet(true)) return
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535) {
            running.set(false)
            _status.value = "Enter Mac IP and port"
            return
        }
        saveEndpoint(cleanHost, port)
        activeDisplayRotation = displayRotationDegrees
        cachedConfigBytes = ByteArray(0)
        seq.set(0L)
        sendQueue = ArrayBlockingQueue(MAX_QUEUED_FRAMES)
        _isStreaming.value = true
        _status.value = "Connecting to $cleanHost:$port..."
        _statsText.value = "—"

        val camId = chooseCameraId(useFrontCamera)
        if (camId == null) {
            failAndStop("No matching camera found")
            return
        }

        val chars = runCatching { cameraManager.getCameraCharacteristics(camId) }.getOrNull()
        val chosenSize = chooseVideoSize(chars, if (fullHd) 1920 else 1280, if (fullHd) 1080 else 720)
        currentWidth = chosenSize.width
        currentHeight = chosenSize.height
        currentFps = TARGET_FPS
        currentRotation = computeRelativeRotation(chars, useFrontCamera, displayRotationDegrees)

        val thread = HandlerThread("ih-webcam-cam").also { it.start() }
        camThread = thread
        camHandler = Handler(thread.looper)

        val sThread = Thread({
            runSenderLoop(cleanHost, port, camId, chosenSize, useFrontCamera)
        }, "ih-webcam-tx").apply {
            isDaemon = true
            start()
        }
        senderThread = sThread
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        if (!wasRunning && !_isStreaming.value) return
        _isStreaming.value = false
        _statsText.value = "—"
        if (wasRunning) {
            sendQueue.offer(OutboundFrame.Stop)
        }
        closeMediaAndCamera()
        runCatching { socket?.close() }
        socket = null
        camThread?.quitSafely()
        camThread = null
        camHandler = null
        if (_status.value.startsWith("Streaming") || _status.value.startsWith("Connecting")) {
            _status.value = "Stopped"
        }
    }

    @SuppressLint("MissingPermission")
    private fun runSenderLoop(
        host: String,
        port: Int,
        camId: String,
        size: Size,
        useFrontCamera: Boolean,
    ) {
        val deviceKey = pairingStore.readDeviceKey()
        if (deviceKey == null) {
            failAndStop("Pair with your Mac first")
            return
        }
        val keyBytes = BleCrypto.hkdfSha256(
            ikm = deviceKey,
            salt = "IH-WEBCAM-SALT-V1".toByteArray(Charsets.UTF_8),
            info = "IH-WEBCAM-KEY-V1".toByteArray(Charsets.UTF_8),
        )
        deviceKey.fill(0)
        val keySpec = SecretKeySpec(keyBytes, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        try {
            val sock = Socket()
            sock.tcpNoDelay = true
            runCatching { sock.trafficClass = 0x10 }
            sock.connect(InetSocketAddress(host, port), 5000)
            sock.soTimeout = 5000
            socket = sock
            val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 65536))

            // 1. Send HELLO so Mac authenticates the device key & replaces any stale session.
            val nameBytes = (Build.MODEL ?: "Android").toByteArray(Charsets.UTF_8).take(48).toByteArray()
            val hello = ByteBuffer.allocate(2 + nameBytes.size)
                .put(OP_HELLO)
                .put(nameBytes.size.toByte())
                .put(nameBytes)
                .array()
            writeEncryptedFrame(out, cipher, keySpec, hello)

            // 2. Send video configuration.
            val cfg = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .put(OP_CONFIG)
                .putShort(size.width.toShort())
                .putShort(size.height.toShort())
                .put(currentFps.toByte())
                .putShort(currentRotation.toShort())
                .array()
            writeEncryptedFrame(out, cipher, keySpec, cfg)

            // 3. Configure encoder + Camera2 now that encrypted TCP link is established.
            if (!setupEncoderAndCamera(camId, size, useFrontCamera)) {
                return
            }

            _status.value = "Streaming ${size.width}×${size.height} (${if (useFrontCamera) "Front" else "Back"})"
            Log.i(TAG, "WEBCAM started ${size.width}x${size.height}@${currentFps} rot=$currentRotation")

            var sentFrames = 0
            var sentBytes = 0L
            var statWindowStart = System.currentTimeMillis()
            var lastPingAt = statWindowStart

            while (running.get() && !sock.isClosed) {
                val item = sendQueue.poll(500, TimeUnit.MILLISECONDS)
                val now = System.currentTimeMillis()
                if (item == null) {
                    if (now - lastPingAt >= 4000L) {
                        writeEncryptedFrame(out, cipher, keySpec, byteArrayOf(OP_PING))
                        lastPingAt = now
                    }
                    continue
                }
                when (item) {
                    is OutboundFrame.Stop -> {
                        runCatching { writeEncryptedFrame(out, cipher, keySpec, byteArrayOf(OP_STOP)) }
                        break
                    }
                    is OutboundFrame.Raw -> {
                        writeEncryptedFrame(out, cipher, keySpec, item.payload)
                        sentFrames++
                        sentBytes += item.payload.size
                        lastPingAt = now
                    }
                }
                val elapsed = now - statWindowStart
                if (elapsed >= 1000L) {
                    val fps = (sentFrames * 1000.0 / elapsed)
                    val mbps = (sentBytes * 8.0) / (elapsed * 1000.0)
                    _statsText.value = String.format(java.util.Locale.US, "%.1f fps · %.2f Mbps", fps, mbps)
                    sentFrames = 0
                    sentBytes = 0L
                    statWindowStart = now
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.w(TAG, "WEBCAM stream error: ${t.javaClass.simpleName}")
                failAndStop("Disconnected: ${t.message ?: t.javaClass.simpleName}")
            }
        } finally {
            keyBytes.fill(0)
            closeMediaAndCamera()
            runCatching { socket?.close() }
            socket = null
            if (running.getAndSet(false)) {
                _isStreaming.value = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupEncoderAndCamera(camId: String, size: Size, useFrontCamera: Boolean): Boolean {
        return try {
            val bitrate = if (size.width >= 1920) 7_500_000 else 4_000_000
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, currentFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                )
                if (Build.VERSION.SDK_INT >= 29) {
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                }
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }

            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encSurf = codec.createInputSurface()
            codec.start()
            encoder = codec
            encoderSurface = encSurf

            val dThread = Thread({ drainEncoderLoop(codec) }, "ih-webcam-enc").apply {
                isDaemon = true
                start()
            }
            drainThread = dThread

            val handler = camHandler ?: error("Camera handler missing")
            cameraManager.openCamera(
                camId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (!running.get()) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                        createCaptureSession(camera, encSurf, size, useFrontCamera, handler)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        failAndStop("Camera disconnected")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        failAndStop("Camera error ($error)")
                    }
                },
                handler,
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "WEBCAM setup failed: ${t.javaClass.simpleName}")
            failAndStop("Camera/encoder failed: ${t.message ?: t.javaClass.simpleName}")
            false
        }
    }

    private fun createCaptureSession(
        camera: CameraDevice,
        encSurf: Surface,
        size: Size,
        useFrontCamera: Boolean,
        handler: Handler,
    ) {
        try {
            val targets = mutableListOf(encSurf)
            val tex = activePreviewTexture
            if (tex != null) {
                tex.setDefaultBufferSize(size.width, size.height)
                val pSurf = Surface(tex)
                previewSurface = pSurf
                targets.add(pSurf)
            }

            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!running.get()) {
                            session.close()
                            return
                        }
                        captureSession = session
                        runCatching {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                targets.forEach { addTarget(it) }
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(15, currentFps))
                            }
                            session.setRepeatingRequest(req.build(), null, handler)
                        }.onFailure { err ->
                            failAndStop("Capture request failed: ${err.message ?: err.javaClass.simpleName}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        failAndStop("Camera session failed (${if (useFrontCamera) "front" else "back"})")
                    }
                },
                handler,
            )
        } catch (t: Throwable) {
            failAndStop("Session error: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun drainEncoderLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 25_000L)
            } catch (_: Throwable) {
                break
            }
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = codec.outputFormat
                    val sps = fmt.getByteBuffer("csd-0")?.toByteArrayCopy()
                    val pps = fmt.getByteBuffer("csd-1")?.toByteArrayCopy()
                    val combined = combineAnnexB(sps, pps)
                    if (combined.isNotEmpty()) {
                        cachedConfigBytes = combined
                    }
                }
                outIdx >= 0 -> {
                    val buf = codec.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val chunk = ByteArray(info.size)
                        buf.get(chunk)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            cachedConfigBytes = ensureAnnexBStartCode(chunk)
                        } else {
                            val frameBytes = if (isKey && cachedConfigBytes.isNotEmpty() && !startsWithSps(chunk)) {
                                cachedConfigBytes + ensureAnnexBStartCode(chunk)
                            } else {
                                ensureAnnexBStartCode(chunk)
                            }
                            if (frameBytes.size <= MAX_H264_FRAME_BYTES) {
                                val payload = ByteBuffer.allocate(10 + frameBytes.size)
                                    .order(ByteOrder.LITTLE_ENDIAN)
                                    .put(OP_H264)
                                    .put(if (isKey) 1.toByte() else 0.toByte())
                                    .putLong(info.presentationTimeUs)
                                    .put(frameBytes)
                                    .array()
                                enqueueFrame(OutboundFrame.Raw(payload, isKey))
                            }
                        }
                    }
                    runCatching { codec.releaseOutputBuffer(outIdx, false) }
                }
            }
        }
    }

    private fun enqueueFrame(frame: OutboundFrame.Raw) {
        if (sendQueue.offer(frame)) return
        // Backpressure: drop an older non-keyframe (never keep growing latency).
        if (!frame.isKeyframe) {
            return
        }
        val drained = mutableListOf<OutboundFrame>()
        sendQueue.drainTo(drained)
        sendQueue.offer(frame)
    }

    private fun writeEncryptedFrame(
        out: DataOutputStream,
        cipher: Cipher,
        keySpec: SecretKeySpec,
        plaintext: ByteArray,
    ) {
        val seqNum = seq.incrementAndGet()
        val seqBe = BleCrypto.longToBytesBe(seqNum)
        val aad = ByteArray(aadPrefix.size + 1 + 8)
        System.arraycopy(aadPrefix, 0, aad, 0, aadPrefix.size)
        aad[aadPrefix.size] = VERSION
        System.arraycopy(seqBe, 0, aad, aadPrefix.size + 1, 8)

        val nonce = ByteArray(12)
        secureRandom.nextBytes(nonce)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val ctAndTag = cipher.doFinal(plaintext)

        val totalLen = 1 + 8 + nonce.size + ctAndTag.size
        out.writeInt(totalLen)
        out.writeByte(VERSION.toInt())
        out.write(seqBe)
        out.write(nonce)
        out.write(ctAndTag)
        out.flush()
    }

    private fun closeMediaAndCamera() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { encoder?.signalEndOfInputStream() }
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { encoderSurface?.release() }
        encoderSurface = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        drainThread = null
    }

    private fun failAndStop(message: String) {
        running.set(false)
        _isStreaming.value = false
        _statsText.value = "—"
        _status.value = message
        closeMediaAndCamera()
        runCatching { socket?.close() }
        socket = null
    }

    private fun chooseCameraId(useFront: Boolean): String? {
        val targetFacing = if (useFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        return runCatching {
            cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == targetFacing
            } ?: cameraManager.cameraIdList.firstOrNull()
        }.getOrNull()
    }

    private fun chooseVideoSize(chars: CameraCharacteristics?, wantW: Int, wantH: Int): Size {
        val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(MediaCodec::class.java)
            ?: map?.getOutputSizes(SurfaceTexture::class.java)
            ?: return Size(1280, 720)
        return sizes.firstOrNull { it.width == wantW && it.height == wantH }
            ?: sizes.filter { it.width in 640..1920 && it.height in 480..1080 }
                .minByOrNull { abs(it.width - wantW) + abs(it.height - wantH) }
            ?: Size(1280, 720)
    }

    private fun computeRelativeRotation(
        chars: CameraCharacteristics?,
        useFront: Boolean,
        displayRotationDegrees: Int,
    ): Int {
        val sensor = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        return if (useFront) {
            val res = (sensor + displayRotationDegrees) % 360
            (360 - res) % 360
        } else {
            (sensor - displayRotationDegrees + 360) % 360
        }
    }

    private fun ByteBuffer.toByteArrayCopy(): ByteArray {
        val dup = duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    private fun ensureAnnexBStartCode(data: ByteArray): ByteArray {
        if (data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte()) {
            return data
        }
        if (data.size >= 3 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte()) {
            return data
        }
        return ANNEX_B_START_CODE + data
    }

    private fun combineAnnexB(sps: ByteArray?, pps: ByteArray?): ByteArray {
        val parts = mutableListOf<ByteArray>()
        if (sps != null && sps.isNotEmpty()) parts.add(ensureAnnexBStartCode(sps))
        if (pps != null && pps.isNotEmpty()) parts.add(ensureAnnexBStartCode(pps))
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var off = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    private fun startsWithSps(data: ByteArray): Boolean {
        val offset = when {
            data.size >= 5 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte() -> 4
            data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte() -> 3
            else -> return false
        }
        return (data[offset].toInt() and 0x1F) == 7
    }

    companion object {
        private const val TAG = "IH_WEBCAM"
        private const val PREFS_NAME = "ih_webcam"
        private const val KEY_HOST = "mac_host"
        private const val KEY_PORT = "mac_port"
        const val DEFAULT_PORT = 49557
        private const val TARGET_FPS = 30
        private const val MAX_QUEUED_FRAMES = 6
        private const val MAX_H264_FRAME_BYTES = 2 * 1024 * 1024
        private const val VERSION: Byte = 0x01

        private const val OP_HELLO: Byte = 0x01
        private const val OP_CONFIG: Byte = 0x02
        private const val OP_H264: Byte = 0x03
        private const val OP_STOP: Byte = 0x04
        private const val OP_PING: Byte = 0x05

        private val ANNEX_B_START_CODE = byteArrayOf(0, 0, 0, 1)
    }
}
