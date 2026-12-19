#include "sba_crypto.h"

#include <string.h>
#include <stdlib.h>

#include "aegis.h"
#include "argon2.h"

extern int aegis256_pick_best_implementation(void);
/* Stubs for excluded libaegis variants referenced by common.c:aegis_init() */
int aegis128l_pick_best_implementation(void) { return 0; }
int aegis128x2_pick_best_implementation(void) { return 0; }
int aegis128x4_pick_best_implementation(void) { return 0; }
int aegis256x2_pick_best_implementation(void) { return 0; }
int aegis256x4_pick_best_implementation(void) { return 0; }

static void put_be32(uint8_t *dst, uint32_t v) {
    dst[0] = (uint8_t)((v >> 24) & 0xFFu);
    dst[1] = (uint8_t)((v >> 16) & 0xFFu);
    dst[2] = (uint8_t)((v >> 8) & 0xFFu);
    dst[3] = (uint8_t)(v & 0xFFu);
}

static void put_be64(uint8_t *dst, uint64_t v) {
    for (int i = 0; i < 8; i++) {
        dst[i] = (uint8_t)((v >> ((7 - i) * 8)) & 0xFFu);
    }
}

void sba_crypto_init(void) {
    static int initialized = 0;
    if (!initialized) {
        aegis256_pick_best_implementation();
        initialized = 1;
    }
}

/* ---- IEEE CRC32 ---- */
static uint32_t crc32_table[256];
static int crc32_ready = 0;

static void init_crc32_table(void) {
    if (crc32_ready) return;
    for (uint32_t i = 0; i < 256u; i++) {
        uint32_t c = i;
        for (int k = 0; k < 8; k++) {
            c = (c & 1u) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
        }
        crc32_table[i] = c;
    }
    crc32_ready = 1;
}

uint32_t sba_crc32_init(void) {
    init_crc32_table();
    return 0xFFFFFFFFu;
}

uint32_t sba_crc32_update(uint32_t crc, const uint8_t *data, size_t len) {
    init_crc32_table();
    for (size_t i = 0; i < len; i++) {
        crc = crc32_table[(crc ^ data[i]) & 0xFFu] ^ (crc >> 8);
    }
    return crc;
}

uint32_t sba_crc32_final(uint32_t crc) {
    return crc ^ 0xFFFFFFFFu;
}

uint32_t sba_crc32(const uint8_t *data, size_t len) {
    return sba_crc32_final(sba_crc32_update(sba_crc32_init(), data, len));
}

/* ---- SHA-256 (FIPS 180-4) ---- */
static const uint32_t sha256_k[64] = {
    0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
    0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
    0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
    0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
    0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
    0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
    0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
    0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u
};

static inline uint32_t rotr32(uint32_t x, unsigned n) {
    return (x >> n) | (x << (32u - n));
}

static void sha256_transform(sba_sha256_ctx *ctx, const uint8_t data[64]) {
    uint32_t m[64];
    for (int i = 0; i < 16; i++) {
        m[i] = ((uint32_t)data[i * 4] << 24) |
               ((uint32_t)data[i * 4 + 1] << 16) |
               ((uint32_t)data[i * 4 + 2] << 8) |
               ((uint32_t)data[i * 4 + 3]);
    }
    for (int i = 16; i < 64; i++) {
        uint32_t s0 = rotr32(m[i - 15], 7) ^ rotr32(m[i - 15], 18) ^ (m[i - 15] >> 3);
        uint32_t s1 = rotr32(m[i - 2], 17) ^ rotr32(m[i - 2], 19) ^ (m[i - 2] >> 10);
        m[i] = m[i - 16] + s0 + m[i - 7] + s1;
    }
    uint32_t a = ctx->state[0], b = ctx->state[1], c = ctx->state[2], d = ctx->state[3];
    uint32_t e = ctx->state[4], f = ctx->state[5], g = ctx->state[6], h = ctx->state[7];
    for (int i = 0; i < 64; i++) {
        uint32_t S1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t temp1 = h + S1 + ch + sha256_k[i] + m[i];
        uint32_t S0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t temp2 = S0 + maj;
        h = g; g = f; f = e; e = d + temp1;
        d = c; c = b; b = a; a = temp1 + temp2;
    }
    ctx->state[0] += a; ctx->state[1] += b; ctx->state[2] += c; ctx->state[3] += d;
    ctx->state[4] += e; ctx->state[5] += f; ctx->state[6] += g; ctx->state[7] += h;
}

