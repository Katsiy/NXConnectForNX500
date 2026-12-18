/*
 * NEON-accelerated NV12 -> JPEG single-frame & non-blocking MJPEG streamer.
 * Dynamically loads camera's native /usr/lib/libjpeg.so.8 (ABI v80, NEON SIMD)
 * via dlopen so no extra static library bloat or build-host headers are needed.
 */
#include <dlfcn.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <setjmp.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <linux/sockios.h>

#include "liveview.h"
#include "nx_mjpeg.h"
#include "nx_model.h"
#include "osd.h"
#include "util.h"

/* ---- Minimal libjpeg v80 ABI definitions (ARM32 EABI, verified against NX500 libjpeg.so.8.0.2) ---- */
#define JPEG_LIB_VERSION_80 80
#define JCS_YCbCr 3
#define DCTSIZE 8

typedef unsigned char JSAMPLE;
typedef JSAMPLE *JSAMPROW;
typedef JSAMPROW *JSAMPARRAY;
typedef JSAMPARRAY *JSAMPIMAGE;
typedef unsigned int JDIMENSION;

struct nx_jpeg_error_mgr {
    void (*error_exit)(void *cinfo);
    void (*emit_message)(void *cinfo, int msg_level);
    void (*output_message)(void *cinfo);
    void (*format_message)(void *cinfo, char *buffer);
    void (*reset_error_mgr)(void *cinfo);
    int msg_code;
    union { int i[8]; char s[80]; } msg_parm;
    int trace_level;
    long num_warnings;
    const char *const *jpeg_message_table;
    int last_jpeg_message;
    const char *const *addon_message_table;
    int first_addon_message;
    int last_addon_message;
};

struct nx_jpeg_comp_info {
    int component_id;
    int component_index;
    int h_samp_factor;
    int v_samp_factor;
    int quant_tbl_no;
    int dc_tbl_no;
    int ac_tbl_no;
    JDIMENSION width_in_blocks;
    JDIMENSION height_in_blocks;
    int DCT_h_scaled_size;
    int DCT_v_scaled_size;
    JDIMENSION downsampled_width;
    JDIMENSION downsampled_height;
    int component_needed;
    int MCU_width;
    int MCU_height;
    int MCU_blocks;
    int MCU_sample_width;
    int last_col_width;
    int last_row_height;
    void *quant_table;
    void *dct_table;
};

/*
 * Standard libjpeg v80 jpeg_compress_struct layout on 32-bit ARM.
 * Padding at tail ensures sufficient storage even if vendor extended private fields.
 */
struct nx_jpeg_compress_struct {
    struct nx_jpeg_error_mgr *err;
    void *mem;
    void *progress;
    void *client_data;
    int is_decompressor;
    int global_state;

    void *dest;
    JDIMENSION image_width;
    JDIMENSION image_height;
    int input_components;
    int in_color_space;
    double input_gamma;

    unsigned int scale_num, scale_denom;
    JDIMENSION jpeg_width, jpeg_height;
    int data_precision;
    int num_components;
    int jpeg_color_space;
    struct nx_jpeg_comp_info *comp_info;
    void *quant_tbl_ptrs[4];
    int q_scale_factor[4];
    void *dc_huff_tbl_ptrs[4];
    void *ac_huff_tbl_ptrs[4];
    unsigned char arith_dc_L[16];
    unsigned char arith_dc_U[16];
    unsigned char arith_dc_K[16];
    int num_scans;
    const void *scan_info;
    int raw_data_in;
    int arith_code;
    int optimize_coding;
    int CCIR601_sampling;
    int do_fancy_downsampling;
    int smoothing_factor;
    int dct_method;
    unsigned int restart_interval;
    int restart_in_rows;
    int write_JFIF_header;
    unsigned char JFIF_major_version;
    unsigned char JFIF_minor_version;
    unsigned char density_unit;
    unsigned short X_density;
    unsigned short Y_density;
    int write_Adobe_marker;
    JDIMENSION next_scanline;
    int progressive_mode;
    int max_h_samp_factor;
    int max_v_samp_factor;
    int min_DCT_h_scaled_size;
    int min_DCT_v_scaled_size;
    JDIMENSION total_iMCU_rows;
    int comps_in_scan;
    struct nx_jpeg_comp_info *cur_comp_info[4];
    JDIMENSION MCUs_per_row;
    JDIMENSION MCU_rows_in_scan;
    int blocks_in_MCU;
    int MCU_membership[10];
    int Ss, Se, Ah, Al;
    int block_size;
    const int *natural_order;
    int lim_Se;
    void *master;
    void *main;
    void *prep;
    void *coef;
    void *marker;
    void *cconvert;
    void *downsample;
    void *fdct;
    void *entropy;
    void *script_space;
    int script_space_size;
    unsigned char _vendor_pad[256];
};

