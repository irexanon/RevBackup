#include "sba_tar_fd.h"
#include "sba_crypto.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <libgen.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

#include "zstd.h"

#define IO_BUF_SIZE (512u * 1024u)
#define TAR_BLOCK_SIZE 512u
#define TAR_TYPE_FILE         '0'
#define TAR_TYPE_FILE_OLD     '\0'
#define TAR_TYPE_SYMLINK      '2'
#define TAR_TYPE_DIR          '5'
#define TAR_TYPE_PAX          'x'
#define TAR_TYPE_GNU_LONGNAME 'L'
#define TAR_TYPE_GNU_LONGLINK 'K'
#define TAR_TYPE_GNU_SPARSE   'S'

static inline void w_be16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)((v >> 8) & 0xFFu);
    p[1] = (uint8_t)(v & 0xFFu);
}
static inline void w_be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)((v >> 24) & 0xFFu);
    p[1] = (uint8_t)((v >> 16) & 0xFFu);
    p[2] = (uint8_t)((v >> 8) & 0xFFu);
    p[3] = (uint8_t)(v & 0xFFu);
}
static inline void w_be64(uint8_t *p, uint64_t v) {
    for (int i = 0; i < 8; i++) p[i] = (uint8_t)((v >> ((7 - i) * 8)) & 0xFFu);
}
static inline uint16_t r_be16(const uint8_t *p) {
    return ((uint16_t)p[0] << 8) | (uint16_t)p[1];
}
static inline uint32_t r_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}
static inline uint64_t r_be64(const uint8_t *p) {
    uint64_t v = 0;
    for (int i = 0; i < 8; i++) v = (v << 8) | (uint64_t)p[i];
    return v;
}

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return (uint64_t)ts.tv_sec * 1000ull + (uint64_t)(ts.tv_nsec / 1000000l);
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void set_err(sba_progress_t *p, int code, const char *msg) {
    if (!p) return;
    atomic_store(&p->error_code, code);
    if (msg) {
        snprintf(p->error_msg, sizeof(p->error_msg), "%s", msg);
    }
}

sba_progress_t *sba_progress_create(void) {
    sba_progress_t *p = (sba_progress_t *)calloc(1, sizeof(sba_progress_t));
    if (!p) return NULL;
    atomic_init(&p->bytes_processed, 0);
    atomic_init(&p->entries_processed, 0);
    atomic_init(&p->warnings, 0);
    atomic_init(&p->done, 0);
    atomic_init(&p->cancelled, 0);
    atomic_init(&p->error_code, 0);
    return p;
}

void sba_progress_destroy(sba_progress_t *p) {
    free(p);
}

void sba_progress_cancel(sba_progress_t *p) {
    if (p) atomic_store(&p->cancelled, 1);
}

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        off += (size_t)n;
    }
    return 0;
}

static int pwrite_all(int fd, const void *buf, size_t len, off_t offset) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = pwrite(fd, p + off, len - off, offset + (off_t)off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        off += (size_t)n;
    }
    return 0;
}

static int pread_all(int fd, void *buf, size_t len, off_t offset) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = pread(fd, p + off, len - off, offset + (off_t)off);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return -1;
        }
        off += (size_t)n;
    }
    return 0;
}

static int random_bytes(uint8_t *dst, size_t len) {
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    size_t off = 0;
    while (off < len) {
        ssize_t n = read(fd, dst + off, len - off);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            close(fd);
            return -1;
        }
        off += (size_t)n;
    }
    close(fd);
    return 0;
}

static int should_exclude_rel(const char *rel, int exclude_cache) {
    if (strcmp(rel, "code_cache") == 0 || strncmp(rel, "code_cache/", 11) == 0) return 1;
    if (strcmp(rel, "lib") == 0 || strncmp(rel, "lib/", 4) == 0) return 1;
    if (exclude_cache && (strcmp(rel, "cache") == 0 || strncmp(rel, "cache/", 6) == 0)) return 1;
    if (strncmp(rel, "shared_prefs/com.google.android.gms.", 36) == 0) return 1;
    /* NOTE: no_backup is intentionally NOT excluded per Swift Backup v5.1.1 spec */
    return 0;
}

static int is_allowed_xattr(const char *name) {
    if (strcmp(name, "security.selinux") == 0) return 1;
    if (strcmp(name, "security.capability") == 0) return 1;
    if (strncmp(name, "user.", 5) == 0) return 1;
    return 0;
}

static int is_cache_rel(const char *rel) {
    return (strcmp(rel, "cache") == 0 || strncmp(rel, "cache/", 6) == 0 ||
            strcmp(rel, "code_cache") == 0 || strncmp(rel, "code_cache/", 11) == 0);
}

static int is_safe_rel_path(const char *rel) {
    if (!rel || rel[0] == '\0' || rel[0] == '/') return 0;
    const char *p = rel;
    while (*p) {
        if (p[0] == '.' && p[1] == '.' && (p[2] == '/' || p[2] == '\0')) return 0;
        const char *slash = strchr(p, '/');
        if (!slash) break;
        p = slash + 1;
    }
    return 1;
}

/* ---- Streaming sink: raw -> optional Zstd -> optional AEGIS-256 chunking -> fd ---- */
typedef struct {
    int out_fd;
    off_t file_offset;
    uint64_t entry_order;
    const char *entry_name;
    size_t entry_name_len;
    uint32_t zstd_level;
    int encrypted;
    uint32_t chunk_size;
    uint8_t key[32];
    uint8_t nonce_seed[16];
    ZSTD_CCtx *cctx;

    uint8_t *chunk_buf;
    size_t chunk_used;
    uint8_t *cipher_buf;
    uint8_t *zstd_out_buf;
    size_t zstd_out_cap;

    uint64_t uncompressed_bytes;
    uint64_t compressed_bytes;
    uint64_t stored_bytes;
    uint64_t total_count;
    uint64_t dir_count;
    uint64_t file_count;
    uint64_t chunk_count;
    sba_progress_t *progress;
    int err;
} entry_writer_t;

static int ew_flush_chunk(entry_writer_t *w, int allow_empty) {
    if (w->err) return w->err;
    if (!w->encrypted) {
        if (w->chunk_used > 0) {
            if (write_all(w->out_fd, w->chunk_buf, w->chunk_used) != 0) {
                w->err = -EIO;
                return w->err;
            }
            w->file_offset += (off_t)w->chunk_used;
            w->compressed_bytes += (uint64_t)w->chunk_used;
            w->stored_bytes += (uint64_t)w->chunk_used;
            w->chunk_used = 0;
        }
        return 0;
    }
    /* Encrypted (sample-exact): raw back-to-back [ciphertext + 16B AEGIS-256 tag], NO 4B length prefix */
    if (w->chunk_used == 0 && !allow_empty) return 0;
    size_t cipher_len = w->chunk_used + SBA_AEGIS_TAG_LEN;
    if (sba_aegis256_seal_chunk(
            w->key, w->nonce_seed, w->entry_order,
            (const uint8_t *)w->entry_name, w->entry_name_len, w->chunk_count,
            w->chunk_buf, w->chunk_used, w->cipher_buf) != 0) {
        w->err = -EFAULT;
        return w->err;
    }
    if (write_all(w->out_fd, w->cipher_buf, cipher_len) != 0) {
        w->err = -EIO;
        return w->err;
    }
    w->file_offset += (off_t)cipher_len;
    w->compressed_bytes += (uint64_t)w->chunk_used;
    w->stored_bytes += (uint64_t)cipher_len;
    w->chunk_count++;
    w->chunk_used = 0;
    return 0;
}

static int ew_push_compressed(entry_writer_t *w, const uint8_t *data, size_t len) {
    size_t off = 0;
    while (off < len) {
        size_t avail = w->chunk_size - w->chunk_used;
        size_t take = (len - off < avail) ? (len - off) : avail;
        memcpy(w->chunk_buf + w->chunk_used, data + off, take);
        w->chunk_used += take;
        off += take;
        if (w->chunk_used == w->chunk_size) {
            if (ew_flush_chunk(w, 0) != 0) return w->err;
        }
    }
    return 0;
}

static int ew_write_plain(entry_writer_t *w, const void *data, size_t len) {
    if (w->err || len == 0) return w->err;
    if (w->progress && atomic_load(&w->progress->cancelled)) {
        w->err = -ECANCELED;
        return w->err;
    }
    w->uncompressed_bytes += (uint64_t)len;
    if (w->progress) {
        atomic_fetch_add(&w->progress->bytes_processed, (long long)len);
    }
    if (w->zstd_level == 0) {
        return ew_push_compressed(w, (const uint8_t *)data, len);
    }
    ZSTD_inBuffer in = { data, len, 0 };
    while (in.pos < in.size) {
        ZSTD_outBuffer out = { w->zstd_out_buf, w->zstd_out_cap, 0 };
        size_t ret = ZSTD_compressStream2(w->cctx, &out, &in, ZSTD_e_continue);
        if (ZSTD_isError(ret)) {
            w->err = -EIO;
            return w->err;
        }
        if (out.pos > 0) {
            if (ew_push_compressed(w, w->zstd_out_buf, out.pos) != 0) return w->err;
        }
    }
    return 0;
}

static int ew_finish(entry_writer_t *w) {
    if (w->err) return w->err;
    if (w->zstd_level > 0) {
        ZSTD_inBuffer in = { NULL, 0, 0 };
        size_t remaining = 1;
        while (remaining > 0) {
            ZSTD_outBuffer out = { w->zstd_out_buf, w->zstd_out_cap, 0 };
            remaining = ZSTD_compressStream2(w->cctx, &out, &in, ZSTD_e_end);
            if (ZSTD_isError(remaining)) {
                w->err = -EIO;
                return w->err;
            }
            if (out.pos > 0) {
                if (ew_push_compressed(w, w->zstd_out_buf, out.pos) != 0) return w->err;
            }
        }
    }
    return ew_flush_chunk(w, w->chunk_count == 0 ? 1 : 0);
}

/* ---- Xattr helpers with retry on ERANGE ---- */
typedef struct {
    char *name;
    uint8_t *val;
    uint32_t val_len;
} xattr_item_t;

static int collect_xattrs_fd(int fd, xattr_item_t **out_items, uint32_t *out_count) {
    *out_items = NULL;
    *out_count = 0;
    ssize_t list_len = 0;
    char *names = NULL;
    for (int attempt = 0; attempt < 4; attempt++) {
        list_len = flistxattr(fd, NULL, 0);
        if (list_len <= 0) return 0;
        names = (char *)malloc((size_t)list_len + 1u);
        if (!names) return -ENOMEM;
        ssize_t got = flistxattr(fd, names, (size_t)list_len);
        if (got >= 0) {
            list_len = got;
            break;
        }
        free(names);
        names = NULL;
        if (errno != ERANGE) return 0;
    }
    if (!names || list_len <= 0) {
        free(names);
        return 0;
    }
    names[list_len] = '\0';

    xattr_item_t *items = NULL;
    uint32_t count = 0;
    const char *cur = names;
    const char *end = names + list_len;
    while (cur < end) {
        size_t nlen = strlen(cur);
        if (nlen > 0 && is_allowed_xattr(cur)) {
            uint8_t *val = NULL;
            ssize_t vlen = -1;
            for (int attempt = 0; attempt < 4; attempt++) {
                vlen = fgetxattr(fd, cur, NULL, 0);
                if (vlen < 0) break;
                val = (uint8_t *)malloc((size_t)vlen + 1u);
                if (!val) { vlen = -1; break; }
                ssize_t got = fgetxattr(fd, cur, val, (size_t)vlen);
                if (got >= 0) {
                    vlen = got;
                    break;
                }
                free(val);
                val = NULL;
                if (errno != ERANGE) break;
            }
            if (vlen >= 0 && (val || vlen == 0)) {
                xattr_item_t *ni = (xattr_item_t *)realloc(items, (count + 1u) * sizeof(xattr_item_t));
                if (!ni) {
                    free(val);
                    break;
                }
                items = ni;
                items[count].name = strdup(cur);
                items[count].val = val;
                items[count].val_len = (uint32_t)vlen;
                count++;
            }
        }
        cur += nlen + 1u;
    }
    free(names);
    *out_items = items;
    *out_count = count;
    return 0;
}

