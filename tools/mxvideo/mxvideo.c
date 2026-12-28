// FFmpeg's video decoders, and dav1d for AV1, for Media3 (MxSoftVideo.kt): what the phone has no decoder for, or its
// decoder failed on.
// A decoded frame stays an AVFrame in the output buffer's own slot and is copied once, straight into the window.

#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>

#include "dav1d/dav1d.h"
#include "libavcodec/avcodec.h"
#include "libavutil/pixdesc.h"

#define LOG(...) __android_log_print(ANDROID_LOG_WARN, "mxvideo", __VA_ARGS__)
#define FN(name) Java_top_rootu_lampa_movixio_MxFfmpegVideo_##name
#define SLOTS 8
/** broken packets in a row, without one picture, after which the stream counts as undecodable */
#define MAX_BAD 200

typedef struct {
    AVCodecContext *av;
    Dav1dContext *av1; // in place of av
    AVPacket *packet;
    AVFrame *slot[SLOTS];
    int bad;
    ANativeWindow *window;
    jobject surface;
    int w, h;
    uint8_t *line;  // a row's Y, U and V in 8 bits
    int lineFor;    // for a picture so wide
    uint8_t *pq;    // PQ (HDR10) to the ordinary screen's curve
} Ctx;

// the order is MxFfmpegVideo.CODECS'
static const enum AVCodecID CODECS[] = {
    AV_CODEC_ID_H264, AV_CODEC_ID_HEVC, AV_CODEC_ID_MPEG4, AV_CODEC_ID_MSMPEG4V2, AV_CODEC_ID_MSMPEG4V3,
    AV_CODEC_ID_H263, AV_CODEC_ID_MPEG1VIDEO, AV_CODEC_ID_MPEG2VIDEO, AV_CODEC_ID_VC1, AV_CODEC_ID_VP8, AV_CODEC_ID_VP9,
};

/** after CODECS */
#define AV1 ((jint) (sizeof(CODECS) / sizeof(*CODECS)))

static void dropWindow(JNIEnv *env, Ctx *c) {
    if (c->window) ANativeWindow_release(c->window);
    if (c->surface) (*env)->DeleteGlobalRef(env, c->surface);
    c->window = NULL;
    c->surface = NULL;
    c->w = c->h = 0;
}

static void closeAll(JNIEnv *env, Ctx *c) {
    if (!c) return;
    dropWindow(env, c);
    for (int i = 0; i < SLOTS; i++) av_frame_free(&c->slot[i]);
    av_packet_free(&c->packet);
    avcodec_free_context(&c->av);
    if (c->av1) dav1d_close(&c->av1);
    free(c->line);
    free(c->pq);
    free(c);
}

JNIEXPORT jlong JNICALL FN(nOpen)(JNIEnv *env, jclass k, jint codec, jbyteArray extra, jint w, jint h, jint threads) {
    if (codec < 0 || codec > AV1) return 0;
    const AVCodec *dec = codec == AV1 ? NULL : avcodec_find_decoder(CODECS[codec]);
    Ctx *c = dec || codec == AV1 ? calloc(1, sizeof(Ctx)) : NULL;
    if (!c) return 0;
    int ok = 1;
    for (int i = 0; i < SLOTS; i++) ok = (c->slot[i] = av_frame_alloc()) && ok;
    if (codec == AV1) {
        Dav1dSettings s;
        dav1d_default_settings(&s);
        s.n_threads = threads;
        ok = ok && dav1d_open(&c->av1, &s) >= 0;
    } else {
        c->av = avcodec_alloc_context3(dec);
        c->packet = av_packet_alloc();
        ok = ok && c->av && c->packet;
    }
    if (ok && c->av) {
        jsize n = extra ? (*env)->GetArrayLength(env, extra) : 0;
        if (n > 0 && (c->av->extradata = av_mallocz(n + AV_INPUT_BUFFER_PADDING_SIZE))) {
            (*env)->GetByteArrayRegion(env, extra, 0, n, (jbyte *) c->av->extradata);
            c->av->extradata_size = n;
        }
        if (w > 0 && h > 0) {
            c->av->width = c->av->coded_width = w;
            c->av->height = c->av->coded_height = h;
        }
        c->av->thread_count = threads;
        c->av->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;
        c->av->workaround_bugs = FF_BUG_AUTODETECT;
        c->av->pkt_timebase = (AVRational) {1, 1000000};
        int e = avcodec_open2(c->av, dec, NULL);
        if (e < 0) LOG("open %s: %s", dec->name, av_err2str(e));
        ok = e >= 0;
    }
    if (!ok) {
        closeAll(env, c);
        return 0;
    }
    return (jlong) (intptr_t) c;
}

