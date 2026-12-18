/*
 * Fast DCIM directory listing (opendir + stat -> JSON) and zero-decode
 * embedded JPEG thumbnail / preview slicer for both Samsung .JPG and .SRW RAW.
 */
#include <ctype.h>
#include <dirent.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>

#include "api_server.h"
#include "nx_fs.h"
#include "util.h"

#define DCIM_ROOT "/mnt/mmc/DCIM"
#define MAX_EMBED_THUMB_BYTES (2 * 1024 * 1024)

/* Rejects path traversal, leading slash, or control characters */
static bool is_safe_rel_path(const char *p)
{
    if (!p) return false;
    if (p[0] == '/' || p[0] == '\\') return false;
    const char *s = p;
    while (*s) {
        if ((unsigned char)*s < 0x20 || *s == '\\') return false;
        if (s[0] == '.' && s[1] == '.') return false;
        s++;
    }
    return true;
}

static void json_escape_append(struct mbuf *mb, const char *s)
{
    mbuf_append(mb, "\"", 1);
    for (; *s; s++) {
        unsigned char c = (unsigned char)*s;
        if (c == '"' || c == '\\') {
            char esc[2] = { '\\', (char)c };
            mbuf_append(mb, esc, 2);
        } else if (c >= 0x20) {
            mbuf_append(mb, s, 1);
        }
    }
    mbuf_append(mb, "\"", 1);
}

void nx_fs_handle_dirlist(struct mg_connection *nc, struct http_message *hm)
{
    char rel[256] = "";
    char full_dir[512];
    char entry_path[768];
    DIR *dp;
    struct dirent *de;
    struct stat st;
    struct mbuf dirs_buf, files_buf, out;
    int dir_cnt = 0, file_cnt = 0;

    mg_get_http_var(&hm->query_string, "p", rel, sizeof(rel));
    if (!is_safe_rel_path(rel)) {
        mg_printf(nc, "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n");
        return;
    }

    if (rel[0] == '\0') {
        snprintf(full_dir, sizeof(full_dir), "%s", DCIM_ROOT);
    } else {
        snprintf(full_dir, sizeof(full_dir), "%s/%s", DCIM_ROOT, rel);
    }

    dp = opendir(full_dir);
    if (!dp) {
        mg_printf(nc, "HTTP/1.1 200 OK\r\n"
                      "Access-Control-Allow-Origin: *\r\n"
                      "Content-Type: application/json; charset=utf-8\r\n"
                      "Content-Length: 43\r\n\r\n"
                      "{\"ok\":false,\"err\":\"cannot open directory\"}");
        return;
    }

    mbuf_init(&dirs_buf, 512);
    mbuf_init(&files_buf, 4096);

    while ((de = readdir(dp)) != NULL) {
        if (de->d_name[0] == '.') continue;
        snprintf(entry_path, sizeof(entry_path), "%s/%s", full_dir, de->d_name);
        if (stat(entry_path, &st) != 0) continue;

        if (S_ISDIR(st.st_mode)) {
            if (dir_cnt++ > 0) mbuf_append(&dirs_buf, ",", 1);
            json_escape_append(&dirs_buf, de->d_name);
        } else if (S_ISREG(st.st_mode)) {
            char meta[96];
            if (file_cnt++ > 0) mbuf_append(&files_buf, ",", 1);
            mbuf_append(&files_buf, "{\"name\":", 8);
            json_escape_append(&files_buf, de->d_name);
            int n = snprintf(meta, sizeof(meta), ",\"size\":%lld,\"mtime\":%lld}",
                             (long long)st.st_size, (long long)st.st_mtime);
            mbuf_append(&files_buf, meta, n);
        }
    }
    closedir(dp);

    mbuf_init(&out, dirs_buf.len + files_buf.len + 128);
    mbuf_append(&out, "{\"ok\":true,\"path\":", 18);
    json_escape_append(&out, rel);
    mbuf_append(&out, ",\"dirs\":[", 9);
    mbuf_append(&out, dirs_buf.buf, dirs_buf.len);
    mbuf_append(&out, "],\"files\":[", 11);
    mbuf_append(&out, files_buf.buf, files_buf.len);
    mbuf_append(&out, "]}", 2);

    mg_printf(nc, "HTTP/1.1 200 OK\r\n"
                  "Access-Control-Allow-Origin: *\r\n"
                  "Cache-Control: no-store\r\n"
                  "Content-Type: application/json; charset=utf-8\r\n"
                  "Content-Length: %lu\r\n\r\n", (unsigned long)out.len);
    mg_send(nc, out.buf, (int)out.len);

    mbuf_free(&dirs_buf);
    mbuf_free(&files_buf);
    mbuf_free(&out);
}

