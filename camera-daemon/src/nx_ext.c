/*
 * Capability negotiation (/api/v1/caps), whitelisted Metol LUT HTTP endpoints,
 * camera wall-clock sync, and shared dlopen'd zlib helper for compressed OSD.
 *
 * Security design: NEVER exposes arbitrary shell execution. Every external call
 * uses fork() + execv() with strict whitelisted arguments and validated filenames.
 */
#include <ctype.h>
#include <dirent.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include "api_server.h"
#include "nx_events.h"
#include "nx_ext.h"
#include "nx_mjpeg.h"
#include "util.h"

#define LUT_SCRIPT   "/opt/usr/nx-ks/lut.sh"
#define LOOKS_DIR    "/mnt/mmc/looks"
#define VLOG_DIR     "/mnt/mmc/looks/_vlog"
#define TRASH_DIR    "/mnt/mmc/looks/_trash"
#define ORDER_FILE   "/mnt/mmc/lut/state/order"
#define CURRENT_FILE "/tmp/nx/lut/current"
#define STOCK_FILE   "/mnt/mmc/looks/_stock_A17.bin"

#define LUT_TABLE_BYTES 19652
#define LUT_SLOT_BYTES  19712

#ifdef NX_ZIG_GLIBC213_COMPAT
/*
 * Zig 0.13 omits arm/xstatver.h so its libc_nonshared stat() wrapper passes
 * _STAT_VER=0 instead of _STAT_VER_LINUX=3, causing glibc 2.13 to return EINVAL.
 * Overriding the weak stat/lstat/fstat wrappers fixes all callers (including Mongoose).
 */
extern int __xstat(int ver, const char *path, struct stat *buf);
extern int __lxstat(int ver, const char *path, struct stat *buf);
extern int __fxstat(int ver, int fd, struct stat *buf);
int stat(const char *path, struct stat *buf) { return __xstat(3, path, buf); }
int lstat(const char *path, struct stat *buf) { return __lxstat(3, path, buf); }
int fstat(int fd, struct stat *buf) { return __fxstat(3, fd, buf); }
#endif

/* ---- Dynamic zlib (/lib/libz.so.1) ---- */
typedef unsigned long (*fn_compressBound)(unsigned long);
typedef int (*fn_compress2)(unsigned char *, unsigned long *, const unsigned char *, unsigned long, int);

static bool s_zlib_probed = false;
static bool s_zlib_ok = false;
static fn_compressBound p_compressBound = NULL;
static fn_compress2 p_compress2 = NULL;

static void probe_zlib(void)
{
    if (s_zlib_probed) return;
    s_zlib_probed = true;
    void *h = dlopen("/lib/libz.so.1", RTLD_NOW);
    if (!h) h = dlopen("libz.so.1", RTLD_NOW);
    if (!h) return;
    p_compressBound = (fn_compressBound)dlsym(h, "compressBound");
    p_compress2 = (fn_compress2)dlsym(h, "compress2");
    s_zlib_ok = (p_compressBound && p_compress2);
}

bool nx_zlib_available(void)
{
    probe_zlib();
    return s_zlib_ok;
}

bool nx_zlib_compress(const unsigned char *src, unsigned long src_len,
                      unsigned char **dst_out, unsigned long *dst_len_out)
{
    probe_zlib();
    if (!s_zlib_ok || !src || src_len == 0) return false;
    unsigned long bound = p_compressBound(src_len);
    unsigned char *buf = (unsigned char *)malloc(bound);
    if (!buf) return false;
    unsigned long out_len = bound;
    int rc = p_compress2(buf, &out_len, src, src_len, 1 /* Z_BEST_SPEED */);
    if (rc != 0) {
        free(buf);
        return false;
    }
    *dst_out = buf;
    *dst_len_out = out_len;
    return true;
}

/* ---- Helpers ---- */

static bool file_exists(const char *path)
{
    struct stat st;
    return stat(path, &st) == 0 && S_ISREG(st.st_mode);
}

static bool has_lut_script(void)
{
    return access(LUT_SCRIPT, X_OK) == 0 || file_exists(LUT_SCRIPT);
}

static bool is_safe_lut_name(const char *s, bool strict_import)
{
    size_t len = s ? strlen(s) : 0;
    size_t max_len = strict_import ? 24 : 64;
    if (len == 0 || len > max_len) return false;
    if (s[0] == '_' || s[0] == '.') return false;
    if (strstr(s, "..") != NULL) return false;
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)s[i];
        if (strict_import) {
            if (!(isalnum(c) || c == '_' || c == '-')) return false;
        } else {
            if (c < 0x20 || c == '/' || c == '\\' || c == '|' || c == ';' ||
                c == '$' || c == '`' || c == '\'' || c == '"') return false;
        }
    }
    return true;
}

