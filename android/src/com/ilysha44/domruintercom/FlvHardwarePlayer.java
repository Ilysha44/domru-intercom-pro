package com.ilysha44.domruintercom;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-dependency, ultra-low-latency (~200ms) hardware HTTP-FLV player for Android.
 * Synchronized per-session generation prevents worker races, Surface collisions, and MediaCodec leaks.
 */
public final class FlvHardwarePlayer {
    public interface Callback {
        void onStateChanged(String stateText, boolean playing);
        void onVideoSize(int width, int height);
    }

    private final AtomicInteger sessionGen = new AtomicInteger(0);
    private volatile boolean muted = false;
    private volatile Surface surface;
    private final Callback callback;

    private final Object controlLock = new Object();
    private Thread workerThread;
    private AtomicBoolean activeCancel;
    private HttpURLConnection activeConn;

    public FlvHardwarePlayer(Callback callback) {
        this.callback = callback;
    }

    public void setSurface(Surface s) {
        this.surface = s;
    }

    public void setMuted(boolean m) {
        this.muted = m;
    }

    public boolean isMuted() {
        return muted;
    }

    public void playUrl(String url) {
        synchronized (controlLock) {
            stopLocked(250L);
            if (url == null || url.isEmpty()) return;
            final int gen = sessionGen.incrementAndGet();
            final AtomicBoolean cancelled = new AtomicBoolean(false);
            activeCancel = cancelled;
            workerThread = new Thread(() -> runLoop(url, gen, cancelled), "FlvHwPlayer-" + gen);
            workerThread.setDaemon(true);
            workerThread.start();
        }
    }

    public void stop() {
        synchronized (controlLock) {
            stopLocked(0L);
        }
    }

    /** Stops playback and briefly waits for MediaCodec release (call before Surface.release()). */
    public void stopAndWait(long timeoutMs) {
        synchronized (controlLock) {
            stopLocked(timeoutMs);
        }
    }

    private void stopLocked(long joinTimeoutMs) {
        sessionGen.incrementAndGet();
        if (activeCancel != null) {
            activeCancel.set(true);
            activeCancel = null;
        }
        final HttpURLConnection c = activeConn;
        activeConn = null;
        if (c != null) {
            new Thread(() -> {
                try { c.disconnect(); } catch (Exception ignored) {}
            }, "FlvDisc").start();
        }
        Thread t = workerThread;
        workerThread = null;
        if (t != null) {
            t.interrupt();
            if (joinTimeoutMs > 0L && t != Thread.currentThread()) {
                try { t.join(joinTimeoutMs); } catch (InterruptedException ignored) {}
            }
        }
    }

    private boolean isSessionAlive(int gen, AtomicBoolean cancelled) {
        return !cancelled.get() && sessionGen.get() == gen;
    }

    private void notifyState(int gen, AtomicBoolean cancelled, String msg, boolean playing) {
        if (callback != null && isSessionAlive(gen, cancelled)) {
            callback.onStateChanged(msg, playing);
        }
    }

