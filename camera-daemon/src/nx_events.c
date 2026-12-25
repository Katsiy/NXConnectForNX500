/*
 * Zero-polling exFAT DCIM watcher (inotify IN_CLOSE_WRITE | IN_MOVED_TO) +
 * HTTP Server-Sent Events (GET /api/v1/fs/events) with 64-entry replay ring.
 */
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include "nx_events.h"
#include "util.h"

#define EVENT_RING_CAP        64
#define MAX_SUBDIR_WATCHES    32
#define MAX_SSE_CLIENTS       4
#define SSE_HEARTBEAT_MS      15000LL
#define SSE_MAX_BACKPRESSURE  16384
#define SSE_CLIENT_MAGIC      0x4E585345  /* "NXSE" */

struct dir_watch {
    int wd;
    char dir[64];
};

struct photo_event {
    uint64_t id;
    char dir[64];
    char name[96];
    char kind[8];
    long long size;
    long long mtime;
};

struct sse_client {
    int magic;
    uint64_t last_sent_id;
    long long last_tx_ms;
};

static int s_ifd = -1;
static int s_root_wd = -1;
static char s_dcim_root[128] = "";
static struct dir_watch s_watches[MAX_SUBDIR_WATCHES];
static int s_watch_count = 0;

static struct photo_event s_ring[EVENT_RING_CAP];
static uint64_t s_last_id = 0;
static int s_client_count = 0;

static const char *classify_media_ext(const char *name)
{
    if (!name || name[0] == '.' || name[0] == '\0') return NULL;
    const char *dot = strrchr(name, '.');
    if (!dot || dot[1] == '\0') return NULL;
    char ext[8];
    size_t i = 0;
    for (const char *p = dot + 1; *p && i + 1 < sizeof(ext); p++, i++) {
        ext[i] = (char)tolower((unsigned char)*p);
    }
    ext[i] = '\0';
    if (strcmp(ext, "jpg") == 0 || strcmp(ext, "jpeg") == 0) return "jpg";
    if (strcmp(ext, "srw") == 0) return "srw";
    if (strcmp(ext, "mp4") == 0) return "mp4";
    return NULL;
}

static void add_subdir_watch(const char *subdir)
{
    if (s_ifd < 0 || !subdir || subdir[0] == '.' || subdir[0] == '\0') return;
    if (s_watch_count >= MAX_SUBDIR_WATCHES) return;

    for (int i = 0; i < s_watch_count; i++) {
        if (strcmp(s_watches[i].dir, subdir) == 0) return;
    }

    char path[256];
    snprintf(path, sizeof(path), "%s/%s", s_dcim_root, subdir);
    struct stat st;
    if (stat(path, &st) != 0 || !S_ISDIR(st.st_mode)) return;

    int wd = inotify_add_watch(s_ifd, path, IN_CLOSE_WRITE | IN_MOVED_TO);
    if (wd < 0) {
        print_error("nx_events: inotify_add_watch(%s) failed: %s", path, strerror(errno));
        return;
    }

    s_watches[s_watch_count].wd = wd;
    snprintf(s_watches[s_watch_count].dir, sizeof(s_watches[s_watch_count].dir), "%s", subdir);
    s_watch_count++;
    print_log("nx_events: watching %s (wd=%d)", path, wd);
}

static const char *find_watch_dir(int wd)
{
    for (int i = 0; i < s_watch_count; i++) {
        if (s_watches[i].wd == wd) return s_watches[i].dir;
    }
    return NULL;
}

void nx_events_init(void)
{
    if (s_ifd >= 0) return;

    struct stat st;
    if (stat("/opt/storage/sdcard/DCIM", &st) == 0 && S_ISDIR(st.st_mode)) {
        snprintf(s_dcim_root, sizeof(s_dcim_root), "%s", "/opt/storage/sdcard/DCIM");
    } else if (stat("/mnt/mmc/DCIM", &st) == 0 && S_ISDIR(st.st_mode)) {
        snprintf(s_dcim_root, sizeof(s_dcim_root), "%s", "/mnt/mmc/DCIM");
    } else {
        print_error("nx_events: DCIM directory not found");
        return;
    }

    s_ifd = inotify_init();
    if (s_ifd < 0) {
        print_error("nx_events: inotify_init failed: %s", strerror(errno));
        return;
    }

    int flags = fcntl(s_ifd, F_GETFL, 0);
    if (flags >= 0) {
        fcntl(s_ifd, F_SETFL, flags | O_NONBLOCK);
    }

    s_root_wd = inotify_add_watch(s_ifd, s_dcim_root, IN_CREATE | IN_MOVED_TO);
    if (s_root_wd < 0) {
        print_error("nx_events: watch root %s failed: %s", s_dcim_root, strerror(errno));
        close(s_ifd);
        s_ifd = -1;
        return;
    }

    s_watch_count = 0;
    DIR *dp = opendir(s_dcim_root);
    if (dp) {
        struct dirent *de;
        while ((de = readdir(dp)) != NULL) {
            if (de->d_name[0] == '.') continue;
            add_subdir_watch(de->d_name);
        }
        closedir(dp);
    }
    print_log("nx_events: ready on %s (%d subdirs)", s_dcim_root, s_watch_count);
}