static void free_xattrs(xattr_item_t *items, uint32_t count) {
    if (!items) return;
    for (uint32_t i = 0; i < count; i++) {
        free(items[i].name);
        free(items[i].val);
    }
    free(items);
}

/* ---- Sparse extent helpers (SEEK_DATA / SEEK_HOLE) ---- */
typedef struct {
    uint64_t offset;
    uint64_t length;
} extent_t;

static int collect_extents_fd(int fd, uint64_t file_size, extent_t **out_ext, uint32_t *out_count) {
    *out_ext = NULL;
    *out_count = 0;
    if (file_size == 0) return 0;

#ifdef SEEK_DATA
    extent_t *exts = NULL;
    uint32_t count = 0;
    off_t pos = 0;
    off_t fsz = (off_t)file_size;
    while (pos < fsz) {
        off_t data_off = lseek(fd, pos, SEEK_DATA);
        if (data_off < 0) {
            if (errno == ENXIO) break; /* Trailing hole to EOF */
            /* Filesystem doesn't support SEEK_DATA: fall back to single full extent */
            free(exts);
            exts = (extent_t *)malloc(sizeof(extent_t));
            if (!exts) return -ENOMEM;
            exts[0].offset = 0;
            exts[0].length = file_size;
            *out_ext = exts;
            *out_count = 1;
            lseek(fd, 0, SEEK_SET);
            return 0;
        }
        off_t hole_off = lseek(fd, data_off, SEEK_HOLE);
        if (hole_off < 0 || hole_off > fsz) hole_off = fsz;
        if (hole_off > data_off) {
            extent_t *ne = (extent_t *)realloc(exts, (count + 1u) * sizeof(extent_t));
            if (!ne) {
                free(exts);
                return -ENOMEM;
            }
            exts = ne;
            exts[count].offset = (uint64_t)data_off;
            exts[count].length = (uint64_t)(hole_off - data_off);
            count++;
        }
        pos = hole_off;
    }
    lseek(fd, 0, SEEK_SET);
    *out_ext = exts;
    *out_count = count;
    return 0;
#else
    extent_t *exts = (extent_t *)malloc(sizeof(extent_t));
    if (!exts) return -ENOMEM;
    exts[0].offset = 0;
    exts[0].length = file_size;
    *out_ext = exts;
    *out_count = 1;
    return 0;
#endif
}

/* ---- Real POSIX ustar / PAX / GNU sparse 1.0 tar writer helpers ---- */
typedef struct {
    uint8_t *buf;
    size_t len;
    size_t cap;
} pax_buf_t;

static int pax_reserve(pax_buf_t *pb, size_t need) {
    if (pb->len + need <= pb->cap) return 0;
    size_t ncap = pb->cap ? pb->cap * 2u : 256u;
    while (ncap < pb->len + need) ncap *= 2u;
    uint8_t *nb = (uint8_t *)realloc(pb->buf, ncap);
    if (!nb) return -ENOMEM;
    pb->buf = nb;
    pb->cap = ncap;
    return 0;
}

/* Binary-safe PAX record: "<decimal_len> <key>=<value>\n" */
static int pax_append_kv(pax_buf_t *pb, const char *key, const uint8_t *val, size_t vlen) {
    size_t klen = strlen(key);
    size_t body = 1u + klen + 1u + vlen + 1u;
    size_t total = body + 1u;
    char len_str[32];
    for (;;) {
        int n = snprintf(len_str, sizeof(len_str), "%zu", total);
        if (n < 0) return -EINVAL;
        size_t actual = (size_t)n + body;
        if (actual == total) break;
        total = actual;
    }
    if (pax_reserve(pb, total) != 0) return -ENOMEM;
    size_t nlen = strlen(len_str);
    memcpy(pb->buf + pb->len, len_str, nlen); pb->len += nlen;
    pb->buf[pb->len++] = ' ';
    memcpy(pb->buf + pb->len, key, klen); pb->len += klen;
    pb->buf[pb->len++] = '=';
    if (vlen > 0) {
        memcpy(pb->buf + pb->len, val, vlen); pb->len += vlen;
    }
    pb->buf[pb->len++] = '\n';
    return 0;
}

static int tar_has_non_ascii(const char *s) {
    const uint8_t *p = (const uint8_t *)s;
    while (*p) {
        if (*p >= 0x80u) return 1;
        p++;
    }
    return 0;
}

static void tar_write_octal(uint8_t *dst, size_t len, uint64_t val) {
    char tmp[32];
    snprintf(tmp, sizeof(tmp), "%0*llo", (int)(len - 1u), (unsigned long long)val);
    size_t tlen = strlen(tmp);
    size_t start = (tlen > len - 1u) ? (tlen - (len - 1u)) : 0u;
    memcpy(dst, tmp + start, len - 1u);
    dst[len - 1u] = '\0';
}

static void tar_build_header(
    uint8_t hdr[TAR_BLOCK_SIZE],
    const char *name,
    uint32_t mode,
    uint64_t uid,
    uint64_t gid,
    uint64_t size,
    uint64_t mtime_sec,
    char type_flag,
    const char *link_name
) {
    memset(hdr, 0, TAR_BLOCK_SIZE);
    size_t nlen = strlen(name);
    memcpy(hdr, name, nlen > 100u ? 100u : nlen);
    tar_write_octal(hdr + 100, 8, (uint64_t)(mode & 07777u));
    tar_write_octal(hdr + 108, 8, uid > 07777777ull ? 07777777ull : uid);
    tar_write_octal(hdr + 116, 8, gid > 07777777ull ? 07777777ull : gid);
    tar_write_octal(hdr + 124, 12, size);
    tar_write_octal(hdr + 136, 12, mtime_sec);
    memset(hdr + 148, ' ', 8);
    hdr[156] = (uint8_t)type_flag;
    if (link_name && link_name[0]) {
        size_t llen = strlen(link_name);
        memcpy(hdr + 157, link_name, llen > 100u ? 100u : llen);
    }
    memcpy(hdr + 257, "ustar", 6); /* includes NUL */
    hdr[263] = '0';
    hdr[264] = '0';
    uint32_t sum = 0;
    for (size_t i = 0; i < TAR_BLOCK_SIZE; i++) sum += hdr[i];
    snprintf((char *)(hdr + 148), 7, "%06o", sum);
    hdr[154] = '\0';
    hdr[155] = ' ';
}

static int tar_write_pad(entry_writer_t *w, uint64_t size) {
    size_t rem = (size_t)(size % TAR_BLOCK_SIZE);
    if (rem == 0u) return 0;
    uint8_t zeros[TAR_BLOCK_SIZE];
    memset(zeros, 0, sizeof(zeros));
    return ew_write_plain(w, zeros, TAR_BLOCK_SIZE - rem);
}

static int tar_write_trailer(entry_writer_t *w) {
    uint8_t zeros[TAR_BLOCK_SIZE * 2u];
    memset(zeros, 0, sizeof(zeros));
    return ew_write_plain(w, zeros, sizeof(zeros));
}

static int tar_build_sparse_10_map(const extent_t *exts, uint32_t ext_count, uint8_t **out_buf, size_t *out_len) {
    size_t cap = 64u + ((size_t)ext_count * 48u);
    char *txt = (char *)calloc(1, cap);
    if (!txt) return -ENOMEM;
    size_t pos = (size_t)snprintf(txt, cap, "%u\n", ext_count);
    for (uint32_t i = 0; i < ext_count; i++) {
        pos += (size_t)snprintf(txt + pos, cap - pos, "%llu\n%llu\n",
            (unsigned long long)exts[i].offset, (unsigned long long)exts[i].length);
    }
    size_t padded = ((pos + TAR_BLOCK_SIZE - 1u) / TAR_BLOCK_SIZE) * TAR_BLOCK_SIZE;
    if (padded < TAR_BLOCK_SIZE) padded = TAR_BLOCK_SIZE;
    uint8_t *buf = (uint8_t *)calloc(1, padded);
    if (!buf) { free(txt); return -ENOMEM; }
    memcpy(buf, txt, pos);
    free(txt);
    *out_buf = buf;
    *out_len = padded;
    return 0;
}

static int tar_is_sparse_entry(uint64_t file_size, const extent_t *exts, uint32_t ext_count) {
    if (file_size == 0ull) return 0;
    if (ext_count == 0u) return 1;
    if (ext_count == 1u && exts[0].offset == 0ull && exts[0].length == file_size) return 0;
    return 1;
}

static int tar_write_entry_prefix(
    entry_writer_t *w,
    char type_flag,
    const struct stat *st,
    const char *rel_path,
    const char *link_target,
    const xattr_item_t *xattrs,
    uint32_t xattr_count,
    const extent_t *exts,
    uint32_t ext_count,
    uint64_t *out_stored_size,
    uint8_t **out_sparse_map,
    size_t *out_sparse_map_len
) {
    *out_stored_size = 0;
    *out_sparse_map = NULL;
    *out_sparse_map_len = 0;

    char norm_path[PATH_MAX + 2];
    if (type_flag == TAR_TYPE_DIR) {
        size_t l = strlen(rel_path);
        if (l > 0 && rel_path[l - 1] != '/') snprintf(norm_path, sizeof(norm_path), "%s/", rel_path);
        else snprintf(norm_path, sizeof(norm_path), "%s", rel_path);
    } else {
        snprintf(norm_path, sizeof(norm_path), "%s", rel_path);
    }

    uint64_t fsize = (type_flag == TAR_TYPE_FILE) ? (uint64_t)st->st_size : 0ull;
    int is_sparse = (type_flag == TAR_TYPE_FILE) && tar_is_sparse_entry(fsize, exts, ext_count);
    uint64_t data_sum = 0;
    uint8_t *smap = NULL;
    size_t smap_len = 0;
    if (is_sparse) {
        for (uint32_t i = 0; i < ext_count; i++) data_sum += exts[i].length;
        int rc = tar_build_sparse_10_map(exts, ext_count, &smap, &smap_len);
        if (rc != 0) return rc;
        *out_stored_size = (uint64_t)smap_len + data_sum;
        *out_sparse_map = smap;
        *out_sparse_map_len = smap_len;
    } else if (type_flag == TAR_TYPE_FILE) {
        *out_stored_size = fsize;
    }

    pax_buf_t pax = { NULL, 0, 0 };
    int rc = 0;
    size_t np_len = strlen(norm_path);
    if (!is_sparse && (np_len > 100u || tar_has_non_ascii(norm_path))) {
        rc = pax_append_kv(&pax, "path", (const uint8_t *)norm_path, np_len);
    }
    if (rc == 0 && type_flag == TAR_TYPE_SYMLINK && link_target &&
        (strlen(link_target) > 100u || tar_has_non_ascii(link_target))) {
        rc = pax_append_kv(&pax, "linkpath", (const uint8_t *)link_target, strlen(link_target));
    }
    if (rc == 0 && (uint64_t)st->st_uid > 07777777ull) {
        char num[32]; snprintf(num, sizeof(num), "%llu", (unsigned long long)st->st_uid);
        rc = pax_append_kv(&pax, "uid", (const uint8_t *)num, strlen(num));
    }
    if (rc == 0 && (uint64_t)st->st_gid > 07777777ull) {
        char num[32]; snprintf(num, sizeof(num), "%llu", (unsigned long long)st->st_gid);
        rc = pax_append_kv(&pax, "gid", (const uint8_t *)num, strlen(num));
    }
    if (rc == 0 && (*out_stored_size > 077777777777ull || is_sparse)) {
        char num[32]; snprintf(num, sizeof(num), "%llu", (unsigned long long)*out_stored_size);
        rc = pax_append_kv(&pax, "size", (const uint8_t *)num, strlen(num));
    }
    if (rc == 0 && st->st_mtim.tv_nsec != 0) {
        char mt[48];
        snprintf(mt, sizeof(mt), "%lld.%09ld", (long long)st->st_mtim.tv_sec, (long)st->st_mtim.tv_nsec);
        rc = pax_append_kv(&pax, "mtime", (const uint8_t *)mt, strlen(mt));
    }
    for (uint32_t i = 0; rc == 0 && i < xattr_count; i++) {
        size_t klen = strlen("SCHILY.xattr.") + strlen(xattrs[i].name) + 1u;
        char *key = (char *)malloc(klen);
        if (!key) { rc = -ENOMEM; break; }
        snprintf(key, klen, "SCHILY.xattr.%s", xattrs[i].name);
        rc = pax_append_kv(&pax, key, xattrs[i].val, xattrs[i].val_len);
        free(key);
    }
    if (rc == 0 && is_sparse) {
        char num[32];
        rc = pax_append_kv(&pax, "GNU.sparse.major", (const uint8_t *)"1", 1);
        if (rc == 0) rc = pax_append_kv(&pax, "GNU.sparse.minor", (const uint8_t *)"0", 1);
        if (rc == 0) rc = pax_append_kv(&pax, "GNU.sparse.name", (const uint8_t *)norm_path, np_len);
        if (rc == 0) {
            snprintf(num, sizeof(num), "%llu", (unsigned long long)fsize);
            rc = pax_append_kv(&pax, "GNU.sparse.realsize", (const uint8_t *)num, strlen(num));
        }
    }

    if (rc == 0 && pax.len > 0) {
        const char *slash = strrchr(rel_path, '/');
        const char *base = slash ? slash + 1 : rel_path;
        char pax_name[100];
        snprintf(pax_name, sizeof(pax_name), "PaxHeaders.0/%.80s", base[0] ? base : "entry");
        uint8_t pax_hdr[TAR_BLOCK_SIZE];
        tar_build_header(pax_hdr, pax_name, 0644u, (uint64_t)st->st_uid, (uint64_t)st->st_gid,
            (uint64_t)pax.len, (uint64_t)st->st_mtim.tv_sec, TAR_TYPE_PAX, NULL);
        rc = ew_write_plain(w, pax_hdr, TAR_BLOCK_SIZE);
        if (rc == 0) rc = ew_write_plain(w, pax.buf, pax.len);
        if (rc == 0) rc = tar_write_pad(w, (uint64_t)pax.len);
    }
    free(pax.buf);

    if (rc == 0) {
        uint8_t hdr[TAR_BLOCK_SIZE];
        tar_build_header(hdr, norm_path, (uint32_t)(st->st_mode & 07777u),
            (uint64_t)st->st_uid, (uint64_t)st->st_gid,
            (type_flag == TAR_TYPE_FILE) ? *out_stored_size : 0ull,
            (uint64_t)st->st_mtim.tv_sec, type_flag,
            (type_flag == TAR_TYPE_SYMLINK) ? link_target : NULL);
        rc = ew_write_plain(w, hdr, TAR_BLOCK_SIZE);
    }
    if (rc != 0) {
        free(smap);
        *out_sparse_map = NULL;
        *out_sparse_map_len = 0;
    }
    return rc;
}

