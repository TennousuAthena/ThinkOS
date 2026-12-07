/* MIT. The stock framework owns its groups and extended-listen schedule. Only
 * take over fields we can read back and restore. Persist an intention BEFORE
 * the first SET, including which supplicant instance it belongs to. */
#define _GNU_SOURCE
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <strings.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>
#include "shared_wfd.h"

struct endpoint { uint64_t device, inode; int64_t sec, nsec; };
struct fields { char display[2], element[17], name[33]; };
struct lease {
    char magic[8];
    struct endpoint instance;
    struct fields original, applied;
};

static int directory_fd = -1;
static const char *socket_path;
static const struct endpoint *expected;
/* A new daemon must reconcile the previous daemon's lease before accepting a
 * new request, even when both requests happen to use the same name/port. */
enum lease_state { INHERITED, APPLYING, ADVERTISED };
static enum lease_state local_state;

static int generation(struct endpoint *out) {
    struct stat st;
    if (lstat(socket_path, &st) || !S_ISSOCK(st.st_mode)) return -1;
    out->device = st.st_dev; out->inode = st.st_ino;
#ifdef __APPLE__
    out->sec = st.st_ctimespec.tv_sec; out->nsec = st.st_ctimespec.tv_nsec;
#else
    out->sec = st.st_ctim.tv_sec; out->nsec = st.st_ctim.tv_nsec;
#endif
    return 0;
}

/* Called after connect and before send, including for each restoration SET. */
int shared_wfd_same_endpoint(void) {
    struct endpoint current;
    return !expected || (!generation(&current) && !memcmp(expected, &current, sizeof(current)));
}

