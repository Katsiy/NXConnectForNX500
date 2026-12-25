/*
 * Capability negotiation (/api/v1/caps), whitelisted Metol LUT HTTP endpoints,
 * custom shutter sound & audible e-shutter endpoints (/api/v1/sound/...),
 * camera wall-clock sync, and shared dlopen'd zlib helper for compressed OSD.
 *
 * Security design: NEVER exposes arbitrary shell execution. Every external call
 * uses fork() + execv() with strict whitelisted arguments and validated filenames.
 */
#include <ctype.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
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

#define REFRAME_GALLERY_DIR "/usr/lib/nx500-gallery"
#define REFRAME_NATIVE_SO   "/usr/lib/libnx500_native_features.so"
#define METOL_KEYSCAN       "/opt/usr/nx-ks/keyscan"
#define COMPANION_MARKER    "/opt/usr/nx-ks/.reframe-companion"
#define HIST_BIN            "/opt/usr/nx-ks/nx-hist"
#define HIST_SCRIPT         "/opt/usr/nx-ks/hist.sh"

#define ESHUTTER_BIN        "/opt/usr/nx-ks/nx-eshutter-sound"
#define ESHUTTER_ON_SCRIPT  "/opt/usr/nx-ks/eshutter_sound.sh"
#define ESHUTTER_OFF_SCRIPT "/opt/usr/nx-ks/off_eshutter_sound.sh"
#define ESHUTTER_PERSIST    "/mnt/mmc/nx-ks/eshutter_sound.on"
#define SOUND_DIR           "/mnt/mmc/nx-ks"
#define CUSTOM_SOUND_OGG    "/mnt/mmc/nx-ks/shutter.ogg"
#define CUSTOM_SOUND_WAV    "/mnt/mmc/nx-ks/shutter.wav"
#define DEFAULT_SOUND_OGG   "/usr/share/feedback/sound/operation/shutter.ogg"
#define PAPLAY_BIN          "/usr/bin/paplay"
#define ST_BIN              "/usr/bin/st"
#define MAX_SOUND_BYTES     (512 * 1024)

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

static bool has_reframe_firmware(void)
{
    return access(REFRAME_GALLERY_DIR, F_OK) == 0 || access(REFRAME_NATIVE_SO, F_OK) == 0;
}

static bool has_metol_install(void)
{
    return has_lut_script() || file_exists(METOL_KEYSCAN);
}

static bool has_companion_install(void)
{
    if (file_exists(COMPANION_MARKER)) return true;
    return has_reframe_firmware() && !has_metol_install();
}

static bool has_hist_support(void)
{
    return file_exists(HIST_BIN) || file_exists(HIST_SCRIPT);
}

static bool has_paplay(void)
{
    return access(PAPLAY_BIN, X_OK) == 0;
}

static bool has_eshutter_binary(void)
{
    return file_exists(ESHUTTER_BIN);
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
    const char *reason = (code == 200) ? "OK"
                       : (code == 400) ? "Bad Request"
                       : (code == 405) ? "Method Not Allowed"
                       : (code == 413) ? "Payload Too Large"
                       : (code == 415) ? "Unsupported Media Type"
                       : "Internal Server Error";
    mg_printf(nc, "HTTP/1.1 %d %s\r\n"
                  "Access-Control-Allow-Origin: *\r\n"
                  "Cache-Control: no-store\r\n"
                  "Content-Type: application/json; charset=utf-8\r\n"
                  "Content-Length: %lu\r\n\r\n", code, reason, (unsigned long)len);
    mg_send(nc, body, (int)len);
}

static bool require_post(struct mg_connection *nc, struct http_message *hm)
{
    if (mg_vcmp(&hm->method, "POST") != 0) {
        const char *err = "{\"ok\":false,\"msg\":\"method not allowed (POST required)\"}";
        send_json(nc, 405, err, strlen(err));
        return false;
    }
    return true;
}

