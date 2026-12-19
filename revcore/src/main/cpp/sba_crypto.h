#ifndef REVBACKUP_SBA_CRYPTO_H
#define REVBACKUP_SBA_CRYPTO_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Exact SBA1 / SBA2 constants matching Swift Backup v5.1.1 spec */
#define SBA_MAGIC_FILE   "SBA1"
#define SBA_MAGIC_ENTRY  "SAE1"
#define SBA_MAGIC_INDEX  "SAI1"
#define SBA_MAGIC_FOOTER "SAF1"

#define SBA_HEADER_SIZE_V2 144u
#define SBA_ENTRY_HDR_SIZE 24u
#define SBA_INDEX_HDR_SIZE 16u
#define SBA_INDEX_REC_V2   108u
#define SBA_FOOTER_SIZE    32u

#define SBA_FLAG_COMPRESSED 0x01u
#define SBA_FLAG_ENCRYPTED  0x02u

#define SBA_ENTRY_FLAG_COMPRESSED 0x01u
#define SBA_ENTRY_FLAG_ENCRYPTED  0x02u
#define SBA_ENTRY_FLAG_TAR        0x04u
#define SBA_ENTRY_FLAG_CHUNKED    0x10u

#define SBA_COMP_NONE 0u
#define SBA_COMP_ZSTD 1u

#define SBA_ENC_NONE       0u
#define SBA_ENC_7ZAES      1u
#define SBA_ENC_AES256GCM  2u
#define SBA_ENC_GCMSIV     3u
#define SBA_ENC_AEGIS256   4u
#define SBA_ENC_AEGIS128X2 5u

#define SBA_KDF_NONE     0u
#define SBA_KDF_ARGON2ID 1u

#define SBA_INDEX_MAC_OFFSET_V2 104u
#define SBA_V1_CHUNK_SIZE       16384u
#define SBA_MIN_CHUNK_SIZE      4096u
#define SBA_MAX_CHUNK_SIZE      (16u * 1024u * 1024u)
#define SBA_DEFAULT_CHUNK_SIZE  (1024u * 1024u)
#define SBA_MAX_ARCHIVE_META    (1024u * 1024u)
#define SBA_MAX_LOCAL_METADATA  (100u * 1024u)

#define SBA_SALT_LEN       16u
#define SBA_NONCE_SEED_LEN 16u
#define SBA_KEY_CHECK_LEN  16u
#define SBA_INDEX_MAC_LEN  32u
#define SBA_AEGIS_TAG_LEN  16u

#define SBA_DOMAIN_AAD      "SBA1-AEGIS256-entry-chunk-aad-v1"
#define SBA_DOMAIN_NONCE    "SBA1-AEGIS256-entry-chunk-nonce-v1"
#define SBA_DOMAIN_KEYCHECK "SBA1-AEGIS256-key-check-v1"
#define SBA_DOMAIN_IDXMAC   "SBA2-index-mac-key-v1"
#define SBA_DOMAIN_IDXMETA  "SBA2-index-metadata-mac-v1"

void sba_crypto_init(void);

uint32_t sba_crc32_init(void);
uint32_t sba_crc32_update(uint32_t crc, const uint8_t *data, size_t len);
uint32_t sba_crc32_final(uint32_t crc);
uint32_t sba_crc32(const uint8_t *data, size_t len);

typedef struct {
    uint32_t state[8];
    uint64_t bitlen;
    uint8_t data[64];
    size_t datalen;
} sba_sha256_ctx;

void sba_sha256_init(sba_sha256_ctx *ctx);
void sba_sha256_update(sba_sha256_ctx *ctx, const uint8_t *data, size_t len);
void sba_sha256_final(sba_sha256_ctx *ctx, uint8_t out[32]);
void sba_sha256(const uint8_t *data, size_t len, uint8_t out[32]);

void sba_hmac_sha256(
    const uint8_t *key, size_t key_len,
    const uint8_t *data, size_t data_len,
    uint8_t out[32]
);

int sba_ct_equal(const uint8_t *a, const uint8_t *b, size_t len);

/* Validates Argon2id limits: salt=16B, iters 1..100, mem 16384..65536 KiB, par 1..8, out 16..128B */
int sba_argon2id_derive(
    const char *password, size_t password_len,
    const uint8_t salt[16],
    uint32_t iterations,
    uint32_t memory_kib,
    uint32_t parallelism,
    uint8_t *out_key, size_t out_len
);

void sba_compute_key_check(
    const uint8_t *key, size_t key_len,
    const uint8_t salt[16],
    const uint8_t nonce_seed[16],
    uint8_t out[32]
);

void sba_compute_index_mac(
    const uint8_t *key, size_t key_len,
    int has_key,
    const uint8_t salt[16],
    const uint8_t nonce_seed[16],
    const uint8_t header_144[144],
    uint64_t index_offset,
    uint64_t index_size,
    uint32_t index_crc32,
    const uint8_t *index_bytes, size_t index_len,
    uint8_t out[32]
);

void sba_derive_chunk_nonce(
    const uint8_t nonce_seed[16],
    uint64_t entry_order,
    const uint8_t *entry_name, size_t entry_name_len,
    uint64_t chunk_index,
    uint8_t out_nonce[32]
);

size_t sba_build_chunk_aad(
    uint64_t entry_order,
    const uint8_t *entry_name, size_t entry_name_len,
    uint64_t chunk_index,
    uint64_t plaintext_len,
    uint8_t *out_aad
);

/* out_cipher must have capacity >= plain_len + SBA_AEGIS_TAG_LEN */
int sba_aegis256_seal_chunk(
    const uint8_t key[32],
    const uint8_t nonce_seed[16],
    uint64_t entry_order,
    const uint8_t *entry_name, size_t entry_name_len,
    uint64_t chunk_index,
    const uint8_t *plain, size_t plain_len,
    uint8_t *out_cipher_with_tag
);

/* out_plain must have capacity >= cipher_with_tag_len - SBA_AEGIS_TAG_LEN */
int sba_aegis256_open_chunk(
    const uint8_t key[32],
    const uint8_t nonce_seed[16],
    uint64_t entry_order,
    const uint8_t *entry_name, size_t entry_name_len,
    uint64_t chunk_index,
    const uint8_t *cipher_with_tag, size_t cipher_with_tag_len,
    uint8_t *out_plain
);

#ifdef __cplusplus
}
#endif

#endif /* REVBACKUP_SBA_CRYPTO_H */