static void unrefPicture(void *pic, uint8_t *data) {
    dav1d_picture_unref(pic);
    free(pic);
}

/** dav1d's next picture as FFmpeg's frame, without a copy. */
static int av1Picture(Ctx *c, AVFrame *f) {
    static const enum AVPixelFormat KIND[4][3] = { // by the colour's grid, then by the depth: 8, 10, 12
        {AV_PIX_FMT_GRAY8, AV_PIX_FMT_GRAY10, AV_PIX_FMT_GRAY12},
        {AV_PIX_FMT_YUV420P, AV_PIX_FMT_YUV420P10, AV_PIX_FMT_YUV420P12},
        {AV_PIX_FMT_YUV422P, AV_PIX_FMT_YUV422P10, AV_PIX_FMT_YUV422P12},
        {AV_PIX_FMT_YUV444P, AV_PIX_FMT_YUV444P10, AV_PIX_FMT_YUV444P12},
    };
    Dav1dPicture *p = calloc(1, sizeof(*p));
    if (!p) return DAV1D_ERR(ENOMEM);
    int e = dav1d_get_picture(c->av1, p);
    if (e < 0) {
        free(p);
        return e;
    }
    if (!(f->buf[0] = av_buffer_create(p->data[0], 1, unrefPicture, p, 0))) {
        unrefPicture(p, NULL);
        return DAV1D_ERR(ENOMEM);
    }
    for (int i = 0; i < 3; i++) {
        f->data[i] = p->data[i];
        f->linesize[i] = (int) p->stride[i > 0];
    }
    f->width = p->p.w;
    f->height = p->p.h;
    f->format = KIND[p->p.layout][p->seq_hdr->hbd];
    f->colorspace = (enum AVColorSpace) p->seq_hdr->mtrx; // both count as the standard does
    f->color_trc = (enum AVColorTransferCharacteristic) p->seq_hdr->trc;
    f->color_range = p->seq_hdr->color_range ? AVCOL_RANGE_JPEG : AVCOL_RANGE_MPEG;
    f->best_effort_timestamp = p->m.timestamp;
    return 0;
}

static int av1Decode(Ctx *c, AVFrame *f, const uint8_t *in, int size, int64_t time, int *got) {
    Dav1dData d = {0};
    uint8_t *to = dav1d_data_create(&d, size);
    if (!to) return AVERROR(ENOMEM);
    memcpy(to, in, size);
    d.m.timestamp = time;
    int e = dav1d_send_data(c->av1, &d);
    if (e == DAV1D_ERR(EAGAIN)) { // full: one picture out makes room
        *got = av1Picture(c, f) >= 0;
        e = dav1d_send_data(c->av1, &d);
    }
    if (d.sz) dav1d_data_unref(&d);
    if (!*got) {
        int r = av1Picture(c, f);
        *got = r >= 0;
        if (e >= 0 && r < 0 && r != DAV1D_ERR(EAGAIN)) e = r;
    }
    return e; // DAV1D_ERR is AVERROR
}

/** One packet in, at most one picture out, into the slot. 1 a picture (info: its time, width, height), 0 none yet, -1 failed. */
JNIEXPORT jint JNICALL FN(nDecode)(JNIEnv *env, jclass k, jlong p, jobject data, jint size, jlong time, jboolean flush, jint slot, jlongArray info) {
    Ctx *c = (Ctx *) (intptr_t) p;
    AVFrame *f = c->slot[slot];
    av_frame_unref(f);
    if (flush) {
        if (c->av1) dav1d_flush(c->av1);
        else avcodec_flush_buffers(c->av);
    }

    uint8_t *in = (*env)->GetDirectBufferAddress(env, data);
    jlong room = (*env)->GetDirectBufferCapacity(env, data);
    if (!in || size <= 0) return 0;
    int got = 0, e;
    if (c->av1) {
        e = av1Decode(c, f, in, size, time, &got);
    } else {
        if (room >= (jlong) size + AV_INPUT_BUFFER_PADDING_SIZE) memset(in + size, 0, AV_INPUT_BUFFER_PADDING_SIZE);
        c->packet->data = in;
        c->packet->size = size;
        c->packet->pts = c->packet->dts = time;
        e = avcodec_send_packet(c->av, c->packet);
        if (e == AVERROR(EAGAIN)) { // its queue is full: one picture out makes room
            got = avcodec_receive_frame(c->av, f) >= 0;
            e = avcodec_send_packet(c->av, c->packet);
        }
        if (!got) {
            int r = avcodec_receive_frame(c->av, f);
            got = r >= 0;
            if (e >= 0 && r < 0 && r != AVERROR(EAGAIN)) e = r;
        }
    }
    if (got) {
        c->bad = 0;
        // AVI has no order of showing: there the time of decoding is right (FFmpeg tells which)
        int64_t t = f->best_effort_timestamp != AV_NOPTS_VALUE ? f->best_effort_timestamp : time;
        jlong v[3] = {t, f->width, f->height};
        (*env)->SetLongArrayRegion(env, info, 0, 3, v);
        return 1;
    }
    if (e < 0 && e != AVERROR(EAGAIN)) {
        if (c->bad++ == 0) LOG("decode: %s", av_err2str(e));
        if (e == AVERROR(ENOMEM) || c->bad > MAX_BAD) return -1;
    }
    return 0;
}