typedef struct nx_jpeg_error_mgr *(*fn_jpeg_std_error)(struct nx_jpeg_error_mgr *);
typedef void (*fn_jpeg_CreateCompress)(struct nx_jpeg_compress_struct *, int, size_t);
typedef void (*fn_jpeg_destroy_compress)(struct nx_jpeg_compress_struct *);
typedef void (*fn_jpeg_mem_dest)(struct nx_jpeg_compress_struct *, unsigned char **, unsigned long *);
typedef void (*fn_jpeg_set_defaults)(struct nx_jpeg_compress_struct *);
typedef void (*fn_jpeg_set_quality)(struct nx_jpeg_compress_struct *, int, int);
typedef void (*fn_jpeg_start_compress)(struct nx_jpeg_compress_struct *, int);
typedef JDIMENSION (*fn_jpeg_write_raw_data)(struct nx_jpeg_compress_struct *, JSAMPIMAGE, JDIMENSION);
typedef void (*fn_jpeg_finish_compress)(struct nx_jpeg_compress_struct *);

static void *s_jpeg_lib = NULL;
static fn_jpeg_std_error        p_jpeg_std_error;
static fn_jpeg_CreateCompress   p_jpeg_CreateCompress;
static fn_jpeg_destroy_compress p_jpeg_destroy_compress;
static fn_jpeg_mem_dest         p_jpeg_mem_dest;
static fn_jpeg_set_defaults     p_jpeg_set_defaults;
static fn_jpeg_set_quality      p_jpeg_set_quality;
static fn_jpeg_start_compress   p_jpeg_start_compress;
static fn_jpeg_write_raw_data   p_jpeg_write_raw_data;
static fn_jpeg_finish_compress  p_jpeg_finish_compress;
static bool s_jpeg_ok = false;

struct nx_err_ctx {
    struct nx_jpeg_error_mgr pub;
    jmp_buf setjmp_buf;
};

static void nx_jpeg_error_exit(void *cinfo)
{
    struct nx_jpeg_compress_struct *c = (struct nx_jpeg_compress_struct *)cinfo;
    struct nx_err_ctx *e = (struct nx_err_ctx *)c->err;
    longjmp(e->setjmp_buf, 1);
}

/* ---- Client state & shared per-frame JPEG cache ---- */
#define MJPEG_BOUNDARY "nxframe"
/* Zero-backlog threshold: only allow HTTP response header (<512B), never queue a 2nd frame */
#define MAX_SEND_MBUF_BACKPRESSURE 512
/* Kernel TCP unsent byte cap via TIOCOUTQ: keeps <= 1 frame in flight for <70ms latency */
#define MAX_KERNEL_OUTQ_BYTES 4096

struct mjpeg_client {
    int magic;
    int quality;
    int scale;
    int interval_ms;
    long long next_send_ms;
    uint32_t last_sent_hash;
    long long last_sent_ms;
};
#define MJPEG_CLIENT_MAGIC 0x4E584D4A

static int s_client_count = 0;

/* Cached RAM copy of /dev/mem NV12 frame (avoids 500k uncached bus loads & DMA tearing) */
static unsigned char *s_nv12_cache = NULL;
static size_t         s_nv12_cache_cap = 0;

/* Reusable encoded frame buffer (avoids per-frame malloc/free and lets multiple clients share) */
static unsigned char *s_cached_jpeg = NULL;
static unsigned long  s_cached_jpeg_cap = 0;
static unsigned long  s_cached_jpeg_len = 0;
static uint32_t       s_cached_hash = 0;
static int            s_cached_quality = 0;
static int            s_cached_scale = 1;
static long long      s_cached_time_ms = 0;

