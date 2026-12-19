package com.arcwise.airplay;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;

import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 音频解码驱动：镜像音频为 AAC-ELD（ct=8），MediaCodec 解码 → AudioTrack。
 *
 * 节奏控制要点（爆音排查结论：解码 PCM 本身干净，杂音来自供数不平稳导致的 underrun）：
 *  - 严格 FIFO：input buffer 不可用时帧挂起在 pending，绝不放回队尾（否则多帧时乱序出爆音）；
 *  - 预缓冲：攒够 PREBUFFER_FRAMES 帧再 play()，吸收 WiFi 收包突发；
 *  - underrun / 丢帧计数每 5s 打一条日志，供 dumpsys 交叉验证。
 */
public class AudioSink {

    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNELS = 2;
    /* AirPlay 镜像 AAC-ELD 的 AudioSpecificConfig（44100Hz 立体声，与 UxPlay gstreamer caps 一致：f8e85000） */
    private static final byte[] ASC = {(byte) 0xF8, (byte) 0xE8, 0x50, 0x00};

    private static final int QUEUE_CAP = 512;              /* AAC 帧上限 ≈ 5.8s，纯防抖 */
    private static final int PREBUFFER_BYTES = 1920 * 8;   /* 攒 8 帧解码 PCM（≈87ms）后才开始播 */

    private static final class Frame { final byte[] data; final long ntp; Frame(byte[] d, long n) { data = d; ntp = n; } }
    private final LinkedBlockingQueue<Frame> queue = new LinkedBlockingQueue<>(QUEUE_CAP);

    /* A/V sync. Each frame carries its capture time (sender clock mapped to ours); its playout time follows from
       AudioTrack.getTimestamp(). The picture is never held back (holding decoded frames stalls this decoder): the
       sound is brought to the picture's latency instead, by skipping decoded frames while it is late and writing
       a little silence when it is early. trimMs (file filesDir/av_offset_ms) moves the sound later (+) or
       earlier (-) by hand, for the TV's own picture processing that no clock can see. */
    static volatile int trimMs = 0;
    private double audioLatencyMs = -1;
    private long framesWritten;
    private long skippedFrames, paddedMs;
    /* Sync controller: gap = sound latency - picture latency (ms, + = sound late), smoothed over valid samples only.
       One correction at a time, when |gap| > CORRECT_OVER_MS, at most once a second, then measure afresh. Sound is
       never cut below AUDIO_FLOOR_MS of buffer (thin buffers click on Wi-Fi jitter); the picture is never delayed. */
    private static final double CORRECT_OVER_MS = 60, AUDIO_FLOOR_MS = 100, MAX_STEP_MS = 200;
    private static final double FRAME_MS = 480 * 1000.0 / SAMPLE_RATE;   /* one AAC-ELD frame */
    private double gapEma = Double.NaN;
    private int gapSamples, skipBudget, corrections;
    private long lastCorrection, lastUnderrunCount = -1, lastUnderrunMs;
    /* Skipping is only safe while the track is really playing and has sound to spare: after an underrun Android
       pauses the track, its position stops, the measured latency grows, and skipping would keep it starved. */
    private long lastHeadPos = -1, lastHeadMoveMs;
    private static final int MIN_BUFFERED_FRAMES = SAMPLE_RATE * 60 / 1000;
    private final android.media.AudioTimestamp tstamp = new android.media.AudioTimestamp();
    private final Object trackLock = new Object();
    private MediaCodec codec;
    private volatile AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private volatile long droppedFrames;
    private volatile long pushedFrames;
    private long lastUnderrun;
    private long lastHead;
    private int intervalPeak;              /* 5s 统计窗口内 PCM 峰值(16-bit),区分"静音数据"与"播放异常" */
    private final StringBuilder sizeHist = new StringBuilder();

    public synchronized boolean isRunning() { return running; }