int shared_wfd_open(const char *directory, const char *endpoint) {
    if (directory[0] != '/' || (mkdir(directory, 0700) && errno != EEXIST)) return -1;
    int fd = open(directory, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    struct stat st;
    if (fd < 0) return -1;
    if (fstat(fd, &st) || st.st_uid != getuid() || (st.st_mode & 0077) || flock(fd, LOCK_EX | LOCK_NB)) {
        close(fd); return -1;
    }
    directory_fd = fd; socket_path = endpoint; return 0;
}
void shared_wfd_close(void) { if (directory_fd >= 0) close(directory_fd); }
int shared_wfd_pending(void) {
    struct stat st;
    return directory_fd >= 0 && (!fstatat(directory_fd, "lease", &st, AT_SYMLINK_NOFOLLOW) || errno != ENOENT);
}

int valid_wfd_element(const char *element) {
    size_t n = strnlen(element, 17);
    if (!n) return 1;
    if (n != 16 || strncmp(element, "0006", 4)) return 0;
    for (size_t i = 4; i < n; i++) if (!isxdigit((unsigned char)element[i])) return 0;
    return 1;
}
static int valid_fields(const struct fields *f) {
    return !f->display[1] && (f->display[0] == '0' || f->display[0] == '1') &&
        memchr(f->name, 0, sizeof(f->name)) && valid_name(f->name) &&
        strcmp(f->name, "FAIL") && strcmp(f->name, "UNKNOWN COMMAND") && valid_wfd_element(f->element);
}
static int read_value(const char *command, char *value, size_t capacity) {
    char reply[128];
    int n = wpa_cmd(command, reply, sizeof(reply));
    if (n < 0) return n;
    if ((size_t)n >= capacity || strlen(reply) != (size_t)n) return -3;
    memcpy(value, reply, (size_t)n + 1); return 0;
}
static int read_fields(struct fields *f) {
    int rc = read_value("GET wifi_display", f->display, sizeof(f->display));
    if (!rc) rc = read_value("WFD_SUBELEM_GET 0", f->element, sizeof(f->element));
    if (!rc) rc = read_value("GET device_name", f->name, sizeof(f->name));
    return rc ? rc : valid_fields(f) ? 0 : -3;
}
static int set_value(const char *prefix, const char *value) {
    char command[80];
    int n = snprintf(command, sizeof(command), "%s %s", prefix, value);
    return n >= 0 && (size_t)n < sizeof(command) ? wpa_ok(command) : -3;
}
static int forget(void) {
    local_state = INHERITED;
    return unlinkat(directory_fd, "lease", 0) || fsync(directory_fd) ? -3 : 0;
}

/* Return 1 for a valid record, 0 for no record, negative for an unsafe record. */
static int load(struct lease *record) {
    int fd = openat(directory_fd, "lease", O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return errno == ENOENT ? 0 : -3;
    struct stat st;
    int good = !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_uid == getuid() &&
        !(st.st_mode & 0077) && st.st_size == sizeof(*record) && read(fd, record, sizeof(*record)) == sizeof(*record);
    close(fd);
    return good && !memcmp(record->magic, "TOSWFD1", 8) && valid_fields(&record->original) &&
        valid_fields(&record->applied) && record->applied.display[0] == '1' && record->applied.element[0] ? 1 : -3;
}
static int save(const struct lease *record) {
    unlinkat(directory_fd, "lease.new", 0);
    int fd = openat(directory_fd, "lease.new", O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return -3;
    int bad = write(fd, record, sizeof(*record)) != sizeof(*record) || fsync(fd) ||
        renameat(directory_fd, "lease.new", directory_fd, "lease") || fsync(directory_fd);
    close(fd); return bad ? -3 : 0;
}
static int same_element(const char *a, const char *b) { return !strcasecmp(a,b); }

static int restore_fields(const struct lease *record) {
    struct fields now; int rc = read_fields(&now);
    if (rc) return rc;
    const struct fields *ours = &record->applied, *before = &record->original;
    int owned_ad = same_element(now.element, ours->element);
    /* If an independent producer already announced a different element, its
     * display-enable bit is needed by that advertisement. Leave it alone. */
    int foreign_ad = !owned_ad && !same_element(now.element, before->element);
    if (!strcmp(now.name, ours->name) && strcmp(now.name, before->name))
        rc = set_value("SET device_name", before->name);
    if (!rc && owned_ad && !same_element(now.element, before->element))
        rc = set_value("WFD_SUBELEM_SET 0", before->element);
    if (!rc && !foreign_ad && now.display[0] == '1' && before->display[0] == '0')
        rc = set_value("SET wifi_display", "0");
    return rc;
}
int shared_wfd_restore(void) {
    struct lease record; struct endpoint current;
    int have = load(&record);
    if (have <= 0) return have;
    if (generation(&current)) return -1; /* retry when Wi-Fi returns */
    if (memcmp(&current, &record.instance, sizeof(current))) return forget();
    expected = &record.instance;
    int rc = restore_fields(&record);
    expected = NULL;
    return rc ? rc : forget();
}

int shared_wfd_apply(const char *hex, const char *name) {
    struct lease record = {0}; struct endpoint current; struct fields live = {0};
    if (generation(&current)) return -1;
    int have = load(&record);
    if (have < 0) return have;
    if (have && (local_state == INHERITED || memcmp(&current, &record.instance, sizeof(current)) ||
            strcmp(record.applied.name, name) || !same_element(record.applied.element, hex))) {
        int rc = shared_wfd_restore();
        if (rc) return rc;
        have = 0;
    }
    expected = &current;
    int rc = read_fields(&live);
    if (rc) goto done;
    if (!have) {
        /* The app periodically retries SINK_ON. A live foreign WFD
         * advertisement remains its owner's on every retry. */
        if (live.display[0] == '1' && live.element[0]) { rc = -4; goto done; }
        memcpy(record.magic, "TOSWFD1", 8);
        record.instance = current; record.original = live;
        strcpy(record.applied.display, "1");
        snprintf(record.applied.element, sizeof(record.applied.element), "%s", hex);
        snprintf(record.applied.name, sizeof(record.applied.name), "%s", name);
        if (!valid_fields(&record.applied) || save(&record)) { rc = -3; goto done; }
        local_state = APPLYING;
    } else if ((!same_element(live.element, hex) && (local_state == ADVERTISED || !same_element(live.element, record.original.element))) ||
            (strcmp(live.name, name) && (local_state == ADVERTISED || strcmp(live.name, record.original.name))) ||
            (live.display[0] != '1' && local_state == ADVERTISED)) {
        rc = -4; /* The same supplicant was changed by another owner. */
        goto done;
    }
    if (live.display[0] != '1') rc = set_value("SET wifi_display", "1");
    if (!rc && !same_element(live.element, hex)) rc = set_value("WFD_SUBELEM_SET 0", hex);
    if (!rc && strcmp(live.name, name)) rc = set_value("SET device_name", name);
    if (!rc) local_state = ADVERTISED;
done:
    expected = NULL; return rc;
}