/*
 * Executes argv safely without invoking a shell; captures last non-empty output line
 * and true exit status even though main.c sets SIGCHLD=SIG_IGN (via an intermediate
 * reaper child that resets SIGCHLD=SIG_DFL and reports status over a pipe).
 */
static int exec_capture(char *const argv[], char *last_line, size_t last_cap)
{
    int pfd[2], sfd[2];
    if (last_line && last_cap > 0) last_line[0] = '\0';
    if (pipe(pfd) != 0) return -1;
    if (pipe(sfd) != 0) {
        close(pfd[0]);
        close(pfd[1]);
        return -1;
    }

    pid_t mid = fork();
    if (mid < 0) {
        close(pfd[0]); close(pfd[1]);
        close(sfd[0]); close(sfd[1]);
        return -1;
    }
    if (mid == 0) {
        close(pfd[0]);
        close(sfd[0]);
        signal(SIGCHLD, SIG_DFL);
        pid_t gc = fork();
        if (gc < 0) {
            int rc = -1;
            (void)write(sfd[1], &rc, sizeof(rc));
            _exit(0);
        }
        if (gc == 0) {
            close(sfd[1]);
            dup2(pfd[1], STDOUT_FILENO);
            dup2(pfd[1], STDERR_FILENO);
            close(pfd[1]);
            execv(argv[0], argv);
            _exit(127);
        }
        close(pfd[1]);
        int status = 0, rc = -1;
        if (waitpid(gc, &status, 0) > 0) {
            rc = WIFEXITED(status) ? WEXITSTATUS(status) : (128 + WTERMSIG(status));
        }
        (void)write(sfd[1], &rc, sizeof(rc));
        close(sfd[1]);
        _exit(0);
    }

    close(pfd[1]);
    close(sfd[1]);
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

    int rc = -1;
    if (read(sfd[0], &rc, sizeof(rc)) != (ssize_t)sizeof(rc)) {
        rc = (last_line && strncmp(last_line, "ERR ", 4) == 0) ? 1 : -1;
    }
    close(sfd[0]);
    return rc;
}

static bool spawn_detached(char *const argv[])
{
    pid_t pid = fork();
    if (pid < 0) return false;
    if (pid == 0) {
        signal(SIGCHLD, SIG_DFL);
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            if (devnull > 2) close(devnull);
        }
        for (int fd = 3; fd < 64; fd++) close(fd);
        execv(argv[0], argv);
        _exit(127);
    }
    return true;
}

static bool write_all_sync_close(int fd, const char *data, size_t len)
{
    size_t written = 0;
    while (written < len) {
        ssize_t w = write(fd, data + written, len - written);
        if (w < 0) {
            if (errno == EINTR) continue;
            (void)close(fd);
            return false;
        }
        if (w == 0) {
            (void)close(fd);
            return false;
        }
        written += (size_t)w;
    }
    if (fsync(fd) != 0) {
        (void)close(fd);
        return false;
    }
    return close(fd) == 0;
}

/* Scans /proc/<pid>/cmdline matching only argv[0] basename (BusyBox lacks pidof). */
static int find_or_kill_process(const char *needle, int sig)
{
    DIR *dp = opendir("/proc");
    if (!dp) return 0;
    int found = 0;
    pid_t self = getpid();
    struct dirent *de;
    while ((de = readdir(dp)) != NULL) {
        if (!isdigit((unsigned char)de->d_name[0])) continue;
        pid_t pid = (pid_t)atoi(de->d_name);
        if (pid <= 1 || pid == self) continue;
        char path[64], cmd[256];
        snprintf(path, sizeof(path), "/proc/%d/cmdline", (int)pid);
        int fd = open(path, O_RDONLY);
        if (fd < 0) continue;
        ssize_t n = read(fd, cmd, sizeof(cmd) - 1);
        close(fd);
        if (n <= 0) continue;
        cmd[n] = '\0';
        const char *slash = strrchr(cmd, '/');
        const char *base = slash ? slash + 1 : cmd;
        if (strcmp(base, needle) == 0) {
            found++;
            if (sig > 0) kill(pid, sig);
        }
    }
    closedir(dp);
    return found;
}