    public synchronized void start() {
        stop();
        try {
            MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectELD);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(ASC));
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(fmt, null, null, 0);
            codec.start();
            int bufSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT) * 8;
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufSize)
                    .build();
            /* 不在此处 play()：等预缓冲攒够再起播 */
            running = true;
            droppedFrames = 0;
            pushedFrames = 0;
            thread = new Thread(this::loop, "audiosink");
            thread.start();
            android.util.Log.i("AudioSink", "start: trackBuffer=" + bufSize + "B (" + (bufSize / 4 * 1000 / SAMPLE_RATE) + "ms)");
        } catch (Exception e) {
            android.util.Log.e("AudioSink", "start failed", e);
        }
    }

    public void push(byte[] aac, long ntpLocalNs) {
        if (!running) return;
        pushedFrames++;
        if (!queue.offer(new Frame(aac, ntpLocalNs))) droppedFrames++;
    }

    /** PCM 直播（ct=0）不经解码 */
    public void pushPcm(byte[] pcm) {
        if (!running) return;
        playTrack();
        writePcm(pcm, pcm.length);
    }

    private void playTrack() {
        synchronized (trackLock) {
            if (track != null && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) track.play();
        }
    }

    /** AirPlay 音量为 dB：0=最大，-144=静音（raop_rtp_set_volume 钳制区间），转线性增益给 AudioTrack */
    public void setVolume(float db) {
        double gain = Math.pow(10, db / 20.0);
        android.util.Log.i("AudioSink", "volume: " + db + "dB → gain " + String.format("%.4f", gain));
        synchronized (trackLock) {
            if (track != null) track.setVolume((float) gain);
        }
    }

    /** 会话 FLUSH：丢弃未解码队列与 AudioTrack 残留缓冲（对齐上游 gstreamer flush 语义） */
    public synchronized void flush() {
        queue.clear();
        synchronized (trackLock) {
            if (track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause();
                track.flush();
                track.play();
            }
        }
        android.util.Log.i("AudioSink", "FLUSH: audio queue and buffer cleared");
    }

    public synchronized void stop() {
        running = false;
        WorkerThread.stop(thread);
        thread = null;
        if (codec != null) { codec.stop(); codec.release(); codec = null; }
        synchronized (trackLock) {
            if (track != null) { track.stop(); track.release(); track = null; }
        }
        queue.clear();
        audioLatencyMs = -1;
        framesWritten = 0;
        gapEma = Double.NaN;
        gapSamples = skipBudget = 0;
        lastHeadPos = -1;
        lastUnderrunCount = -1;
    }

    private void writePcm(byte[] pcm, int len) {
        int offset = 0;
        while (running && offset < len) {
            int written;
            synchronized (trackLock) {
                if (track == null) return;
                written = track.write(pcm, offset, len - offset, AudioTrack.WRITE_NON_BLOCKING);
            }
            if (written < 0) {
                android.util.Log.w("AudioSink", "PCM write failed: " + written);
                return;
            }
            if (written == 0) {
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            offset += written;
            framesWritten += written / 4;
        }
    }

    private void logStats() {
        long u = 0;
        long head;
        synchronized (trackLock) {
            if (track == null) return;
            try { u = track.getUnderrunCount(); } catch (Exception ignored) { }
            head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
        }
        long headDelta = head - lastHead;   /* 负数说明 track 被重建/回绕，忽略 */
        lastHead = head;
        android.util.Log.i("AudioSink", "stats: queue=" + queue.size() + " in=" + pushedFrames
                + " dropped=" + droppedFrames + " underrun=" + u + " (+" + (u - lastUnderrun) + ")"
                + " head+" + headDelta + "frames/5s (expect ≈" + (SAMPLE_RATE * 5) + ")"
                + " peak=" + intervalPeak + "/32767"
                + " sizes[" + sizeHist + "]");
        intervalPeak = 0;
        lastUnderrun = u;
        sizeHist.setLength(0);
    }

    /**
     * Playout time minus the frame's timestamp (ms) for the frame about to be written, or NaN when it cannot be
     * trusted: track not playing, position not moving, or an underrun in the last second. AirPlay timestamps mark
     * when to play, and the sender moves them mid-session, so the value may be negative.
     */
    private double measure(long ntpNs) {
        if (ntpNs <= 0) return Double.NaN;
        boolean ok;
        long underruns = 0;
        synchronized (trackLock) {
            ok = track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING && track.getTimestamp(tstamp);
            if (ok) try { underruns = track.getUnderrunCount(); } catch (Exception ignored) { }
        }
        if (!ok) return Double.NaN;
        long nowMs = System.currentTimeMillis();
        if (underruns != lastUnderrunCount) { lastUnderrunCount = underruns; lastUnderrunMs = nowMs; }
        if (tstamp.framePosition != lastHeadPos) { lastHeadPos = tstamp.framePosition; lastHeadMoveMs = nowMs; }
        if (nowMs - lastUnderrunMs < 1000 || nowMs - lastHeadMoveMs > 300) return Double.NaN;
        long monoAtPlayout = tstamp.nanoTime + (framesWritten - tstamp.framePosition) * 1_000_000_000L / SAMPLE_RATE;
        double realAtPlayout = System.currentTimeMillis() * 1e6 + (monoAtPlayout - System.nanoTime());
        double l = (realAtPlayout - ntpNs) / 1e6;
        if (l < -1000 || l > 3000) return Double.NaN;
        audioLatencyMs = audioLatencyMs == -1 ? l : audioLatencyMs * 0.95 + l * 0.05;
        return l;
    }

    /** Every 5 s: log where sound and picture stand and what the controller did. */
    private void sync() {
        android.util.Log.i("AVSync", "audioMs=" + Math.round(audioLatencyMs) + " videoMs=" + Math.round(VideoSink.videoLatencyMs)
                + " gap=" + (Double.isNaN(gapEma) ? "?" : String.valueOf(Math.round(gapEma))) + " trimMs=" + trimMs
                + " corrections=" + corrections + " skippedFrames=" + skippedFrames + " paddedMs=" + paddedMs);
        corrections = 0;
        skippedFrames = 0;
        paddedMs = 0;
    }

    private void loop() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Exception ignored) { }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        Frame pending = null;                  /* input buffer 未就绪时挂起的帧，保序 */
        byte[] pcmBuf = new byte[8192];
        long lastStat = 0;
        boolean prebuffering = true;
        int prebuffered = 0;
        while (running) {
            try {
                Frame frame = (pending != null) ? pending : queue.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS);
                boolean fed = false;
                if (frame != null) {
                    int inIdx = codec.dequeueInputBuffer(0);
                    if (inIdx < 0) {
                        pending = frame;                       /* 保序挂起，绝不放回队尾 */
                        Thread.sleep(2);
                    } else {
                        pending = null;
                        ByteBuffer in = codec.getInputBuffer(inIdx);
                        in.clear();
                        in.put(frame.data);
                        codec.queueInputBuffer(inIdx, 0, frame.data.length, frame.ntp / 1000, 0);
                        fed = true;
                    }
                }
                boolean got = false;
                while (running) {
                    int outIdx = codec.dequeueOutputBuffer(info, fed ? 0 : 10000);
                    if (outIdx >= 0) {
                        ByteBuffer out = codec.getOutputBuffer(outIdx);
                        if (out != null && info.size > 0) {
                            if (pcmBuf.length < info.size) pcmBuf = new byte[info.size];
                            out.position(info.offset);
                            out.get(pcmBuf, 0, info.size);
                            /* PCM 16-bit LE 峰值计量：>1000 才算有可闻信号 */
                            int peak = intervalPeak;
                            for (int i = info.offset; i + 1 < info.offset + info.size; i += 2) {
                                int s = (short) ((pcmBuf[i] & 0xFF) | (pcmBuf[i + 1] << 8));
                                int a = s < 0 ? -s : s;
                                if (a > peak) peak = a;
                            }
                            intervalPeak = peak;
                            if (prebuffering) {
                                prebuffered += info.size;
                                if (prebuffered >= PREBUFFER_BYTES) {
                                    playTrack();
                                    prebuffering = false;
                                    android.util.Log.i("AudioSink", "prebuffer done " + prebuffered + "B, playing");
                                }
                            }
                            double l = prebuffering ? Double.NaN : measure(info.presentationTimeUs * 1000L);
                            double v = VideoSink.videoLatencyMs;
                            if (!Double.isNaN(l) && v >= 0) {
                                double gap = l - v - trimMs;
                                gapEma = Double.isNaN(gapEma) ? gap : gapEma * 0.9 + gap * 0.1;
                                gapSamples++;
                                long now = System.currentTimeMillis();
                                if (skipBudget == 0 && gapSamples >= 50 && now - lastCorrection > 1000) {
                                    if (gapEma > CORRECT_OVER_MS) {          /* sound late: cut some of its buffer */
                                        double bufferedMs = (framesWritten - lastHeadPos) * 1000.0 / SAMPLE_RATE;
                                        double cut = Math.min(Math.min(gapEma - 20, MAX_STEP_MS), bufferedMs - AUDIO_FLOOR_MS);
                                        if (cut >= FRAME_MS) { skipBudget = (int) (cut / FRAME_MS); corrections++; }
                                    } else if (gapEma < -CORRECT_OVER_MS) {  /* sound early: a little silence */
                                        int ms = (int) Math.min(-gapEma - 20, MAX_STEP_MS);
                                        byte[] zeros = new byte[ms * SAMPLE_RATE / 1000 * 4];
                                        writePcm(zeros, zeros.length);
                                        paddedMs += ms;
                                        corrections++;
                                    }
                                    lastCorrection = now;
                                    gapEma = Double.NaN;
                                    gapSamples = 0;
                                }
                            }
                            boolean skip = false;
                            if (skipBudget > 0) { skip = true; skipBudget--; skippedFrames++; }
                            if (!skip) writePcm(pcmBuf, info.size);
                            got = true;
                            if (sizeHist.indexOf("x" + info.size) < 0 && sizeHist.length() < 80) {
                                if (sizeHist.length() > 0) sizeHist.append(' ');
                                sizeHist.append(info.size);
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false);
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break;
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        android.util.Log.i("AudioSink", "output format: " + codec.getOutputFormat());
                    } else break;
                }
                if (!fed && !got) continue;   /* poll 已带 50ms 等待 */
                long now = System.currentTimeMillis();
                if (now - lastStat > 5000) {
                    lastStat = now;
                    logStats();
                    sync();
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                if (running) android.util.Log.e("AudioSink", "decoder error", e);
            }
        }
    }
}
