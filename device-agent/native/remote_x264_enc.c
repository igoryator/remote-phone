/*
 * remote_x264_enc.c
 *
 * Static ARM64 NEON zero-latency H.264 encoder helper for Redroid (Raspberry Pi 5).
 * Reads RGBA_8888 frames from a shared-memory mmap file written by device-agent's ImageReader,
 * converts RGBA -> I420 using ARMv8 NEON (vld4q_u8), and encodes H.264 Annex-B using libx264
 * (ultrafast + zerolatency + sliced-threads across 4 Cortex-A76 cores).
 *
 * Stdin binary control protocol (big-endian):
 *   cmd=1 (RECONFIG):     u16 width, u16 height, u8 fps, u32 bitrate_kbps
 *   cmd=2 (ENCODE_FRAME): u32 row_stride, i64 pts_us, u8 force_idr
 *   cmd=3 (SET_BITRATE):  u32 bitrate_kbps
 *   cmd=4 (FORCE_IDR):    (no payload)
 *   cmd=5 (QUIT):         (no payload)
 *
 * Stdout binary output protocol (big-endian):
 *   u8 flags (0x01=KEYFRAME, 0x02=CSD), i64 pts_us, u32 len, u8 data[len]
 */

#define _GNU_SOURCE
#include <arm_neon.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <x264.h>

#define SHM_MAX_SIZE (16 * 1024 * 1024)

#define CMD_RECONFIG     1
#define CMD_ENCODE_FRAME 2
#define CMD_SET_BITRATE  3
#define CMD_FORCE_IDR    4
#define CMD_QUIT         5

#define FLAG_KEYFRAME    0x01
#define FLAG_CSD         0x02

static int read_full(int fd, void *buf, size_t n) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    while (off < n) {
        ssize_t r = read(fd, p + off, n - off);
        if (r == 0) return 0;
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        off += (size_t)r;
    }
    return 1;
}

static int write_full(int fd, const void *buf, size_t n) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < n) {
        ssize_t w = write(fd, p + off, n - off);
        if (w < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        off += (size_t)w;
    }
    return 0;
}

static uint16_t rd_u16(const uint8_t *b) {
    return (uint16_t)(((uint16_t)b[0] << 8) | b[1]);
}

static uint32_t rd_u32(const uint8_t *b) {
    return ((uint32_t)b[0] << 24) | ((uint32_t)b[1] << 16) |
           ((uint32_t)b[2] << 8) | (uint32_t)b[3];
}

static int64_t rd_i64(const uint8_t *b) {
    uint64_t hi = rd_u32(b);
    uint64_t lo = rd_u32(b + 4);
    return (int64_t)((hi << 32) | lo);
}

static void wr_u32(uint8_t *b, uint32_t v) {
    b[0] = (uint8_t)((v >> 24) & 0xFF);
    b[1] = (uint8_t)((v >> 16) & 0xFF);
    b[2] = (uint8_t)((v >> 8) & 0xFF);
    b[3] = (uint8_t)(v & 0xFF);
}

static void wr_i64(uint8_t *b, int64_t v) {
    wr_u32(b, (uint32_t)((uint64_t)v >> 32));
    wr_u32(b + 4, (uint32_t)((uint64_t)v & 0xFFFFFFFFULL));
}

static int write_packet(uint8_t flags, int64_t pts_us, const uint8_t *data, uint32_t len) {
    uint8_t hdr[13];
    hdr[0] = flags;
    wr_i64(hdr + 1, pts_us);
    wr_u32(hdr + 9, len);
    if (write_full(STDOUT_FILENO, hdr, sizeof(hdr)) < 0) return -1;
    if (len > 0 && write_full(STDOUT_FILENO, data, len) < 0) return -1;
    return 0;
}

/*
 * Fast ARMv8 NEON RGBA_8888 -> I420 (BT.601 limited range).
 * Processes 16 pixels per inner iteration for Y and 2x2 subsampled UV.
 */
