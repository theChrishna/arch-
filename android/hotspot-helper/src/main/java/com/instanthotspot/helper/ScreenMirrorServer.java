package com.instanthotspot.helper;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Isolated shell-level screen mirroring server (UID 2000).
 * Uses DisplayManager.createVirtualDisplay(5) -> hardware H.264 MediaCodec (proven on
 * S24 Android 17 / SDK 37 and Tab A9 Android 16 / SDK 36 with zero MediaProjection prompt),
 * and InputManagerGlobal.injectInputEvent for touch, scroll, keys, text, and Back/Home/Recents.
 *
 * Security:
 * - Only runs when explicitly started by the UID-authenticated app via TX_START_MIRROR.
 * - Uses only the derived AES-256-GCM mirror key ("IH-MIRROR-KEY-V1"); zeroes it on stop.
 * - NEVER logs screen pixels, frame contents, typed text, or keys.
 */
final class ScreenMirrorServer {
    private static final byte VERSION = 0x01;
    private static final int GCM_NONCE_LEN = 12;
    private static final int GCM_TAG_LEN = 16;
    private static final int MAX_FRAME_BYTES = 4 * 1024 * 1024;
    private static final int MAX_CTRL_BYTES = 64 * 1024;
    private static final int TARGET_FPS = 60;
    // Keep queue shallow so a rare Wi-Fi stall never builds 0.9 s of stale lag.
    private static final int MAX_QUEUED = 12;

    private static final byte OP_HELLO = 0x01;
    private static final byte OP_CONFIG = 0x02;
    private static final byte OP_H264 = 0x03;
    private static final byte OP_STOP = 0x04;
    private static final byte OP_PING = 0x05;

    private static final byte OP_TOUCH = 0x10;
    private static final byte OP_SCROLL = 0x11;
    private static final byte OP_KEY = 0x12;
    private static final byte OP_TEXT = 0x13;
    private static final byte OP_NAV = 0x14;
    private static final byte OP_CTRL_PING = 0x15;
    private static final byte OP_REQ_KEYFRAME = 0x16;
    private static final byte OP_PINCH = 0x17;
    private static final byte OP_SCREEN_POWER = 0x18;

    private static final byte[] AAD_PREFIX = "IH-MIRROR-V1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] UDP_AAD_PREFIX = "IH-MIRROR-U1".getBytes(StandardCharsets.UTF_8);
    private static final int UDP_CHUNK_BYTES = 1200;
    private static final byte[] ANNEX_B_START = new byte[]{0, 0, 0, 1};

    private final Consumer<String> logger;
    private final ScreenMirrorAudio audio;
    private final Object udpSendLock = new Object();
    private final SecureRandom random = new SecureRandom();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong txSeq = new AtomicLong(0L);
    private final AtomicLong udpSeq = new AtomicLong(0L);

    private volatile String status = "Idle";
    private volatile String lastError = "";
    private volatile Socket socket;
    private volatile DatagramSocket udpSocket;
    private volatile InetAddress udpAddr;
    private volatile int udpPort = 49561;
    private volatile int nextFrameId = 1;
    private final byte[] udpNoncePrefix = new byte[4];
    private volatile MediaCodec encoder;
    private volatile Surface encoderSurface;
    private volatile VirtualDisplay virtualDisplay;
    private volatile byte[] cachedConfig = new byte[0];
    private volatile int logicalW = 1080;
    private volatile int logicalH = 2340;
    private volatile int logicalRot = 0;
    private volatile int encW = 590;
    private volatile int encH = 1280;
    private volatile boolean activeHevc = false;
    private volatile long touchDownTimeMs = 0L;
    private volatile boolean touchIsDown = false;
    private volatile long pinchDownTimeMs = 0L;
    private volatile boolean pinchIsDown = false;
    private volatile float lastPinchX0 = 0f;
    private volatile float lastPinchY0 = 0f;
    private volatile float lastPinchX1 = 0f;
    private volatile float lastPinchY1 = 0f;
    private volatile boolean physicalScreenOff = false;

    private Thread txThread;
    private Thread rxThread;
    private Thread drainThread;
    private ArrayBlockingQueue<byte[]> txQueue = new ArrayBlockingQueue<>(MAX_QUEUED);

    private final Object imLock = new Object();
    private Object inputManager;
    private Method injectMethod;