void sba_sha256_init(sba_sha256_ctx *ctx) {
    ctx->datalen = 0;
    ctx->bitlen = 0;
    ctx->state[0] = 0x6a09e667u; ctx->state[1] = 0xbb67ae85u;
    ctx->state[2] = 0x3c6ef372u; ctx->state[3] = 0xa54ff53au;
    ctx->state[4] = 0x510e527fu; ctx->state[5] = 0x9b05688cu;
    ctx->state[6] = 0x1f83d9abu; ctx->state[7] = 0x5be0cd19u;
}

void sba_sha256_update(sba_sha256_ctx *ctx, const uint8_t *data, size_t len) {
    for (size_t i = 0; i < len; i++) {
        ctx->data[ctx->datalen++] = data[i];
        if (ctx->datalen == 64) {
            sha256_transform(ctx, ctx->data);
            ctx->bitlen += 512;
            ctx->datalen = 0;
        }
    }
}

void sba_sha256_final(sba_sha256_ctx *ctx, uint8_t out[32]) {
    size_t i = ctx->datalen;
    if (i < 56) {
        ctx->data[i++] = 0x80;
        while (i < 56) ctx->data[i++] = 0x00;
    } else {
        ctx->data[i++] = 0x80;
        while (i < 64) ctx->data[i++] = 0x00;
        sha256_transform(ctx, ctx->data);
        memset(ctx->data, 0, 56);
    }
    ctx->bitlen += (uint64_t)ctx->datalen * 8u;
    ctx->data[63] = (uint8_t)(ctx->bitlen);
    ctx->data[62] = (uint8_t)(ctx->bitlen >> 8);
    ctx->data[61] = (uint8_t)(ctx->bitlen >> 16);
    ctx->data[60] = (uint8_t)(ctx->bitlen >> 24);
    ctx->data[59] = (uint8_t)(ctx->bitlen >> 32);
    ctx->data[58] = (uint8_t)(ctx->bitlen >> 40);
    ctx->data[57] = (uint8_t)(ctx->bitlen >> 48);
    ctx->data[56] = (uint8_t)(ctx->bitlen >> 56);
    sha256_transform(ctx, ctx->data);
    for (int j = 0; j < 8; j++) {
        out[j * 4]     = (uint8_t)((ctx->state[j] >> 24) & 0xFFu);
        out[j * 4 + 1] = (uint8_t)((ctx->state[j] >> 16) & 0xFFu);
        out[j * 4 + 2] = (uint8_t)((ctx->state[j] >> 8) & 0xFFu);
        out[j * 4 + 3] = (uint8_t)(ctx->state[j] & 0xFFu);
    }
}

void sba_sha256(const uint8_t *data, size_t len, uint8_t out[32]) {
    sba_sha256_ctx ctx;
    sba_sha256_init(&ctx);
    sba_sha256_update(&ctx, data, len);
    sba_sha256_final(&ctx, out);
}

void sba_hmac_sha256(
    const uint8_t *key, size_t key_len,
    const uint8_t *data, size_t data_len,
    uint8_t out[32]
) {
    uint8_t kblock[64];
    memset(kblock, 0, sizeof(kblock));
    if (key_len > 64) {
        sba_sha256(key, key_len, kblock);
    } else if (key_len > 0) {
        memcpy(kblock, key, key_len);
    }
    uint8_t ipad[64], opad[64];
    for (int i = 0; i < 64; i++) {
        ipad[i] = (uint8_t)(kblock[i] ^ 0x36u);
        opad[i] = (uint8_t)(kblock[i] ^ 0x5Cu);
    }
    uint8_t inner[32];
    sba_sha256_ctx ictx;
    sba_sha256_init(&ictx);
    sba_sha256_update(&ictx, ipad, 64);
    sba_sha256_update(&ictx, data, data_len);
    sba_sha256_final(&ictx, inner);

    sba_sha256_ctx octx;
    sba_sha256_init(&octx);
    sba_sha256_update(&octx, opad, 64);
    sba_sha256_update(&octx, inner, 32);
    sba_sha256_final(&octx, out);
    memset(kblock, 0, sizeof(kblock));
    memset(ipad, 0, sizeof(ipad));
    memset(opad, 0, sizeof(opad));
}

int sba_ct_equal(const uint8_t *a, const uint8_t *b, size_t len) {
    uint8_t diff = 0;
    for (size_t i = 0; i < len; i++) {
        diff |= (uint8_t)(a[i] ^ b[i]);
    }
    return diff == 0;
}