    private void runLoop(String url, int gen, AtomicBoolean cancelled) {
        MediaCodec vCodec = null;
        MediaCodec aCodec = null;
        AudioTrack audioTrack = null;
        HttpURLConnection localConn = null;
        int nalLenSize = 4;
        boolean gotKeyframe = false;
        boolean notifiedPlaying = false;
        boolean aacConfigured = false;
        boolean mp3Configured = false;

        try {
            for (int i = 0; i < 40 && isSessionAlive(gen, cancelled) && surface == null; i++) {
                Thread.sleep(50);
            }
            Surface surf = surface;
            if (!isSessionAlive(gen, cancelled) || surf == null || !surf.isValid()) return;

            notifyState(gen, cancelled, "Подключение к видео...", false);

            URL u = new URL(url);
            localConn = (HttpURLConnection) u.openConnection();
            localConn.setConnectTimeout(8000);
            localConn.setReadTimeout(12000);
            localConn.setRequestProperty("User-Agent", "DomruIntercomProAndroid/2.4");
            synchronized (controlLock) {
                if (!isSessionAlive(gen, cancelled)) return;
                activeConn = localConn;
            }

            int code = localConn.getResponseCode();
            if (code != 200) {
                notifyState(gen, cancelled, "Ошибка потока (HTTP " + code + ")", false);
                return;
            }

            InputStream rawIn = localConn.getInputStream();
            DataInputStream dis = new DataInputStream(rawIn);

            byte[] hdr = new byte[13];
            dis.readFully(hdr);
            if (hdr[0] != 'F' || hdr[1] != 'L' || hdr[2] != 'V') {
                notifyState(gen, cancelled, "Неизвестный формат видео", false);
                return;
            }

            MediaCodec.BufferInfo vInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();
            byte[] tagHdr = new byte[11];
            byte[] prevSize = new byte[4];
            ByteArrayOutputStream annexB = new ByteArrayOutputStream(65536);

            while (isSessionAlive(gen, cancelled)) {
                dis.readFully(tagHdr);
                int tagType = tagHdr[0] & 0x1F;
                int dataSize = ((tagHdr[1] & 0xFF) << 16) | ((tagHdr[2] & 0xFF) << 8) | (tagHdr[3] & 0xFF);
                long tsMs = ((tagHdr[4] & 0xFFL) << 16) | ((tagHdr[5] & 0xFFL) << 8)
                    | (tagHdr[6] & 0xFFL) | ((tagHdr[7] & 0xFFL) << 24);

                if (dataSize <= 0 || dataSize > 4_000_000) {
                    if (dataSize > 0) skipFully(dis, dataSize);
                    dis.readFully(prevSize);
                    continue;
                }

                byte[] payload = new byte[dataSize];
                dis.readFully(payload);
                dis.readFully(prevSize);

                if (!isSessionAlive(gen, cancelled)) break;

                // --- VIDEO TAG (9) ---
                if (tagType == 9 && dataSize >= 5) {
                    int frameType = (payload[0] >> 4) & 0x0F;
                    int codecId = payload[0] & 0x0F;
                    if (codecId != 7) continue;
                    int avcPkt = payload[1] & 0xFF;

                    if (avcPkt == 0 && dataSize > 11) {
                        int off = 5;
                        nalLenSize = (payload[off + 4] & 0x03) + 1;
                        int p = off + 5;
                        int numSps = payload[p++] & 0x1F;
                        ByteArrayOutputStream csd0 = new ByteArrayOutputStream();
                        for (int i = 0; i < numSps && p + 2 <= dataSize; i++) {
                            int sLen = ((payload[p] & 0xFF) << 8) | (payload[p + 1] & 0xFF);
                            p += 2;
                            if (p + sLen <= dataSize) {
                                csd0.write(0); csd0.write(0); csd0.write(0); csd0.write(1);
                                csd0.write(payload, p, sLen);
                                p += sLen;
                            }
                        }
                        ByteArrayOutputStream csd1 = new ByteArrayOutputStream();
                        if (p < dataSize) {
                            int numPps = payload[p++] & 0xFF;
                            for (int i = 0; i < numPps && p + 2 <= dataSize; i++) {
                                int pLen = ((payload[p] & 0xFF) << 8) | (payload[p + 1] & 0xFF);
                                p += 2;
                                if (p + pLen <= dataSize) {
                                    csd1.write(0); csd1.write(0); csd1.write(0); csd1.write(1);
                                    csd1.write(payload, p, pLen);
                                    p += pLen;
                                }
                            }
                        }

                        Surface curSurf = surface;
                        if (vCodec == null && curSurf != null && curSurf.isValid() && isSessionAlive(gen, cancelled)) {
                            MediaCodec tmpCodec = null;
                            try {
                                MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080);
                                if (csd0.size() > 0) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd0.toByteArray()));
                                if (csd1.size() > 0) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(csd1.toByteArray()));
                                tmpCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                                tmpCodec.configure(fmt, curSurf, null, 0);
                                tmpCodec.start();
                                vCodec = tmpCodec;
                                gotKeyframe = false;
                            } catch (Exception e) {
                                if (tmpCodec != null) {
                                    try { tmpCodec.release(); } catch (Exception ignored) {}
                                }
                                throw e;
                            }
                        }
                    } else if (avcPkt == 1 && vCodec != null) {
                        boolean isKey = (frameType == 1);
                        if (!gotKeyframe) {
                            if (!isKey) continue;
                            gotKeyframe = true;
                        }

                        annexB.reset();
                        int p = 5;
                        while (p + nalLenSize <= dataSize) {
                            int nLen = 0;
                            for (int k = 0; k < nalLenSize; k++) {
                                nLen = (nLen << 8) | (payload[p + k] & 0xFF);
                            }
                            p += nalLenSize;
                            if (nLen <= 0 || p + nLen > dataSize) break;
                            annexB.write(0); annexB.write(0); annexB.write(0); annexB.write(1);
                            annexB.write(payload, p, nLen);
                            p += nLen;
                        }
                        byte[] frameBytes = annexB.toByteArray();
                        if (frameBytes.length > 0 && isSessionAlive(gen, cancelled)) {
                            int inIdx = vCodec.dequeueInputBuffer(15_000);
                            if (inIdx >= 0) {
                                ByteBuffer inBuf = vCodec.getInputBuffer(inIdx);
                                if (inBuf != null && inBuf.capacity() >= frameBytes.length) {
                                    inBuf.clear();
                                    inBuf.put(frameBytes);
                                    int flags = isKey ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                    vCodec.queueInputBuffer(inIdx, 0, frameBytes.length, tsMs * 1000L, flags);
                                } else {
                                    vCodec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                                }
                            }
                            int outIdx;
                            while ((outIdx = vCodec.dequeueOutputBuffer(vInfo, 0)) >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    MediaFormat of = vCodec.getOutputFormat();
                                    int w = of.getInteger(MediaFormat.KEY_WIDTH);
                                    int h = of.getInteger(MediaFormat.KEY_HEIGHT);
                                    if (callback != null && w > 0 && h > 0 && isSessionAlive(gen, cancelled)) {
                                        callback.onVideoSize(w, h);
                                    }
                                } else if (outIdx >= 0) {
                                    boolean render = isSessionAlive(gen, cancelled);
                                    vCodec.releaseOutputBuffer(outIdx, render);
                                    if (render && !notifiedPlaying) {
                                        notifiedPlaying = true;
                                        notifyState(gen, cancelled, "LIVE", true);
                                    }
                                }
                            }
                        }
                    }
                }
                // --- AUDIO TAG (8) ---
                else if (tagType == 8 && dataSize > 2) {
                    int soundFmt = (payload[0] >> 4) & 0x0F;
                    if (soundFmt == 2) {
                        if (!mp3Configured && aCodec == null) {
                            MediaCodec tmpA = null;
                            try {
                                int[] rates = {5512, 11025, 22050, 44100};
                                int sr = rates[(payload[0] >> 2) & 0x03];
                                int ch = (payload[0] & 0x01) == 1 ? 2 : 1;
                                MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_MPEG, sr, ch);
                                tmpA = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_MPEG);
                                tmpA.configure(af, null, null, 0);
                                tmpA.start();
                                aCodec = tmpA;
                                mp3Configured = true;
                            } catch (Exception ignored) {
                                if (tmpA != null) {
                                    try { tmpA.release(); } catch (Exception ignored2) {}
                                }
                                mp3Configured = true;
                            }
                        }
                        if (aCodec != null) {
                            audioTrack = decodeAndPlayAudio(aCodec, audioTrack, aInfo, payload, 1, dataSize - 1, tsMs * 1000L);
                        }
                    } else if (soundFmt == 10 && dataSize > 2) {
                        int aacPkt = payload[1] & 0xFF;
                        if (aacPkt == 0 && !aacConfigured && aCodec == null) {
                            MediaCodec tmpA = null;
                            try {
                                int sr = 44100, ch = 1;
                                MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch);
                                byte[] asc = new byte[dataSize - 2];
                                System.arraycopy(payload, 2, asc, 0, asc.length);
                                af.setByteBuffer("csd-0", ByteBuffer.wrap(asc));
                                tmpA = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                                tmpA.configure(af, null, null, 0);
                                tmpA.start();
                                aCodec = tmpA;
                                aacConfigured = true;
                            } catch (Exception ignored) {
                                if (tmpA != null) {
                                    try { tmpA.release(); } catch (Exception ignored2) {}
                                }
                                aacConfigured = true;
                            }
                        } else if (aacPkt == 1 && aCodec != null) {
                            audioTrack = decodeAndPlayAudio(aCodec, audioTrack, aInfo, payload, 2, dataSize - 2, tsMs * 1000L);
                        }
                    }
                }
            }
        } catch (EOFException eof) {
            notifyState(gen, cancelled, "Поток завершён", false);
        } catch (Exception e) {
            notifyState(gen, cancelled, "Нет видеопотока", false);
        } finally {
            // Independent try/catch for stop() AND release() so hardware decoders NEVER leak!
            if (vCodec != null) {
                try { vCodec.stop(); } catch (Exception ignored) {}
                try { vCodec.release(); } catch (Exception ignored) {}
            }
            if (aCodec != null) {
                try { aCodec.stop(); } catch (Exception ignored) {}
                try { aCodec.release(); } catch (Exception ignored) {}
            }
            if (audioTrack != null) {
                try { audioTrack.stop(); } catch (Exception ignored) {}
                try { audioTrack.release(); } catch (Exception ignored) {}
            }
            if (localConn != null) {
                try { localConn.disconnect(); } catch (Exception ignored) {}
                synchronized (controlLock) {
                    if (activeConn == localConn) activeConn = null;
                }
            }
        }
    }

    private AudioTrack decodeAndPlayAudio(
        MediaCodec aCodec, AudioTrack track, MediaCodec.BufferInfo aInfo,
        byte[] data, int offset, int length, long ptsUs
    ) {
        try {
            int inIdx = aCodec.dequeueInputBuffer(2000);
            if (inIdx >= 0) {
                ByteBuffer inBuf = aCodec.getInputBuffer(inIdx);
                if (inBuf != null && inBuf.capacity() >= length) {
                    inBuf.clear();
                    inBuf.put(data, offset, length);
                    aCodec.queueInputBuffer(inIdx, 0, length, ptsUs, 0);
                } else {
                    aCodec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                }
            }
            int outIdx;
            while ((outIdx = aCodec.dequeueOutputBuffer(aInfo, 0)) >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = aCodec.getOutputFormat();
                    int sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    int ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    int chMask = (ch >= 2) ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
                    int minBuf = AudioTrack.getMinBufferSize(sr, chMask, AudioFormat.ENCODING_PCM_16BIT);
                    if (track != null) {
                        try { track.stop(); } catch (Exception ignored) {}
                        try { track.release(); } catch (Exception ignored) {}
                    }
                    track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                        .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(chMask)
                            .build())
                        .setBufferSizeInBytes(Math.max(minBuf * 2, 8192))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                    track.play();
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = aCodec.getOutputBuffer(outIdx);
                    if (outBuf != null && aInfo.size > 0 && track != null && !muted) {
                        byte[] pcm = new byte[aInfo.size];
                        outBuf.position(aInfo.offset);
                        outBuf.get(pcm);
                        track.write(pcm, 0, pcm.length);
                    }
                    aCodec.releaseOutputBuffer(outIdx, false);
                }
            }
        } catch (Exception ignored) {}
        return track;
    }

    private static void skipFully(InputStream is, int n) throws Exception {
        int rem = n;
        while (rem > 0) {
            long s = is.skip(rem);
            if (s <= 0) {
                if (is.read() < 0) throw new EOFException();
                rem--;
            } else {
                rem -= (int) s;
            }
        }
    }
}