void nx_mjpeg_init(void)
{
    if (s_jpeg_lib != NULL) return;
    s_jpeg_lib = dlopen("/usr/lib/libjpeg.so.8", RTLD_NOW);
    if (!s_jpeg_lib) s_jpeg_lib = dlopen("libjpeg.so.8", RTLD_NOW);
    if (!s_jpeg_lib) {
        print_error("dlopen(libjpeg.so.8) failed: %s", dlerror());
        return;
    }

    p_jpeg_std_error        = (fn_jpeg_std_error)dlsym(s_jpeg_lib, "jpeg_std_error");
    p_jpeg_CreateCompress   = (fn_jpeg_CreateCompress)dlsym(s_jpeg_lib, "jpeg_CreateCompress");
    p_jpeg_destroy_compress = (fn_jpeg_destroy_compress)dlsym(s_jpeg_lib, "jpeg_destroy_compress");
    p_jpeg_mem_dest         = (fn_jpeg_mem_dest)dlsym(s_jpeg_lib, "jpeg_mem_dest");
    p_jpeg_set_defaults     = (fn_jpeg_set_defaults)dlsym(s_jpeg_lib, "jpeg_set_defaults");
    p_jpeg_set_quality      = (fn_jpeg_set_quality)dlsym(s_jpeg_lib, "jpeg_set_quality");
    p_jpeg_start_compress   = (fn_jpeg_start_compress)dlsym(s_jpeg_lib, "jpeg_start_compress");
    p_jpeg_write_raw_data   = (fn_jpeg_write_raw_data)dlsym(s_jpeg_lib, "jpeg_write_raw_data");
    p_jpeg_finish_compress  = (fn_jpeg_finish_compress)dlsym(s_jpeg_lib, "jpeg_finish_compress");

    s_jpeg_ok = (p_jpeg_std_error && p_jpeg_CreateCompress && p_jpeg_destroy_compress &&
                 p_jpeg_mem_dest && p_jpeg_set_defaults && p_jpeg_set_quality &&
                 p_jpeg_start_compress && p_jpeg_write_raw_data && p_jpeg_finish_compress);
    print_log("nx_mjpeg_init: libjpeg8 %s", s_jpeg_ok ? "ready" : "missing symbols");
}

void nx_mjpeg_destroy(void)
{
    if (s_cached_jpeg) {
        free(s_cached_jpeg);
        s_cached_jpeg = NULL;
        s_cached_jpeg_cap = 0;
        s_cached_jpeg_len = 0;
    }
    if (s_nv12_cache) {
        free(s_nv12_cache);
        s_nv12_cache = NULL;
        s_nv12_cache_cap = 0;
    }
    s_client_count = 0;
}

bool nx_mjpeg_is_available(void)
{
    return s_jpeg_ok;
}

bool nx_mjpeg_has_clients(void)
{
    return s_client_count > 0;
}

/* Fast sparse FNV-1a hash across the NV12 Y plane to detect unchanged frames */
static uint32_t hash_nv12_sparse(const unsigned char *nv12, int w, int h)
{
    uint32_t hash = 2166136261u;
    int y, x;
    for (y = 8; y < h; y += 24) {
        const unsigned char *row = nv12 + y * w;
        for (x = 8; x < w; x += 24) {
            hash ^= row[x];
            hash *= 16777619u;
        }
    }
    return hash ? hash : 1u;
}

/*
 * Direct NV12 -> YCbCr 4:2:0 JPEG compression via libjpeg8 jpeg_write_raw_data.
 * Reads from L1/L2 cached RAM copy (s_nv12_cache); supports scale=1 (720x480)
 * and scale=2 (360x240 ultra-low-bandwidth LQ mode, ~4-5 KB/frame).
 */
