package com.instanthotspot.helper;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Captures system playback audio via AudioSource.REMOTE_SUBMIX (UID 2000 shell)
 * and forwards 48 kHz stereo 16-bit PCM chunks (1200 B = 6.25 ms) over the existing
 * encrypted UDP mirroring channel. Never logs audio samples.
 */
final class ScreenMirrorAudio {
    static final int SAMPLE_RATE = 48_000;
    static final int CHANNELS = 2;
    static final int CHUNK_BYTES = 1200; // 300 stereo 16-bit frames = 6.25 ms
    static final byte OP_AUDIO = 0x06;

    interface ChunkSink {
        void onAudioChunk(byte[] payload) throws Exception;
    }

    private static final class ShellAudioContext extends ContextWrapper {
        private final AttributionSource attr;

        ShellAudioContext(Context base) {
            super(base);
            this.attr = new AttributionSource.Builder(Process.myUid())
                .setPackageName("com.android.shell")
                .build();
        }

        @Override public String getPackageName() { return "com.android.shell"; }
        @Override public String getOpPackageName() { return "com.android.shell"; }
        @Override public AttributionSource getAttributionSource() { return attr; }
    }

    private final Consumer<String> logger;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Context baseContext;
    private Thread thread;
    private volatile AudioRecord recorder;

    ScreenMirrorAudio(Consumer<String> logger) {
        this.logger = logger;
    }

    void setBaseContext(Context ctx) {
        this.baseContext = ctx;
    }

    void start(ChunkSink sink) {
        stop();
        running.set(true);
        thread = new Thread(() -> captureLoop(sink), "ih-mirror-audio");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running.set(false);
        AudioRecord ar = recorder;
        recorder = null;
        if (ar != null) {
            try { ar.stop(); } catch (Throwable ignored) {}
            try { ar.release(); } catch (Throwable ignored) {}
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    private void captureLoop(ChunkSink sink) {
        AudioRecord ar = null;
        try {
            int chMask = AudioFormat.CHANNEL_IN_STEREO;
            int enc = AudioFormat.ENCODING_PCM_16BIT;
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, chMask, enc);
            if (minBuf <= 0) minBuf = 16384;
            int bufSize = Math.max(minBuf * 2, 16384);

            AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(chMask)
                .setEncoding(enc)
                .build();

            AudioRecord.Builder builder = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bufSize);

            // Android 17 requires AttributionSource packageName="com.android.shell" matching UID 2000.
            Context ctx = baseContext;
            if (ctx != null) {
                try {
                    Method setCtx = builder.getClass().getMethod("setContext", Context.class);
                    setCtx.invoke(builder, new ShellAudioContext(ctx));
                } catch (Throwable ignored) {}
            }

            ar = builder.build();

            if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                logger.accept("WARN: MIRROR audio REMOTE_SUBMIX init failed state=" + ar.getState());
                return;
            }

            recorder = ar;
            ar.startRecording();
            logger.accept("MIRROR audio started REMOTE_SUBMIX 48kHz stereo PCM");

            byte[] pcm = new byte[CHUNK_BYTES];
            ByteBuffer pkt = ByteBuffer.allocate(6 + CHUNK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            long statStart = System.currentTimeMillis();
            long chunksSent = 0L;
            long bytesSent = 0L;
            boolean sawNonZero = false;
            while (running.get()) {
                int read = ar.read(pcm, 0, pcm.length);
                if (read <= 0) {
                    if (read < 0) {
                        logger.accept("WARN: MIRROR audio read error=" + read);
                        break;
                    }
                    try { Thread.sleep(1); } catch (InterruptedException ignored) { break; }
                    continue;
                }
                // Align to 4-byte stereo 16-bit frame boundary.
                int valid = read & ~3;
                if (valid <= 0) continue;
                if (!sawNonZero) {
                    for (int i = 0; i < valid; i++) {
                        if (pcm[i] != 0) { sawNonZero = true; break; }
                    }
                }

                pkt.clear();
                pkt.put(OP_AUDIO);
                pkt.putInt(SAMPLE_RATE);
                pkt.put((byte) CHANNELS);
                pkt.put(pcm, 0, valid);
                byte[] out = new byte[6 + valid];
                System.arraycopy(pkt.array(), 0, out, 0, out.length);
                try {
                    sink.onAudioChunk(out);
                    chunksSent++;
                    bytesSent += valid;
                } catch (Throwable ignored) {
                    if (!running.get()) break;
                }
                long now = System.currentTimeMillis();
                if (now - statStart >= 3000L) {
                    logger.accept("MIRROR audio tx chunks=" + chunksSent + " bytes=" + bytesSent + " signal=" + sawNonZero);
                    chunksSent = 0L;
                    bytesSent = 0L;
                    sawNonZero = false;
                    statStart = now;
                }
            }
        } catch (Throwable t) {
            if (running.get()) {
                logger.accept("WARN: MIRROR audio stopped: " + t.getClass().getSimpleName());
            }
        } finally {
            if (ar != null) {
                try { ar.stop(); } catch (Throwable ignored) {}
                try { ar.release(); } catch (Throwable ignored) {}
            }
            if (recorder == ar) recorder = null;
            running.set(false);
        }
    }
}