static void rgba_to_i420_neon(
    const uint8_t *restrict rgba,
    int row_stride,
    uint8_t *restrict y_plane,
    int y_stride,
    uint8_t *restrict u_plane,
    int u_stride,
    uint8_t *restrict v_plane,
    int v_stride,
    int width,
    int height
) {
    const uint8x8_t c_yr = vdup_n_u8(66);
    const uint8x8_t c_yg = vdup_n_u8(129);
    const uint8x8_t c_yb = vdup_n_u8(25);
    const uint16x8_t c_y_bias = vdupq_n_u16(128 + (16 << 8));

    const int16x8_t c_ur = vdupq_n_s16(-38);
    const int16x8_t c_ug = vdupq_n_s16(-74);
    const int16x8_t c_ub = vdupq_n_s16(112);

    const int16x8_t c_vr = vdupq_n_s16(112);
    const int16x8_t c_vg = vdupq_n_s16(-94);
    const int16x8_t c_vb = vdupq_n_s16(-18);

    const int16x8_t c_uv_bias = vdupq_n_s16(128);
    const int16x8_t c_128 = vdupq_n_s16(128);

    for (int y = 0; y < height; y += 2) {
        const uint8_t *src0 = rgba + (size_t)y * (size_t)row_stride;
        const uint8_t *src1 = rgba + (size_t)(y + 1) * (size_t)row_stride;
        uint8_t *dst_y0 = y_plane + (size_t)y * (size_t)y_stride;
        uint8_t *dst_y1 = y_plane + (size_t)(y + 1) * (size_t)y_stride;
        uint8_t *dst_u = u_plane + (size_t)(y >> 1) * (size_t)u_stride;
        uint8_t *dst_v = v_plane + (size_t)(y >> 1) * (size_t)v_stride;

        int x = 0;
        for (; x <= width - 16; x += 16) {
            uint8x16x4_t p0 = vld4q_u8(src0 + x * 4);
            uint8x16x4_t p1 = vld4q_u8(src1 + x * 4);

            // Row 0 Y (low 8 + high 8)
            uint16x8_t y0_lo = vmlal_u8(c_y_bias, vget_low_u8(p0.val[0]), c_yr);
            y0_lo = vmlal_u8(y0_lo, vget_low_u8(p0.val[1]), c_yg);
            y0_lo = vmlal_u8(y0_lo, vget_low_u8(p0.val[2]), c_yb);

            uint16x8_t y0_hi = vmlal_u8(c_y_bias, vget_high_u8(p0.val[0]), c_yr);
            y0_hi = vmlal_u8(y0_hi, vget_high_u8(p0.val[1]), c_yg);
            y0_hi = vmlal_u8(y0_hi, vget_high_u8(p0.val[2]), c_yb);

            vst1q_u8(dst_y0 + x, vcombine_u8(vshrn_n_u16(y0_lo, 8), vshrn_n_u16(y0_hi, 8)));

            // Row 1 Y (low 8 + high 8)
            uint16x8_t y1_lo = vmlal_u8(c_y_bias, vget_low_u8(p1.val[0]), c_yr);
            y1_lo = vmlal_u8(y1_lo, vget_low_u8(p1.val[1]), c_yg);
            y1_lo = vmlal_u8(y1_lo, vget_low_u8(p1.val[2]), c_yb);

            uint16x8_t y1_hi = vmlal_u8(c_y_bias, vget_high_u8(p1.val[0]), c_yr);
            y1_hi = vmlal_u8(y1_hi, vget_high_u8(p1.val[1]), c_yg);
            y1_hi = vmlal_u8(y1_hi, vget_high_u8(p1.val[2]), c_yb);

            vst1q_u8(dst_y1 + x, vcombine_u8(vshrn_n_u16(y1_lo, 8), vshrn_n_u16(y1_hi, 8)));

            // 2x2 averaged R, G, B -> 8 chroma samples
            uint16x8_t r_avg = vshrq_n_u16(vaddq_u16(vpaddlq_u8(p0.val[0]), vpaddlq_u8(p1.val[0])) + vdupq_n_u16(2), 2);
            uint16x8_t g_avg = vshrq_n_u16(vaddq_u16(vpaddlq_u8(p0.val[1]), vpaddlq_u8(p1.val[1])) + vdupq_n_u16(2), 2);
            uint16x8_t b_avg = vshrq_n_u16(vaddq_u16(vpaddlq_u8(p0.val[2]), vpaddlq_u8(p1.val[2])) + vdupq_n_u16(2), 2);

            int16x8_t rs = vreinterpretq_s16_u16(r_avg);
            int16x8_t gs = vreinterpretq_s16_u16(g_avg);
            int16x8_t bs = vreinterpretq_s16_u16(b_avg);

            int16x8_t u16 = vmlaq_s16(c_uv_bias, rs, c_ur);
            u16 = vmlaq_s16(u16, gs, c_ug);
            u16 = vmlaq_s16(u16, bs, c_ub);
            int16x8_t u_out = vaddq_s16(vshrq_n_s16(u16, 8), c_128);

            int16x8_t v16 = vmlaq_s16(c_uv_bias, rs, c_vr);
            v16 = vmlaq_s16(v16, gs, c_vg);
            v16 = vmlaq_s16(v16, bs, c_vb);
            int16x8_t v_out = vaddq_s16(vshrq_n_s16(v16, 8), c_128);

            vst1_u8(dst_u + (x >> 1), vqmovun_s16(u_out));
            vst1_u8(dst_v + (x >> 1), vqmovun_s16(v_out));
        }

        // Scalar tail if width is not a multiple of 16
        for (; x < width; x += 2) {
            int r00 = src0[x * 4 + 0], g00 = src0[x * 4 + 1], b00 = src0[x * 4 + 2];
            int r01 = src0[(x + 1) * 4 + 0], g01 = src0[(x + 1) * 4 + 1], b01 = src0[(x + 1) * 4 + 2];
            int r10 = src1[x * 4 + 0], g10 = src1[x * 4 + 1], b10 = src1[x * 4 + 2];
            int r11 = src1[(x + 1) * 4 + 0], g11 = src1[(x + 1) * 4 + 1], b11 = src1[(x + 1) * 4 + 2];

            dst_y0[x]     = (uint8_t)(((66 * r00 + 129 * g00 + 25 * b00 + 128) >> 8) + 16);
            dst_y0[x + 1] = (uint8_t)(((66 * r01 + 129 * g01 + 25 * b01 + 128) >> 8) + 16);
            dst_y1[x]     = (uint8_t)(((66 * r10 + 129 * g10 + 25 * b10 + 128) >> 8) + 16);
            dst_y1[x + 1] = (uint8_t)(((66 * r11 + 129 * g11 + 25 * b11 + 128) >> 8) + 16);

            int r = (r00 + r01 + r10 + r11 + 2) >> 2;
            int g = (g00 + g01 + g10 + g11 + 2) >> 2;
            int b = (b00 + b01 + b10 + b11 + 2) >> 2;
            int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
            int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
            dst_u[x >> 1] = (uint8_t)(u < 0 ? 0 : (u > 255 ? 255 : u));
            dst_v[x >> 1] = (uint8_t)(v < 0 ? 0 : (v > 255 ? 255 : v));
        }
    }
}