int sba_argon2id_derive(
    const char *password, size_t password_len,
    const uint8_t salt[16],
    uint32_t iterations,
    uint32_t memory_kib,
    uint32_t parallelism,
    uint8_t *out_key, size_t out_len
) {
    if (!password || !salt || !out_key) return -1;
    if (iterations < 1u || iterations > 100u) return -2;
    if (memory_kib < 16384u || memory_kib > 65536u) return -3;
    if (parallelism < 1u || parallelism > 8u) return -4;
    if (out_len < 16u || out_len > 128u) return -5;
    int rc = argon2id_hash_raw(
        iterations,
        memory_kib,
        parallelism,
        password,
        password_len,
        salt,
        SBA_SALT_LEN,
        out_key,
        out_len
    );
    return (rc == ARGON2_OK) ? 0 : -10;
}

void sba_compute_key_check(
    const uint8_t *key, size_t key_len,
    const uint8_t salt[16],
    const uint8_t nonce_seed[16],
    uint8_t out[32]
) {
    sba_sha256_ctx ctx;
    sba_sha256_init(&ctx);
    sba_sha256_update(&ctx, (const uint8_t *)SBA_DOMAIN_KEYCHECK, strlen(SBA_DOMAIN_KEYCHECK));
    sba_sha256_update(&ctx, salt, SBA_SALT_LEN);
    sba_sha256_update(&ctx, nonce_seed, SBA_NONCE_SEED_LEN);
    sba_sha256_update(&ctx, key, key_len);
    sba_sha256_final(&ctx, out);
}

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
) {
    uint8_t hdr_zeroed[SBA_HEADER_SIZE_V2];
    memcpy(hdr_zeroed, header_144, SBA_HEADER_SIZE_V2);
    memset(hdr_zeroed + SBA_INDEX_MAC_OFFSET_V2, 0, SBA_INDEX_MAC_LEN);

    uint8_t footer_meta[20];
    put_be64(footer_meta, index_offset);
    put_be64(footer_meta + 8, index_size);
    put_be32(footer_meta + 16, index_crc32);

    const uint8_t *meta_dom = (const uint8_t *)SBA_DOMAIN_IDXMETA;
    const size_t meta_dom_len = strlen(SBA_DOMAIN_IDXMETA);

    if (has_key && key && key_len > 0) {
        uint8_t mac_key[32];
        sba_sha256_ctx kctx;
        sba_sha256_init(&kctx);
        sba_sha256_update(&kctx, (const uint8_t *)SBA_DOMAIN_IDXMAC, strlen(SBA_DOMAIN_IDXMAC));
        sba_sha256_update(&kctx, salt, SBA_SALT_LEN);
        sba_sha256_update(&kctx, nonce_seed, SBA_NONCE_SEED_LEN);
        sba_sha256_update(&kctx, key, key_len);
        sba_sha256_final(&kctx, mac_key);

        uint8_t ipad[64], opad[64];
        for (int i = 0; i < 64; i++) {
            uint8_t kb = (i < 32) ? mac_key[i] : 0u;
            ipad[i] = (uint8_t)(kb ^ 0x36u);
            opad[i] = (uint8_t)(kb ^ 0x5Cu);
        }
        uint8_t inner[32];
        sba_sha256_ctx ictx;
        sba_sha256_init(&ictx);
        sba_sha256_update(&ictx, ipad, 64);
        sba_sha256_update(&ictx, meta_dom, meta_dom_len);
        sba_sha256_update(&ictx, hdr_zeroed, sizeof(hdr_zeroed));
        sba_sha256_update(&ictx, footer_meta, sizeof(footer_meta));
        sba_sha256_update(&ictx, index_bytes, index_len);
        sba_sha256_final(&ictx, inner);

        sba_sha256_ctx octx;
        sba_sha256_init(&octx);
        sba_sha256_update(&octx, opad, 64);
        sba_sha256_update(&octx, inner, 32);
        sba_sha256_final(&octx, out);

        memset(mac_key, 0, sizeof(mac_key));
        memset(ipad, 0, sizeof(ipad));
        memset(opad, 0, sizeof(opad));
    } else {
        sba_sha256_ctx ctx;
        sba_sha256_init(&ctx);
        sba_sha256_update(&ctx, meta_dom, meta_dom_len);
        sba_sha256_update(&ctx, hdr_zeroed, sizeof(hdr_zeroed));
        sba_sha256_update(&ctx, footer_meta, sizeof(footer_meta));
        sba_sha256_update(&ctx, index_bytes, index_len);
        sba_sha256_final(&ctx, out);
    }
}

