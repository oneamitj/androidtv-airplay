package com.arcwise.airplay;

import android.view.Surface;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;

import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;

/** 视频解码驱动：C 侧 NALU → AvCC→AnnexB 转换 → MediaCodec（csd 惰性配置）→ Surface */
public class VideoSink {

    /** 视频真实分辨率回调（UI 层据此做 letterbox 等比缩放，避免拉伸） */
    public interface VideoSizeListener { void onVideoSize(int width, int height); }

    private static final boolean H265_SUPPORTED = detectH265Support();
    private static volatile VideoSizeListener sizeListener;
    private int lastReportedW, lastReportedH;

    public static boolean isH265Supported() { return H265_SUPPORTED; }

    private static boolean detectH265Support() {
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(type)) return true;
                }
            }
        } catch (Exception e) {
            android.util.Log.w("VideoSink", "HEVC decoder check failed", e);
        }
        return false;
    }

    public static void setVideoSizeListener(VideoSizeListener l) { sizeListener = l; }

    private static final class Frame { final byte[] data; final long ntp; final long arrivedNs = System.nanoTime(); Frame(byte[] d, long n) { data = d; ntp = n; } }
    private final LinkedBlockingQueue<Frame> queue = new LinkedBlockingQueue<>(BACKLOG_CAP + 16);

    /* Every frame since the last full picture (IDR). An iPhone sends its stream setup and a full picture once, at
       the start, and the mirror screen only opens after that: without this backlog the decoder would never get a
       picture to build on (sound, black screen). Fed to the decoder whenever it (re)starts. */
    private static final int BACKLOG_CAP = 300;
    private final java.util.ArrayList<Frame> backlog = new java.util.ArrayList<>();
    private MediaCodec codec;
    private Thread thread;
    private volatile boolean running;
    private volatile boolean csdConfigured;
    private Surface surface;
    private boolean h265;

    /* Stats, logged every 5 s: frames in, dropped (queue full), fed to the decoder, rendered, decode latency. */
    private int stIn, stDrop, stFed, stOut; private long stLatSum, stLatMax, stLast;
    private final long[] feedAt = new long[128];
    private final long[] ntpAt = new long[128];

    /* A/V sync: capture-to-screen latency of the video (sender clock mapped to ours, ms, smoothed), and the extra
       delay AudioSink asks for when the audio comes out later than the picture. */
    static volatile double videoLatencyMs = -1;
    /* Picture delay for lip sync, applied BEFORE decoding (holding decoded frames stalls this decoder). */
    static volatile long inputDelayNs = 0;


    private byte[] vpsNal;  /* H.265：含起始码的 VPS */
    private byte[] spsNal;  /* 含起始码的 SPS */
    private byte[] ppsNal;  /* 含起始码的 PPS */

    public synchronized boolean isRunning() { return running; }

    public synchronized void start(boolean h265, Surface surface) {
        stop();
        if (this.h265 != h265) clearParameterSets();
        this.h265 = h265;
        this.surface = surface;
        try {
            csdConfigured = hasParameterSets();
            createCodec();
            running = true;
            feedBacklog();
            thread = new Thread(this::loop, "videosink");
            thread.start();
        } catch (Exception e) {
            android.util.Log.e("VideoSink", "start failed", e);
        }
    }

    private void clearParameterSets() {
        vpsNal = null;
        spsNal = null;
        ppsNal = null;
        csdConfigured = false;
    }

    private byte[] joinParameterSets() {
        byte[] csd = new byte[vpsNal.length + spsNal.length + ppsNal.length];
        System.arraycopy(vpsNal, 0, csd, 0, vpsNal.length);
        System.arraycopy(spsNal, 0, csd, vpsNal.length, spsNal.length);
        System.arraycopy(ppsNal, 0, csd, vpsNal.length + spsNal.length, ppsNal.length);
        return csd;
    }

    private void createCodec() throws Exception {
        String mime = h265 ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        MediaFormat fmt = MediaFormat.createVideoFormat(mime, 1920, 1080);
        if (csdConfigured) {
            if (h265) {
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(joinParameterSets()));
            } else {
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(spsNal));
                fmt.setByteBuffer("csd-1", ByteBuffer.wrap(ppsNal));
            }
        }
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);   /* realtime (tested alone this time) */
        codec = MediaCodec.createDecoderByType(mime);
        codec.configure(fmt, surface, null, 0);
        codec.start();
    }

    private void reconfigureWithCsd() {
        csdConfigured = true;
        running = false;
        queue.clear();
        if (thread != null) { thread.interrupt(); try { thread.join(500); } catch (InterruptedException ignored) { } thread = null; }
        if (codec != null) { try { codec.stop(); codec.release(); } catch (Exception ignored) { } codec = null; }
        try {
            createCodec();
            running = true;
            feedBacklog();
            thread = new Thread(this::loop, "videosink");
            thread.start();
            android.util.Log.i("VideoSink", "decoder reconfigured with csd");
        } catch (Exception e) {
            running = false;
            android.util.Log.e("VideoSink", "csd reconfigure failed", e);
        }
    }

    public void push(byte[] nal, boolean h265, long ntpLocalNs) {
        synchronized (this) {
            if (this.h265 != h265) {   /* codec changed: old parameter sets and frames are useless */
                clearParameterSets();
                backlog.clear();
                this.h265 = h265;
                if (running) stop();
            }
        }
        byte[] annexb = avccToAnnexB(nal);
        if (!h265) annexb = fixSps(annexb);
        Frame f = new Frame(annexb, ntpLocalNs);
        synchronized (this) {
            extractParameterSets(annexb);
            remember(f);
            stIn++;
            if (!running) {
                /* No screen yet: the frame waits in the backlog, and start() feeds it once the screen is up. */
                if (surface != null && surface.isValid()) start(h265, surface);
                return;
            }
            if (!csdConfigured && hasParameterSets()) {
                reconfigureWithCsd();   /* this decoder needs the parameter sets at configure; feeds the backlog */
                return;
            }
            if (!queue.offer(f)) stDrop++;
        }
    }

    private void remember(Frame f) {
        if (containsIdr(f.data)) backlog.clear();
        else if (backlog.isEmpty() || backlog.size() >= BACKLOG_CAP) return;   /* nothing to build on, or full */
        backlog.add(f);
    }

    private void feedBacklog() {
        queue.clear();
        for (Frame f : backlog) if (!queue.offer(f)) { stDrop++; break; }
    }

    private boolean containsIdr(byte[] b) {
        for (int i = 0; i + 4 < b.length; i++) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1) {
                int h = b[i + 4] & 0xff;
                if (h265 ? ((h >> 1) & 0x3f) >= 16 && ((h >> 1) & 0x3f) <= 21 : (h & 0x1f) == 5) return true;
            }
        }
        return false;
    }

    /** Rewrites every H.264 SPS in an Annex-B access unit with SpsFix (no frame reordering, so no DPB delay). */
    private static byte[] fixSps(byte[] b) {
        boolean any = false;
        for (int i = 0; i + 4 < b.length; i++)
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1 && (b[i + 4] & 0x1f) == 7) { any = true; break; }
        if (!any) return b;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(b.length + 16);
        int i = 0;
        while (i < b.length) {
            int start = (i + 3 < b.length && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1) ? i + 4 : -1;
            if (start < 0) { out.write(b, i, b.length - i); break; }
            int next = findNextStartCode(b, start);
            int end = next < 0 ? b.length : next;
            byte[] nal = slice(b, start, end);
            if (nal.length > 0 && (nal[0] & 0x1f) == 7) {
                byte[] fixed = SpsFix.fix(nal);
                if (fixed != nal && !spsLogged) { spsLogged = true; android.util.Log.i("VideoSink", "SPS: added max_num_reorder_frames=0"); }
                nal = fixed;
            }
            out.write(0); out.write(0); out.write(0); out.write(1);
            out.write(nal, 0, nal.length);
            i = end;
        }
        return out.toByteArray();
    }
    private static volatile boolean spsLogged;

    private boolean hasParameterSets() {
        return spsNal != null && ppsNal != null && (!h265 || vpsNal != null);
    }

    /** H.264 提取 SPS/PPS；H.265 提取 VPS/SPS/PPS（均含起始码） */
    private void extractParameterSets(byte[] b) {
        int i = 0;
        while (i < b.length - 4) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1) {
                int next = findNextStartCode(b, i + 4);
                int nalEnd = next < 0 ? b.length : next;
                saveParameterSet(b[i + 4] & 0xff, b, i, nalEnd);
                i = i + 4;
            } else {
                i++;
            }
        }
    }

    private void saveParameterSet(int header, byte[] b, int from, int to) {
        int type;
        int vpsType = -1;
        int spsType = 7;
        int ppsType = 8;
        if (h265) {
            type = (header >> 1) & 0x3f;
            vpsType = 32;
            spsType = 33;
            ppsType = 34;
        } else {
            type = header & 0x1f;
        }
        if (type == vpsType && vpsNal == null) vpsNal = slice(b, from, to);
        if (type == spsType && spsNal == null) spsNal = slice(b, from, to);
        if (type == ppsType && ppsNal == null) ppsNal = slice(b, from, to);
    }

    private static int findNextStartCode(byte[] b, int from) {
        for (int i = from; i < b.length - 3; i++)
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1) return i;
        return -1;
    }

    private static byte[] slice(byte[] b, int from, int to) {
        byte[] r = new byte[to - from];
        System.arraycopy(b, from, r, 0, r.length);
        return r;
    }

    /** AvCC（4 字节大端长度前缀）转 Annex-B；UxPlay 已转换的 Annex-B 输入原样返回 */
    private static byte[] avccToAnnexB(byte[] avcc) {
        if (avcc.length >= 4 && avcc[0] == 0 && avcc[1] == 0 && avcc[2] == 0 && avcc[3] == 1) return avcc;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(avcc.length + 16);
        java.nio.ByteBuffer wrap = java.nio.ByteBuffer.wrap(avcc);
        byte[] sc = {0, 0, 0, 1};
        while (wrap.remaining() >= 4) {
            int len = wrap.getInt();
            if (len <= 0 || len > wrap.remaining()) return avcc;  /* 已是 Annex-B 或格式异常 */
            out.write(sc, 0, 4);
            byte[] nal = new byte[len];
            wrap.get(nal);
            out.write(nal, 0, len);
        }
        return out.toByteArray();
    }

    public synchronized void stop() {
        running = false;
        /* 同编码的参数集刻意保留：Surface 重建后带缓存 csd 启动可立即出画 */
        WorkerThread.stop(thread);
        thread = null;
        if (codec != null) { codec.stop(); codec.release(); codec = null; }
        queue.clear();
    }

    public synchronized void endSession() {
        stop();
        backlog.clear();
        videoLatencyMs = -1;
        inputDelayNs = 0;
        clearParameterSets();
    }

    public synchronized void clearSurface() {
        surface = null;
    }

    /** 从输出格式解析实际显示尺寸：优先 crop 裁剪框（硬解常带对齐 padding），否则退回 width/height */
    private static int[] displaySizeOf(MediaFormat f) {
        int w = -1, h = -1;
        try {
            if (f.containsKey("crop-right") && f.containsKey("crop-left"))
                w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
            else if (f.containsKey("width")) w = f.getInteger("width");
            if (f.containsKey("crop-bottom") && f.containsKey("crop-top"))
                h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
            else if (f.containsKey("height")) h = f.getInteger("height");
        } catch (Exception ignored) { }
        return new int[]{w, h};
    }

    /** 分辨率没变化不重复通知；iPhone 横竖屏切换、iPad 接入都会带新分辨率进来 */
    private void reportVideoSize(int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (w == lastReportedW && h == lastReportedH) return;
        lastReportedW = w;
        lastReportedH = h;
        VideoSizeListener l = sizeListener;
        if (l != null) l.onVideoSize(w, h);
    }

    /** 热循环：按 FIFO 喂入一帧后榨干输出；输入缓冲不可用时保留 pending，绝不重新排队乱序 */
    private void loop() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY); } catch (Exception ignored) { }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        Frame pending = null;
        long ts = 0;
        while (running) {
            try {
                boolean fed = false;
                if (pending == null) pending = queue.poll();
                if (pending != null && System.nanoTime() - pending.arrivedNs < inputDelayNs) {
                    Thread.sleep(2);   /* not due yet: lip-sync delay */
                    continue;
                }
                if (pending != null) {
                    int inIdx = codec.dequeueInputBuffer(0);
                    if (inIdx >= 0) {
                        ByteBuffer in = codec.getInputBuffer(inIdx);
                        in.clear();
                        in.put(pending.data);
                        ts += 33367;
                        feedAt[(int) ((ts / 33367) & 127)] = System.nanoTime();
                        ntpAt[(int) ((ts / 33367) & 127)] = pending.ntp;
                        codec.queueInputBuffer(inIdx, 0, pending.data.length, ts, 0);
                        stFed++;
                        pending = null;
                        fed = true;
                    }
                }
                /* 榨干全部输出 */
                boolean got = false;
                while (running) {
                    int outIdx = codec.dequeueOutputBuffer(info, fed ? 0 : 10000);
                    if (outIdx >= 0) {
                        int slot = (int) ((info.presentationTimeUs / 33367) & 127);
                        long lat = (System.nanoTime() - feedAt[slot]) / 1000000;
                        stOut++; stLatSum += lat; if (lat > stLatMax) stLatMax = lat;
                        long ntp = ntpAt[slot];
                        if (ntp > 0) {
                            double l = (System.currentTimeMillis() * 1e6 - ntp) / 1e6;
                            if (l > -500 && l < 5000) videoLatencyMs = videoLatencyMs < 0 ? l : videoLatencyMs * 0.95 + l * 0.05;
                        }
                        codec.releaseOutputBuffer(outIdx, true);   /* never held: holding output stalls the decoder */
                        got = true;
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!fed) Thread.sleep(10);
                        break;
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat f = codec.getOutputFormat();
                        int[] disp = displaySizeOf(f);
                        android.util.Log.i("VideoSink", "format: " + f + " → display " + disp[0] + "x" + disp[1]);
                        reportVideoSize(disp[0], disp[1]);
                    } else break;
                }
                long now = System.currentTimeMillis();
                if (now - stLast >= 5000) {
                    if (stIn > 0 || stOut > 0) android.util.Log.i("VideoStats", "in=" + stIn + " drop=" + stDrop + " fed=" + stFed
                            + " out=" + stOut + " queue=" + queue.size() + " decodeMs avg=" + (stOut > 0 ? stLatSum / stOut : -1) + " max=" + stLatMax
                            + " captureToScreenMs=" + Math.round(videoLatencyMs));
                    stIn = stDrop = stFed = stOut = 0; stLatSum = stLatMax = 0; stLast = now;
                }
                if (!fed && !got) Thread.sleep(10);   /* 空闲降温 */
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (running) android.util.Log.e("VideoSink", "decoder error", e);
            }
        }
    }
}