typedef struct {
    x264_t *enc;
    x264_param_t param;
    x264_picture_t pic_in;
    int width;
    int height;
    int fps;
    int bitrate_kbps;
    int force_idr_next;
    uint8_t *nal_buf;
    size_t nal_cap;
} EncoderState;

static void close_encoder(EncoderState *st) {
    if (st->enc) {
        x264_picture_clean(&st->pic_in);
        x264_encoder_close(st->enc);
        st->enc = NULL;
    }
}

static int open_encoder(EncoderState *st, int w, int h, int fps, int bitrate_kbps) {
    close_encoder(st);

    w = (w / 2) * 2;
    h = (h / 2) * 2;
    if (w < 64 || h < 64 || w > 2048 || h > 2048) return -1;
    if (fps < 10) fps = 10;
    if (fps > 60) fps = 60;
    if (bitrate_kbps < 150) bitrate_kbps = 150;
    if (bitrate_kbps > 15000) bitrate_kbps = 15000;

    x264_param_default_preset(&st->param, "ultrafast", "zerolatency");
    st->param.i_log_level = X264_LOG_NONE;
    st->param.i_csp = X264_CSP_I420;
    st->param.i_width = w;
    st->param.i_height = h;
    st->param.i_fps_num = (uint32_t)fps;
    st->param.i_fps_den = 1;
    st->param.i_threads = 4;
    st->param.b_sliced_threads = 1;
    st->param.i_keyint_max = fps * 10;
    st->param.i_keyint_min = fps;
    st->param.b_repeat_headers = 0;
    st->param.b_annexb = 1;
    st->param.rc.i_rc_method = X264_RC_ABR;
    st->param.rc.i_bitrate = bitrate_kbps;
    st->param.rc.i_vbv_max_bitrate = (bitrate_kbps * 12) / 10;
    st->param.rc.i_vbv_buffer_size = bitrate_kbps / 4;
    if (st->param.rc.i_vbv_buffer_size < 100) st->param.rc.i_vbv_buffer_size = 100;
    x264_param_apply_profile(&st->param, "baseline");

    st->enc = x264_encoder_open(&st->param);
    if (!st->enc) {
        fprintf(stderr, "[remote-x264] x264_encoder_open failed for %dx%d\n", w, h);
        return -1;
    }
    if (x264_picture_alloc(&st->pic_in, X264_CSP_I420, w, h) < 0) {
        x264_encoder_close(st->enc);
        st->enc = NULL;
        return -1;
    }

    st->width = w;
    st->height = h;
    st->fps = fps;
    st->bitrate_kbps = bitrate_kbps;
    st->force_idr_next = 1;

    // Emit SPS + PPS header packet immediately (FLAG_CSD)
    x264_nal_t *nals = NULL;
    int nnals = 0;
    int hdr_bytes = x264_encoder_headers(st->enc, &nals, &nnals);
    if (hdr_bytes > 0 && nals != NULL) {
        // Concatenate SPS + PPS (skip SEI if any)
        size_t total = 0;
        for (int i = 0; i < nnals; i++) {
            if (nals[i].i_type == NAL_SPS || nals[i].i_type == NAL_PPS) {
                total += (size_t)nals[i].i_payload;
            }
        }
        if (total > st->nal_cap) {
            st->nal_cap = total + 65536;
            st->nal_buf = (uint8_t *)realloc(st->nal_buf, st->nal_cap);
        }
        size_t off = 0;
        for (int i = 0; i < nnals; i++) {
            if (nals[i].i_type == NAL_SPS || nals[i].i_type == NAL_PPS) {
                memcpy(st->nal_buf + off, nals[i].p_payload, (size_t)nals[i].i_payload);
                off += (size_t)nals[i].i_payload;
            }
        }
        if (off > 0) {
            if (write_packet(FLAG_CSD, 0, st->nal_buf, (uint32_t)off) < 0) return -1;
        }
    }

    fprintf(stderr, "[remote-x264] Opened %dx%d@%dfps %dkbps (NEON 4t sliced)\n",
            w, h, fps, bitrate_kbps);
    return 0;
}