static void json_str(struct mbuf *mb, const char *s)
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

static void send_json(struct mg_connection *nc, int code, const char *body, size_t len)
{
    const char *reason = (code == 200) ? "OK" : (code == 400 ? "Bad Request" : "Internal Server Error");
    mg_printf(nc, "HTTP/1.1 %d %s\r\n"
                  "Access-Control-Allow-Origin: *\r\n"
                  "Cache-Control: no-store\r\n"
                  "Content-Type: application/json; charset=utf-8\r\n"
                  "Content-Length: %lu\r\n\r\n", code, reason, (unsigned long)len);
    mg_send(nc, body, (int)len);
}

/* Executes argv safely without invoking a shell; captures last non-empty stdout line */
static int exec_capture(char *const argv[], char *last_line, size_t last_cap)
{
    int pfd[2];
    if (last_line && last_cap > 0) last_line[0] = '\0';
    if (pipe(pfd) != 0) return -1;

    pid_t pid = fork();
    if (pid < 0) {
        close(pfd[0]);
        close(pfd[1]);
        return -1;
    }
    if (pid == 0) {
        close(pfd[0]);
        dup2(pfd[1], STDOUT_FILENO);
        dup2(pfd[1], STDERR_FILENO);
        close(pfd[1]);
        execv(argv[0], argv);
        _exit(127);
    }

    close(pfd[1]);
    char buf[1024];
    char line[256];
    size_t lpos = 0;
    ssize_t n;
    while ((n = read(pfd[0], buf, sizeof(buf))) > 0) {
        for (ssize_t i = 0; i < n; i++) {
            char c = buf[i];
            if (c == '\r') continue;
            if (c == '\n') {
                line[lpos] = '\0';
                if (lpos > 0 && last_line && last_cap > 0) {
                    snprintf(last_line, last_cap, "%s", line);
                }
                lpos = 0;
            } else if (lpos + 1 < sizeof(line)) {
                line[lpos++] = c;
            }
        }
    }
    if (lpos > 0 && last_line && last_cap > 0) {
        line[lpos] = '\0';
        snprintf(last_line, last_cap, "%s", line);
    }
    close(pfd[0]);

    int status = 0;
    /* Note: main.c sets SIGCHLD=SIG_IGN, so waitpid may return -1/ECHILD; treat as ok if output has OK */
    if (waitpid(pid, &status, 0) > 0 && WIFEXITED(status)) {
        return WEXITSTATUS(status);
    }
    if (last_line && strncmp(last_line, "ERR ", 4) == 0) return 1;
    return 0;
}

/* ---- /api/v1/caps ---- */

void nx_ext_handle_caps(struct mg_connection *nc, struct http_message *hm)
{
    (void)hm;
    char body[256];
    int n = snprintf(body, sizeof(body),
                     "{\"version\":2,\"daemon\":\"nx-rc-v2\","
                     "\"mjpeg\":%s,\"osd_z\":%s,"
                     "\"fs_api\":true,\"fs_events\":%s,\"raw_thumb\":true,"
                     "\"lut\":%s,\"time_sync\":true}",
                     nx_mjpeg_is_available() ? "true" : "false",
                     nx_zlib_available() ? "true" : "false",
                     nx_events_is_available() ? "true" : "false",
                     has_lut_script() ? "true" : "false");
    send_json(nc, 200, body, (size_t)n);
}

/* ---- /api/v1/lut/... ---- */