static int walk_dir_fd(
    int dir_fd,
    const char *rel_prefix,
    int exclude_cache,
    entry_writer_t *w,
    uint8_t *io_buf
) {
    DIR *dir = fdopendir(dir_fd);
    if (!dir) {
        close(dir_fd);
        if (w->progress) atomic_fetch_add(&w->progress->warnings, 1);
        return 0;
    }
    struct dirent *ent;
    while ((ent = readdir(dir)) != NULL) {
        if (w->progress && atomic_load(&w->progress->cancelled)) {
            closedir(dir);
            return -ECANCELED;
        }
        const char *name = ent->d_name;
        if (strcmp(name, ".") == 0 || strcmp(name, "..") == 0) continue;

        size_t rel_len = strlen(rel_prefix) + (rel_prefix[0] ? 1u : 0u) + strlen(name) + 1u;
        char *rel = (char *)malloc(rel_len);
        if (!rel) {
            closedir(dir);
            return -ENOMEM;
        }
        if (rel_prefix[0]) snprintf(rel, rel_len, "%s/%s", rel_prefix, name);
        else snprintf(rel, rel_len, "%s", name);

        if (should_exclude_rel(rel, exclude_cache)) {
            free(rel);
            continue;
        }

        struct stat st;
        if (fstatat(dir_fd, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
            if (w->progress) atomic_fetch_add(&w->progress->warnings, 1);
            free(rel);
            continue;
        }

        if (S_ISDIR(st.st_mode)) {
            int sub_fd = openat(dir_fd, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (sub_fd < 0) {
                if (w->progress) atomic_fetch_add(&w->progress->warnings, 1);
                free(rel);
                continue;
            }
            xattr_item_t *xattrs = NULL;
            uint32_t xcount = 0;
            collect_xattrs_fd(sub_fd, &xattrs, &xcount);
            uint64_t stored_sz = 0; uint8_t *smap = NULL; size_t smap_len = 0;
            int rc = tar_write_entry_prefix(w, TAR_TYPE_DIR, &st, rel, NULL, xattrs, xcount, NULL, 0,
                &stored_sz, &smap, &smap_len);
            free(smap);
            free_xattrs(xattrs, xcount);
            if (rc != 0) {
                close(sub_fd);
                free(rel);
                closedir(dir);
                return rc;
            }
            w->total_count++;
            w->dir_count++;
            if (w->progress) atomic_fetch_add(&w->progress->entries_processed, 1);
            rc = walk_dir_fd(sub_fd, rel, exclude_cache, w, io_buf);
            free(rel);
            if (rc != 0) {
                closedir(dir);
                return rc;
            }
        } else if (S_ISREG(st.st_mode)) {
            int f_fd = openat(dir_fd, name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
            if (f_fd < 0) {
                if (w->progress) atomic_fetch_add(&w->progress->warnings, 1);
                free(rel);
                continue;
            }
            xattr_item_t *xattrs = NULL;
            uint32_t xcount = 0;
            collect_xattrs_fd(f_fd, &xattrs, &xcount);
            extent_t *exts = NULL;
            uint32_t ext_count = 0;
            collect_extents_fd(f_fd, (uint64_t)st.st_size, &exts, &ext_count);

            uint64_t stored_sz = 0; uint8_t *smap = NULL; size_t smap_len = 0;
            int rc = tar_write_entry_prefix(w, TAR_TYPE_FILE, &st, rel, NULL, xattrs, xcount, exts, ext_count,
                &stored_sz, &smap, &smap_len);
            free_xattrs(xattrs, xcount);
            if (rc == 0 && smap && smap_len > 0) {
                rc = ew_write_plain(w, smap, smap_len);
            }
            free(smap);
            if (rc == 0) {
                for (uint32_t i = 0; i < ext_count && rc == 0; i++) {
                    if (lseek(f_fd, (off_t)exts[i].offset, SEEK_SET) < 0) {
                        rc = -EIO;
                        break;
                    }
                    uint64_t rem = exts[i].length;
                    while (rem > 0) {
                        size_t want = (rem > IO_BUF_SIZE) ? IO_BUF_SIZE : (size_t)rem;
                        ssize_t nr = read(f_fd, io_buf, want);
                        if (nr < 0) {
                            if (errno == EINTR) continue;
                            rc = -EIO;
                            break;
                        }
                        if (nr == 0) break;
                        rc = ew_write_plain(w, io_buf, (size_t)nr);
                        if (rc != 0) break;
                        rem -= (uint64_t)nr;
                    }
                }
            }
            if (rc == 0) rc = tar_write_pad(w, stored_sz);
            free(exts);
            close(f_fd);
            free(rel);
            if (rc != 0) {
                closedir(dir);
                return rc;
            }
            w->total_count++;
            w->file_count++;
            if (w->progress) atomic_fetch_add(&w->progress->entries_processed, 1);
        } else if (S_ISLNK(st.st_mode)) {
            char target[PATH_MAX];
            ssize_t tlen = readlinkat(dir_fd, name, target, sizeof(target) - 1u);
            if (tlen < 0) {
                if (w->progress) atomic_fetch_add(&w->progress->warnings, 1);
                free(rel);
                continue;
            }
            target[tlen] = '\0';
            uint64_t stored_sz = 0; uint8_t *smap = NULL; size_t smap_len = 0;
            int rc = tar_write_entry_prefix(w, TAR_TYPE_SYMLINK, &st, rel, target, NULL, 0, NULL, 0,
                &stored_sz, &smap, &smap_len);
            free(smap);
            free(rel);
            if (rc != 0) {
                closedir(dir);
                return rc;
            }
            w->total_count++;
            if (w->progress) atomic_fetch_add(&w->progress->entries_processed, 1);
        } else {
            /* Unsupported special file (FIFO, socket, device) — skip with warning */
            if (w->progress) atomic_fetch_add(&w->progress->warnings, 1);
            free(rel);
        }
    }
    closedir(dir);
    return 0;
}

typedef struct {
    uint64_t entry_offset;
    uint64_t data_offset;
    uint64_t stored_size;
    uint64_t compressed_size;
    uint64_t uncompressed_size;
    uint32_t entry_flags;
    uint64_t total_count;
    uint64_t dir_count;
    uint64_t file_count;
    char *name;
} idx_entry_t;

int sba_pack_trees_to_fd(
    int out_fd,
    const char **source_dirs,
    const char **entry_names,
    int root_count,
    int exclude_cache,
    int zstd_level,
    int enc_method,
    const char *passphrase,
    uint32_t argon2_iters,
    uint32_t argon2_mem_kib,
    uint32_t argon2_par,
    uint32_t chunk_size,
    const char *archive_meta_json,
    sba_progress_t *progress
) {
    sba_crypto_init();
    if (out_fd < 0 || !source_dirs || !entry_names || root_count <= 0) {
        set_err(progress, -EINVAL, "Invalid pack arguments");
        if (progress) atomic_store(&progress->done, 1);
        return -EINVAL;
    }
    int use_enc = (enc_method == (int)SBA_ENC_AEGIS256 && passphrase && passphrase[0] != '\0');
    int use_comp = (zstd_level > 0);
    if (zstd_level < 0) zstd_level = 0;
    if (zstd_level > 22) zstd_level = 22;
    if (chunk_size < SBA_MIN_CHUNK_SIZE || chunk_size > SBA_MAX_CHUNK_SIZE) {
        chunk_size = SBA_DEFAULT_CHUNK_SIZE;
    }
    if (argon2_iters < 1u || argon2_iters > 100u) argon2_iters = 3u;
    if (argon2_mem_kib < 16384u || argon2_mem_kib > 65536u) argon2_mem_kib = 16384u;
    if (argon2_par < 1u || argon2_par > 8u) argon2_par = 1u;

    const char *meta_str = archive_meta_json ? archive_meta_json : "{}";
    size_t meta_len = strlen(meta_str);
    if (meta_len > SBA_MAX_ARCHIVE_META) {
        set_err(progress, -EINVAL, "Archive metadata exceeds 1 MiB limit");
        if (progress) atomic_store(&progress->done, 1);
        return -EINVAL;
    }

    uint8_t salt[SBA_SALT_LEN] = {0};
    uint8_t nonce_seed[SBA_NONCE_SEED_LEN] = {0};
    uint8_t master_key[32] = {0};
    uint8_t key_check_full[32] = {0};

    if (use_enc) {
        if (random_bytes(salt, sizeof(salt)) != 0 || random_bytes(nonce_seed, sizeof(nonce_seed)) != 0) {
            set_err(progress, -EIO, "Failed to generate random salt/nonce");
            if (progress) atomic_store(&progress->done, 1);
            return -EIO;
        }
        int krc = sba_argon2id_derive(
            passphrase, strlen(passphrase), salt,
            argon2_iters, argon2_mem_kib, argon2_par,
            master_key, sizeof(master_key)
        );
        if (krc != 0) {
            set_err(progress, krc, "Argon2id key derivation failed");
            if (progress) atomic_store(&progress->done, 1);
            return krc;
        }
        sba_compute_key_check(master_key, sizeof(master_key), salt, nonce_seed, key_check_full);
    }

    uint64_t created_ms = now_ms();
    uint32_t hdr_flags = (use_comp ? SBA_FLAG_COMPRESSED : 0u) | (use_enc ? SBA_FLAG_ENCRYPTED : 0u);
    uint16_t mem_mib = use_enc ? (uint16_t)(argon2_mem_kib / 1024u) : 0u;

    uint8_t file_hdr[SBA_HEADER_SIZE_V2];
    memset(file_hdr, 0, sizeof(file_hdr));
    memcpy(file_hdr, SBA_MAGIC_FILE, 4);
    w_be16(file_hdr + 4, 2u);
    w_be16(file_hdr + 6, SBA_HEADER_SIZE_V2);
    w_be32(file_hdr + 8, hdr_flags);
    w_be64(file_hdr + 12, created_ms);
    w_be16(file_hdr + 20, use_comp ? (uint16_t)SBA_COMP_ZSTD : (uint16_t)SBA_COMP_NONE);
    w_be16(file_hdr + 22, (uint16_t)zstd_level);
    w_be16(file_hdr + 24, use_enc ? (uint16_t)SBA_ENC_AEGIS256 : (uint16_t)SBA_ENC_NONE);
    w_be16(file_hdr + 26, use_enc ? (uint16_t)SBA_KDF_ARGON2ID : (uint16_t)SBA_KDF_NONE);
    w_be16(file_hdr + 28, use_enc ? (uint16_t)argon2_iters : 0u);
    w_be16(file_hdr + 30, mem_mib);
    w_be16(file_hdr + 32, use_enc ? (uint16_t)SBA_SALT_LEN : 0u);
    w_be16(file_hdr + 34, use_enc ? (uint16_t)SBA_NONCE_SEED_LEN : 0u);
    memcpy(file_hdr + 36, salt, SBA_SALT_LEN);
    memcpy(file_hdr + 52, nonce_seed, SBA_NONCE_SEED_LEN);
    memcpy(file_hdr + 68, key_check_full, SBA_KEY_CHECK_LEN);
    w_be64(file_hdr + 84, (uint64_t)chunk_size);
    w_be32(file_hdr + 92, use_enc ? argon2_mem_kib : 0u);
    w_be16(file_hdr + 96, use_enc ? (uint16_t)argon2_par : 0u);
    w_be16(file_hdr + 98, use_enc ? 1u : 0u);
    w_be16(file_hdr + 100, use_enc ? 32u : 0u);
    w_be16(file_hdr + 102, 1u); /* indexMacFlag */
    /* offset 104..135: indexMac placeholder, filled after index is written */

    if (lseek(out_fd, 0, SEEK_SET) < 0 || write_all(out_fd, file_hdr, sizeof(file_hdr)) != 0) {
        set_err(progress, -EIO, "Failed to write SBA1 header");
        if (progress) atomic_store(&progress->done, 1);
        return -EIO;
    }

    off_t cur_off = (off_t)SBA_HEADER_SIZE_V2;
    uint8_t *io_buf = (uint8_t *)malloc(IO_BUF_SIZE);
    uint8_t *chunk_buf = (uint8_t *)malloc(chunk_size);
    uint8_t *cipher_buf = use_enc ? (uint8_t *)malloc(chunk_size + SBA_AEGIS_TAG_LEN) : NULL;
    size_t zstd_out_cap = ZSTD_CStreamOutSize();
    uint8_t *zstd_out_buf = use_comp ? (uint8_t *)malloc(zstd_out_cap) : NULL;
    ZSTD_CCtx *cctx = use_comp ? ZSTD_createCCtx() : NULL;
    idx_entry_t *entries = (idx_entry_t *)calloc((size_t)root_count, sizeof(idx_entry_t));
    int written_entries = 0;
    int rc = 0;

    if (!io_buf || !chunk_buf || (use_enc && !cipher_buf) || (use_comp && (!zstd_out_buf || !cctx)) || !entries) {
        rc = -ENOMEM;
        set_err(progress, rc, "Out of memory");
        goto cleanup;
    }

    if (cctx) {
        ZSTD_CCtx_setParameter(cctx, ZSTD_c_compressionLevel, zstd_level);
        /* Multi-threaded compression (up to 4 workers on device) */
        long cpus = sysconf(_SC_NPROCESSORS_ONLN);
        int workers = (cpus >= 4) ? 4 : ((cpus >= 2) ? 2 : 1);
        if (workers > 1) {
            ZSTD_CCtx_setParameter(cctx, ZSTD_c_nbWorkers, workers);
        }
    }

    for (int r = 0; r < root_count; r++) {
        if (!source_dirs[r] || !entry_names[r] || source_dirs[r][0] == '\0') continue;
        int root_fd = open(source_dirs[r], O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (root_fd < 0) {
            if (progress) atomic_fetch_add(&progress->warnings, 1);
            continue;
        }
        off_t entry_off = cur_off;
        size_t ename_len = strlen(entry_names[r]);
        if (ename_len > 0xFFFFu) ename_len = 0xFFFFu;
        uint16_t e_flags = (uint16_t)(
            (use_comp ? SBA_ENTRY_FLAG_COMPRESSED : 0u) |
            (use_enc ? SBA_ENTRY_FLAG_ENCRYPTED : 0u) |
            SBA_ENTRY_FLAG_TAR |
            SBA_ENTRY_FLAG_CHUNKED
        );
        uint8_t ehdr[SBA_ENTRY_HDR_SIZE];
        memset(ehdr, 0, sizeof(ehdr));
        memcpy(ehdr, SBA_MAGIC_ENTRY, 4);
        w_be16(ehdr + 4, SBA_ENTRY_HDR_SIZE);
        w_be32(ehdr + 6, 0u);
        w_be16(ehdr + 10, e_flags);
        w_be16(ehdr + 12, (uint16_t)ename_len);
        if (write_all(out_fd, ehdr, sizeof(ehdr)) != 0 ||
            write_all(out_fd, entry_names[r], ename_len) != 0) {
            close(root_fd);
            rc = -EIO;
            set_err(progress, rc, "Failed to write entry header");
            goto cleanup;
        }
        off_t data_off = entry_off + (off_t)(SBA_ENTRY_HDR_SIZE + ename_len);
        cur_off = data_off;

        if (cctx) ZSTD_CCtx_reset(cctx, ZSTD_reset_session_only);

        entry_writer_t ew;
        memset(&ew, 0, sizeof(ew));
        ew.out_fd = out_fd;
        ew.file_offset = cur_off;
        ew.entry_order = (uint64_t)written_entries;
        ew.entry_name = entry_names[r];
        ew.entry_name_len = ename_len;
        ew.zstd_level = (uint32_t)zstd_level;
        ew.encrypted = use_enc;
        ew.chunk_size = chunk_size;
        memcpy(ew.key, master_key, 32);
        memcpy(ew.nonce_seed, nonce_seed, 16);
        ew.cctx = cctx;
        ew.chunk_buf = chunk_buf;
        ew.cipher_buf = cipher_buf;
        ew.zstd_out_buf = zstd_out_buf;
        ew.zstd_out_cap = zstd_out_cap;
        ew.progress = progress;

        rc = walk_dir_fd(root_fd, "", exclude_cache, &ew, io_buf);
        if (rc == 0) rc = tar_write_trailer(&ew);
        if (rc == 0) rc = ew_finish(&ew);
        if (rc != 0) {
            set_err(progress, rc, rc == -ECANCELED ? "Cancelled" : "Failed packing directory tree");
            goto cleanup;
        }
        cur_off = ew.file_offset;

        idx_entry_t *ie = &entries[written_entries];
        ie->entry_offset = (uint64_t)entry_off;
        ie->data_offset = (uint64_t)data_off;
        ie->stored_size = ew.stored_bytes;
        ie->compressed_size = ew.compressed_bytes;
        ie->uncompressed_size = ew.uncompressed_bytes;
        ie->entry_flags = e_flags;
        ie->total_count = ew.total_count;
        ie->dir_count = ew.dir_count;
        ie->file_count = ew.file_count;
        ie->name = strndup(entry_names[r], ename_len);
        written_entries++;
    }

    /* Serialize SAI1 index (16B header + JSON + per-entry 108B record + inline UTF-8 name, BIG-ENDIAN) */
    size_t names_total = 0;
    for (int i = 0; i < written_entries; i++) names_total += strlen(entries[i].name);
    size_t idx_size = SBA_INDEX_HDR_SIZE + meta_len + ((size_t)written_entries * SBA_INDEX_REC_V2) + names_total;
    uint8_t *idx_buf = (uint8_t *)calloc(1, idx_size);
    if (!idx_buf) {
        rc = -ENOMEM;
        set_err(progress, rc, "Out of memory allocating index");
        goto cleanup;
    }
    memcpy(idx_buf, SBA_MAGIC_INDEX, 4);
    w_be16(idx_buf + 4, SBA_INDEX_HDR_SIZE);
    w_be16(idx_buf + 6, 2u);
    w_be32(idx_buf + 8, (uint32_t)written_entries);
    w_be32(idx_buf + 12, (uint32_t)meta_len);
    size_t p = SBA_INDEX_HDR_SIZE;
    if (meta_len > 0) {
        memcpy(idx_buf + p, meta_str, meta_len);
        p += meta_len;
    }
    for (int i = 0; i < written_entries; i++) {
        idx_entry_t *ie = &entries[i];
        uint32_t nlen = (uint32_t)strlen(ie->name);
        w_be64(idx_buf + p + 0, ie->entry_offset);
        w_be64(idx_buf + p + 8, ie->data_offset);
        w_be64(idx_buf + p + 16, ie->stored_size);
        w_be64(idx_buf + p + 24, ie->compressed_size);
        w_be64(idx_buf + p + 32, ie->uncompressed_size);
        w_be32(idx_buf + p + 40, ie->entry_flags);
        w_be16(idx_buf + p + 44, (uint16_t)nlen);
        w_be16(idx_buf + p + 46, 0u);
        /* p+48..p+79: 32 zero bytes; p+80..p+83: reserved 0 */
        w_be64(idx_buf + p + 84, ie->total_count);
        w_be64(idx_buf + p + 92, ie->dir_count);
        w_be64(idx_buf + p + 100, ie->file_count);
        p += SBA_INDEX_REC_V2;
        memcpy(idx_buf + p, ie->name, nlen);
        p += nlen;
    }

    off_t index_offset = cur_off;
    if (write_all(out_fd, idx_buf, idx_size) != 0) {
        free(idx_buf);
        rc = -EIO;
        set_err(progress, rc, "Failed to write SAI1 index");
        goto cleanup;
    }
    cur_off += (off_t)idx_size;

    uint32_t idx_crc = sba_crc32(idx_buf, idx_size);
    uint8_t idx_mac[SBA_INDEX_MAC_LEN];
    sba_compute_index_mac(
        master_key, sizeof(master_key), use_enc, salt, nonce_seed,
        file_hdr, (uint64_t)index_offset, (uint64_t)idx_size, idx_crc,
        idx_buf, idx_size, idx_mac
    );
    free(idx_buf);

    /* Write SAF1 footer (32 bytes BE: indexCrc32 at 24..27, footerCrc32 over 0..27 at 28..31) */
    uint8_t footer[SBA_FOOTER_SIZE];
    memcpy(footer, SBA_MAGIC_FOOTER, 4);
    w_be16(footer + 4, SBA_FOOTER_SIZE);
    w_be16(footer + 6, 2u);
    w_be64(footer + 8, (uint64_t)index_offset);
    w_be64(footer + 16, (uint64_t)idx_size);
    w_be32(footer + 24, idx_crc);
    w_be32(footer + 28, sba_crc32(footer, 28));
    if (write_all(out_fd, footer, sizeof(footer)) != 0) {
        rc = -EIO;
        set_err(progress, rc, "Failed to write SAF1 footer");
        goto cleanup;
    }

    /* Patch indexMac at offset 104 in SBA1 v2 header */
    memcpy(file_hdr + SBA_INDEX_MAC_OFFSET_V2, idx_mac, SBA_INDEX_MAC_LEN);
    if (pwrite_all(out_fd, file_hdr + SBA_INDEX_MAC_OFFSET_V2, SBA_INDEX_MAC_LEN, (off_t)SBA_INDEX_MAC_OFFSET_V2) != 0) {
        rc = -EIO;
        set_err(progress, rc, "Failed to patch index MAC");
        goto cleanup;
    }
    if (written_entries > 0) {
        (void)fsync(out_fd);
    }

cleanup:
    memset(master_key, 0, sizeof(master_key));
    if (entries) {
        for (int i = 0; i < written_entries; i++) free(entries[i].name);
        free(entries);
    }
    if (cctx) ZSTD_freeCCtx(cctx);
    free(zstd_out_buf);
    free(cipher_buf);
    free(chunk_buf);
    free(io_buf);
    if (progress) atomic_store(&progress->done, 1);
    return rc;
}

/* ---- Entry streaming reader (fd -> AEGIS-256 open -> Zstd decompress -> plain bytes) ---- */
typedef struct {
    int in_fd;
    off_t cur_off;
    off_t end_off;
    uint64_t entry_order;
    const char *entry_name;
    size_t entry_name_len;
    int encrypted;
    int compressed;
    uint32_t expected_chunks;
    uint32_t chunks_read;
    uint64_t rem_compressed;
    uint32_t chunk_size;
    uint8_t key[32];
    uint8_t nonce_seed[16];
    ZSTD_DCtx *dctx;

    uint8_t *cipher_buf;
    size_t cipher_cap;
    uint8_t *dec_buf;
    size_t dec_pos;
    size_t dec_len;

    uint8_t *plain_buf;
    size_t plain_pos;
    size_t plain_len;
    size_t plain_cap;
    sba_progress_t *progress;
    int err;
} entry_reader_t;

static int er_refill_dec(entry_reader_t *r) {
    if (r->cur_off >= r->end_off) return 0;
    if (!r->encrypted) {
        off_t rem = r->end_off - r->cur_off;
        size_t take = ((size_t)rem > r->cipher_cap) ? r->cipher_cap : (size_t)rem;
        if (pread_all(r->in_fd, r->dec_buf, take, r->cur_off) != 0) {
            r->err = -EIO;
            return -1;
        }
        r->cur_off += (off_t)take;
        r->dec_pos = 0;
        r->dec_len = take;
        return 1;
    }
    if (r->chunks_read >= r->expected_chunks) {
        r->err = -EBADMSG;
        return -1;
    }
    uint64_t plain_len64 = (r->rem_compressed < (uint64_t)r->chunk_size) ? r->rem_compressed : (uint64_t)r->chunk_size;
    uint32_t clen = (uint32_t)plain_len64 + SBA_AEGIS_TAG_LEN;
    if (clen > r->cipher_cap || r->cur_off + (off_t)clen > r->end_off) {
        r->err = -EBADMSG;
        return -1;
    }
    if (pread_all(r->in_fd, r->cipher_buf, clen, r->cur_off) != 0) {
        r->err = -EIO;
        return -1;
    }
    r->cur_off += (off_t)clen;
    r->rem_compressed -= plain_len64;
    if (sba_aegis256_open_chunk(
            r->key, r->nonce_seed, r->entry_order,
            (const uint8_t *)r->entry_name, r->entry_name_len, (uint64_t)r->chunks_read,
            r->cipher_buf, clen, r->dec_buf) != 0) {
        r->err = -EACCES;
        return -1;
    }
    r->chunks_read++;
    r->dec_pos = 0;
    r->dec_len = (size_t)plain_len64;
    return 1;
}

static int er_read_plain(entry_reader_t *r, void *out, size_t len) {
    uint8_t *dst = (uint8_t *)out;
    size_t got = 0;
    while (got < len) {
        if (r->progress && atomic_load(&r->progress->cancelled)) {
            r->err = -ECANCELED;
            return r->err;
        }
        if (r->plain_pos < r->plain_len) {
            size_t take = (len - got < r->plain_len - r->plain_pos) ? (len - got) : (r->plain_len - r->plain_pos);
            memcpy(dst + got, r->plain_buf + r->plain_pos, take);
            r->plain_pos += take;
            got += take;
            continue;
        }
        if (r->dec_pos >= r->dec_len) {
            int rf = er_refill_dec(r);
            if (rf < 0) return r->err;
            if (rf == 0) {
                if (r->encrypted && r->chunks_read != r->expected_chunks) {
                    r->err = -EBADMSG;
                    return r->err;
                }
                return -EPIPE;
            }
        }
        if (!r->compressed) {
            size_t avail = r->dec_len - r->dec_pos;
            size_t take = (len - got < avail) ? (len - got) : avail;
            memcpy(dst + got, r->dec_buf + r->dec_pos, take);
            r->dec_pos += take;
            got += take;
        } else {
            ZSTD_inBuffer zin = { r->dec_buf + r->dec_pos, r->dec_len - r->dec_pos, 0 };
            ZSTD_outBuffer zout = { r->plain_buf, r->plain_cap, 0 };
            size_t ret = ZSTD_decompressStream(r->dctx, &zout, &zin);
            if (ZSTD_isError(ret)) {
                r->err = -EBADMSG;
                return r->err;
            }
            r->dec_pos += zin.pos;
            r->plain_pos = 0;
            r->plain_len = zout.pos;
        }
    }
    if (r->progress) atomic_fetch_add(&r->progress->bytes_processed, (long long)len);
    return 0;
}

static int ensure_dirs_open_at(int root_fd, const char *rel_dir, uid_t uid, gid_t gid, gid_t cache_gid, int keep_final_fd) {
    char *copy = strdup(rel_dir);
    if (!copy) return -ENOMEM;
    int cur_fd = dup(root_fd);
    if (cur_fd < 0) { free(copy); return -errno; }
    char *save = NULL;
    char *tok = strtok_r(copy, "/", &save);
    while (tok) {
        if (mkdirat(cur_fd, tok, 0755) != 0 && errno != EEXIST) {
            int err = -errno;
            close(cur_fd);
            free(copy);
            return err;
        }
        int next_fd = openat(cur_fd, tok, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        close(cur_fd);
        if (next_fd < 0) {
            int err = -errno;
            free(copy);
            return err;
        }
        if (uid != (uid_t)-1 && gid != (gid_t)-1) {
            gid_t g = (cache_gid != (gid_t)-1 && (strcmp(tok, "cache") == 0 || strcmp(tok, "code_cache") == 0)) ? cache_gid : gid;
            fchown(next_fd, uid, g);
        }
        cur_fd = next_fd;
        tok = strtok_r(NULL, "/", &save);
    }
    free(copy);
    if (keep_final_fd) return cur_fd;
    close(cur_fd);
    return 0;
}

static int ensure_dirs_at(int root_fd, const char *rel_dir, uid_t uid, gid_t gid, gid_t cache_gid) {
    return ensure_dirs_open_at(root_fd, rel_dir, uid, gid, cache_gid, 0);
}

static int open_parent_dir_fd(int root_fd, const char *rel_path, char *out_base, size_t base_cap, uid_t uid, gid_t gid, gid_t cache_gid) {
    const char *slash = strrchr(rel_path, '/');
    if (!slash) {
        snprintf(out_base, base_cap, "%s", rel_path);
        return dup(root_fd);
    }
    size_t dlen = (size_t)(slash - rel_path);
    char *dpath = (char *)malloc(dlen + 1u);
    if (!dpath) return -ENOMEM;
    memcpy(dpath, rel_path, dlen);
    dpath[dlen] = '\0';
    snprintf(out_base, base_cap, "%s", slash + 1);
    int pfd = ensure_dirs_open_at(root_fd, dpath, uid, gid, cache_gid, 1);
    free(dpath);
    return pfd;
}

static int is_safe_symlink_target(const char *rel_path, const char *link_target, const char *target_root) {
    if (!rel_path || !link_target || link_target[0] == '\0') return 0;
    const char *check_rel = NULL;
    int depth = 0;
    if (link_target[0] == '/') {
        if (!target_root || target_root[0] != '/') return 0;
        size_t rlen = strlen(target_root);
        while (rlen > 1 && target_root[rlen - 1] == '/') rlen--;
        if (strncmp(link_target, target_root, rlen) != 0) return 0;
        if (link_target[rlen] != '/' && link_target[rlen] != '\0') return 0;
        check_rel = (link_target[rlen] == '/') ? (link_target + rlen + 1) : "";
        depth = 0;
    } else {
        /* Count parent directory depth of rel_path */
        for (const char *p = rel_path; *p; ) {
            const char *sl = strchr(p, '/');
            if (!sl) break;
            if (sl > p && !(sl - p == 1 && p[0] == '.')) depth++;
            p = sl + 1;
        }
        check_rel = link_target;
    }
    const char *p = check_rel;
    while (*p) {
        while (*p == '/') p++;
        if (*p == '\0') break;
        const char *end = strchr(p, '/');
        size_t slen = end ? (size_t)(end - p) : strlen(p);
        if (slen == 1 && p[0] == '.') {
            /* stay */
        } else if (slen == 2 && p[0] == '.' && p[1] == '.') {
            depth--;
            if (depth < 0) return 0;
        } else {
            depth++;
        }
        if (!end) break;
        p = end + 1;
    }
    return 1;
}

/* ---- Real POSIX ustar / PAX / GNU long name / GNU sparse tar reader helpers ---- */
static uint64_t tar_parse_octal(const uint8_t *src, size_t len) {
    if (len > 0 && (src[0] & 0x80u) != 0) {
        uint64_t v = 0;
        for (size_t i = 1; i < len; i++) v = (v << 8) | src[i];
        return v;
    }
    size_t s = 0, e = len;
    while (s < e && (src[s] == ' ' || src[s] == '\0')) s++;
    while (e > s && (src[e - 1] == ' ' || src[e - 1] == '\0')) e--;
    uint64_t v = 0;
    for (size_t i = s; i < e; i++) {
        if (src[i] < '0' || src[i] > '7') break;
        v = (v << 3) | (uint64_t)(src[i] - '0');
    }
    return v;
}

static int tar_is_zero_block(const uint8_t blk[TAR_BLOCK_SIZE]) {
    for (size_t i = 0; i < TAR_BLOCK_SIZE; i++) if (blk[i] != 0) return 0;
    return 1;
}

static int tar_verify_checksum(const uint8_t hdr[TAR_BLOCK_SIZE]) {
    uint64_t expected = tar_parse_octal(hdr + 148, 8);
    uint64_t sum = 0;
    for (size_t i = 0; i < TAR_BLOCK_SIZE; i++) {
        sum += (i >= 148u && i < 156u) ? (uint64_t)' ' : (uint64_t)hdr[i];
    }
    return sum == expected;
}

static int tar_skip_bytes(entry_reader_t *er, uint64_t count, uint8_t *io_buf) {
    while (count > 0) {
        size_t take = (count > IO_BUF_SIZE) ? IO_BUF_SIZE : (size_t)count;
        int rc = er_read_plain(er, io_buf, take);
        if (rc != 0) return rc;
        count -= (uint64_t)take;
    }
    return 0;
}

static int tar_skip_pad(entry_reader_t *er, uint64_t size, uint8_t *io_buf) {
    size_t rem = (size_t)(size % TAR_BLOCK_SIZE);
    if (rem == 0u) return 0;
    return tar_skip_bytes(er, (uint64_t)(TAR_BLOCK_SIZE - rem), io_buf);
}

typedef struct {
    char *path;
    char *linkpath;
    char *sparse_name;
    char *sparse_map_01;
    int has_uid; uint64_t uid;
    int has_gid; uint64_t gid;
    int has_size; uint64_t size;
    int has_mtime; int64_t mtime_sec; int32_t mtime_nsec;
    int sparse_major;
    int sparse_minor;
    int has_sparse_realsize; uint64_t sparse_realsize;
    xattr_item_t *xattrs;
    uint32_t xattr_count;
} pax_state_t;

static void pax_state_reset(pax_state_t *ps) {
    free(ps->path);
    free(ps->linkpath);
    free(ps->sparse_name);
    free(ps->sparse_map_01);
    free_xattrs(ps->xattrs, ps->xattr_count);
    memset(ps, 0, sizeof(*ps));
}

static char *dup_bytes_cstr(const uint8_t *p, size_t len) {
    char *s = (char *)malloc(len + 1u);
    if (!s) return NULL;
    if (len > 0) memcpy(s, p, len);
    s[len] = '\0';
    return s;
}

static void pax_parse_records(const uint8_t *buf, size_t len, pax_state_t *ps) {
    size_t pos = 0;
    while (pos < len) {
        size_t sp = pos;
        while (sp < len && buf[sp] != ' ') sp++;
        if (sp >= len) break;
        char num_buf[32];
        size_t nlen = sp - pos;
        if (nlen == 0 || nlen >= sizeof(num_buf)) break;
        memcpy(num_buf, buf + pos, nlen);
        num_buf[nlen] = '\0';
        size_t rec_len = (size_t)strtoull(num_buf, NULL, 10);
        if (rec_len == 0 || pos + rec_len > len) break;
        size_t rec_end = pos + rec_len;
        size_t eq = sp + 1u;
        while (eq < rec_end && buf[eq] != '=') eq++;
        if (eq < rec_end) {
            char *key = dup_bytes_cstr(buf + sp + 1u, eq - (sp + 1u));
            const uint8_t *vp = buf + eq + 1u;
            size_t vlen = rec_end - (eq + 1u);
            if (vlen > 0 && vp[vlen - 1u] == '\n') vlen--;
            if (key) {
                if (strcmp(key, "path") == 0) {
                    free(ps->path); ps->path = dup_bytes_cstr(vp, vlen);
                } else if (strcmp(key, "linkpath") == 0) {
                    free(ps->linkpath); ps->linkpath = dup_bytes_cstr(vp, vlen);
                } else if (strcmp(key, "uid") == 0) {
                    char *s = dup_bytes_cstr(vp, vlen);
                    if (s) { ps->has_uid = 1; ps->uid = strtoull(s, NULL, 10); free(s); }
                } else if (strcmp(key, "gid") == 0) {
                    char *s = dup_bytes_cstr(vp, vlen);
                    if (s) { ps->has_gid = 1; ps->gid = strtoull(s, NULL, 10); free(s); }
                } else if (strcmp(key, "size") == 0) {
                    char *s = dup_bytes_cstr(vp, vlen);
                    if (s) { ps->has_size = 1; ps->size = strtoull(s, NULL, 10); free(s); }
                } else if (strcmp(key, "mtime") == 0) {
                    char *s = dup_bytes_cstr(vp, vlen);
                    if (s) {
                        ps->has_mtime = 1;
                        char *dot = strchr(s, '.');
                        if (dot) {
                            *dot = '\0';
                            ps->mtime_sec = strtoll(s, NULL, 10);
                            char frac[10] = "000000000";
                            size_t fl = strlen(dot + 1);
                            if (fl > 9) fl = 9;
                            memcpy(frac, dot + 1, fl);
                            ps->mtime_nsec = (int32_t)strtol(frac, NULL, 10);
                        } else {
                            ps->mtime_sec = strtoll(s, NULL, 10);
                            ps->mtime_nsec = 0;
                        }
                        free(s);
                    }
                } else if (strcmp(key, "GNU.sparse.major") == 0) {
                    char *s = dup_bytes_cstr(vp, vlen);
                    if (s) { ps->sparse_major = (int)strtol(s, NULL, 10); free(s); }
                } else if (strcmp(key, "GNU.sparse.minor") == 0) {
                    char *s = dup_bytes_cstr(vp, vlen);
                    if (s) { ps->sparse_minor = (int)strtol(s, NULL, 10); free(s); }
                } else if (strcmp(key, "GNU.sparse.name") == 0) {
                    free(ps->sparse_name); ps->sparse_name = dup_bytes_cstr(vp, vlen);
                } else if (strcmp(key, "GNU.sparse.realsize") == 0 || strcmp(key, "GNU.sparse.size") == 0) {
                    char *s = dup_bytes_cstr(vp, vlen);
                    if (s) { ps->has_sparse_realsize = 1; ps->sparse_realsize = strtoull(s, NULL, 10); free(s); }
                } else if (strcmp(key, "GNU.sparse.map") == 0) {
                    free(ps->sparse_map_01); ps->sparse_map_01 = dup_bytes_cstr(vp, vlen);
                } else if (strncmp(key, "SCHILY.xattr.", 13) == 0) {
                    const char *xname = key + 13;
                    xattr_item_t *ni = (xattr_item_t *)realloc(ps->xattrs, (ps->xattr_count + 1u) * sizeof(xattr_item_t));
                    if (ni) {
                        ps->xattrs = ni;
                        ps->xattrs[ps->xattr_count].name = strdup(xname);
                        ps->xattrs[ps->xattr_count].val = vlen ? (uint8_t *)malloc(vlen) : NULL;
                        if (vlen && ps->xattrs[ps->xattr_count].val) memcpy(ps->xattrs[ps->xattr_count].val, vp, vlen);
                        ps->xattrs[ps->xattr_count].val_len = (uint32_t)vlen;
                        ps->xattr_count++;
                    }
                }
                free(key);
            }
        }
        pos = rec_end;
    }
}

static int tar_read_sparse_10_map(entry_reader_t *er, extent_t **out_exts, uint32_t *out_count, uint64_t *out_consumed) {
    *out_exts = NULL;
    *out_count = 0;
    *out_consumed = 0;
    uint8_t *raw = NULL;
    size_t raw_len = 0;
    uint8_t blk[TAR_BLOCK_SIZE];
    long needed_lines = -1;
    for (;;) {
        int rc = er_read_plain(er, blk, TAR_BLOCK_SIZE);
        if (rc != 0) { free(raw); return rc; }
        uint8_t *nr = (uint8_t *)realloc(raw, raw_len + TAR_BLOCK_SIZE + 1u);
        if (!nr) { free(raw); return -ENOMEM; }
        raw = nr;
        memcpy(raw + raw_len, blk, TAR_BLOCK_SIZE);
        raw_len += TAR_BLOCK_SIZE;
        raw[raw_len] = '\0';
        *out_consumed += TAR_BLOCK_SIZE;

        size_t nl_count = 0;
        for (size_t i = 0; i < raw_len; i++) if (raw[i] == '\n') nl_count++;
        if (needed_lines < 0 && nl_count >= 1) {
            unsigned long cnt = strtoul((const char *)raw, NULL, 10);
            needed_lines = 1L + (long)(cnt * 2ul);
        }
        if (needed_lines >= 0 && (long)nl_count >= needed_lines) {
            char *cur = (char *)raw;
            unsigned long cnt = strtoul(cur, &cur, 10);
            if (cnt > 0) {
                extent_t *exts = (extent_t *)calloc(cnt, sizeof(extent_t));
                if (!exts) { free(raw); return -ENOMEM; }
                for (unsigned long i = 0; i < cnt; i++) {
                    if (*cur == '\n') cur++;
                    uint64_t off = strtoull(cur, &cur, 10);
                    if (*cur == '\n') cur++;
                    uint64_t len = strtoull(cur, &cur, 10);
                    exts[i].offset = off;
                    exts[i].length = len;
                }
                *out_exts = exts;
                *out_count = (uint32_t)cnt;
            }
            free(raw);
            return 0;
        }
    }
}

static void tar_append_oldgnu_extents(const uint8_t *blk, size_t start, int max_n, extent_t **exts, uint32_t *count) {
    for (int i = 0; i < max_n; i++) {
        size_t off = start + ((size_t)i * 24u);
        uint64_t eoff = tar_parse_octal(blk + off, 12);
        uint64_t elen = tar_parse_octal(blk + off + 12, 12);
        if (eoff > 0 || elen > 0) {
            extent_t *ne = (extent_t *)realloc(*exts, (*count + 1u) * sizeof(extent_t));
            if (!ne) return;
            *exts = ne;
            (*exts)[*count].offset = eoff;
            (*exts)[*count].length = elen;
            (*count)++;
        }
    }
}

static void tar_trim_trailing_slash(char *s) {
    size_t l = strlen(s);
    while (l > 0 && s[l - 1] == '/') {
        s[l - 1] = '\0';
        l--;
    }
}

int sba_unpack_fd_to_trees(
    int in_fd,
    const char **entry_names,
    const char **target_dirs,
    int root_count,
    const char *passphrase,
    int target_uid,
    int target_gid,
    int cache_gid,
    int restore_selinux,
    sba_progress_t *progress
) {
    sba_crypto_init();
    if (in_fd < 0) {
        set_err(progress, -EINVAL, "Invalid input fd");
        if (progress) atomic_store(&progress->done, 1);
        return -EINVAL;
    }
    struct stat fst;
    if (fstat(in_fd, &fst) != 0 || fst.st_size < (off_t)(SBA_HEADER_SIZE_V2 + SBA_FOOTER_SIZE)) {
        set_err(progress, -EBADMSG, "Archive too small");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }

    uint8_t footer[SBA_FOOTER_SIZE];
    if (pread_all(in_fd, footer, sizeof(footer), fst.st_size - (off_t)SBA_FOOTER_SIZE) != 0 ||
        memcmp(footer, SBA_MAGIC_FOOTER, 4) != 0) {
        set_err(progress, -EBADMSG, "Invalid SBA footer magic");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }
    uint32_t footer_crc = r_be32(footer + 28);
    if (sba_crc32(footer, 28) != footer_crc) {
        set_err(progress, -EBADMSG, "SBA footer CRC mismatch");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }
    uint16_t footer_size = r_be16(footer + 4);
    uint16_t footer_ver = r_be16(footer + 6);
    uint64_t idx_off = r_be64(footer + 8);
    uint64_t idx_size = r_be64(footer + 16);
    uint32_t footer_idx_crc = r_be32(footer + 24);

    uint8_t hdr[SBA_HEADER_SIZE_V2];
    memset(hdr, 0, sizeof(hdr));
    if (pread_all(in_fd, hdr, SBA_HEADER_SIZE_V2, 0) != 0 || memcmp(hdr, SBA_MAGIC_FILE, 4) != 0) {
        set_err(progress, -EBADMSG, "Invalid SBA1 header magic");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }
    uint16_t ver = r_be16(hdr + 4);
    uint16_t hdr_size = r_be16(hdr + 6);
    if (ver != 2u || hdr_size != SBA_HEADER_SIZE_V2 || footer_size != SBA_FOOTER_SIZE || ver != footer_ver) {
        set_err(progress, -EBADMSG, "Unsupported SBA header version/size");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }

    uint32_t flags = r_be32(hdr + 8);
    int is_comp = (flags & SBA_FLAG_COMPRESSED) != 0;
    int is_enc = (flags & SBA_FLAG_ENCRYPTED) != 0;
    uint16_t enc_method = r_be16(hdr + 24);
    uint16_t a_iters = r_be16(hdr + 28);
    uint8_t salt[SBA_SALT_LEN], nonce_seed[SBA_NONCE_SEED_LEN], stored_kc[SBA_KEY_CHECK_LEN];
    memcpy(salt, hdr + 36, SBA_SALT_LEN);
    memcpy(nonce_seed, hdr + 52, SBA_NONCE_SEED_LEN);
    memcpy(stored_kc, hdr + 68, SBA_KEY_CHECK_LEN);
    uint64_t chunk_size64 = r_be64(hdr + 84);
    uint32_t a_mem = r_be32(hdr + 92);
    uint16_t a_par = r_be16(hdr + 96);
    uint16_t kdf_out = r_be16(hdr + 100);
    uint16_t idx_mac_flag = r_be16(hdr + 102);
    if (chunk_size64 < SBA_MIN_CHUNK_SIZE || chunk_size64 > SBA_MAX_CHUNK_SIZE) {
        set_err(progress, -EBADMSG, "Invalid SBA chunk size");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }
    uint32_t chunk_size = (uint32_t)chunk_size64;

    uint8_t master_key[32] = {0};
    if (is_enc) {
        if (enc_method != SBA_ENC_AEGIS256 || !passphrase || passphrase[0] == '\0') {
            set_err(progress, -EACCES, "Wrong password");
            if (progress) atomic_store(&progress->done, 1);
            return -EACCES;
        }
        uint32_t out_len = (kdf_out >= 16u && kdf_out <= 128u) ? (uint32_t)kdf_out : 32u;
        int krc = sba_argon2id_derive(passphrase, strlen(passphrase), salt, a_iters, a_mem, a_par, master_key, out_len);
        if (krc != 0) {
            set_err(progress, krc, "Argon2id derivation failed");
            if (progress) atomic_store(&progress->done, 1);
            return krc;
        }
        uint8_t got_kc[32];
        sba_compute_key_check(master_key, out_len, salt, nonce_seed, got_kc);
        if (!sba_ct_equal(got_kc, stored_kc, SBA_KEY_CHECK_LEN)) {
            memset(master_key, 0, sizeof(master_key));
            set_err(progress, -EACCES, "Wrong password");
            if (progress) atomic_store(&progress->done, 1);
            return -EACCES;
        }
    }

    if (idx_off < hdr_size || idx_size < SBA_INDEX_HDR_SIZE ||
        idx_off + idx_size != (uint64_t)(fst.st_size - (off_t)SBA_FOOTER_SIZE)) {
        memset(master_key, 0, sizeof(master_key));
        set_err(progress, -EBADMSG, "Invalid SBA index bounds");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }
    uint8_t *idx_buf = (uint8_t *)malloc((size_t)idx_size);
    if (!idx_buf || pread_all(in_fd, idx_buf, (size_t)idx_size, (off_t)idx_off) != 0) {
        free(idx_buf);
        memset(master_key, 0, sizeof(master_key));
        set_err(progress, -EIO, "Failed reading SBA index");
        if (progress) atomic_store(&progress->done, 1);
        return -EIO;
    }
    if (sba_crc32(idx_buf, (size_t)idx_size) != footer_idx_crc) {
        free(idx_buf);
        memset(master_key, 0, sizeof(master_key));
        set_err(progress, -EBADMSG, "SBA index CRC mismatch");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }
    if (idx_mac_flag != 0u) {
        uint8_t got_mac[SBA_INDEX_MAC_LEN];
        sba_compute_index_mac(
            master_key, 32, is_enc, salt, nonce_seed,
            hdr, idx_off, idx_size, footer_idx_crc,
            idx_buf, (size_t)idx_size, got_mac
        );
        if (!sba_ct_equal(got_mac, hdr + SBA_INDEX_MAC_OFFSET_V2, SBA_INDEX_MAC_LEN)) {
            free(idx_buf);
            memset(master_key, 0, sizeof(master_key));
            set_err(progress, -EBADMSG, "SBA index MAC mismatch");
            if (progress) atomic_store(&progress->done, 1);
            return -EBADMSG;
        }
    }
    if (memcmp(idx_buf, SBA_MAGIC_INDEX, 4) != 0) {
        free(idx_buf);
        memset(master_key, 0, sizeof(master_key));
        set_err(progress, -EBADMSG, "Invalid SAI1 index magic");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }
    uint16_t idx_hdr_size = r_be16(idx_buf + 4);
    uint16_t idx_ver = r_be16(idx_buf + 6);
    uint32_t entry_count = r_be32(idx_buf + 8);
    uint32_t meta_len = r_be32(idx_buf + 12);
    if (idx_hdr_size != SBA_INDEX_HDR_SIZE || idx_ver != 2u || meta_len > SBA_MAX_ARCHIVE_META ||
        (size_t)idx_hdr_size + meta_len > idx_size) {
        free(idx_buf);
        memset(master_key, 0, sizeof(master_key));
        set_err(progress, -EBADMSG, "Invalid SAI1 index fields");
        if (progress) atomic_store(&progress->done, 1);
        return -EBADMSG;
    }

    size_t pos = (size_t)idx_hdr_size + meta_len;
    uint64_t expected_next_off = hdr_size;
    int rc = 0;
    uint8_t *io_buf = (uint8_t *)malloc(IO_BUF_SIZE);
    uint8_t *cipher_buf = (uint8_t *)malloc(chunk_size + SBA_AEGIS_TAG_LEN);
    uint8_t *dec_buf = (uint8_t *)malloc(chunk_size + SBA_AEGIS_TAG_LEN);
    size_t plain_cap = ZSTD_DStreamOutSize();
    uint8_t *plain_buf = (uint8_t *)malloc(plain_cap);
    ZSTD_DCtx *dctx = is_comp ? ZSTD_createDCtx() : NULL;
    if (!io_buf || !cipher_buf || !dec_buf || !plain_buf || (is_comp && !dctx)) {
        rc = -ENOMEM;
        set_err(progress, rc, "Out of memory");
        goto cleanup;
    }

    for (uint32_t i = 0; i < entry_count; i++) {
        if (pos + SBA_INDEX_REC_V2 > idx_size) {
            rc = -EBADMSG;
            set_err(progress, rc, "Truncated SAI1 record");
            goto cleanup;
        }
        const uint8_t *rec = idx_buf + pos;
        uint64_t eoff = r_be64(rec + 0);
        uint64_t doff = r_be64(rec + 8);
        uint64_t ssize = r_be64(rec + 16);
        uint64_t csize = r_be64(rec + 24);
        uint16_t nlen = r_be16(rec + 44);
        pos += SBA_INDEX_REC_V2;
        if (pos + nlen > idx_size || eoff != expected_next_off ||
            doff != eoff + SBA_ENTRY_HDR_SIZE + nlen || doff + ssize > idx_off) {
            rc = -EBADMSG;
            set_err(progress, rc, "Non-contiguous or corrupt SBA entry");
            goto cleanup;
        }
        expected_next_off = doff + ssize;

        const uint8_t *ename_ptr = idx_buf + pos;
        pos += nlen;

        const char *matched_target = NULL;
        for (int r = 0; r < root_count; r++) {
            if (entry_names[r] && target_dirs[r] &&
                strlen(entry_names[r]) == (size_t)nlen &&
                memcmp(entry_names[r], ename_ptr, nlen) == 0 &&
                target_dirs[r][0] != '\0') {
                matched_target = target_dirs[r];
                break;
            }
        }
        if (!matched_target) continue;

        uint8_t ehdr[SBA_ENTRY_HDR_SIZE];
        if (pread_all(in_fd, ehdr, sizeof(ehdr), (off_t)eoff) != 0 ||
            memcmp(ehdr, SBA_MAGIC_ENTRY, 4) != 0 ||
            r_be16(ehdr + 4) != SBA_ENTRY_HDR_SIZE ||
            r_be16(ehdr + 12) != nlen) {
            rc = -EBADMSG;
            set_err(progress, rc, "Invalid SAE1 entry header");
            goto cleanup;
        }

        mkdir(matched_target, 0755);
        int troot_fd = open(matched_target, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (troot_fd < 0) {
            rc = -errno;
            set_err(progress, rc, "Cannot open target directory");
            goto cleanup;
        }

        uint32_t expected_chunks = (csize == 0ull)
            ? 1u
            : (uint32_t)((csize + (uint64_t)chunk_size - 1ull) / (uint64_t)chunk_size);
        if (is_enc && ssize != csize + ((uint64_t)expected_chunks * SBA_AEGIS_TAG_LEN)) {
            close(troot_fd);
            rc = -EBADMSG;
            set_err(progress, rc, "Encrypted payload size mismatch");
            goto cleanup;
        }

        if (dctx) ZSTD_DCtx_reset(dctx, ZSTD_reset_session_only);
        entry_reader_t er;
        memset(&er, 0, sizeof(er));
        er.in_fd = in_fd;
        er.cur_off = (off_t)doff;
        er.end_off = (off_t)(doff + ssize);
        er.entry_order = (uint64_t)i;
        er.entry_name = (const char *)ename_ptr;
        er.entry_name_len = (size_t)nlen;
        er.encrypted = is_enc;
        er.compressed = is_comp;
        er.expected_chunks = expected_chunks;
        er.rem_compressed = csize;
        er.chunk_size = chunk_size;
        memcpy(er.key, master_key, 32);
        memcpy(er.nonce_seed, nonce_seed, 16);
        er.dctx = dctx;
        er.cipher_buf = cipher_buf;
        er.cipher_cap = chunk_size + SBA_AEGIS_TAG_LEN;
        er.dec_buf = dec_buf;
        er.plain_buf = plain_buf;
        er.plain_cap = plain_cap;
        er.progress = progress;

        uid_t eff_uid = (target_uid >= 0) ? (uid_t)target_uid : (uid_t)-1;
        gid_t eff_gid = (target_gid >= 0) ? (gid_t)target_gid : (gid_t)-1;
        gid_t eff_cgid = (cache_gid >= 0) ? (gid_t)cache_gid : (gid_t)-1;

        pax_state_t pax = {0};
        char *gnu_long_name = NULL;
        char *gnu_long_link = NULL;

        while (1) {
            uint8_t th[TAR_BLOCK_SIZE];
            int rr = er_read_plain(&er, th, sizeof(th));
            if (rr == -EPIPE) break;
            if (rr != 0) {
                rc = rr;
                set_err(progress, rc, (rc == -EACCES) ? "AEGIS-256 authentication failed" : "Corrupt tar entry stream");
                pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link);
                close(troot_fd);
                goto cleanup;
            }
            if (tar_is_zero_block(th)) break;
            if (!tar_verify_checksum(th)) {
                rc = -EBADMSG;
                set_err(progress, rc, "Bad tar header checksum");
                pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link);
                close(troot_fd);
                goto cleanup;
            }
            char type_flag = (char)th[156];
            uint64_t raw_size = tar_parse_octal(th + 124, 12);

            if (type_flag == TAR_TYPE_PAX) {
                uint8_t *pbuf = raw_size ? (uint8_t *)malloc((size_t)raw_size) : NULL;
                if (raw_size && !pbuf) { rc = -ENOMEM; pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link); close(troot_fd); goto cleanup; }
                if (raw_size && (rc = er_read_plain(&er, pbuf, (size_t)raw_size)) != 0) {
                    free(pbuf); pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link); close(troot_fd); goto cleanup;
                }
                if ((rc = tar_skip_pad(&er, raw_size, io_buf)) != 0) {
                    free(pbuf); pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link); close(troot_fd); goto cleanup;
                }
                if (pbuf) pax_parse_records(pbuf, (size_t)raw_size, &pax);
                free(pbuf);
                continue;
            }
            if (type_flag == TAR_TYPE_GNU_LONGNAME || type_flag == TAR_TYPE_GNU_LONGLINK) {
                uint8_t *nbuf = (uint8_t *)malloc((size_t)raw_size + 1u);
                if (!nbuf) { rc = -ENOMEM; pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link); close(troot_fd); goto cleanup; }
                if (raw_size && (rc = er_read_plain(&er, nbuf, (size_t)raw_size)) != 0) {
                    free(nbuf); pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link); close(troot_fd); goto cleanup;
                }
                if ((rc = tar_skip_pad(&er, raw_size, io_buf)) != 0) {
                    free(nbuf); pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link); close(troot_fd); goto cleanup;
                }
                nbuf[raw_size] = '\0';
                size_t l = (size_t)raw_size;
                while (l > 0 && nbuf[l - 1u] == '\0') nbuf[--l] = '\0';
                if (type_flag == TAR_TYPE_GNU_LONGNAME) { free(gnu_long_name); gnu_long_name = (char *)nbuf; }
                else { free(gnu_long_link); gnu_long_link = (char *)nbuf; }
                continue;
            }

            char raw_name[101]; memcpy(raw_name, th, 100); raw_name[100] = '\0';
            char raw_prefix[156]; memcpy(raw_prefix, th + 345, 155); raw_prefix[155] = '\0';
            char raw_link[101]; memcpy(raw_link, th + 157, 100); raw_link[100] = '\0';
            uint32_t mode = (uint32_t)(tar_parse_octal(th + 100, 8) & 07777u);
            uint32_t rec_uid = pax.has_uid ? (uint32_t)pax.uid : (uint32_t)tar_parse_octal(th + 108, 8);
            uint32_t rec_gid = pax.has_gid ? (uint32_t)pax.gid : (uint32_t)tar_parse_octal(th + 116, 8);
            int64_t mtime_sec = pax.has_mtime ? pax.mtime_sec : (int64_t)tar_parse_octal(th + 136, 12);
            int32_t mtime_nsec = pax.has_mtime ? pax.mtime_nsec : 0;
            uint64_t stored_sz = pax.has_size ? pax.size : raw_size;
            uint64_t real_sz = stored_sz;

            char *rel = NULL;
            if (pax.sparse_name && pax.sparse_name[0]) rel = strdup(pax.sparse_name);
            else if (pax.path && pax.path[0]) rel = strdup(pax.path);
            else if (gnu_long_name && gnu_long_name[0]) rel = strdup(gnu_long_name);
            else if (raw_prefix[0] && memcmp(th + 257, "ustar", 5) == 0) {
                size_t pl = strlen(raw_prefix) + 1u + strlen(raw_name) + 1u;
                rel = (char *)malloc(pl);
                if (rel) snprintf(rel, pl, "%s/%s", raw_prefix, raw_name);
            } else {
                rel = strdup(raw_name);
            }
            char *link_t = pax.linkpath ? strdup(pax.linkpath) : (gnu_long_link ? strdup(gnu_long_link) : (raw_link[0] ? strdup(raw_link) : NULL));
            if (rel) tar_trim_trailing_slash(rel);

            extent_t *exts = NULL;
            uint32_t ecount = 0;
            uint64_t payload_rem = stored_sz;
            uint64_t pad_ref = stored_sz;
            int is_oldgnu_sparse = (type_flag == TAR_TYPE_GNU_SPARSE);
            int is_pax_sparse_10 = (pax.sparse_major == 1 && pax.sparse_minor == 0);
            int is_pax_sparse_01 = (pax.sparse_major == 0 && pax.sparse_minor == 1 && pax.sparse_map_01 != NULL);

            if (is_oldgnu_sparse) {
                tar_append_oldgnu_extents(th, 386u, 4, &exts, &ecount);
                int is_ext = (th[482] != 0);
                uint8_t eblk[TAR_BLOCK_SIZE];
                while (is_ext) {
                    if ((rc = er_read_plain(&er, eblk, TAR_BLOCK_SIZE)) != 0) {
                        free(exts); free(rel); free(link_t); pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link);
                        close(troot_fd); goto cleanup;
                    }
                    tar_append_oldgnu_extents(eblk, 0u, 21, &exts, &ecount);
                    is_ext = (eblk[504] != 0);
                }
                real_sz = tar_parse_octal(th + 483, 12);
            } else if (is_pax_sparse_10) {
                uint64_t map_consumed = 0;
                if ((rc = tar_read_sparse_10_map(&er, &exts, &ecount, &map_consumed)) != 0) {
                    free(exts); free(rel); free(link_t); pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link);
                    close(troot_fd); goto cleanup;
                }
                real_sz = pax.has_sparse_realsize ? pax.sparse_realsize : stored_sz;
                payload_rem = (stored_sz >= map_consumed) ? (stored_sz - map_consumed) : 0ull;
            } else if (is_pax_sparse_01) {
                real_sz = pax.has_sparse_realsize ? pax.sparse_realsize : stored_sz;
                char *cur = pax.sparse_map_01;
                while (*cur) {
                    uint64_t off = strtoull(cur, &cur, 10);
                    if (*cur == ',') cur++; else break;
                    uint64_t len = strtoull(cur, &cur, 10);
                    if (*cur == ',') cur++;
                    extent_t *ne = (extent_t *)realloc(exts, (ecount + 1u) * sizeof(extent_t));
                    if (!ne) break;
                    exts = ne;
                    exts[ecount].offset = off;
                    exts[ecount].length = len;
                    ecount++;
                }
            }

            if (!rel || rel[0] == '\0' || strcmp(rel, ".") == 0) {
                if (type_flag == TAR_TYPE_FILE || type_flag == TAR_TYPE_FILE_OLD || is_oldgnu_sparse) {
                    tar_skip_bytes(&er, payload_rem, io_buf);
                    tar_skip_pad(&er, pad_ref, io_buf);
                }
                free(exts); free(rel); free(link_t);
                pax_state_reset(&pax); free(gnu_long_name); gnu_long_name = NULL; free(gnu_long_link); gnu_long_link = NULL;
                continue;
            }

            if (!is_safe_rel_path(rel)) {
                free(exts); free(rel); free(link_t);
                pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link);
                close(troot_fd);
                rc = -EBADMSG;
                set_err(progress, rc, "Unsafe path in SBA tar archive");
                goto cleanup;
            }

            uid_t use_uid = (eff_uid != (uid_t)-1) ? eff_uid : (uid_t)rec_uid;
            gid_t use_gid = (eff_gid != (gid_t)-1) ? eff_gid : (gid_t)rec_gid;
            if (is_cache_rel(rel) && eff_cgid != (gid_t)-1) use_gid = eff_cgid;
            struct timespec times[2];
            times[0].tv_sec = mtime_sec; times[0].tv_nsec = mtime_nsec;
            times[1].tv_sec = mtime_sec; times[1].tv_nsec = mtime_nsec;

            if (type_flag == TAR_TYPE_DIR) {
                int dfd = ensure_dirs_open_at(troot_fd, rel, use_uid, use_gid, eff_cgid, 1);
                if (dfd >= 0) {
                    fchown(dfd, use_uid, use_gid);
                    fchmod(dfd, (mode_t)mode);
                    for (uint32_t x = 0; x < pax.xattr_count; x++) {
                        if (!restore_selinux && strcmp(pax.xattrs[x].name, "security.selinux") == 0) continue;
                        fsetxattr(dfd, pax.xattrs[x].name, pax.xattrs[x].val, pax.xattrs[x].val_len, 0);
                    }
                    futimens(dfd, times);
                    close(dfd);
                }
                if (progress) atomic_fetch_add(&progress->entries_processed, 1);
            } else if (type_flag == TAR_TYPE_FILE || type_flag == TAR_TYPE_FILE_OLD || is_oldgnu_sparse) {
                char base[NAME_MAX + 1];
                int pfd = open_parent_dir_fd(troot_fd, rel, base, sizeof(base), use_uid, use_gid, eff_cgid);
                if (pfd < 0) {
                    free(exts); free(rel); free(link_t); pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link);
                    close(troot_fd); rc = pfd; goto cleanup;
                }
                char tmp_name[NAME_MAX + 48];
                snprintf(tmp_name, sizeof(tmp_name), ".%s.root-%llu", base, (unsigned long long)now_ns());
                int out_f = openat(pfd, tmp_name, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, (mode_t)mode);
                if (out_f < 0) {
                    close(pfd); free(exts); free(rel); free(link_t); pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link);
                    close(troot_fd); rc = -errno; goto cleanup;
                }
                if (real_sz > 0 && ftruncate(out_f, (off_t)real_sz) != 0) {
                    /* Best-effort sparse sizing */
                }
                if (is_oldgnu_sparse || is_pax_sparse_10 || is_pax_sparse_01) {
                    uint64_t written_ext = 0;
                    for (uint32_t e = 0; e < ecount && rc == 0; e++) {
                        if (lseek(out_f, (off_t)exts[e].offset, SEEK_SET) < 0) { rc = -EIO; break; }
                        uint64_t rem = exts[e].length;
                        while (rem > 0) {
                            size_t want = (rem > IO_BUF_SIZE) ? IO_BUF_SIZE : (size_t)rem;
                            if ((rc = er_read_plain(&er, io_buf, want)) != 0) break;
                            if (write_all(out_f, io_buf, want) != 0) { rc = -EIO; break; }
                            rem -= (uint64_t)want;
                            written_ext += (uint64_t)want;
                        }
                    }
                    if (rc == 0 && payload_rem > written_ext) {
                        rc = tar_skip_bytes(&er, payload_rem - written_ext, io_buf);
                    }
                } else {
                    uint64_t rem = payload_rem;
                    while (rem > 0 && rc == 0) {
                        size_t want = (rem > IO_BUF_SIZE) ? IO_BUF_SIZE : (size_t)rem;
                        if ((rc = er_read_plain(&er, io_buf, want)) != 0) break;
                        if (write_all(out_f, io_buf, want) != 0) { rc = -EIO; break; }
                        rem -= (uint64_t)want;
                    }
                }
                if (rc == 0) rc = tar_skip_pad(&er, pad_ref, io_buf);
                if (rc == 0) {
                    fchown(out_f, use_uid, use_gid);
                    fchmod(out_f, (mode_t)mode);
                    for (uint32_t x = 0; x < pax.xattr_count; x++) {
                        if (!restore_selinux && strcmp(pax.xattrs[x].name, "security.selinux") == 0) continue;
                        fsetxattr(out_f, pax.xattrs[x].name, pax.xattrs[x].val, pax.xattrs[x].val_len, 0);
                    }
                    futimens(out_f, times);
                }
                close(out_f);
                if (rc == 0) {
                    if (renameat(pfd, tmp_name, pfd, base) != 0) {
                        unlinkat(pfd, tmp_name, 0);
                        rc = -errno;
                    }
                } else {
                    unlinkat(pfd, tmp_name, 0);
                }
                close(pfd);
                if (rc != 0) {
                    free(exts); free(rel); free(link_t); pax_state_reset(&pax); free(gnu_long_name); free(gnu_long_link);
                    close(troot_fd); goto cleanup;
                }
                if (progress) atomic_fetch_add(&progress->entries_processed, 1);
            } else if (type_flag == TAR_TYPE_SYMLINK) {
                if (!is_safe_symlink_target(rel, link_t, matched_target)) {
                    if (progress) atomic_fetch_add(&progress->warnings, 1);
                } else {
                    char base[NAME_MAX + 1];
                    int pfd = open_parent_dir_fd(troot_fd, rel, base, sizeof(base), use_uid, use_gid, eff_cgid);
                    if (pfd >= 0) {
                        unlinkat(pfd, base, 0);
                        if (symlinkat(link_t, pfd, base) == 0) {
                            fchownat(pfd, base, use_uid, use_gid, AT_SYMLINK_NOFOLLOW);
                        }
                        close(pfd);
                    }
                    if (progress) atomic_fetch_add(&progress->entries_processed, 1);
                }
            } else if (stored_sz > 0) {
                tar_skip_bytes(&er, stored_sz, io_buf);
                tar_skip_pad(&er, stored_sz, io_buf);
            }

            free(exts);
            free(rel);
            free(link_t);
            pax_state_reset(&pax);
            free(gnu_long_name); gnu_long_name = NULL;
            free(gnu_long_link); gnu_long_link = NULL;
        }
        pax_state_reset(&pax);
        free(gnu_long_name);
        free(gnu_long_link);
        close(troot_fd);
    }

cleanup:
    memset(master_key, 0, sizeof(master_key));
    free(idx_buf);
    if (dctx) ZSTD_freeDCtx(dctx);
    free(plain_buf);
    free(dec_buf);
    free(cipher_buf);
    free(io_buf);
    if (progress) atomic_store(&progress->done, 1);
    return rc;
}