static bool encode_nv12_to_jpeg(const unsigned char *nv12, int w, int h, int quality, int scale,
                                unsigned char **out_buf, unsigned long *out_len)
{
    struct nx_jpeg_compress_struct cinfo;
    struct nx_err_ctx jerr;
    unsigned char y_strip[16][408];
    unsigned char u_strip[8][408];
    unsigned char v_strip[8][408];
    unsigned char y_pad[800];
    JSAMPROW y_rows[16];
    JSAMPROW u_rows[8];
    JSAMPROW v_rows[8];
    JSAMPARRAY planes[3] = { y_rows, u_rows, v_rows };
    const unsigned char *uv_base = nv12 + (w * h);
    int half_w = w >> 1;
    int half_h = h >> 1;
    int out_w = (scale == 2) ? half_w : w;
    int out_h = (scale == 2) ? half_h : h;
    int out_half_w = out_w >> 1;
    int out_half_h = out_h >> 1;
    int y_row, r, x;

    if (!s_jpeg_ok || w <= 0 || h <= 0 || w > 800 || half_w > 408) return false;

    memset(&cinfo, 0, sizeof(cinfo));
    cinfo.err = p_jpeg_std_error(&jerr.pub);
    jerr.pub.error_exit = nx_jpeg_error_exit;
    if (setjmp(jerr.setjmp_buf)) {
        p_jpeg_destroy_compress(&cinfo);
        return false;
    }

    /* Official libjpeg v80 struct size check: pass offsetof(_vendor_pad) */
    p_jpeg_CreateCompress(&cinfo, JPEG_LIB_VERSION_80,
                          sizeof(struct nx_jpeg_compress_struct) - sizeof(cinfo._vendor_pad));

    unsigned char *mem_buf = *out_buf;
    unsigned long mem_sz = *out_len;
    p_jpeg_mem_dest(&cinfo, &mem_buf, &mem_sz);

    cinfo.image_width = (JDIMENSION)out_w;
    cinfo.image_height = (JDIMENSION)out_h;
    cinfo.input_components = 3;
    cinfo.in_color_space = JCS_YCbCr;

    p_jpeg_set_defaults(&cinfo);
    cinfo.jpeg_color_space = JCS_YCbCr;
    cinfo.raw_data_in = 1;
    cinfo.dct_method = 1; /* JDCT_IFAST */
    cinfo.comp_info[0].h_samp_factor = 2;
    cinfo.comp_info[0].v_samp_factor = 2;
    cinfo.comp_info[1].h_samp_factor = 1;
    cinfo.comp_info[1].v_samp_factor = 1;
    cinfo.comp_info[2].h_samp_factor = 1;
    cinfo.comp_info[2].v_samp_factor = 1;

    p_jpeg_set_quality(&cinfo, quality, 1);
    p_jpeg_start_compress(&cinfo, 1);

    memset(y_pad, 16, sizeof(y_pad));

    if (scale == 2) {
        for (y_row = 0; y_row < out_h; y_row += 16) {
            for (r = 0; r < 16; r++) {
                int oy = y_row + r;
                if (oy < out_h) {
                    const unsigned char *src_y = nv12 + (oy * 2) * w;
                    unsigned char *dy = y_strip[r];
                    for (x = 0; x < out_w; x++) dy[x] = src_y[x * 2];
                    y_rows[r] = dy;
                } else {
                    y_rows[r] = y_pad;
                }
            }
            int uv_start = y_row >> 1;
            for (r = 0; r < 8; r++) {
                int oy = uv_start + r;
                if (oy >= out_half_h) oy = out_half_h - 1;
                const unsigned char *src_uv = uv_base + (oy * 2) * w;
                unsigned char *du = u_strip[r];
                unsigned char *dv = v_strip[r];
                for (x = 0; x < out_half_w; x++) {
                    du[x] = src_uv[x * 4];
                    dv[x] = src_uv[x * 4 + 1];
                }
                u_rows[r] = du;
                v_rows[r] = dv;
            }
            p_jpeg_write_raw_data(&cinfo, planes, 16);
        }
    } else {
        for (y_row = 0; y_row < h; y_row += 16) {
            for (r = 0; r < 16; r++) {
                int sy = y_row + r;
                y_rows[r] = (sy < h) ? (JSAMPROW)(nv12 + sy * w) : y_pad;
            }
            int uv_start = y_row >> 1;
            for (r = 0; r < 8; r++) {
                int uy = uv_start + r;
                if (uy >= half_h) uy = half_h - 1;
                const unsigned char *src_uv = uv_base + uy * w;
                unsigned char *du = u_strip[r];
                unsigned char *dv = v_strip[r];
                for (x = 0; x < half_w; x++) {
                    du[x] = src_uv[x * 2];
                    dv[x] = src_uv[x * 2 + 1];
                }
                u_rows[r] = du;
                v_rows[r] = dv;
            }
            p_jpeg_write_raw_data(&cinfo, planes, 16);
        }
    }

    p_jpeg_finish_compress(&cinfo);
    p_jpeg_destroy_compress(&cinfo);

    *out_buf = mem_buf;
    *out_len = mem_sz;
    return mem_buf != NULL && mem_sz > 0;
}