static void handle_lut_state(struct mg_connection *nc)
{
    if (!has_lut_script()) {
        const char *msg = "{\"supported\":false}";
        send_json(nc, 200, msg, strlen(msg));
        return;
    }

    /* Rebuild order only if missing */
    if (!file_exists(ORDER_FILE)) {
        char *argv[] = { "/bin/sh", LUT_SCRIPT, "index", NULL };
        exec_capture(argv, NULL, 0);
    }

    char active[128] = "";
    FILE *fp = fopen(CURRENT_FILE, "r");
    if (fp) {
        if (fgets(active, sizeof(active), fp)) {
            size_t l = strlen(active);
            while (l > 0 && (active[l - 1] == '\n' || active[l - 1] == '\r')) active[--l] = '\0';
        }
        fclose(fp);
    }

    struct mbuf out;
    mbuf_init(&out, 4096);
    mbuf_append(&out, "{\"supported\":true,\"active\":", 27);
    if (active[0]) json_str(&out, active); else mbuf_append(&out, "null", 4);
    mbuf_append(&out, ",\"stock\":", 9);
    mbuf_append(&out, file_exists(STOCK_FILE) ? "true" : "false",
                file_exists(STOCK_FILE) ? 4 : 5);

    /* Standard looks from order file */
    mbuf_append(&out, ",\"standard\":[", 13);
    int cnt = 0;
    fp = fopen(ORDER_FILE, "r");
    if (fp) {
        char line[128];
        while (fgets(line, sizeof(line), fp)) {
            size_t l = strlen(line);
            while (l > 0 && (line[l - 1] == '\n' || line[l - 1] == '\r')) line[--l] = '\0';
            if (l == 0) continue;
            bool fav = (line[0] == '*');
            const char *name = fav ? line + 1 : line;
            if (name[0] == '\0' || name[0] == '_') continue;
            if (cnt++ > 0) mbuf_append(&out, ",", 1);
            mbuf_append(&out, "{\"name\":", 8);
            json_str(&out, name);
            mbuf_append(&out, fav ? ",\"fav\":true}" : ",\"fav\":false}", fav ? 12 : 13);
        }
        fclose(fp);
    }

    /* V-Log looks from _vlog/ */
    mbuf_append(&out, "],\"vlog\":[", 10);
    cnt = 0;
    DIR *dp = opendir(VLOG_DIR);
    if (dp) {
        struct dirent *de;
        while ((de = readdir(dp)) != NULL) {
            if (de->d_name[0] == '.' || de->d_name[0] == '_') continue;
            size_t nl = strlen(de->d_name);
            if (nl > 4 && strcmp(de->d_name + nl - 4, ".bin") == 0) {
                char stem[128];
                size_t sl = nl - 4 < sizeof(stem) - 1 ? nl - 4 : sizeof(stem) - 1;
                memcpy(stem, de->d_name, sl);
                stem[sl] = '\0';
                if (cnt++ > 0) mbuf_append(&out, ",", 1);
                json_str(&out, stem);
            }
        }
        closedir(dp);
    }

    /* Trash files from _trash/ */
    mbuf_append(&out, "],\"trash\":[", 11);
    cnt = 0;
    dp = opendir(TRASH_DIR);
    if (dp) {
        struct dirent *de;
        while ((de = readdir(dp)) != NULL) {
            if (de->d_name[0] == '.') continue;
            size_t nl = strlen(de->d_name);
            if ((nl > 4 && strcmp(de->d_name + nl - 4, ".bin") == 0) ||
                (nl > 5 && strcmp(de->d_name + nl - 5, ".cube") == 0)) {
                if (cnt++ > 0) mbuf_append(&out, ",", 1);
                json_str(&out, de->d_name);
            }
        }
        closedir(dp);
    }
    mbuf_append(&out, "]}", 2);

    send_json(nc, 200, out.buf, out.len);
    mbuf_free(&out);
}

static void handle_lut_file(struct mg_connection *nc, struct http_message *hm)
{
    char name[96] = "", domain[16] = "std";
    char path[256];
    mg_get_http_var(&hm->query_string, "domain", domain, sizeof(domain));

    if (strcmp(domain, "stock") == 0) {
        snprintf(path, sizeof(path), "%s", STOCK_FILE);
    } else {
        mg_get_http_var(&hm->query_string, "name", name, sizeof(name));
        if (!is_safe_lut_name(name, false)) {
            send_404(nc);
            return;
        }
        if (strcmp(domain, "vlog") == 0) {
            snprintf(path, sizeof(path), "%s/%s.bin", VLOG_DIR, name);
        } else {
            snprintf(path, sizeof(path), "%s/%s.bin", LOOKS_DIR, name);
            if (!file_exists(path)) {
                snprintf(path, sizeof(path), "%s/%s.cube", LOOKS_DIR, name);
            }
        }
    }

    FILE *fp = fopen(path, "rb");
    if (!fp) {
        send_404(nc);
        return;
    }
    struct stat st;
    if (fstat(fileno(fp), &st) != 0 || st.st_size <= 0 || st.st_size > 4 * 1024 * 1024) {
        fclose(fp);
        send_404(nc);
        return;
    }

    bool is_cube = (strstr(path, ".cube") != NULL);
    mg_printf(nc, "HTTP/1.1 200 OK\r\n"
                  "Access-Control-Allow-Origin: *\r\n"
                  "X-LUT-Format: %s\r\n"
                  "Content-Type: application/octet-stream\r\n"
                  "Content-Length: %lld\r\n\r\n",
                  is_cube ? "cube" : "bin", (long long)st.st_size);

    unsigned char chunk[16384];
    size_t got;
    while ((got = fread(chunk, 1, sizeof(chunk), fp)) > 0) {
        mg_send(nc, chunk, (int)got);
    }
    fclose(fp);
}