void nx_events_destroy(void)
{
    if (s_ifd >= 0) {
        close(s_ifd);
        s_ifd = -1;
    }
    s_root_wd = -1;
    s_watch_count = 0;
    s_client_count = 0;
}

bool nx_events_is_available(void)
{
    return s_ifd >= 0;
}

bool nx_events_has_clients(void)
{
    return s_client_count > 0;
}

static void push_photo_event(const char *dir, const char *name, const char *kind,
                             long long size, long long mtime)
{
    s_last_id++;
    struct photo_event *slot = &s_ring[(s_last_id - 1) % EVENT_RING_CAP];
    slot->id = s_last_id;
    snprintf(slot->dir, sizeof(slot->dir), "%s", dir);
    snprintf(slot->name, sizeof(slot->name), "%s", name);
    snprintf(slot->kind, sizeof(slot->kind), "%s", kind);
    slot->size = size;
    slot->mtime = mtime;
    print_log("nx_events: #%llu %s/%s (%lld B, %s)",
              (unsigned long long)slot->id, slot->dir, slot->name, slot->size, slot->kind);
}

void nx_events_poll_inotify(void)
{
    if (s_ifd < 0) return;

    char buf[4096] __attribute__((aligned(4)));
    for (;;) {
        ssize_t n = read(s_ifd, buf, sizeof(buf));
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            break;
        }
        ssize_t pos = 0;
        while (pos + (ssize_t)sizeof(struct inotify_event) <= n) {
            struct inotify_event *ev = (struct inotify_event *)(buf + pos);
            size_t rem = (size_t)(n - pos) - sizeof(struct inotify_event);
            if (ev->len > rem) break;
            if (ev->len > 0 && ev->name[0] != '\0' && ev->name[0] != '.') {
                if (ev->wd == s_root_wd) {
                    if (ev->mask & IN_ISDIR) {
                        add_subdir_watch(ev->name);
                    }
                } else if (ev->mask & (IN_CLOSE_WRITE | IN_MOVED_TO)) {
                    const char *dir = find_watch_dir(ev->wd);
                    const char *kind = classify_media_ext(ev->name);
                    if (dir && kind) {
                        char full[384];
                        snprintf(full, sizeof(full), "%s/%s/%s", s_dcim_root, dir, ev->name);
                        struct stat st;
                        if (stat(full, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0) {
                            push_photo_event(dir, ev->name, kind,
                                             (long long)st.st_size, (long long)st.st_mtime);
                        }
                    }
                }
            }
            pos += (ssize_t)(sizeof(struct inotify_event) + ev->len);
        }
    }
}

static void json_append_escaped(struct mbuf *mb, const char *s)
{
    mbuf_append(mb, "\"", 1);
    for (; s && *s; s++) {
        unsigned char c = (unsigned char)*s;
        if (c == '"' || c == '\\') {
            char e[2] = { '\\', (char)c };
            mbuf_append(mb, e, 2);
        } else if (c >= 0x20) {
            mbuf_append(mb, s, 1);
        }
    }
    mbuf_append(mb, "\"", 1);
}

static void send_sse_event(struct mg_connection *nc, const struct photo_event *ev)
{
    struct mbuf mb;
    char hdr[64];
    char tail[128];

    mbuf_init(&mb, 256);
    int hn = snprintf(hdr, sizeof(hdr), "id: %llu\nevent: photo\ndata: {\"id\":%llu,\"dir\":",
                      (unsigned long long)ev->id, (unsigned long long)ev->id);
    mbuf_append(&mb, hdr, (size_t)hn);
    json_append_escaped(&mb, ev->dir);
    mbuf_append(&mb, ",\"name\":", 8);
    json_append_escaped(&mb, ev->name);
    int tn = snprintf(tail, sizeof(tail), ",\"size\":%lld,\"mtime\":%lld,\"kind\":\"%s\"}\n\n",
                      ev->size, ev->mtime, ev->kind);
    mbuf_append(&mb, tail, (size_t)tn);

    mg_send(nc, mb.buf, (int)mb.len);
    mbuf_free(&mb);
}