static int parse_query_int(struct http_message *hm, const char *key, int def_val, int min_v, int max_v)
{
    char buf[16];
    int n = mg_get_http_var(&hm->query_string, key, buf, sizeof(buf));
    if (n <= 0) return def_val;
    int v = atoi(buf);
    if (v < min_v) v = min_v;
    if (v > max_v) v = max_v;
    return v;
}

/* Acquires latest NV12 frame into cached RAM and encodes (or returns cached JPEG if unchanged) */
static bool get_latest_jpeg(int quality, int scale, const unsigned char **jpeg_ptr,
                            unsigned long *jpeg_len, uint32_t *out_hash)
{
    int w = 0, h = 0;
    if (is_nx1() && osd_is_evf()) return false;

    const unsigned char *nv12_dma = liveview_get_raw_frame(&w, &h);
    if (nv12_dma == NULL || w <= 0 || h <= 0) return false;

    size_t frame_bytes = (size_t)w * (size_t)h * 3 / 2;
    if (s_nv12_cache == NULL || s_nv12_cache_cap < frame_bytes) {
        unsigned char *nb = (unsigned char *)realloc(s_nv12_cache, frame_bytes);
        if (!nb) return false;
        s_nv12_cache = nb;
        s_nv12_cache_cap = frame_bytes;
    }
    /* Single burst memcpy from uncached /dev/mem into L1/L2 cached RAM */
    memcpy(s_nv12_cache, nv12_dma, frame_bytes);

    uint32_t hval = hash_nv12_sparse(s_nv12_cache, w, h);
    long long now = get_current_time();

    if (s_cached_jpeg != NULL && s_cached_jpeg_len > 0 &&
        s_cached_hash == hval && s_cached_quality == quality && s_cached_scale == scale &&
        (now - s_cached_time_ms) < 500) {
        *jpeg_ptr = s_cached_jpeg;
        *jpeg_len = s_cached_jpeg_len;
        if (out_hash) *out_hash = hval;
        return true;
    }

    if (s_cached_jpeg == NULL) {
        s_cached_jpeg_cap = 128 * 1024;
        s_cached_jpeg = (unsigned char *)malloc(s_cached_jpeg_cap);
        if (!s_cached_jpeg) {
            s_cached_jpeg_cap = 0;
            return false;
        }
    }

    unsigned char *buf = s_cached_jpeg;
    unsigned long sz = s_cached_jpeg_cap;
    if (!encode_nv12_to_jpeg(s_nv12_cache, w, h, quality, scale, &buf, &sz)) {
        return false;
    }

    /* libjpeg may realloc buf if larger than initial cap */
    if (buf != s_cached_jpeg) {
        s_cached_jpeg = buf;
        s_cached_jpeg_cap = sz;
    }
    s_cached_jpeg_len = sz;
    s_cached_hash = hval;
    s_cached_quality = quality;
    s_cached_scale = scale;
    s_cached_time_ms = now;

    *jpeg_ptr = s_cached_jpeg;
    *jpeg_len = s_cached_jpeg_len;
    if (out_hash) *out_hash = hval;
    return true;
}

void nx_mjpeg_handle_single(struct mg_connection *nc, struct http_message *hm)
{
    int q = parse_query_int(hm, "q", 70, 25, 95);
    int scale = parse_query_int(hm, "scale", 1, 1, 2);
    const unsigned char *jpg = NULL;
    unsigned long len = 0;
    bool got = false;

    if (s_jpeg_ok) {
        for (int tries = 0; tries < 8; tries++) {
            if (get_latest_jpeg(q, scale, &jpg, &len, NULL)) {
                got = true;
                break;
            }
            usleep(20 * 1000);
        }
    }

    if (!got) {
        mg_printf(nc, "HTTP/1.1 200 OK\r\n"
                      "Access-Control-Allow-Origin: *\r\n"
                      "Content-Type: image/jpeg\r\n"
                      "Content-Length: 0\r\n\r\n");
        return;
    }

    mg_printf(nc, "HTTP/1.1 200 OK\r\n"
                  "Access-Control-Allow-Origin: *\r\n"
                  "Cache-Control: no-store\r\n"
                  "Content-Type: image/jpeg\r\n"
                  "Content-Length: %lu\r\n\r\n", len);
    mg_send(nc, jpg, (int)len);
}