    ScreenMirrorServer(Consumer<String> logger) {
        this.logger = logger;
        this.audio = new ScreenMirrorAudio(logger);
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (physicalScreenOff) {
                    setPhysicalScreenOff(false);
                }
            }, "ih-mirror-screen-restore"));
        } catch (Throwable ignored) {}
    }

    void setBaseContext(android.content.Context ctx) {
        this.audio.setBaseContext(ctx);
    }

    boolean isRunning() {
        return running.get();
    }

    Bundle getStatusBundle() {
        Bundle b = new Bundle();
        b.putBoolean("running", running.get());
        b.putString("status", status);
        b.putString("error", lastError);
        b.putInt("width", encW);
        b.putInt("height", encH);
        return b;
    }

    synchronized boolean start(String host, int port, String deviceName, int maxDim, int bitrate, byte[] derivedKey) {
        stop();
        if (host == null || host.trim().isEmpty() || port < 1 || port > 65535) {
            lastError = "Invalid endpoint";
            status = "Error";
            return false;
        }
        if (derivedKey == null || derivedKey.length != 32) {
            lastError = "Invalid mirror key";
            status = "Error";
            return false;
        }

        final String cleanHost = host.trim();
        final String cleanName = (deviceName == null || deviceName.trim().isEmpty()) ? Build.MODEL : deviceName.trim();
        final int safeMaxDim = Math.max(640, Math.min(maxDim, 2560));
        final int safeBitrate = Math.max(2_000_000, Math.min(bitrate, 20_000_000));
        final byte[] keyCopy = Arrays.copyOf(derivedKey, derivedKey.length);

        running.set(true);
        lastError = "";
        status = "Connecting";
        txSeq.set(0L);
        udpSeq.set(0L);
        nextFrameId = 1;
        random.nextBytes(udpNoncePrefix);
        cachedConfig = new byte[0];
        txQueue = new ArrayBlockingQueue<>(MAX_QUEUED);

        txThread = new Thread(() -> runSession(cleanHost, port, cleanName, safeMaxDim, safeBitrate, keyCopy), "ih-mirror-tx");
        txThread.setDaemon(true);
        txThread.start();
        return true;
    }

    synchronized void stop() {
        boolean was = running.getAndSet(false);
        touchIsDown = false;
        pinchIsDown = false;
        if (physicalScreenOff) {
            setPhysicalScreenOff(false);
        }
        audio.stop();
        releaseCapture();
        closeQuietly(socket);
        socket = null;
        if (udpSocket != null) {
            try { udpSocket.close(); } catch (Throwable ignored) {}
            udpSocket = null;
        }
        if (txThread != null) {
            txThread.interrupt();
            txThread = null;
        }
        if (rxThread != null) {
            rxThread.interrupt();
            rxThread = null;
        }
        status = "Stopped";
        if (was) {
            logger.accept("MIRROR stopped");
        }
    }

    private void runSession(String host, int port, String deviceName, int maxDim, int bitrate, byte[] keyBytes) {
        SecretKeySpec keySpec = new SecretKeySpec(keyBytes, "AES");
        try {
            Socket s = new Socket();
            s.setTcpNoDelay(true);
            try { s.setTrafficClass(0x10); } catch (Throwable ignored) {}
            s.connect(new InetSocketAddress(host, port), 5000);
            s.setSoTimeout(0);
            socket = s;

            final DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 131072));
            // USB-C loopback (127.0.0.1 via adb reverse) is TCP-only and has ~300+ Mbps & <1 ms
            // latency, so send video + audio straight over TCP; over Wi-Fi use encrypted UDP.
            final boolean useTcpMedia = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
            try { s.setSendBufferSize(useTcpMedia ? 524288 : 131072); } catch (Throwable ignored) {}
            final DataInputStream inp = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16384));
            final Cipher txCipher = Cipher.getInstance("AES/GCM/NoPadding");

            if (!useTcpMedia) {
                DatagramSocket uSock = new DatagramSocket();
                try { uSock.setTrafficClass(0x10); } catch (Throwable ignored) {}
                try { uSock.setSendBufferSize(524288); } catch (Throwable ignored) {}
                udpSocket = uSock;
                udpAddr = s.getInetAddress();
                udpPort = port + 1;
            } else {
                udpSocket = null;
                udpAddr = null;
                logger.accept("MIRROR transport=USB-TCP (127.0.0.1)");
            }

            // Capture system playback audio (REMOTE_SUBMIX) and stream over UDP (Wi-Fi) or TCP (USB-C).
            final Cipher audioCipher = Cipher.getInstance("AES/GCM/NoPadding");
            final SecretKeySpec audioKeySpec = new SecretKeySpec(Arrays.copyOf(keyBytes, keyBytes.length), "AES");
            final DatagramSocket aSock = udpSocket;
            final InetAddress aAddr = udpAddr;
            final int aPort = udpPort;
            audio.start(audioPayload -> {
                if (!running.get()) return;
                if (useTcpMedia) {
                    writeEncrypted(out, audioCipher, audioKeySpec, audioPayload);
                } else if (aSock != null && aAddr != null) {
                    writeEncryptedUdpRaw(aSock, aAddr, aPort, audioCipher, audioKeySpec, audioPayload);
                }
            });

            // 1. Authenticate with HELLO
            byte[] nameBytes = deviceName.getBytes(StandardCharsets.UTF_8);
            int nameLen = Math.min(nameBytes.length, 48);
            ByteBuffer hello = ByteBuffer.allocate(2 + nameLen);
            hello.put(OP_HELLO).put((byte) nameLen).put(nameBytes, 0, nameLen);
            writeEncrypted(out, txCipher, keySpec, hello.array());

            // 2. Start control RX thread
            final byte[] rxKey = Arrays.copyOf(keyBytes, keyBytes.length);
            rxThread = new Thread(() -> runRxLoop(s, inp, rxKey), "ih-mirror-rx");
            rxThread.setDaemon(true);
            rxThread.start();

            // 3. Read display info & start capture + encoder
            int[] disp = readDisplayInfo();
            logicalW = disp[0];
            logicalH = disp[1];
            logicalRot = disp[2];
            startCaptureForCurrentDisplay(maxDim, bitrate, out, txCipher, keySpec);

            status = "Mirroring " + encW + "x" + encH;
            logger.accept("MIRROR started host=" + host + ":" + port + " disp=" + logicalW + "x" + logicalH + " enc=" + encW + "x" + encH);

            // Note: keep first keyframe clean on UDP startup; request a second sync frame shortly after.
            final MediaCodec syncCodec = encoder;
            new Thread(() -> {
                try {
                    Thread.sleep(250);
                    if (running.get() && encoder == syncCodec) requestSyncFrame();
                    Thread.sleep(600);
                    if (running.get() && encoder == syncCodec) requestSyncFrame();
                } catch (InterruptedException ignored) {}
            }, "ih-mirror-sync").start();

            long lastPing = System.currentTimeMillis();
            long lastDispCheck = lastPing;
            long statStart = lastPing;
            long txFramesWindow = 0L;
            long txWriteMsWindow = 0L;
            long txMaxWriteMs = 0L;
            statEncFrames.set(0L);
            statDroppedFrames.set(0L);
            statTxBytes.set(0L);
            while (running.get() && !s.isClosed()) {
                byte[] payload = txQueue.poll(16, TimeUnit.MILLISECONDS);
                long now = System.currentTimeMillis();
                if (payload != null) {
                    long w0 = System.currentTimeMillis();
                    if (payload[0] == OP_H264 && !useTcpMedia && udpSocket != null && udpAddr != null) {
                        writeEncryptedUdpFrame(udpSocket, udpAddr, udpPort, txCipher, keySpec, payload);
                    } else {
                        writeEncrypted(out, txCipher, keySpec, payload);
                    }
                    long wMs = System.currentTimeMillis() - w0;
                    txWriteMsWindow += wMs;
                    if (wMs > txMaxWriteMs) txMaxWriteMs = wMs;
                    txFramesWindow++;
                    statTxBytes.addAndGet(payload.length);
                    lastPing = now;
                } else if (now - lastPing >= 4000L) {
                    writeEncrypted(out, txCipher, keySpec, new byte[]{OP_PING});
                    lastPing = now;
                }

                long statElapsed = now - statStart;
                if (statElapsed >= 3000L) {
                    double encFps = statEncFrames.getAndSet(0L) * 1000.0 / statElapsed;
                    double txFps = txFramesWindow * 1000.0 / statElapsed;
                    double kbps = statTxBytes.getAndSet(0L) * 8.0 / statElapsed;
                    long drops = statDroppedFrames.getAndSet(0L);
                    double avgW = txFramesWindow > 0 ? (double) txWriteMsWindow / txFramesWindow : 0.0;
                    logger.accept(String.format(java.util.Locale.US,
                        "MIRROR stats encFps=%.1f txFps=%.1f kbps=%.0f drops=%d q=%d avgW=%.1fms maxW=%dms",
                        encFps, txFps, kbps, drops, txQueue.size(), avgW, txMaxWriteMs));
                    txFramesWindow = 0L;
                    txWriteMsWindow = 0L;
                    txMaxWriteMs = 0L;
                    statStart = now;
                }

                // Detect portrait <-> landscape rotation changes and rebuild VirtualDisplay + encoder cleanly.
                if (now - lastDispCheck >= 900L) {
                    lastDispCheck = now;
                    int[] cur = readDisplayInfo();
                    if (cur[0] != logicalW || cur[1] != logicalH || cur[2] != logicalRot) {
                        logicalW = cur[0];
                        logicalH = cur[1];
                        logicalRot = cur[2];
                        logger.accept("MIRROR rotated disp=" + logicalW + "x" + logicalH + " rot=" + logicalRot);
                        releaseCapture();
                        txQueue.clear();
                        startCaptureForCurrentDisplay(maxDim, bitrate, out, txCipher, keySpec);
                        status = "Mirroring " + encW + "x" + encH;
                    }
                }
            }

            try { writeEncrypted(out, txCipher, keySpec, new byte[]{OP_STOP}); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            if (running.get()) {
                lastError = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
                status = "Disconnected";
                logger.accept("WARN: MIRROR session error: " + t.getClass().getSimpleName());
            }
        } finally {
            audio.stop();
            Arrays.fill(keyBytes, (byte) 0);
            releaseCapture();
            closeQuietly(socket);
            socket = null;
            running.set(false);
            if (!"Error".equals(status) && !"Disconnected".equals(status)) {
                status = "Stopped";
            }
        }
    }

    private void startCaptureForCurrentDisplay(
        int maxDim,
        int bitrate,
        DataOutputStream out,
        Cipher txCipher,
        SecretKeySpec keySpec
    ) throws Exception {
        int w = logicalW;
        int h = logicalH;
        if (Math.max(w, h) > maxDim) {
            double s = (double) maxDim / Math.max(w, h);
            w = ((int) Math.round(w * s)) & ~1;
            h = ((int) Math.round(h * s)) & ~1;
        }
        w = Math.max(256, w & ~1);
        h = Math.max(256, h & ~1);
        encW = w;
        encH = h;
        cachedConfig = new byte[0];

        // Use hardware H.264 (proven 58+ fps on S24 vs HEVC's 12-14 fps encoder cap) over
        // encrypted UDP so 5 GHz & 6 GHz both stay smooth without TCP head-of-line stalls.
        boolean useHevc = false;
        String mime = MediaFormat.MIMETYPE_VIDEO_AVC;
        int effectiveBitrate = bitrate;
        activeHevc = false;

        ByteBuffer cfg = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        cfg.put(OP_CONFIG)
            .putShort((short) logicalW)
            .putShort((short) logicalH)
            .putShort((short) encW)
            .putShort((short) encH)
            .put((byte) logicalRot)
            .put((byte) TARGET_FPS)
            .put((byte) (useHevc ? 1 : 0));
        writeEncrypted(out, txCipher, keySpec, cfg.array());

        MediaFormat fmt = MediaFormat.createVideoFormat(mime, encW, encH);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS);
        fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, TARGET_FPS);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3);
        fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L);
        if (Build.VERSION.SDK_INT >= 29) {
            fmt.setInteger(MediaFormat.KEY_LATENCY, 0);
            fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            fmt.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, (float) TARGET_FPS);
            fmt.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
        }
        try {
            fmt.setInteger("vendor.qti-ext-enc-low-latency.enable", 1);
        } catch (Throwable ignored) {}
        try {
            fmt.setInteger("low-latency", 1);
        } catch (Throwable ignored) {}
        if (!useHevc) {
            try {
                fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            } catch (Throwable ignored) {}
        }

        final MediaCodec codec = MediaCodec.createEncoderByType(mime);
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Throwable profileErr) {
            if (!useHevc) {
                fmt.removeKey(MediaFormat.KEY_PROFILE);
            }
            try { fmt.removeKey("vendor.qti-ext-enc-low-latency.enable"); } catch (Throwable ignored) {}
            try { fmt.removeKey("low-latency"); } catch (Throwable ignored) {}
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        logger.accept("MIRROR codec=" + (useHevc ? "HEVC" : "H264")
            + " encoder=" + codec.getName()
            + " bitrate=" + (effectiveBitrate / 1_000_000.0) + "Mbps VBR I=3 cap60 noBFrames");
        final Surface surf = codec.createInputSurface();
        codec.start();
        encoder = codec;
        encoderSurface = surf;

        Method createVd = DisplayManager.class.getMethod(
            "createVirtualDisplay",
            String.class, int.class, int.class, int.class, Surface.class
        );
        virtualDisplay = (VirtualDisplay) createVd.invoke(null, "ih_mirror", encW, encH, Display.DEFAULT_DISPLAY, surf);
        if (virtualDisplay == null) {
            throw new IllegalStateException("createVirtualDisplay returned null");
        }

        // Request an immediate sync frame so Mac displays the screen right away.
        try {
            Bundle req = new Bundle();
            req.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(req);
        } catch (Throwable ignored) {}

        drainThread = new Thread(() -> drainEncoder(codec), "ih-mirror-enc");
        drainThread.setDaemon(true);
        drainThread.start();
    }

    private void drainEncoder(MediaCodec codec) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running.get() && encoder == codec) {
            int outIdx;
            try {
                outIdx = codec.dequeueOutputBuffer(info, 30_000L);
            } catch (Throwable ignored) {
                break;
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat ofmt = codec.getOutputFormat();
                byte[] sps = copyBuf(ofmt.getByteBuffer("csd-0"));
                byte[] pps = copyBuf(ofmt.getByteBuffer("csd-1"));
                byte[] combined = combineAnnexB(sps, pps);
                if (combined.length > 0) cachedConfig = combined;
            } else if (outIdx >= 0) {
                try {
                    ByteBuffer buf = codec.getOutputBuffer(outIdx);
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        byte[] chunk = new byte[info.size];
                        buf.get(chunk);

                        boolean isCfg = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        if (isCfg) {
                            cachedConfig = ensureAnnexB(chunk);
                        } else {
                            byte[] frameData;
                            if (isKey && cachedConfig.length > 0 && !startsWithConfig(chunk, activeHevc)) {
                                byte[] b = ensureAnnexB(chunk);
                                frameData = new byte[cachedConfig.length + b.length];
                                System.arraycopy(cachedConfig, 0, frameData, 0, cachedConfig.length);
                                System.arraycopy(b, 0, frameData, cachedConfig.length, b.length);
                            } else {
                                frameData = ensureAnnexB(chunk);
                            }
                            if (frameData.length <= MAX_FRAME_BYTES) {
                                ByteBuffer p = ByteBuffer.allocate(10 + frameData.length).order(ByteOrder.LITTLE_ENDIAN);
                                p.put(OP_H264).put((byte) (isKey ? 1 : 0)).putLong(info.presentationTimeUs).put(frameData);
                                enqueueTx(p.array(), isKey);
                            }
                        }
                    }
                } finally {
                    try { codec.releaseOutputBuffer(outIdx, false); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private final AtomicLong statEncFrames = new AtomicLong(0L);
    private final AtomicLong statDroppedFrames = new AtomicLong(0L);
    private final AtomicLong statTxBytes = new AtomicLong(0L);

    private void enqueueTx(byte[] payload, boolean isKey) {
        statEncFrames.incrementAndGet();
        if (txQueue.offer(payload)) return;
        // On a keyframe, drop stale backlog and immediately send the clean keyframe.
        if (isKey) {
            List<byte[]> dropped = new ArrayList<>();
            txQueue.drainTo(dropped);
            statDroppedFrames.addAndGet(dropped.size());
            txQueue.offer(payload);
        } else {
            // Only drop this single overflow frame & ask for a sync frame — never nuke the whole queue!
            statDroppedFrames.incrementAndGet();
            long now = System.currentTimeMillis();
            if (now - lastSyncReqMs >= 500L) {
                lastSyncReqMs = now;
                requestSyncFrame();
            }
        }
    }

    private volatile long lastSyncReqMs = 0L;

    private void requestSyncFrame() {
        MediaCodec c = encoder;
        if (c == null) return;
        try {
            Bundle req = new Bundle();
            req.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(req);
        } catch (Throwable ignored) {}
    }

    private void runRxLoop(Socket s, DataInputStream inp, byte[] keyBytes) {
        long lastRxSeq = 0L;
        try {
            SecretKeySpec spec = new SecretKeySpec(keyBytes, "AES");
            Cipher rxCipher = Cipher.getInstance("AES/GCM/NoPadding");
            while (running.get() && !s.isClosed()) {
                int len = inp.readInt();
                if (len < 1 + 8 + GCM_NONCE_LEN + GCM_TAG_LEN + 1 || len > MAX_CTRL_BYTES) {
                    break;
                }
                byte[] frame = new byte[len];
                inp.readFully(frame);
                byte ver = frame[0];
                if (ver != VERSION) break;

                long seq = 0L;
                for (int i = 0; i < 8; i++) {
                    seq = (seq << 8) | (frame[1 + i] & 0xFFL);
                }
                if (seq <= lastRxSeq) break;

                byte[] aad = new byte[AAD_PREFIX.length + 1 + 8];
                System.arraycopy(AAD_PREFIX, 0, aad, 0, AAD_PREFIX.length);
                aad[AAD_PREFIX.length] = ver;
                System.arraycopy(frame, 1, aad, AAD_PREFIX.length + 1, 8);

                rxCipher.init(Cipher.DECRYPT_MODE, spec, new GCMParameterSpec(128, frame, 9, GCM_NONCE_LEN));
                rxCipher.updateAAD(aad);
                byte[] pt = rxCipher.doFinal(frame, 21, frame.length - 21);
                lastRxSeq = seq;
                handleControl(pt);
                Arrays.fill(pt, (byte) 0);
            }
        } catch (Throwable ignored) {
            // Peer closed or stopped.
        } finally {
            audio.stop();
            Arrays.fill(keyBytes, (byte) 0);
            if (running.get()) {
                stop();
            }
        }
    }

    private void handleControl(byte[] pt) {
        if (pt.length == 0) return;
        byte op = pt[0];
        ByteBuffer bb = ByteBuffer.wrap(pt).order(ByteOrder.LITTLE_ENDIAN);
        switch (op) {
            case OP_TOUCH: {
                if (pt.length < 10) return;
                int action = pt[1] & 0xFF;
                float nx = clamp01(bb.getFloat(2));
                float ny = clamp01(bb.getFloat(6));
                injectTouch(action, nx * logicalW, ny * logicalH);
                break;
            }
            case OP_SCROLL: {
                if (pt.length < 17) return;
                float nx = clamp01(bb.getFloat(1));
                float ny = clamp01(bb.getFloat(5));
                float hScroll = bb.getFloat(9);
                float vScroll = bb.getFloat(13);
                injectScroll(nx * logicalW, ny * logicalH, hScroll, vScroll);
                break;
            }
            case OP_KEY: {
                if (pt.length < 9) return;
                int keyCode = bb.getInt(1);
                int meta = bb.getInt(5);
                injectKeyTap(keyCode, meta);
                break;
            }
            case OP_TEXT: {
                if (pt.length < 3) return;
                int strLen = bb.getShort(1) & 0xFFFF;
                if (strLen == 0 || pt.length < 3 + strLen) return;
                String text = new String(pt, 3, strLen, StandardCharsets.UTF_8);
                injectText(text);
                break;
            }
            case OP_NAV: {
                if (pt.length < 2) return;
                int nav = pt[1] & 0xFF;
                if (nav == 1) injectKeyTap(KeyEvent.KEYCODE_BACK, 0);
                else if (nav == 2) injectKeyTap(KeyEvent.KEYCODE_HOME, 0);
                else if (nav == 3) injectKeyTap(KeyEvent.KEYCODE_APP_SWITCH, 0);
                else if (nav == 4) {
                    if (physicalScreenOff) setPhysicalScreenOff(false);
                    injectKeyTap(KeyEvent.KEYCODE_WAKEUP, 0);
                }
                break;
            }
            case OP_SCREEN_POWER: {
                if (pt.length < 2) return;
                boolean turnOn = (pt[1] != 0);
                setPhysicalScreenOff(!turnOn);
                break;
            }
            case OP_CTRL_PING:
                break;
            case OP_REQ_KEYFRAME:
                requestSyncFrame();
                break;
            case OP_PINCH: {
                if (pt.length < 14) return;
                int action = pt[1] & 0xFF;
                float nx = clamp01(bb.getFloat(2));
                float ny = clamp01(bb.getFloat(6));
                float scale = bb.getFloat(10);
                if (Float.isNaN(scale) || Float.isInfinite(scale)) return;
                injectPinch(action, nx * logicalW, ny * logicalH, scale);
                break;
            }
            default:
                break;
        }
    }

    private void injectTouch(int action, float x, float y) {
        if (action == 0 && pinchIsDown) {
            releaseActivePinch();
        }
        long now = SystemClock.uptimeMillis();
        int meAction;
        if (action == 0) {
            touchDownTimeMs = now;
            touchIsDown = true;
            meAction = MotionEvent.ACTION_DOWN;
        } else if (action == 1) {
            if (!touchIsDown) {
                touchDownTimeMs = now;
                touchIsDown = true;
                meAction = MotionEvent.ACTION_DOWN;
            } else {
                meAction = MotionEvent.ACTION_MOVE;
            }
        } else {
            touchIsDown = false;
            meAction = MotionEvent.ACTION_UP;
        }

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = (meAction == MotionEvent.ACTION_UP) ? 0f : 1f;
        coords[0].size = 1f;

        MotionEvent ev = MotionEvent.obtain(
            touchDownTimeMs, now, meAction, 1, props, coords, 0, 0,
            1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        );
        try {
            injectInput(ev);
        } finally {
            ev.recycle();
        }
    }

    private void releaseActivePinch() {
        if (!pinchIsDown) return;
        long now = Math.max(pinchDownTimeMs, SystemClock.uptimeMillis());
        MotionEvent p1Up = obtainTwoPointer(
            pinchDownTimeMs, now,
            MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            lastPinchX0, lastPinchY0, 1f,
            lastPinchX1, lastPinchY1, 0f
        );
        try {
            injectInput(p1Up);
        } finally {
            p1Up.recycle();
        }
        MotionEvent p0Up = obtainOnePointer(
            pinchDownTimeMs, now + 1, MotionEvent.ACTION_UP, lastPinchX0, lastPinchY0, 0f
        );
        try {
            injectInput(p0Up);
        } finally {
            p0Up.recycle();
        }
        pinchIsDown = false;
    }

    private void injectPinch(int action, float cx, float cy, float scale) {
        float clampedScale = Math.max(0.15f, Math.min(4.0f, scale));
        float minDim = Math.min(logicalW, logicalH);
        float baseR = minDim * 0.22f;
        float r = Math.max(minDim * 0.04f, Math.min(minDim * 0.46f, baseR * clampedScale));
        float off = r * 0.70710678f;
        float maxX = Math.max(12f, logicalW - 12f);
        float maxY = Math.max(12f, logicalH - 12f);
        float x0 = Math.max(12f, Math.min(maxX, cx - off));
        float y0 = Math.max(12f, Math.min(maxY, cy - off));
        float x1 = Math.max(12f, Math.min(maxX, cx + off));
        float y1 = Math.max(12f, Math.min(maxY, cy + off));

        if (action == 0) {
            if (pinchIsDown) releaseActivePinch();
            if (touchIsDown) injectTouch(2, cx, cy);
            long now = SystemClock.uptimeMillis();
            pinchDownTimeMs = now;
            pinchIsDown = true;
            lastPinchX0 = x0;
            lastPinchY0 = y0;
            lastPinchX1 = x1;
            lastPinchY1 = y1;
            MotionEvent p0Down = obtainOnePointer(pinchDownTimeMs, now, MotionEvent.ACTION_DOWN, x0, y0, 1f);
            try {
                injectInput(p0Down);
            } finally {
                p0Down.recycle();
            }
            MotionEvent p1Down = obtainTwoPointer(
                pinchDownTimeMs, now + 1,
                MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                x0, y0, 1f, x1, y1, 1f
            );
            try {
                injectInput(p1Down);
            } finally {
                p1Down.recycle();
            }
        } else if (action == 1) {
            if (!pinchIsDown) {
                injectPinch(0, cx, cy, clampedScale);
                return;
            }
            long now = Math.max(pinchDownTimeMs, SystemClock.uptimeMillis());
            lastPinchX0 = x0;
            lastPinchY0 = y0;
            lastPinchX1 = x1;
            lastPinchY1 = y1;
            MotionEvent move = obtainTwoPointer(
                pinchDownTimeMs, now, MotionEvent.ACTION_MOVE,
                x0, y0, 1f, x1, y1, 1f
            );
            try {
                injectInput(move);
            } finally {
                move.recycle();
            }
        } else {
            lastPinchX0 = x0;
            lastPinchY0 = y0;
            lastPinchX1 = x1;
            lastPinchY1 = y1;
            releaseActivePinch();
        }
    }

    private static MotionEvent obtainOnePointer(long downTime, long eventTime, int action, float x, float y, float pressure) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = pressure;
        coords[0].size = 1f;
        return MotionEvent.obtain(downTime, eventTime, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    private static MotionEvent obtainTwoPointer(
        long downTime, long eventTime, int action,
        float x0, float y0, float p0, float x1, float y1, float p1
    ) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[2];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        props[1] = new MotionEvent.PointerProperties();
        props[1].id = 1;
        props[1].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x0;
        coords[0].y = y0;
        coords[0].pressure = p0;
        coords[0].size = 1f;
        coords[1] = new MotionEvent.PointerCoords();
        coords[1].x = x1;
        coords[1].y = y1;
        coords[1].pressure = p1;
        coords[1].size = 1f;
        return MotionEvent.obtain(downTime, eventTime, action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    private void injectScroll(float x, float y, float hScroll, float vScroll) {
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll);
        coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);

        MotionEvent ev = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0,
            1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
        );
        try {
            injectInput(ev);
        } finally {
            ev.recycle();
        }
    }

    private void injectKeyTap(int keyCode, int metaState) {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(
            now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        KeyEvent up = new KeyEvent(
            now, now + 8, KeyEvent.ACTION_UP, keyCode, 0, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        injectInput(down);
        injectInput(up);
    }

    private synchronized void setPhysicalScreenOff(boolean off) {
        int scMode = off ? 0 : 2; // POWER_MODE_OFF=0, POWER_MODE_NORMAL=2
        // 1) Direct SurfaceControl (verified on Samsung Android 16 SM-X115, UID 2000 shell).
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            long[] ids = (long[]) sc.getMethod("getPhysicalDisplayIds").invoke(null);
            if (ids != null && ids.length > 0) {
                android.os.IBinder tok = (android.os.IBinder) sc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
                if (tok != null) {
                    sc.getMethod("setDisplayPowerMode", android.os.IBinder.class, int.class).invoke(null, tok, scMode);
                    physicalScreenOff = off;
                    logger.accept("MIRROR physical screen off=" + off + " via=SurfaceControl");
                    return;
                }
            }
        } catch (Throwable t) {
            logger.accept("WARN: MIRROR SurfaceControl power failed: " + t.getClass().getSimpleName());
        }

        // 2) Android 14+ DisplayControl fallback (services.jar).
        try {
            try { System.loadLibrary("android_servers"); } catch (Throwable ignored) {}
            ClassLoader cl = new dalvik.system.PathClassLoader("/system/framework/services.jar", ScreenMirrorServer.class.getClassLoader());
            Class<?> dc = cl.loadClass("com.android.server.display.DisplayControl");
            long[] ids = (long[]) dc.getMethod("getPhysicalDisplayIds").invoke(null);
            if (ids != null && ids.length > 0) {
                android.os.IBinder tok = (android.os.IBinder) dc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
                if (tok != null) {
                    Class<?> sc = Class.forName("android.view.SurfaceControl");
                    sc.getMethod("setDisplayPowerMode", android.os.IBinder.class, int.class).invoke(null, tok, scMode);
                    physicalScreenOff = off;
                    logger.accept("MIRROR physical screen off=" + off + " via=DisplayControl");
                    return;
                }
            }
        } catch (Throwable t) {
            logger.accept("WARN: MIRROR DisplayControl power failed: " + t.getClass().getSimpleName());
        }

        // 3) DisplayManagerGlobal.requestDisplayPower fallback (STATE_OFF=1, STATE_ON=2).
        try {
            Class<?> dmg = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object inst = dmg.getMethod("getInstance").invoke(null);
            boolean ok = (boolean) dmg.getMethod("requestDisplayPower", int.class, int.class)
                .invoke(inst, Display.DEFAULT_DISPLAY, off ? 1 : 2);
            if (ok) {
                physicalScreenOff = off;
                logger.accept("MIRROR physical screen off=" + off + " via=DisplayManagerGlobal");
                return;
            }
        } catch (Throwable t) {
            logger.accept("WARN: MIRROR DMG requestDisplayPower failed: " + t.getClass().getSimpleName());
        }
        logger.accept("WARN: MIRROR physical screen toggle unsupported off=" + off);
    }

    private void injectText(String text) {
        KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        KeyEvent[] events = kcm.getEvents(text.toCharArray());
        if (events == null) return;
        for (KeyEvent ev : events) {
            injectInput(ev);
        }
    }

    private void injectInput(InputEvent event) {
        try {
            Method m;
            Object im;
            synchronized (imLock) {
                if (injectMethod == null || inputManager == null) {
                    Class<?> img = Class.forName("android.hardware.input.InputManagerGlobal");
                    inputManager = img.getMethod("getInstance").invoke(null);
                    injectMethod = inputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                }
                m = injectMethod;
                im = inputManager;
            }
            m.invoke(im, event, 0); // INJECT_INPUT_EVENT_MODE_ASYNC
        } catch (Throwable t) {
            logger.accept("WARN: MIRROR injectInput failed: " + t.getClass().getSimpleName());
        }
    }

    private int[] readDisplayInfo() {
        try {
            Class<?> dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgCls.getMethod("getInstance").invoke(null);
            Object di = dmgCls.getMethod("getDisplayInfo", int.class).invoke(dmg, Display.DEFAULT_DISPLAY);
            if (di != null) {
                int w = di.getClass().getField("logicalWidth").getInt(di);
                int h = di.getClass().getField("logicalHeight").getInt(di);
                int r = di.getClass().getField("rotation").getInt(di);
                if (w > 0 && h > 0) return new int[]{w, h, r};
            }
        } catch (Throwable ignored) {}
        return new int[]{1080, 2340, 0};
    }

    private void writeEncryptedUdpFrame(
        DatagramSocket uSock,
        InetAddress addr,
        int port,
        Cipher cipher,
        SecretKeySpec keySpec,
        byte[] h264Payload
    ) throws Exception {
        // h264Payload format: [OP_H264(1), isKey(1), ptsUs(8 LE), annexB...]
        if (h264Payload.length <= 10) return;
        byte isKey = h264Payload[1];
        int dataOffset = 10;
        int dataLen = h264Payload.length - dataOffset;
        int fragCount = (dataLen + UDP_CHUNK_BYTES - 1) / UDP_CHUNK_BYTES;
        if (fragCount <= 0 || fragCount > 65535) return;
        int fid = nextFrameId++;

        for (int fragIdx = 0; fragIdx < fragCount; fragIdx++) {
            int off = dataOffset + fragIdx * UDP_CHUNK_BYTES;
            int chunkLen = Math.min(UDP_CHUNK_BYTES, h264Payload.length - off);

            ByteBuffer pt = ByteBuffer.allocate(18 + chunkLen).order(ByteOrder.LITTLE_ENDIAN);
            pt.put(OP_H264)
                .putInt(fid)
                .putShort((short) fragIdx)
                .putShort((short) fragCount)
                .put(isKey)
                .put(h264Payload, 2, 8) // ptsUs
                .put(h264Payload, off, chunkLen);

            long seqNum;
            byte[] pkt;
            synchronized (udpSendLock) {
                seqNum = udpSeq.incrementAndGet();
                byte[] seqBe = new byte[8];
                long tmp = seqNum;
                for (int i = 7; i >= 0; i--) {
                    seqBe[i] = (byte) (tmp & 0xFFL);
                    tmp >>>= 8;
                }
                byte[] aad = new byte[UDP_AAD_PREFIX.length + 1 + 8];
                System.arraycopy(UDP_AAD_PREFIX, 0, aad, 0, UDP_AAD_PREFIX.length);
                aad[UDP_AAD_PREFIX.length] = VERSION;
                System.arraycopy(seqBe, 0, aad, UDP_AAD_PREFIX.length + 1, 8);

                byte[] nonce = new byte[GCM_NONCE_LEN];
                // NIST SP 800-38D counter nonce: unique 32-bit random session prefix + 64-bit monotonic seq.
                System.arraycopy(udpNoncePrefix, 0, nonce, 0, 4);
                System.arraycopy(seqBe, 0, nonce, 4, 8);
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, nonce));
                cipher.updateAAD(aad);
                byte[] ctAndTag = cipher.doFinal(pt.array());

                pkt = new byte[1 + 8 + GCM_NONCE_LEN + ctAndTag.length];
                pkt[0] = VERSION;
                System.arraycopy(seqBe, 0, pkt, 1, 8);
                System.arraycopy(nonce, 0, pkt, 9, GCM_NONCE_LEN);
                System.arraycopy(ctAndTag, 0, pkt, 9 + GCM_NONCE_LEN, ctAndTag.length);
                uSock.send(new DatagramPacket(pkt, pkt.length, addr, port));
            }

            // Micro-pace large IDR keyframe bursts outside the lock so audio stays unblocked.
            if (fragCount > 20 && (fragIdx & 7) == 7) {
                java.util.concurrent.locks.LockSupport.parkNanos(250_000L);
            }
        }
    }

    private void writeEncryptedUdpRaw(
        DatagramSocket uSock,
        InetAddress addr,
        int port,
        Cipher cipher,
        SecretKeySpec keySpec,
        byte[] payload
    ) throws Exception {
        synchronized (udpSendLock) {
            long seqNum = udpSeq.incrementAndGet();
            byte[] seqBe = new byte[8];
            long tmp = seqNum;
            for (int i = 7; i >= 0; i--) {
                seqBe[i] = (byte) (tmp & 0xFFL);
                tmp >>>= 8;
            }
            byte[] aad = new byte[UDP_AAD_PREFIX.length + 1 + 8];
            System.arraycopy(UDP_AAD_PREFIX, 0, aad, 0, UDP_AAD_PREFIX.length);
            aad[UDP_AAD_PREFIX.length] = VERSION;
            System.arraycopy(seqBe, 0, aad, UDP_AAD_PREFIX.length + 1, 8);

            byte[] nonce = new byte[GCM_NONCE_LEN];
            System.arraycopy(udpNoncePrefix, 0, nonce, 0, 4);
            System.arraycopy(seqBe, 0, nonce, 4, 8);
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad);
            byte[] ctAndTag = cipher.doFinal(payload);

            byte[] pkt = new byte[1 + 8 + GCM_NONCE_LEN + ctAndTag.length];
            pkt[0] = VERSION;
            System.arraycopy(seqBe, 0, pkt, 1, 8);
            System.arraycopy(nonce, 0, pkt, 9, GCM_NONCE_LEN);
            System.arraycopy(ctAndTag, 0, pkt, 9 + GCM_NONCE_LEN, ctAndTag.length);
            uSock.send(new DatagramPacket(pkt, pkt.length, addr, port));
        }
    }

    private void writeEncrypted(DataOutputStream out, Cipher cipher, SecretKeySpec keySpec, byte[] plaintext) throws Exception {
        long seqNum = txSeq.incrementAndGet();
        byte[] seqBe = new byte[8];
        for (int i = 7; i >= 0; i--) {
            seqBe[i] = (byte) (seqNum & 0xFFL);
            seqNum >>>= 8;
        }
        byte[] aad = new byte[AAD_PREFIX.length + 1 + 8];
        System.arraycopy(AAD_PREFIX, 0, aad, 0, AAD_PREFIX.length);
        aad[AAD_PREFIX.length] = VERSION;
        System.arraycopy(seqBe, 0, aad, AAD_PREFIX.length + 1, 8);

        byte[] nonce = new byte[GCM_NONCE_LEN];
        random.nextBytes(nonce);
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        byte[] ctAndTag = cipher.doFinal(plaintext);

        int len = 1 + 8 + GCM_NONCE_LEN + ctAndTag.length;
        byte[] packet = new byte[4 + len];
        packet[0] = (byte) ((len >>> 24) & 0xFF);
        packet[1] = (byte) ((len >>> 16) & 0xFF);
        packet[2] = (byte) ((len >>> 8) & 0xFF);
        packet[3] = (byte) (len & 0xFF);
        packet[4] = VERSION;
        System.arraycopy(seqBe, 0, packet, 5, 8);
        System.arraycopy(nonce, 0, packet, 13, GCM_NONCE_LEN);
        System.arraycopy(ctAndTag, 0, packet, 13 + GCM_NONCE_LEN, ctAndTag.length);
        synchronized (out) {
            out.write(packet);
            out.flush();
        }
    }

    private void releaseCapture() {
        VirtualDisplay vd = virtualDisplay;
        virtualDisplay = null;
        if (vd != null) {
            try { vd.release(); } catch (Throwable ignored) {}
        }
        MediaCodec c = encoder;
        encoder = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignored) {}
            try { c.release(); } catch (Throwable ignored) {}
        }
        Surface s = encoderSurface;
        encoderSurface = null;
        if (s != null) {
            try { s.release(); } catch (Throwable ignored) {}
        }
        drainThread = null;
    }

    private static float clamp01(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private static byte[] copyBuf(ByteBuffer buf) {
        if (buf == null) return null;
        ByteBuffer dup = buf.duplicate();
        byte[] arr = new byte[dup.remaining()];
        dup.get(arr);
        return arr;
    }

    private static byte[] ensureAnnexB(byte[] d) {
        if (d.length >= 4 && d[0] == 0 && d[1] == 0 && d[2] == 0 && d[3] == 1) return d;
        if (d.length >= 3 && d[0] == 0 && d[1] == 0 && d[2] == 1) return d;
        byte[] out = new byte[ANNEX_B_START.length + d.length];
        System.arraycopy(ANNEX_B_START, 0, out, 0, ANNEX_B_START.length);
        System.arraycopy(d, 0, out, ANNEX_B_START.length, d.length);
        return out;
    }

    private static byte[] combineAnnexB(byte[] sps, byte[] pps) {
        byte[] a = (sps != null && sps.length > 0) ? ensureAnnexB(sps) : new byte[0];
        byte[] b = (pps != null && pps.length > 0) ? ensureAnnexB(pps) : new byte[0];
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static String findHardwareEncoderName(String mime) {
        try {
            android.media.MediaCodecList list = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) continue;
                String name = info.getName();
                if (name == null) continue;
                String lower = name.toLowerCase(java.util.Locale.US);
                if (lower.endsWith(".cq") || lower.endsWith(".hdr")) continue;
                if (lower.startsWith("c2.android.") || lower.startsWith("omx.google.")) continue;
                if (Build.VERSION.SDK_INT >= 29 && !info.isHardwareAccelerated()) continue;
                for (String t : info.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(t)) return name;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean startsWithConfig(byte[] d, boolean isHevc) {
        int off;
        if (d.length >= 5 && d[0] == 0 && d[1] == 0 && d[2] == 0 && d[3] == 1) off = 4;
        else if (d.length >= 4 && d[0] == 0 && d[1] == 0 && d[2] == 1) off = 3;
        else return false;
        if (isHevc) {
            return ((d[off] >>> 1) & 0x3F) == 32; // HEVC VPS
        }
        return (d[off] & 0x1F) == 7; // H.264 SPS
    }
}