static void flush_pending_events(struct mg_connection *nc, struct sse_client *cl, long long now_ms)
{
    if (s_last_id <= cl->last_sent_id) return;

    uint64_t oldest = (s_last_id > EVENT_RING_CAP) ? (s_last_id - EVENT_RING_CAP + 1) : 1;
    uint64_t start = cl->last_sent_id + 1;
    if (start < oldest) start = oldest;

    for (uint64_t id = start; id <= s_last_id; id++) {
        if (nc->send_mbuf.len > SSE_MAX_BACKPRESSURE) {
            nc->flags |= MG_F_CLOSE_IMMEDIATELY;
            return;
        }
        const struct photo_event *ev = &s_ring[(id - 1) % EVENT_RING_CAP];
        if (ev->id == id) {
            send_sse_event(nc, ev);
            cl->last_sent_id = id;
            cl->last_tx_ms = now_ms;
        }
    }
}

void nx_events_handle_sse(struct mg_connection *nc, struct http_message *hm)
{
    if (s_ifd < 0) {
        mg_printf(nc, "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n");
        return;
    }
    if (s_client_count >= MAX_SSE_CLIENTS) {
        mg_printf(nc, "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n");
        return;
    }

    struct sse_client *cl = (struct sse_client *)calloc(1, sizeof(struct sse_client));
    if (!cl) {
        mg_printf(nc, "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\n\r\n");
        return;
    }

    /* Determine starting event cursor: ?since=<id> -> Last-Event-ID header -> current tail */
    uint64_t cursor = s_last_id;
    char qbuf[32];
    if (mg_get_http_var(&hm->query_string, "since", qbuf, sizeof(qbuf)) > 0) {
        cursor = strtoull(qbuf, NULL, 10);
    } else {
        struct mg_str *lei = mg_get_http_header(hm, "Last-Event-ID");
        if (lei && lei->len > 0 && lei->len < sizeof(qbuf)) {
            memcpy(qbuf, lei->p, lei->len);
            qbuf[lei->len] = '\0';
            cursor = strtoull(qbuf, NULL, 10);
        }
    }

    int one = 1;
    setsockopt(nc->sock, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));

    long long now_ms = get_current_time();
    cl->magic = SSE_CLIENT_MAGIC;
    cl->last_sent_id = cursor;
    cl->last_tx_ms = now_ms;
    nc->user_data = cl;
    s_client_count++;

    mg_printf(nc, "HTTP/1.1 200 OK\r\n"
                  "Access-Control-Allow-Origin: *\r\n"
                  "Cache-Control: no-cache, no-store\r\n"
                  "Connection: keep-alive\r\n"
                  "Content-Type: text/event-stream; charset=utf-8\r\n\r\n"
                  ": connected\n\n");

    nx_events_poll_inotify();
    flush_pending_events(nc, cl, now_ms);
}

void nx_events_on_poll(struct mg_connection *nc)
{
    struct sse_client *cl = (struct sse_client *)nc->user_data;
    if (!cl || cl->magic != SSE_CLIENT_MAGIC) return;

    if (nc->send_mbuf.len > SSE_MAX_BACKPRESSURE) {
        nc->flags |= MG_F_CLOSE_IMMEDIATELY;
        return;
    }

    long long now_ms = get_current_time();
    flush_pending_events(nc, cl, now_ms);

    if ((now_ms - cl->last_tx_ms) >= SSE_HEARTBEAT_MS) {
        if (nc->send_mbuf.len < 4096) {
            mg_send(nc, ": ping\n\n", 8);
            cl->last_tx_ms = now_ms;
        }
    }
}

void nx_events_on_close(struct mg_connection *nc)
{
    struct sse_client *cl = (struct sse_client *)nc->user_data;
    if (!cl || cl->magic != SSE_CLIENT_MAGIC) return;
    cl->magic = 0;
    free(cl);
    nc->user_data = NULL;
    if (s_client_count > 0) s_client_count--;
}