void sba_derive_chunk_nonce(
    const uint8_t nonce_seed[16],
    uint64_t entry_order,
    const uint8_t *entry_name, size_t entry_name_len,
    uint64_t chunk_index,
    uint8_t out_nonce[32]
) {
    uint8_t order_and_len[12];
    uint8_t idx_be[8];
    put_be64(order_and_len, entry_order);
    put_be32(order_and_len + 8, (uint32_t)entry_name_len);
    put_be64(idx_be, chunk_index);
    sba_sha256_ctx ctx;
    sba_sha256_init(&ctx);
    sba_sha256_update(&ctx, (const uint8_t *)SBA_DOMAIN_NONCE, strlen(SBA_DOMAIN_NONCE));
    sba_sha256_update(&ctx, nonce_seed, SBA_NONCE_SEED_LEN);
    sba_sha256_update(&ctx, order_and_len, sizeof(order_and_len));
    if (entry_name && entry_name_len > 0) {
        sba_sha256_update(&ctx, entry_name, entry_name_len);
    }
    sba_sha256_update(&ctx, idx_be, sizeof(idx_be));
    sba_sha256_final(&ctx, out_nonce);
}

size_t sba_build_chunk_aad(
    uint64_t entry_order,
    const uint8_t *entry_name, size_t entry_name_len,
    uint64_t chunk_index,
    uint64_t plaintext_len,
    uint8_t *out_aad
) {
    const size_t dlen = strlen(SBA_DOMAIN_AAD);
    size_t pos = 0;
    memcpy(out_aad + pos, SBA_DOMAIN_AAD, dlen);
    pos += dlen;
    put_be64(out_aad + pos, entry_order);
    pos += 8;
    put_be32(out_aad + pos, (uint32_t)entry_name_len);
    pos += 4;
    if (entry_name && entry_name_len > 0) {
        memcpy(out_aad + pos, entry_name, entry_name_len);
        pos += entry_name_len;
    }
    put_be64(out_aad + pos, chunk_index);
    pos += 8;
    put_be64(out_aad + pos, plaintext_len);
    pos += 8;
    return pos;
}

int sba_aegis256_seal_chunk(
    const uint8_t key[32],
    const uint8_t nonce_seed[16],
    uint64_t entry_order,
    const uint8_t *entry_name, size_t entry_name_len,
    uint64_t chunk_index,
    const uint8_t *plain, size_t plain_len,
    uint8_t *out_cipher_with_tag
) {
    sba_crypto_init();
    uint8_t nonce[32];
    sba_derive_chunk_nonce(nonce_seed, entry_order, entry_name, entry_name_len, chunk_index, nonce);
    size_t aad_need = strlen(SBA_DOMAIN_AAD) + 12u + entry_name_len + 16u;
    uint8_t stack_aad[256];
    uint8_t *aad = (aad_need <= sizeof(stack_aad)) ? stack_aad : (uint8_t *)malloc(aad_need);
    if (!aad) return -1;
    size_t aad_len = sba_build_chunk_aad(entry_order, entry_name, entry_name_len, chunk_index, (uint64_t)plain_len, aad);
    int rc = aegis256_encrypt(out_cipher_with_tag, SBA_AEGIS_TAG_LEN, plain, plain_len, aad, aad_len, nonce, key);
    if (aad != stack_aad) free(aad);
    return rc;
}

int sba_aegis256_open_chunk(
    const uint8_t key[32],
    const uint8_t nonce_seed[16],
    uint64_t entry_order,
    const uint8_t *entry_name, size_t entry_name_len,
    uint64_t chunk_index,
    const uint8_t *cipher_with_tag, size_t cipher_with_tag_len,
    uint8_t *out_plain
) {
    if (cipher_with_tag_len < SBA_AEGIS_TAG_LEN) return -1;
    sba_crypto_init();
    size_t plain_len = cipher_with_tag_len - SBA_AEGIS_TAG_LEN;
    uint8_t nonce[32];
    sba_derive_chunk_nonce(nonce_seed, entry_order, entry_name, entry_name_len, chunk_index, nonce);
    size_t aad_need = strlen(SBA_DOMAIN_AAD) + 12u + entry_name_len + 16u;
    uint8_t stack_aad[256];
    uint8_t *aad = (aad_need <= sizeof(stack_aad)) ? stack_aad : (uint8_t *)malloc(aad_need);
    if (!aad) return -1;
    size_t aad_len = sba_build_chunk_aad(entry_order, entry_name, entry_name_len, chunk_index, (uint64_t)plain_len, aad);
    int rc = aegis256_decrypt(out_plain, cipher_with_tag, cipher_with_tag_len, SBA_AEGIS_TAG_LEN, aad, aad_len, nonce, key);
    if (aad != stack_aad) free(aad);
    return rc;
}