static void update_bitrate(EncoderState *st, int bitrate_kbps) {
    if (!st->enc) return;
    if (bitrate_kbps < 150) bitrate_kbps = 150;
    if (bitrate_kbps > 15000) bitrate_kbps = 15000;
    st->bitrate_kbps = bitrate_kbps;
    st->param.rc.i_bitrate = bitrate_kbps;
    st->param.rc.i_vbv_max_bitrate = (bitrate_kbps * 12) / 10;
    st->param.rc.i_vbv_buffer_size = bitrate_kbps / 4;
    if (st->param.rc.i_vbv_buffer_size < 100) st->param.rc.i_vbv_buffer_size = 100;
    x264_encoder_reconfig(st->enc, &st->param);
}

int main(int argc, char **argv) {
    const char *shm_path = (argc > 1) ? argv[1] : "/data/local/tmp/rp_fb.shm";

    int shm_fd = open(shm_path, O_RDONLY);
    if (shm_fd < 0) {
        fprintf(stderr, "[remote-x264] Failed to open shm %s: %s\n", shm_path, strerror(errno));
        return 1;
    }
    uint8_t *shm = (uint8_t *)mmap(NULL, SHM_MAX_SIZE, PROT_READ, MAP_SHARED, shm_fd, 0);
    close(shm_fd);
    if (shm == MAP_FAILED) {
        fprintf(stderr, "[remote-x264] mmap failed: %s\n", strerror(errno));
        return 1;
    }

    EncoderState st;
    memset(&st, 0, sizeof(st));
    st.nal_cap = 512 * 1024;
    st.nal_buf = (uint8_t *)malloc(st.nal_cap);

    for (;;) {
        uint8_t cmd = 0;
        int r = read_full(STDIN_FILENO, &cmd, 1);
        if (r <= 0) break;

        if (cmd == CMD_RECONFIG) {
            uint8_t p[9];
            if (read_full(STDIN_FILENO, p, sizeof(p)) <= 0) break;
            int w = rd_u16(p);
            int h = rd_u16(p + 2);
            int fps = p[4];
            int br_kbps = (int)rd_u32(p + 5);
            if (open_encoder(&st, w, h, fps, br_kbps) < 0) break;
        } else if (cmd == CMD_ENCODE_FRAME) {
            uint8_t p[13];
            if (read_full(STDIN_FILENO, p, sizeof(p)) <= 0) break;
            uint32_t row_stride = rd_u32(p);
            int64_t pts_us = rd_i64(p + 4);
            uint8_t force_idr = p[12];
            if (!st.enc) continue;
            if ((size_t)row_stride * (size_t)st.height > SHM_MAX_SIZE) continue;

            rgba_to_i420_neon(
                shm,
                (int)row_stride,
                st.pic_in.img.plane[0], st.pic_in.img.i_stride[0],
                st.pic_in.img.plane[1], st.pic_in.img.i_stride[1],
                st.pic_in.img.plane[2], st.pic_in.img.i_stride[2],
                st.width,
                st.height
            );

            st.pic_in.i_pts = pts_us;
            if (force_idr || st.force_idr_next) {
                st.pic_in.i_type = X264_TYPE_IDR;
                st.force_idr_next = 0;
            } else {
                st.pic_in.i_type = X264_TYPE_AUTO;
            }

            x264_nal_t *nals = NULL;
            int nnals = 0;
            x264_picture_t pic_out;
            int frame_size = x264_encoder_encode(st.enc, &nals, &nnals, &st.pic_in, &pic_out);
            if (frame_size > 0 && nals != NULL) {
                if ((size_t)frame_size > st.nal_cap) {
                    st.nal_cap = (size_t)frame_size + 65536;
                    st.nal_buf = (uint8_t *)realloc(st.nal_buf, st.nal_cap);
                }
                // x264 guarantees all NALs for a frame are contiguous starting at nals[0].p_payload
                uint8_t flags = pic_out.b_keyframe ? FLAG_KEYFRAME : 0;
                if (write_packet(flags, pic_out.i_pts, nals[0].p_payload, (uint32_t)frame_size) < 0) {
                    break;
                }
            }
        } else if (cmd == CMD_SET_BITRATE) {
            uint8_t p[4];
            if (read_full(STDIN_FILENO, p, sizeof(p)) <= 0) break;
            update_bitrate(&st, (int)rd_u32(p));
        } else if (cmd == CMD_FORCE_IDR) {
            st.force_idr_next = 1;
        } else if (cmd == CMD_QUIT) {
            break;
        }
    }

    close_encoder(&st);
    free(st.nal_buf);
    munmap(shm, SHM_MAX_SIZE);
    return 0;
}