static void handle_lut_upload(struct mg_connection *nc, struct http_message *hm)
{
    char name[64] = "", domain[16] = "std";
    mg_get_http_var(&hm->query_string, "name", name, sizeof(name));
    mg_get_http_var(&hm->query_string, "domain", domain, sizeof(domain));

    if (!is_safe_lut_name(name, true) ||
        (hm->body.len != LUT_TABLE_BYTES && hm->body.len != LUT_SLOT_BYTES)) {
        const char *err = "{\"ok\":false,\"msg\":\"invalid name or slot size\"}";
        send_json(nc, 400, err, strlen(err));
        return;
    }

    const char *dir = (strcmp(domain, "vlog") == 0) ? VLOG_DIR : LOOKS_DIR;
    mkdir(dir, 0755);

    char tmp[256], dst[256];
    snprintf(tmp, sizeof(tmp), "%s/.tmp_%s.bin", dir, name);
    snprintf(dst, sizeof(dst), "%s/%s.bin", dir, name);

    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) {
        const char *err = "{\"ok\":false,\"msg\":\"cannot create temp file\"}";
        send_json(nc, 500, err, strlen(err));
        return;
    }
    ssize_t wr = write(fd, hm->body.p, hm->body.len);
    fsync(fd);
    close(fd);

    if (wr != (ssize_t)hm->body.len || rename(tmp, dst) != 0) {
        unlink(tmp);
        const char *err = "{\"ok\":false,\"msg\":\"write failed\"}";
        send_json(nc, 500, err, strlen(err));
        return;
    }

    unlink("/tmp/nxui-look.rec");
    unlink("/tmp/nxui-look-vlog.rec");
    char *argv[] = { "/bin/sh", LUT_SCRIPT, "index", NULL };
    exec_capture(argv, NULL, 0);

    const char *ok = "{\"ok\":true,\"msg\":\"uploaded\"}";
    send_json(nc, 200, ok, strlen(ok));
}

static void send_op_result(struct mg_connection *nc, bool ok, const char *msg)
{
    struct mbuf out;
    mbuf_init(&out, 128);
    mbuf_append(&out, ok ? "{\"ok\":true,\"msg\":" : "{\"ok\":false,\"msg\":", ok ? 17 : 18);
    json_str(&out, msg ? msg : (ok ? "OK" : "failed"));
    mbuf_append(&out, "}", 1);
    send_json(nc, 200, out.buf, out.len);
    mbuf_free(&out);
}