static double pqNits(double v) {
    double x = pow(v, 1 / 78.84375);
    double n = x - 0.8359375;
    return 10000 * pow((n > 0 ? n : 0) / (18.8515625 - 18.6875 * x), 1 / 0.1593017578125);
}

/** The PQ curve on an ordinary screen looks grey and flat: each colour by a soft curve that keeps up to 1000 nits. */
static const uint8_t *pqTable(Ctx *c) {
    if (c->pq || !(c->pq = malloc(256))) return c->pq;
    const double white = 203, peak = 1000 / white;
    for (int i = 0; i < 256; i++) {
        double x = pqNits(i / 255.0) / white;
        double y = x * (1 + x / (peak * peak)) / (1 + x);
        c->pq[i] = (uint8_t) (255 * pow(y > 1 ? 1 : y, 1 / 2.2) + 0.5);
    }
    return c->pq;
}

/** A row of a plane in 8 bits: deeper ones with a fine pattern in place of steps. */
static void row(uint8_t *restrict dst, const uint8_t *restrict src, int w, int depth, int odd) {
    if (depth == 8) {
        memcpy(dst, src, w);
        return;
    }
    const uint16_t *restrict s = (const uint16_t *) src;
    const int cut = depth - 8, one = 1 << cut;
    const int a = one * (odd ? 3 : 0) / 4, b = one * (odd ? 1 : 2) / 4;
    for (int x = 0; x < w; x++) {
        int v = (s[x] + ((x & 1) ? b : a)) >> cut;
        dst[x] = v > 255 ? 255 : v;
    }
}