void nx_mjpeg_handle_stream(struct mg_connection *nc, struct http_message *hm)
{
    if (!s_jpeg_ok) {
        mg_printf(nc, "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n");
        return;
    }

    struct mjpeg_client *cl = (struct mjpeg_client *)calloc(1, sizeof(struct mjpeg_client));
    if (!cl) {
        mg_printf(nc, "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\n\r\n");
        return;
    }

    int q = parse_query_int(hm, "q", 68, 25, 95);
    int fps = parse_query_int(hm, "fps", 25, 1, 30);
    int scale = parse_query_int(hm, "scale", 1, 1, 2);

    /* Low-latency TCP tuning: disable Nagle and cap kernel send buffer to prevent stale frame pile-up */
    int one = 1;
    int sndbuf = 24576;
    setsockopt(nc->sock, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    setsockopt(nc->sock, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));

    cl->magic = MJPEG_CLIENT_MAGIC;
    cl->quality = q;
    cl->scale = scale;
    cl->interval_ms = 1000 / fps;
    cl->next_send_ms = 0;
    cl->last_sent_hash = 0;
    cl->last_sent_ms = 0;

    nc->user_data = cl;
    s_client_count++;

    mg_printf(nc, "HTTP/1.1 200 OK\r\n"
                  "Access-Control-Allow-Origin: *\r\n"
                  "Cache-Control: no-store, no-cache, must-revalidate\r\n"
                  "Pragma: no-cache\r\n"
                  "Connection: close\r\n"
                  "Content-Type: multipart/x-mixed-replace; boundary=" MJPEG_BOUNDARY "\r\n\r\n");

    /* Push first frame immediately if available */
    nx_mjpeg_on_poll(nc);
}

void nx_mjpeg_on_poll(struct mg_connection *nc)
{
    struct mjpeg_client *cl = (struct mjpeg_client *)nc->user_data;
    if (!cl || cl->magic != MJPEG_CLIENT_MAGIC) return;

    /* Zero-backlog user-space check: never queue a 2nd frame behind an unsent frame */
    if (nc->send_mbuf.len > MAX_SEND_MBUF_BACKPRESSURE) return;

    /* Zero-backlog kernel TCP check: wait until Wi-Fi nearly drains the previous frame */
    int outq = 0;
    if (ioctl(nc->sock, TIOCOUTQ, &outq) == 0 && outq > MAX_KERNEL_OUTQ_BYTES) return;

    long long now = get_current_time();
    if (now < cl->next_send_ms) return;

    const unsigned char *jpg = NULL;
    unsigned long len = 0;
    uint32_t hval = 0;
    if (!get_latest_jpeg(cl->quality, cl->scale, &jpg, &len, &hval)) {
        cl->next_send_ms = now + 50;
        return;
    }

    /* Deduplicate unchanged static frames (still send heartbeat frame every 500ms) */
    if (hval == cl->last_sent_hash && (now - cl->last_sent_ms) < 500) {
        cl->next_send_ms = now + cl->interval_ms;
        return;
    }

    mg_printf(nc, "--" MJPEG_BOUNDARY "\r\n"
                  "Content-Type: image/jpeg\r\n"
                  "Content-Length: %lu\r\n\r\n", len);
    mg_send(nc, jpg, (int)len);
    mg_send(nc, "\r\n", 2);

    cl->last_sent_hash = hval;
    cl->last_sent_ms = now;
    cl->next_send_ms = now + cl->interval_ms;
}

void nx_mjpeg_on_close(struct mg_connection *nc)
{
    struct mjpeg_client *cl = (struct mjpeg_client *)nc->user_data;
    if (!cl || cl->magic != MJPEG_CLIENT_MAGIC) return;
    cl->magic = 0;
    free(cl);
    nc->user_data = NULL;
    if (s_client_count > 0) s_client_count--;
}
