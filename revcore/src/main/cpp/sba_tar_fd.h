#ifndef REVBACKUP_SBA_TAR_FD_H
#define REVBACKUP_SBA_TAR_FD_H

#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    atomic_llong bytes_processed;
    atomic_llong entries_processed;
    atomic_int warnings;
    atomic_int done;
    atomic_int cancelled;
    atomic_int error_code;
    char error_msg[256];
} sba_progress_t;

sba_progress_t *sba_progress_create(void);
void sba_progress_destroy(sba_progress_t *p);
void sba_progress_cancel(sba_progress_t *p);

/*
 * Pack one or more source directories into a seekable SBA1 v2 container written to out_fd.
 * zstd_level: 0 = none, 1..22 = zstd (default 1)
 * enc_method: 0 = none, 4 = AEGIS-256
 * Returns 0 on success, negative error code on failure.
 */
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
);

/*
 * Unpack an SBA1 v1/v2 container from seekable in_fd directly into matching target dirs (merge mode).
 * Returns 0 on success, negative error code on failure.
 */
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
);

#ifdef __cplusplus
}
#endif

#endif /* REVBACKUP_SBA_TAR_FD_H */