static inline uint8_t clip(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

/** Fixed point (14 bits) of the picture's own YUV to RGB. */
static void matrix(const AVFrame *f, int m[6]) {
    double r, b;
    switch (f->colorspace) {
        case AVCOL_SPC_BT709: r = 0.2126; b = 0.0722; break;
        case AVCOL_SPC_BT470BG: case AVCOL_SPC_SMPTE170M: r = 0.299; b = 0.114; break;
        case AVCOL_SPC_BT2020_NCL: case AVCOL_SPC_BT2020_CL: r = 0.2627; b = 0.0593; break;
        default: // not told: as every player takes it, by the size
            if (f->height >= 720 || f->width >= 1280) { r = 0.2126; b = 0.0722; } else { r = 0.299; b = 0.114; }
    }
    const int full = f->color_range == AVCOL_RANGE_JPEG || f->format == AV_PIX_FMT_YUVJ420P;
    const double g = 1 - r - b, y = full ? 1 : 255.0 / 219, c = (full ? 1 : 255.0 / 224), one = 1 << 14;
    m[0] = (int) (y * one + 0.5);
    m[1] = full ? 0 : 16;
    m[2] = (int) (2 * (1 - r) * c * one + 0.5);
    m[3] = (int) (2 * (1 - r) * r / g * c * one + 0.5);
    m[4] = (int) (2 * (1 - b) * b / g * c * one + 0.5);
    m[5] = (int) (2 * (1 - b) * c * one + 0.5);
}

static void rgb(uint8_t *restrict dst, const uint8_t *restrict y, const uint8_t *restrict u, const uint8_t *restrict v, int w, const int *restrict m) {
    const int cy = m[0], black = m[1], rv = m[2], gv = m[3], gu = m[4], bu = m[5];
    for (int x = 0; x < w; x++) {
        const int l = (y[x] - black) * cy + (1 << 13), d = u[x] - 128, e = v[x] - 128;
        dst[4 * x] = clip((l + e * rv) >> 14);
        dst[4 * x + 1] = clip((l - e * gv - d * gu) >> 14);
        dst[4 * x + 2] = clip((l + d * bu) >> 14);
        dst[4 * x + 3] = 255;
    }
}

/** Half the columns to all of them: each second one between its neighbours. */
static void widen(uint8_t *restrict dst, const uint8_t *restrict src, int w) {
    const int n = w / 2;
    for (int x = 0; x < n; x++) {
        dst[2 * x] = src[x];
        dst[2 * x + 1] = (src[x] + src[x + 1] + 1) >> 1;
    }
    if (w & 1) dst[w - 1] = src[n];
}

/**
 * The slot's picture on the surface, in RGB: every phone shows that alike (its own YUV formats some don't take from the
 * processor). 0 shown, -1 not (the surface is going away), -2 a kind of picture not known here.
 */
JNIEXPORT jint JNICALL FN(nRender)(JNIEnv *env, jclass k, jlong p, jint slot, jobject surface) {
    Ctx *c = (Ctx *) (intptr_t) p;
    const AVFrame *f = c->slot[slot];
    const AVPixFmtDescriptor *d = f->data[0] ? av_pix_fmt_desc_get(f->format) : NULL;
    if (!d) return -1;
    const int depth = d->comp[0].depth, grey = d->nb_components < 3;
    if ((d->flags & (AV_PIX_FMT_FLAG_RGB | AV_PIX_FMT_FLAG_BE | AV_PIX_FMT_FLAG_HWACCEL | AV_PIX_FMT_FLAG_PAL)) || depth < 8 || depth > 14 ||
        (!grey && !(d->flags & AV_PIX_FMT_FLAG_PLANAR)) || d->log2_chroma_w > 1 || d->log2_chroma_h > 1) return -2;

    const int w = f->width, h = f->height;
    if (c->lineFor != w) {
        free(c->line);
        c->lineFor = 0;
        if (!(c->line = malloc((size_t) (w + 64) * 5))) return -1;
        c->lineFor = w;
    }
    if (!c->surface || !(*env)->IsSameObject(env, c->surface, surface)) {
        dropWindow(env, c);
        c->window = ANativeWindow_fromSurface(env, surface);
        if (!c->window) return -1;
        c->surface = (*env)->NewGlobalRef(env, surface);
    }
    if (w != c->w || h != c->h) {
        if (ANativeWindow_setBuffersGeometry(c->window, w, h, WINDOW_FORMAT_RGBX_8888)) return -1;
        c->w = w;
        c->h = h;
    }
    ANativeWindow_Buffer b;
    if (ANativeWindow_lock(c->window, &b, NULL) || !b.bits) {
        dropWindow(env, c);
        return -1;
    }

    int m[6];
    matrix(f, m);
    const uint8_t *pq = f->color_trc == AVCOL_TRC_SMPTE2084 ? pqTable(c) : NULL;
    const int bw = b.width < w ? b.width : w, bh = b.height < h ? b.height : h, half = d->log2_chroma_w, cw = half ? (bw + 1) / 2 : bw;
    uint8_t *y = c->line, *u = y + w + 64, *v = u + w + 64, *hu = v + w + 64, *hv = hu + w / 2 + 32;
    if (grey) memset(u, 128, (size_t) (w + 64) * 2);
    for (int i = 0, was = -1; i < bh; i++) {
        row(y, f->data[0] + (ptrdiff_t) i * f->linesize[0], bw, depth, i & 1);
        const int ci = i >> d->log2_chroma_h;
        if (!grey && ci != was) {
            was = ci;
            const uint8_t *su = f->data[1] + (ptrdiff_t) ci * f->linesize[1], *sv = f->data[2] + (ptrdiff_t) ci * f->linesize[2];
            row(half ? hu : u, su, cw, depth, ci & 1);
            row(half ? hv : v, sv, cw, depth, ci & 1);
            if (half) {
                hu[cw] = hu[cw - 1];
                hv[cw] = hv[cw - 1];
                widen(u, hu, bw);
                widen(v, hv, bw);
            }
        }
        uint8_t *dst = (uint8_t *) b.bits + (ptrdiff_t) i * b.stride * 4;
        rgb(dst, y, u, v, bw, m);
        if (pq) for (int x = 0; x < bw * 4; x++) dst[x] = pq[dst[x]];
    }
    return ANativeWindow_unlockAndPost(c->window) ? -1 : 0;
}

JNIEXPORT void JNICALL FN(nClose)(JNIEnv *env, jclass k, jlong p) {
    closeAll(env, (Ctx *) (intptr_t) p);
}