/* ---- Zero-decode EXIF / MPF / SRW TIFF embedded JPEG extractor ---- */

static uint16_t rd16(const uint8_t *p, bool le)
{
    return le ? (uint16_t)(p[0] | (p[1] << 8)) : (uint16_t)((p[0] << 8) | p[1]);
}

static uint32_t rd32(const uint8_t *p, bool le)
{
    return le ? ((uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24))
              : (((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | (uint32_t)p[3]);
}

struct embed_slice {
    uint32_t offset;
    uint32_t length;
};

struct tiff_scan_result {
    int orientation;
    struct embed_slice small_jpeg;  /* IFD1 / SubIFD thumbnail (~10 KB, 320x216) */
    struct embed_slice large_jpeg;  /* MPF or SubIFD preview (<= 2 MB) */
    struct embed_slice full_jpeg;   /* SRW SubIFD0 full embedded JPEG (to search its APP2 MPF) */
};

static bool read_at(FILE *fp, uint32_t off, void *buf, size_t len)
{
    if (fseek(fp, (long)off, SEEK_SET) != 0) return false;
    return fread(buf, 1, len, fp) == len;
}

static void scan_tiff_ifd(FILE *fp, uint32_t tiff_base, uint32_t ifd_rel,
                          bool le, int depth, struct tiff_scan_result *res)
{
    if (depth > 4) return;
    if (depth == 0 && ifd_rel == 0) return;

    uint8_t cnt_buf[2];
    if (!read_at(fp, tiff_base + ifd_rel, cnt_buf, 2)) return;
    uint16_t count = rd16(cnt_buf, le);
    if (count == 0 || count > 128) return;

    uint8_t entries[128 * 12];
    if (!read_at(fp, tiff_base + ifd_rel + 2, entries, (size_t)count * 12)) return;

    uint32_t jpg_off = 0, jpg_len = 0;
    uint32_t sub_ifds[4];
    int sub_cnt = 0;
    uint32_t exif_ifd = 0;
    uint32_t makernote_rel = 0;
    uint32_t preview_ifd = 0;

    for (uint16_t i = 0; i < count; i++) {
        const uint8_t *e = entries + i * 12;
        uint16_t tag = rd16(e, le);
        uint16_t typ = rd16(e + 2, le);
        uint32_t cnt = rd32(e + 4, le);
        uint32_t val = rd32(e + 8, le);
        uint16_t short_val = rd16(e + 8, le);

        if (tag == 0x0112 && typ == 3 && cnt == 1 && res->orientation == 1) {
            if (short_val >= 1 && short_val <= 8) res->orientation = short_val;
        } else if (tag == 0x0201) {
            jpg_off = val;
        } else if (tag == 0x0202) {
            jpg_len = val;
        } else if (tag == 0x8769 && depth == 0 && val > 0) {
            exif_ifd = val;
        } else if (tag == 0x927C && depth == 1 && cnt >= 64 && val > 0) {
            makernote_rel = val;
        } else if (tag == 0x0035 && depth == 2 && val > 0) {
            preview_ifd = val;
        } else if (tag == 0x014A && cnt >= 1) {
            if (cnt == 1) {
                if (sub_cnt < 4) sub_ifds[sub_cnt++] = val;
            } else {
                uint32_t n = cnt < 4 ? cnt : 4;
                uint8_t sbuf[16];
                if (read_at(fp, tiff_base + val, sbuf, n * 4)) {
                    for (uint32_t k = 0; k < n; k++) {
                        if (sub_cnt < 4) sub_ifds[sub_cnt++] = rd32(sbuf + k * 4, le);
                    }
                }
            }
        }
    }

    if (jpg_off > 0 && jpg_len >= 512) {
        uint32_t abs_off = tiff_base + jpg_off;
        if (jpg_len <= 128 * 1024) {
            if (res->small_jpeg.length == 0) {
                res->small_jpeg.offset = abs_off;
                res->small_jpeg.length = jpg_len;
            }
        } else if (jpg_len <= MAX_EMBED_THUMB_BYTES) {
            if (jpg_len > res->large_jpeg.length) {
                res->large_jpeg.offset = abs_off;
                res->large_jpeg.length = jpg_len;
            }
        } else {
            if (res->full_jpeg.length == 0) {
                res->full_jpeg.offset = abs_off;
                res->full_jpeg.length = jpg_len;
            }
        }
    }

    for (int k = 0; k < sub_cnt; k++) {
        scan_tiff_ifd(fp, tiff_base, sub_ifds[k], le, depth + 1, res);
    }

    /* Follow ExifIFD -> Samsung Type2 MakerNote -> PreviewIFD (1616x1080 SRW preview) */
    if (exif_ifd > 0) {
        scan_tiff_ifd(fp, tiff_base, exif_ifd, le, depth + 1, res);
    }
    if (makernote_rel > 0) {
        scan_tiff_ifd(fp, tiff_base + makernote_rel, 0, le, depth + 1, res);
    }
    if (preview_ifd > 0) {
        scan_tiff_ifd(fp, tiff_base, preview_ifd, le, depth + 1, res);
    }

    /* Follow next IFD pointer (IFD0 -> IFD1 thumbnail) */
    if (depth == 0) {
        uint8_t nxt_buf[4];
        if (read_at(fp, tiff_base + ifd_rel + 2 + (uint32_t)count * 12, nxt_buf, 4)) {
            uint32_t next_ifd = rd32(nxt_buf, le);
            if (next_ifd > 0) {
                scan_tiff_ifd(fp, tiff_base, next_ifd, le, depth + 1, res);
            }
        }
    }
}

/* Scans a JPEG starting at jpeg_base for APP1 Exif (IFD1 + orientation) and APP2 MPF (1616px preview) */
static void scan_jpeg_segments(FILE *fp, uint32_t jpeg_base, struct tiff_scan_result *res)
{
    uint8_t hdr[4];
    if (!read_at(fp, jpeg_base, hdr, 2) || hdr[0] != 0xFF || hdr[1] != 0xD8) return;

    uint32_t pos = jpeg_base + 2;
    for (int seg = 0; seg < 24; seg++) {
        if (!read_at(fp, pos, hdr, 4)) break;
        if (hdr[0] != 0xFF) break;
        uint8_t marker = hdr[1];
        if (marker == 0xDA || marker == 0xD9) break; /* SOS or EOI */
        uint16_t seg_len = (uint16_t)((hdr[2] << 8) | hdr[3]);
        if (seg_len < 2) break;
        uint32_t payload = pos + 4;
        uint32_t payload_len = (uint32_t)seg_len - 2;

        if (marker == 0xE1 && payload_len >= 14) {
            /* APP1: Exif\0\0 + TIFF */
            uint8_t tag6[14];
            if (read_at(fp, payload, tag6, 14) && memcmp(tag6, "Exif\0\0", 6) == 0) {
                bool le = (tag6[6] == 'I' && tag6[7] == 'I');
                bool be = (tag6[6] == 'M' && tag6[7] == 'M');
                if (le || be) {
                    uint32_t ifd0 = rd32(tag6 + 10, le);
                    scan_tiff_ifd(fp, payload + 6, ifd0, le, 0, res);
                }
            }
        } else if (marker == 0xE2 && payload_len >= 16) {
            /* APP2: MPF\0 + TIFF header containing MPEntry (0xB002) */
            uint8_t mp_hdr[12];
            if (read_at(fp, payload, mp_hdr, 12) && memcmp(mp_hdr, "MPF\0", 4) == 0) {
                uint32_t mp_base = payload + 4;
                bool le = (mp_hdr[4] == 'I' && mp_hdr[5] == 'I');
                bool be = (mp_hdr[4] == 'M' && mp_hdr[5] == 'M');
                if (le || be) {
                    uint32_t mp_ifd = rd32(mp_hdr + 8, le);
                    uint8_t cnt_b[2];
                    if (read_at(fp, mp_base + mp_ifd, cnt_b, 2)) {
                        uint16_t cnt = rd16(cnt_b, le);
                        if (cnt > 0 && cnt <= 32) {
                            uint8_t ents[32 * 12];
                            if (read_at(fp, mp_base + mp_ifd + 2, ents, (size_t)cnt * 12)) {
                                for (uint16_t i = 0; i < cnt; i++) {
                                    uint16_t tag = rd16(ents + i * 12, le);
                                    uint32_t bytes = rd32(ents + i * 12 + 4, le);
                                    uint32_t val = rd32(ents + i * 12 + 8, le);
                                    if (tag == 0xB002 && bytes >= 32 && bytes <= 256) {
                                        uint8_t mp_ents[256];
                                        if (read_at(fp, mp_base + val, mp_ents, bytes)) {
                                            /* Entry 0 is primary image; entries 1..N are preview images */
                                            for (uint32_t off = 16; off + 16 <= bytes; off += 16) {
                                                uint32_t img_sz = rd32(mp_ents + off + 4, le);
                                                uint32_t img_rel = rd32(mp_ents + off + 8, le);
                                                if (img_rel > 0 && img_sz >= 2048 && img_sz <= MAX_EMBED_THUMB_BYTES) {
                                                    if (img_sz > res->large_jpeg.length) {
                                                        res->large_jpeg.offset = mp_base + img_rel;
                                                        res->large_jpeg.length = img_sz;
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        pos += 2 + seg_len;
    }
}

/* Minimal 36-byte EXIF APP1 Orientation segment (matches nxthumb.arm) */
static void build_orientation_app1(uint8_t out[36], int orient)
{
    static const uint8_t tmpl[36] = {
        0xFF, 0xE1, 0x00, 0x22,
        'E',  'x',  'i',  'f',  0x00, 0x00,
        'M',  'M',  0x00, 0x2A,
        0x00, 0x00, 0x00, 0x08,
        0x00, 0x01,
        0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01,
        0x00, 0x01, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00
    };
    memcpy(out, tmpl, 36);
    out[29] = (uint8_t)orient;
}

void nx_fs_handle_thumb(struct mg_connection *nc, struct http_message *hm)
{
    char rel[256] = "";
    char size_param[16] = "small";
    char full_path[512];
    FILE *fp;
    uint8_t magic[8];
    struct tiff_scan_result res;
    struct embed_slice chosen = { 0, 0 };

    mg_get_http_var(&hm->query_string, "f", rel, sizeof(rel));
    mg_get_http_var(&hm->query_string, "size", size_param, sizeof(size_param));
    if (rel[0] == '\0' || !is_safe_rel_path(rel)) {
        mg_printf(nc, "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n");
        return;
    }

    snprintf(full_path, sizeof(full_path), "%s/%s", DCIM_ROOT, rel);
    fp = fopen(full_path, "rb");
    if (!fp) {
        send_404(nc);
        return;
    }

    memset(&res, 0, sizeof(res));
    res.orientation = 1;

    if (fread(magic, 1, 8, fp) == 8) {
        if (magic[0] == 0xFF && magic[1] == 0xD8) {
            /* Standard JPEG */
            scan_jpeg_segments(fp, 0, &res);
        } else if ((magic[0] == 'I' && magic[1] == 'I' && magic[2] == 0x2A && magic[3] == 0x00) ||
                   (magic[0] == 'M' && magic[1] == 'M' && magic[2] == 0x00 && magic[3] == 0x2A)) {
            /* Samsung .SRW / TIFF RAW */
            bool le = (magic[0] == 'I');
            uint32_t ifd0 = rd32(magic + 4, le);
            scan_tiff_ifd(fp, 0, ifd0, le, 0, &res);
            /* If SRW embeds a full JPEG in SubIFD0, inspect its APP2 MPF for a fast 1616px preview */
            if (res.large_jpeg.length == 0 && res.full_jpeg.length > 0) {
                scan_jpeg_segments(fp, res.full_jpeg.offset, &res);
            }
        }
    }

    bool want_large = (strcmp(size_param, "large") == 0);
    if (want_large) {
        chosen = res.large_jpeg.length > 0 ? res.large_jpeg : res.small_jpeg;
    } else {
        chosen = res.small_jpeg.length > 0 ? res.small_jpeg : res.large_jpeg;
    }

    if (chosen.length == 0 || chosen.length > MAX_EMBED_THUMB_BYTES) {
        fclose(fp);
        send_404(nc);
        return;
    }

    /* Verify embedded JPEG starts with SOI (FF D8) */
    uint8_t soi[2];
    if (!read_at(fp, chosen.offset, soi, 2) || soi[0] != 0xFF || soi[1] != 0xD8) {
        fclose(fp);
        send_404(nc);
        return;
    }

    bool inject_orient = (res.orientation >= 2 && res.orientation <= 8);
    uint32_t total_len = chosen.length + (inject_orient ? 36u : 0u);

    int one = 1;
    setsockopt(nc->sock, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    /* Pre-reserve send_mbuf once so 600KB+ previews don't trigger repeated realloc+memcpy */
    mbuf_resize(&nc->send_mbuf, nc->send_mbuf.len + total_len + 256);

    mg_printf(nc, "HTTP/1.1 200 OK\r\n"
                  "Access-Control-Allow-Origin: *\r\n"
                  "Cache-Control: public, max-age=3600\r\n"
                  "Content-Type: image/jpeg\r\n"
                  "Content-Length: %u\r\n\r\n", total_len);

    if (inject_orient) {
        uint8_t app1[36];
        build_orientation_app1(app1, res.orientation);
        mg_send(nc, soi, 2);
        mg_send(nc, app1, 36);
        fseek(fp, (long)(chosen.offset + 2), SEEK_SET);
        uint32_t rem = chosen.length - 2;
        uint8_t chunk[16384];
        while (rem > 0) {
            size_t want = rem < sizeof(chunk) ? rem : sizeof(chunk);
            size_t got = fread(chunk, 1, want, fp);
            if (got == 0) break;
            mg_send(nc, chunk, (int)got);
            rem -= (uint32_t)got;
        }
    } else {
        fseek(fp, (long)chosen.offset, SEEK_SET);
        uint32_t rem = chosen.length;
        uint8_t chunk[16384];
        while (rem > 0) {
            size_t want = rem < sizeof(chunk) ? rem : sizeof(chunk);
            size_t got = fread(chunk, 1, want, fp);
            if (got == 0) break;
            mg_send(nc, chunk, (int)got);
            rem -= (uint32_t)got;
        }
    }

    fclose(fp);
}