void nx_ext_handle_lut(struct mg_connection *nc, struct http_message *hm, struct mg_str *func)
{
    if (mg_vcmp(func, "state") == 0) {
        handle_lut_state(nc);
        return;
    }
    if (mg_vcmp(func, "file") == 0) {
        handle_lut_file(nc, hm);
        return;
    }
    if (!has_lut_script()) {
        send_op_result(nc, false, "Metol lut.sh not installed");
        return;
    }
    if (mg_vcmp(func, "upload") == 0) {
        handle_lut_upload(nc, hm);
        return;
    }

    char out_line[256] = "";
    if (mg_vcmp(func, "off") == 0) {
        char *argv[] = { "/bin/sh", LUT_SCRIPT, "off", NULL };
        int rc = exec_capture(argv, out_line, sizeof(out_line));
        send_op_result(nc, rc == 0, out_line);
    } else if (mg_vcmp(func, "apply") == 0) {
        char name[96] = "", str_s[16] = "100";
        mg_get_http_var(&hm->query_string, "name", name, sizeof(name));
        mg_get_http_var(&hm->query_string, "strength", str_s, sizeof(str_s));
        if (!is_safe_lut_name(name, false)) {
            send_op_result(nc, false, "invalid LUT name");
            return;
        }
        int pct = atoi(str_s);
        if (pct <= 0) {
            char *argv[] = { "/bin/sh", LUT_SCRIPT, "off", NULL };
            int rc = exec_capture(argv, out_line, sizeof(out_line));
            send_op_result(nc, rc == 0, out_line);
        } else if (pct >= 100) {
            char *argv[] = { "/bin/sh", LUT_SCRIPT, "apply", name, NULL };
            int rc = exec_capture(argv, out_line, sizeof(out_line));
            send_op_result(nc, rc == 0, out_line);
        } else {
            if (!file_exists(STOCK_FILE)) {
                char *sargv[] = { "/bin/sh", LUT_SCRIPT, "stock", NULL };
                exec_capture(sargv, NULL, 0);
            }
            char pct_buf[8];
            snprintf(pct_buf, sizeof(pct_buf), "%d", pct);
            char *argv[] = { "/bin/sh", LUT_SCRIPT, "strength", name, pct_buf, NULL };
            int rc = exec_capture(argv, out_line, sizeof(out_line));
            send_op_result(nc, rc == 0, out_line);
        }
    } else if (mg_vcmp(func, "fav") == 0) {
        char name[96] = "";
        mg_get_http_var(&hm->query_string, "name", name, sizeof(name));
        if (!is_safe_lut_name(name, false)) { send_op_result(nc, false, "invalid name"); return; }
        char *argv[] = { "/bin/sh", LUT_SCRIPT, "fav", name, NULL };
        int rc = exec_capture(argv, out_line, sizeof(out_line));
        send_op_result(nc, rc == 0, out_line);
    } else if (mg_vcmp(func, "move") == 0) {
        char name[96] = "", dir[16] = "";
        mg_get_http_var(&hm->query_string, "name", name, sizeof(name));
        mg_get_http_var(&hm->query_string, "dir", dir, sizeof(dir));
        if (!is_safe_lut_name(name, false) ||
            (strcmp(dir, "up") != 0 && strcmp(dir, "down") != 0 && strcmp(dir, "top") != 0)) {
            send_op_result(nc, false, "invalid args");
            return;
        }
        char *argv[] = { "/bin/sh", LUT_SCRIPT, "move", name, dir, NULL };
        int rc = exec_capture(argv, out_line, sizeof(out_line));
        send_op_result(nc, rc == 0, out_line);
    } else if (mg_vcmp(func, "del") == 0) {
        char name[96] = "";
        mg_get_http_var(&hm->query_string, "name", name, sizeof(name));
        if (!is_safe_lut_name(name, false)) { send_op_result(nc, false, "invalid name"); return; }
        char *argv[] = { "/bin/sh", LUT_SCRIPT, "del", name, NULL };
        int rc = exec_capture(argv, out_line, sizeof(out_line));
        unlink("/tmp/nxui-look.rec");
        send_op_result(nc, rc == 0, out_line);
    } else if (mg_vcmp(func, "restore") == 0) {
        char file[96] = "";
        mg_get_http_var(&hm->query_string, "file", file, sizeof(file));
        if (file[0] == '\0' || file[0] == '.' || strchr(file, '/') || strstr(file, "..")) {
            send_op_result(nc, false, "invalid file");
            return;
        }
        char src[256], dst[256];
        snprintf(src, sizeof(src), "%s/%s", TRASH_DIR, file);
        snprintf(dst, sizeof(dst), "%s/%s", LOOKS_DIR, file);
        if (rename(src, dst) != 0) {
            send_op_result(nc, false, "restore failed");
            return;
        }
        unlink("/tmp/nxui-look.rec");
        char *argv[] = { "/bin/sh", LUT_SCRIPT, "index", NULL };
        exec_capture(argv, out_line, sizeof(out_line));
        send_op_result(nc, true, out_line[0] ? out_line : "restored");
    } else {
        send_404(nc);
    }
}

/* ---- /api/v1/time/sync ---- */

void nx_ext_handle_time(struct mg_connection *nc, struct http_message *hm, struct mg_str *func)
{
    if (mg_vcmp(func, "sync") != 0) {
        send_404(nc);
        return;
    }
    char wall[32] = "";
    mg_get_http_var(&hm->query_string, "wall", wall, sizeof(wall));
    /* Strict validation: "YYYY-MM-DD HH:MM:SS" (19 chars) */
    if (strlen(wall) != 19 || wall[4] != '-' || wall[7] != '-' ||
        wall[10] != ' ' || wall[13] != ':' || wall[16] != ':') {
        send_op_result(nc, false, "invalid wall time format");
        return;
    }
    for (int i = 0; i < 19; i++) {
        if (i == 4 || i == 7 || i == 10 || i == 13 || i == 16) continue;
        if (!isdigit((unsigned char)wall[i])) {
            send_op_result(nc, false, "invalid digits");
            return;
        }
    }
    char out_line[128] = "";
    char *argv[] = { "/bin/date", "-s", wall, NULL };
    int rc = exec_capture(argv, out_line, sizeof(out_line));
    send_op_result(nc, rc == 0, rc == 0 ? wall : out_line);
}
