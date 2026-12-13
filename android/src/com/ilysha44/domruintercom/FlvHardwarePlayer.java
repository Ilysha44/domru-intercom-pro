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

/**
 * Zero-dependency, ultra-low-latency (~200ms) hardware HTTP-FLV player for Android.
 * Demuxes Dom.ru FLV streams (H.264 AVC video + MP3/AAC audio) directly into
 * Android hardware MediaCodec -> Surface + AudioTrack.
 */
public final class FlvHardwarePlayer {
    public interface Callback {
        void onStateChanged(String stateText, boolean playing);
        void onVideoSize(int width, int height);
    }

    private volatile boolean running = false;
    private volatile boolean muted = false;
    private volatile Surface surface;
    private volatile String currentUrl;
    private final Callback callback;

    private Thread workerThread;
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
        stop();
        if (url == null || url.isEmpty()) return;
        currentUrl = url;
        running = true;
        workerThread = new Thread(() -> runLoop(url), "FlvHwPlayer");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    public void stop() {
        running = false;
        HttpURLConnection c = activeConn;
        activeConn = null;
        if (c != null) {
            new Thread(() -> {
                try { c.disconnect(); } catch (Exception ignored) {}
            }, "FlvDisc").start();
        }
        Thread t = workerThread;
        workerThread = null;
        if (t != null) t.interrupt();
    }

    private void notifyState(String msg, boolean playing) {
        if (callback != null) callback.onStateChanged(msg, playing);
    }

    private void runLoop(String url) {
        MediaCodec vCodec = null;
        MediaCodec aCodec = null;
        AudioTrack audioTrack = null;
        int nalLenSize = 4;
        boolean gotKeyframe = false;
        boolean notifiedPlaying = false;
        boolean aacConfigured = false;
        boolean mp3Configured = false;

        try {
            // Wait briefly for Surface if layout is still initializing
            for (int i = 0; i < 40 && running && surface == null; i++) {
                Thread.sleep(50);
            }
            if (!running || surface == null) return;

            notifyState("Подключение к видео...", false);

            URL u = new URL(url);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("User-Agent", "DomruIntercomProAndroid/1.1");
            activeConn = conn;

            int code = conn.getResponseCode();
            if (code != 200) {
                notifyState("Ошибка потока (HTTP " + code + ")", false);
                return;
            }

            InputStream rawIn = conn.getInputStream();
            DataInputStream dis = new DataInputStream(rawIn);

            // FLV Header (9 bytes) + PreviousTagSize0 (4 bytes)
            byte[] hdr = new byte[13];
            dis.readFully(hdr);
            if (hdr[0] != 'F' || hdr[1] != 'L' || hdr[2] != 'V') {
                notifyState("Неизвестный формат видео", false);
                return;
            }

            MediaCodec.BufferInfo vInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();
            byte[] tagHdr = new byte[11];
            byte[] prevSize = new byte[4];
            ByteArrayOutputStream annexB = new ByteArrayOutputStream(65536);

            while (running) {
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

                if (!running) break;

                // --- VIDEO TAG (9) ---
                if (tagType == 9 && dataSize >= 5) {
                    int frameType = (payload[0] >> 4) & 0x0F;
                    int codecId = payload[0] & 0x0F;
                    if (codecId != 7) continue; // H.264 AVC only
                    int avcPkt = payload[1] & 0xFF;

                    if (avcPkt == 0 && dataSize > 11) {
                        // AVCDecoderConfigurationRecord -> extract SPS & PPS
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

                        if (vCodec == null && surface != null && surface.isValid()) {
                            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080);
                            if (csd0.size() > 0) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd0.toByteArray()));
                            if (csd1.size() > 0) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(csd1.toByteArray()));
                            vCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                            vCodec.configure(fmt, surface, null, 0);
                            vCodec.start();
                            gotKeyframe = false;
                        }
                    } else if (avcPkt == 1 && vCodec != null) {
                        boolean isKey = (frameType == 1);
                        if (!gotKeyframe) {
                            if (!isKey) continue;
                            gotKeyframe = true;
                        }

                        // Convert AVCC length-prefixed NALUs to Annex-B start codes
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
                        if (frameBytes.length > 0) {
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
                            // Drain decoded frames immediately onto Surface!
                            int outIdx;
                            while ((outIdx = vCodec.dequeueOutputBuffer(vInfo, 0)) >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    MediaFormat of = vCodec.getOutputFormat();
                                    int w = of.getInteger(MediaFormat.KEY_WIDTH);
                                    int h = of.getInteger(MediaFormat.KEY_HEIGHT);
                                    if (callback != null && w > 0 && h > 0) callback.onVideoSize(w, h);
                                } else if (outIdx >= 0) {
                                    vCodec.releaseOutputBuffer(outIdx, true);
                                    if (!notifiedPlaying) {
                                        notifiedPlaying = true;
                                        notifyState("LIVE", true);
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
                        // MP3 audio (Dom.ru standard!)
                        if (!mp3Configured && aCodec == null) {
                            try {
                                int[] rates = {5512, 11025, 22050, 44100};
                                int sr = rates[(payload[0] >> 2) & 0x03];
                                int ch = (payload[0] & 0x01) == 1 ? 2 : 1;
                                MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_MPEG, sr, ch);
                                aCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_MPEG);
                                aCodec.configure(af, null, null, 0);
                                aCodec.start();
                                mp3Configured = true;
                            } catch (Exception ignored) {
                                mp3Configured = true;
                            }
                        }
                        if (aCodec != null) {
                            audioTrack = decodeAndPlayAudio(aCodec, audioTrack, aInfo, payload, 1, dataSize - 1, tsMs * 1000L);
                        }
                    } else if (soundFmt == 10 && dataSize > 2) {
                        // AAC fallback for cameras using AAC
                        int aacPkt = payload[1] & 0xFF;
                        if (aacPkt == 0 && !aacConfigured && aCodec == null) {
                            try {
                                int sr = 44100, ch = 1;
                                MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch);
                                byte[] asc = new byte[dataSize - 2];
                                System.arraycopy(payload, 2, asc, 0, asc.length);
                                af.setByteBuffer("csd-0", ByteBuffer.wrap(asc));
                                aCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                                aCodec.configure(af, null, null, 0);
                                aCodec.start();
                                aacConfigured = true;
                            } catch (Exception ignored) {
                                aacConfigured = true;
                            }
                        } else if (aacPkt == 1 && aCodec != null) {
                            audioTrack = decodeAndPlayAudio(aCodec, audioTrack, aInfo, payload, 2, dataSize - 2, tsMs * 1000L);
                        }
                    }
                }
            }
        } catch (EOFException eof) {
            if (running) notifyState("Поток завершён", false);
        } catch (Exception e) {
            if (running) notifyState("Нет видеопотока", false);
        } finally {
            try { if (vCodec != null) { vCodec.stop(); vCodec.release(); } } catch (Exception ignored) {}
            try { if (aCodec != null) { aCodec.stop(); aCodec.release(); } } catch (Exception ignored) {}
            try { if (audioTrack != null) { audioTrack.stop(); audioTrack.release(); } } catch (Exception ignored) {}
            try { if (activeConn != null) activeConn.disconnect(); } catch (Exception ignored) {}
            activeConn = null;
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
                        try { track.stop(); track.release(); } catch (Exception ignored) {}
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