/* ---- /api/v1/caps ---- */

void nx_ext_handle_caps(struct mg_connection *nc, struct http_message *hm)
{
    (void)hm;
    bool reframe = has_reframe_firmware();
    bool metol = has_metol_install();
    bool companion = has_companion_install();
    const char *env = (reframe && metol) ? "reframe_metol"
                    : (reframe && !metol) ? "reframe_companion"
                    : (!reframe && metol) ? "pure_metol"
                    : "unknown";
    bool sound_ok = has_paplay() || has_eshutter_binary();

    char body[512];
    int n = snprintf(body, sizeof(body),
                     "{\"version\":2,\"daemon\":\"nx-rc-v2\","
                     "\"env\":\"%s\",\"reframe\":%s,\"metol\":%s,\"companion\":%s,"
                     "\"mjpeg\":%s,\"osd_z\":%s,"
                     "\"fs_api\":true,\"fs_events\":%s,\"raw_thumb\":true,"
                     "\"lut\":%s,\"shutter_sound\":%s,\"hist\":%s,\"time_sync\":true}",
                     env,
                     reframe ? "true" : "false",
                     metol ? "true" : "false",
                     companion ? "true" : "false",
                     nx_mjpeg_is_available() ? "true" : "false",
                     nx_zlib_available() ? "true" : "false",
                     nx_events_is_available() ? "true" : "false",
                     has_lut_script() ? "true" : "false",
                     sound_ok ? "true" : "false",
                     has_hist_support() ? "true" : "false");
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
    bool wrote_ok = write_all_sync_close(fd, hm->body.p, hm->body.len);

    if (!wrote_ok || rename(tmp, dst) != 0) {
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
    if (!require_post(nc, hm)) return;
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

/* ---- /api/v1/sound/... ---- */

static const char *active_sound_path(const char **fmt_out, long long *bytes_out)
{
    struct stat st;
    if (stat(CUSTOM_SOUND_OGG, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0) {
        if (fmt_out) *fmt_out = "ogg";
        if (bytes_out) *bytes_out = (long long)st.st_size;
        return CUSTOM_SOUND_OGG;
    }
    if (stat(CUSTOM_SOUND_WAV, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0) {
        if (fmt_out) *fmt_out = "wav";
        if (bytes_out) *bytes_out = (long long)st.st_size;
        return CUSTOM_SOUND_WAV;
    }
    if (fmt_out) *fmt_out = NULL;
    if (bytes_out) *bytes_out = 0;
    return DEFAULT_SOUND_OGG;
}

static void handle_sound_state(struct mg_connection *nc)
{
    bool bin_ok = has_eshutter_binary();
    bool paplay_ok = has_paplay();
    bool running = find_or_kill_process("nx-eshutter-sound", 0) > 0;
    bool persist_on = file_exists(ESHUTTER_PERSIST);
    const char *custom_fmt = NULL;
    long long custom_bytes = 0;
    active_sound_path(&custom_fmt, &custom_bytes);

    char body[320];
    int n = snprintf(body, sizeof(body),
                     "{\"supported\":%s,\"binary_installed\":%s,"
                     "\"running\":%s,\"eshutter_enabled\":%s,"
                     "\"custom\":%s%s%s,\"custom_bytes\":%lld,"
                     "\"max_bytes\":%d,\"paplay\":%s}",
                     (bin_ok || paplay_ok) ? "true" : "false",
                     bin_ok ? "true" : "false",
                     running ? "true" : "false",
                     (running || persist_on) ? "true" : "false",
                     custom_fmt ? "\"" : "",
                     custom_fmt ? custom_fmt : "null",
                     custom_fmt ? "\"" : "",
                     custom_bytes,
                     MAX_SOUND_BYTES,
                     paplay_ok ? "true" : "false");
    send_json(nc, 200, body, (size_t)n);
}

static void handle_sound_upload(struct mg_connection *nc, struct http_message *hm)
{
    char fmt[16] = "";
    mg_get_http_var(&hm->query_string, "fmt", fmt, sizeof(fmt));
    bool is_ogg = (strcmp(fmt, "ogg") == 0);
    bool is_wav = (strcmp(fmt, "wav") == 0);
    if (!is_ogg && !is_wav) {
        const char *err = "{\"ok\":false,\"msg\":\"fmt must be ogg or wav\"}";
        send_json(nc, 400, err, strlen(err));
        return;
    }
    if (hm->body.len == 0) {
        const char *err = "{\"ok\":false,\"msg\":\"empty payload\"}";
        send_json(nc, 400, err, strlen(err));
        return;
    }
    if (hm->body.len > MAX_SOUND_BYTES) {
        const char *err = "{\"ok\":false,\"msg\":\"sound file exceeds 512 KB limit\"}";
        send_json(nc, 413, err, strlen(err));
        return;
    }

    const unsigned char *p = (const unsigned char *)hm->body.p;
    if (is_ogg) {
        if (hm->body.len < 4 || memcmp(p, "OggS", 4) != 0) {
            const char *err = "{\"ok\":false,\"msg\":\"invalid Ogg header\"}";
            send_json(nc, 415, err, strlen(err));
            return;
        }
    } else {
        if (hm->body.len < 12 || memcmp(p, "RIFF", 4) != 0 || memcmp(p + 8, "WAVE", 4) != 0) {
            const char *err = "{\"ok\":false,\"msg\":\"invalid WAV header\"}";
            send_json(nc, 415, err, strlen(err));
            return;
        }
    }

    mkdir(SOUND_DIR, 0755);
    const char *dst = is_ogg ? CUSTOM_SOUND_OGG : CUSTOM_SOUND_WAV;
    const char *other = is_ogg ? CUSTOM_SOUND_WAV : CUSTOM_SOUND_OGG;
    char tmp[128];
    snprintf(tmp, sizeof(tmp), "%s/.tmp_shutter.%s", SOUND_DIR, fmt);

    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) {
        const char *err = "{\"ok\":false,\"msg\":\"cannot write to SD card /mnt/mmc/nx-ks\"}";
        send_json(nc, 500, err, strlen(err));
        return;
    }
    bool wrote_ok = write_all_sync_close(fd, hm->body.p, hm->body.len);

    if (!wrote_ok || rename(tmp, dst) != 0) {
        unlink(tmp);
        const char *err = "{\"ok\":false,\"msg\":\"write or rename failed\"}";
        send_json(nc, 500, err, strlen(err));
        return;
    }
    /* Remove the opposite format so shutter.ogg never shadows a newly uploaded shutter.wav */
    unlink(other);

    char body[160];
    int n = snprintf(body, sizeof(body),
                     "{\"ok\":true,\"msg\":\"uploaded\",\"custom\":\"%s\",\"custom_bytes\":%lu}",
                     fmt, (unsigned long)hm->body.len);
    send_json(nc, 200, body, (size_t)n);
}

static void handle_sound_test(struct mg_connection *nc)
{
    if (!has_paplay()) {
        send_op_result(nc, false, "paplay not found on camera");
        return;
    }
    const char *sound = active_sound_path(NULL, NULL);
    if (access(sound, R_OK) != 0) {
        send_op_result(nc, false, "sound file unreadable");
        return;
    }
    char *argv[] = { PAPLAY_BIN, (char *)sound, NULL };
    if (!spawn_detached(argv)) {
        send_op_result(nc, false, "failed to launch paplay");
        return;
    }
    send_op_result(nc, true, "playing");
}

static void handle_sound_enable(struct mg_connection *nc)
{
    if (!has_eshutter_binary() && !file_exists(ESHUTTER_ON_SCRIPT)) {
        send_op_result(nc, false, "nx-eshutter-sound not installed");
        return;
    }
    char out_line[128] = "";
    int rc = 0;
    if (file_exists(ESHUTTER_ON_SCRIPT)) {
        char *argv[] = { "/bin/sh", ESHUTTER_ON_SCRIPT, NULL };
        rc = exec_capture(argv, out_line, sizeof(out_line));
    } else {
        if (access(ST_BIN, X_OK) == 0) {
            char *st_argv[] = { ST_BIN, "cap", "capdtm", "setusr", "ADJUSTSHUTTERTYPE", "0x750001", NULL };
            exec_capture(st_argv, NULL, 0);
        }
        find_or_kill_process("nx-eshutter-sound", SIGTERM);
        usleep(100000);
        char *bin_argv[] = { ESHUTTER_BIN, NULL };
        rc = spawn_detached(bin_argv) ? 0 : 1;
    }
    if (rc == 0) {
        mkdir(SOUND_DIR, 0755);
        int fd = open(ESHUTTER_PERSIST, O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd >= 0) {
            (void)write(fd, "1\n", 2);
            close(fd);
        }
    }
    send_op_result(nc, rc == 0, rc == 0 ? "enabled" : (out_line[0] ? out_line : "enable failed"));
}

static void handle_sound_disable(struct mg_connection *nc)
{
    char out_line[128] = "";
    int rc = 0;
    if (file_exists(ESHUTTER_OFF_SCRIPT)) {
        char *argv[] = { "/bin/sh", ESHUTTER_OFF_SCRIPT, NULL };
        rc = exec_capture(argv, out_line, sizeof(out_line));
    } else {
        find_or_kill_process("nx-eshutter-sound", SIGTERM);
        if (access(ST_BIN, X_OK) == 0) {
            char *st_argv[] = { ST_BIN, "cap", "capdtm", "setusr", "ADJUSTSHUTTERTYPE", "0x750000", NULL };
            rc = exec_capture(st_argv, out_line, sizeof(out_line));
        }
    }
    if (rc == 0) {
        unlink(ESHUTTER_PERSIST);
    }
    send_op_result(nc, rc == 0, rc == 0 ? "disabled" : (out_line[0] ? out_line : "disable failed"));
}

void nx_ext_handle_sound(struct mg_connection *nc, struct http_message *hm, struct mg_str *func)
{
    if (mg_vcmp(func, "state") == 0) {
        handle_sound_state(nc);
        return;
    }
    if (!require_post(nc, hm)) return;

    if (mg_vcmp(func, "upload") == 0) {
        handle_sound_upload(nc, hm);
    } else if (mg_vcmp(func, "reset") == 0) {
        unlink(CUSTOM_SOUND_OGG);
        unlink(CUSTOM_SOUND_WAV);
        send_op_result(nc, true, "reset");
    } else if (mg_vcmp(func, "test") == 0) {
        handle_sound_test(nc);
    } else if (mg_vcmp(func, "enable") == 0) {
        handle_sound_enable(nc);
    } else if (mg_vcmp(func, "disable") == 0) {
        handle_sound_disable(nc);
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
    if (!require_post(nc, hm)) return;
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
    bool rtc_synced = false;
    if (rc == 0) {
        static const char *const hw_paths[] = {
            "/sbin/hwclock", "/usr/sbin/hwclock", "/bin/hwclock", "/usr/bin/hwclock"
        };
        for (size_t i = 0; i < sizeof(hw_paths) / sizeof(hw_paths[0]); i++) {
            if (access(hw_paths[i], X_OK) == 0) {
                char *hw_argv[] = { (char *)hw_paths[i], "-w", NULL };
                rtc_synced = (exec_capture(hw_argv, NULL, 0) == 0);
                break;
            }
        }
    }
    struct mbuf out;
    mbuf_init(&out, 160);
    mbuf_append(&out, rc == 0 ? "{\"ok\":true,\"msg\":" : "{\"ok\":false,\"msg\":", rc == 0 ? 17 : 18);
    json_str(&out, rc == 0 ? wall : (out_line[0] ? out_line : "failed"));
    mbuf_append(&out, rtc_synced ? ",\"rtc_synced\":true}" : ",\"rtc_synced\":false}",
                rtc_synced ? 19 : 20);
    send_json(nc, 200, out.buf, out.len);
    mbuf_free(&out);
}
