package com.arcwise.airplay;

import java.io.ByteArrayOutputStream;

/**
 * Adds VUI bitstream_restriction (max_num_reorder_frames = 0) to an H.264 SPS that lacks it.
 *
 * iPhone mirroring streams have no B-frames, but their SPS does not say so. Without that, a decoder must assume
 * frames may be reordered and holds a full DPB of them before output: on the Realtek decoder of a TCL BeyondTV2 that
 * is about 8 frames, 300 ms of lag, and on a still screen (no new frames) the last frames are never shown at all.
 * An SPS that already carries bitstream_restriction (macOS sends one) is returned unchanged.
 */
final class SpsFix {
    private SpsFix() {}

    /**
     * max_dec_frame_buffering to write; -1 = max_num_ref_frames, as the spec requires. iPhone mirroring declares 4
     * reference frames but only uses the previous one, and the Realtek decoder holds back as many frames as this
     * says (~140 ms at 4), so 1 is tried here. Set to -1 if the picture smears or shows blocks.
     */
    static int DEC_BUFFERING = -1;

    /** @param nal one SPS NAL unit, without start code (first byte is the NAL header). Returns it fixed, or as is. */
    static byte[] fix(byte[] nal) {
        try {
            byte[] rbsp = unescape(nal, 1);
            Reader r = new Reader(rbsp);
            Writer w = new Writer();
            int profile = r.copyU(w, 8);
            r.copyU(w, 8);                 // constraint flags
            r.copyU(w, 8);                 // level
            r.copyUe(w);                   // sps id
            if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44
                    || profile == 83 || profile == 86 || profile == 118 || profile == 128 || profile == 138
                    || profile == 139 || profile == 134 || profile == 135) {
                int chroma = r.copyUe(w);
                if (chroma == 3) r.copyU(w, 1);
                r.copyUe(w); r.copyUe(w);  // bit depths
                r.copyU(w, 1);             // qpprime_y_zero_transform_bypass
                if (r.copyU(w, 1) == 1) {  // seq_scaling_matrix_present
                    int lists = chroma != 3 ? 8 : 12;
                    for (int i = 0; i < lists; i++) {
                        if (r.copyU(w, 1) == 1) {
                            int size = i < 6 ? 16 : 64, last = 8, next = 8;
                            for (int j = 0; j < size; j++) {
                                if (next != 0) { int d = r.copySe(w); next = (last + d + 256) % 256; }
                                last = next == 0 ? last : next;
                            }
                        }
                    }
                }
            }
            r.copyUe(w);                   // log2_max_frame_num
            int poc = r.copyUe(w);
            if (poc == 0) r.copyUe(w);
            else if (poc == 1) {
                r.copyU(w, 1); r.copySe(w); r.copySe(w);
                int n = r.copyUe(w);
                for (int i = 0; i < n; i++) r.copySe(w);
            }
            int maxRef = r.copyUe(w);
            r.copyU(w, 1);                 // gaps_in_frame_num_allowed
            r.copyUe(w); r.copyUe(w);      // width, height in map units
            if (r.copyU(w, 1) == 0) r.copyU(w, 1); // frame_mbs_only, mb_adaptive_frame_field
            r.copyU(w, 1);                 // direct_8x8_inference
            if (r.copyU(w, 1) == 1) { r.copyUe(w); r.copyUe(w); r.copyUe(w); r.copyUe(w); } // cropping

            if (r.u(1) == 0) {
                // No VUI: write one with every part absent except bitstream_restriction.
                w.u(1, 1);
                for (int i = 0; i < 8; i++) w.u(1, 0); // aspect, overscan, video_signal, chroma_loc, timing, nal_hrd, vcl_hrd, pic_struct
            } else {
                w.u(1, 1);
                if (r.copyU(w, 1) == 1 && r.copyU(w, 8) == 255) { r.copyU(w, 16); r.copyU(w, 16); }
                if (r.copyU(w, 1) == 1) r.copyU(w, 1);
                if (r.copyU(w, 1) == 1) { r.copyU(w, 3); r.copyU(w, 1); if (r.copyU(w, 1) == 1) { r.copyU(w, 24); } }
                if (r.copyU(w, 1) == 1) { r.copyUe(w); r.copyUe(w); }
                if (r.copyU(w, 1) == 1) { r.copyU(w, 32); r.copyU(w, 32); r.copyU(w, 1); }
                int nal_hrd = r.copyU(w, 1);
                if (nal_hrd == 1) copyHrd(r, w);
                int vcl_hrd = r.copyU(w, 1);
                if (vcl_hrd == 1) copyHrd(r, w);
                if (nal_hrd == 1 || vcl_hrd == 1) r.copyU(w, 1);
                r.copyU(w, 1);             // pic_struct_present
                if (r.u(1) == 1) return nal; // bitstream_restriction already there: leave it
            }
            w.u(1, 1);                     // bitstream_restriction_flag
            w.u(1, 1);                     // motion_vectors_over_pic_boundaries
            w.ue(2); w.ue(1);              // max_bytes_per_pic_denom, max_bits_per_mb_denom (defaults)
            w.ue(16); w.ue(16);            // log2_max_mv_length horizontal / vertical (defaults)
            w.ue(0);                       // max_num_reorder_frames
            w.ue(DEC_BUFFERING < 0 ? Math.max(1, maxRef) : DEC_BUFFERING); // max_dec_frame_buffering
            w.u(1, 1);                     // rbsp_stop_one_bit
            w.align();
            return escape(nal[0], w.bytes());
        } catch (RuntimeException e) {
            return nal;                    // anything unexpected: pass the original through
        }
    }

    private static void copyHrd(Reader r, Writer w) {
        int count = r.copyUe(w) + 1;
        r.copyU(w, 4); r.copyU(w, 4);
        for (int i = 0; i < count; i++) { r.copyUe(w); r.copyUe(w); r.copyU(w, 1); }
        r.copyU(w, 20);
    }

    private static byte[] unescape(byte[] b, int from) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(b.length);
        int zeros = 0;
        for (int i = from; i < b.length; i++) {
            int x = b[i] & 0xff;
            if (zeros >= 2 && x == 3) { zeros = 0; continue; }
            o.write(x);
            zeros = x == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private static byte[] escape(byte header, byte[] rbsp) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(rbsp.length + 8);
        o.write(header);
        int zeros = 0;
        for (byte v : rbsp) {
            int x = v & 0xff;
            if (zeros >= 2 && x <= 3) { o.write(3); zeros = 0; }
            o.write(x);
            zeros = x == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private static final class Reader {
        final byte[] b; int p;
        Reader(byte[] b) { this.b = b; }
        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                if (p >= b.length * 8) throw new IllegalStateException("SPS too short");
                v = (v << 1) | ((b[p >> 3] >> (7 - (p & 7))) & 1); p++;
            }
            return v;
        }
        int ue() { int z = 0; while (u(1) == 0) { if (++z > 31) throw new IllegalStateException(); } return (int) ((1L << z) - 1 + (z == 0 ? 0 : u(z))); }
        int copyU(Writer w, int n) { int v = u(n); w.u(n, v); return v; }
        int copyUe(Writer w) { int v = ue(); w.ue(v); return v; }
        int copySe(Writer w) { int k = ue(); w.ue(k); return (k & 1) == 1 ? (k + 1) / 2 : -(k / 2); }
    }

    private static final class Writer {
        final ByteArrayOutputStream o = new ByteArrayOutputStream(); int cur, bits;
        void u(int n, int v) {
            for (int i = n - 1; i >= 0; i--) {
                cur = (cur << 1) | ((v >>> i) & 1);
                if (++bits == 8) { o.write(cur); cur = 0; bits = 0; }
            }
        }
        void ue(int v) {
            long x = (long) v + 1; int len = 64 - Long.numberOfLeadingZeros(x);
            u(len - 1, 0);
            for (int i = len - 1; i >= 0; i--) u(1, (int) ((x >>> i) & 1));
        }
        void align() { while (bits != 0) u(1, 0); }
        byte[] bytes() { return o.toByteArray(); }
    }
}
