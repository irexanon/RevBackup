#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "sba_crypto.h"
#include "sba_tar_fd.h"

JNIEXPORT jboolean JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeAvailable(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    sba_crypto_init();
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeCrc32(JNIEnv *env, jclass clazz, jbyteArray data) {
    (void)clazz;
    if (!data) return 0;
    jsize len = (*env)->GetArrayLength(env, data);
    jbyte *ptr = (*env)->GetByteArrayElements(env, data, NULL);
    uint32_t crc = sba_crc32((const uint8_t *)ptr, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, data, ptr, JNI_ABORT);
    return (jint)crc;
}

JNIEXPORT jbyteArray JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeArgon2idDerive(
    JNIEnv *env, jclass clazz,
    jbyteArray password, jbyteArray salt,
    jint iterations, jint memoryKib, jint parallelism, jint outLen
) {
    (void)clazz;
    if (!password || !salt || outLen < 16 || outLen > 128) return NULL;
    jsize plen = (*env)->GetArrayLength(env, password);
    jsize slen = (*env)->GetArrayLength(env, salt);
    if (slen != (jsize)SBA_SALT_LEN) return NULL;
    jbyte *pptr = (*env)->GetByteArrayElements(env, password, NULL);
    jbyte *sptr = (*env)->GetByteArrayElements(env, salt, NULL);
    uint8_t out[128];
    int rc = sba_argon2id_derive(
        (const char *)pptr, (size_t)plen,
        (const uint8_t *)sptr,
        (uint32_t)iterations, (uint32_t)memoryKib, (uint32_t)parallelism,
        out, (size_t)outLen
    );
    (*env)->ReleaseByteArrayElements(env, password, pptr, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, salt, sptr, JNI_ABORT);
    if (rc != 0) return NULL;
    jbyteArray res = (*env)->NewByteArray(env, outLen);
    if (res) (*env)->SetByteArrayRegion(env, res, 0, outLen, (const jbyte *)out);
    memset(out, 0, sizeof(out));
    return res;
}

JNIEXPORT jbyteArray JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeAegis256SealChunk(
    JNIEnv *env, jclass clazz,
    jbyteArray key, jbyteArray nonceSeed,
    jlong entryOrder, jbyteArray entryNameUtf8, jlong chunkIndex,
    jbyteArray plain
) {
    (void)clazz;
    if (!key || !nonceSeed || !entryNameUtf8 || !plain) return NULL;
    if ((*env)->GetArrayLength(env, key) != 32 || (*env)->GetArrayLength(env, nonceSeed) != 16) return NULL;
    jsize nlen = (*env)->GetArrayLength(env, entryNameUtf8);
    jsize plen = (*env)->GetArrayLength(env, plain);
    jbyte *kptr = (*env)->GetByteArrayElements(env, key, NULL);
    jbyte *nptr = (*env)->GetByteArrayElements(env, nonceSeed, NULL);
    jbyte *eptr = (*env)->GetByteArrayElements(env, entryNameUtf8, NULL);
    jbyte *pptr = (*env)->GetByteArrayElements(env, plain, NULL);
    size_t clen = (size_t)plen + SBA_AEGIS_TAG_LEN;
    uint8_t *cbuf = (uint8_t *)malloc(clen);
    jbyteArray res = NULL;
    if (cbuf && sba_aegis256_seal_chunk(
            (const uint8_t *)kptr, (const uint8_t *)nptr,
            (uint64_t)entryOrder, (const uint8_t *)eptr, (size_t)nlen, (uint64_t)chunkIndex,
            (const uint8_t *)pptr, (size_t)plen, cbuf) == 0) {
        res = (*env)->NewByteArray(env, (jsize)clen);
        if (res) (*env)->SetByteArrayRegion(env, res, 0, (jsize)clen, (const jbyte *)cbuf);
    }
    free(cbuf);
    (*env)->ReleaseByteArrayElements(env, key, kptr, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, nonceSeed, nptr, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, entryNameUtf8, eptr, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, plain, pptr, JNI_ABORT);
    return res;
}

JNIEXPORT jbyteArray JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeAegis256OpenChunk(
    JNIEnv *env, jclass clazz,
    jbyteArray key, jbyteArray nonceSeed,
    jlong entryOrder, jbyteArray entryNameUtf8, jlong chunkIndex,
    jbyteArray cipherWithTag
) {
    (void)clazz;
    if (!key || !nonceSeed || !entryNameUtf8 || !cipherWithTag) return NULL;
    if ((*env)->GetArrayLength(env, key) != 32 || (*env)->GetArrayLength(env, nonceSeed) != 16) return NULL;
    jsize nlen = (*env)->GetArrayLength(env, entryNameUtf8);
    jsize clen = (*env)->GetArrayLength(env, cipherWithTag);
    if (clen < (jsize)SBA_AEGIS_TAG_LEN) return NULL;
    size_t plen = (size_t)clen - SBA_AEGIS_TAG_LEN;
    jbyte *kptr = (*env)->GetByteArrayElements(env, key, NULL);
    jbyte *nptr = (*env)->GetByteArrayElements(env, nonceSeed, NULL);
    jbyte *eptr = (*env)->GetByteArrayElements(env, entryNameUtf8, NULL);
    jbyte *cptr = (*env)->GetByteArrayElements(env, cipherWithTag, NULL);
    uint8_t *pbuf = (uint8_t *)malloc(plen > 0 ? plen : 1);
    jbyteArray res = NULL;
    if (pbuf && sba_aegis256_open_chunk(
            (const uint8_t *)kptr, (const uint8_t *)nptr,
            (uint64_t)entryOrder, (const uint8_t *)eptr, (size_t)nlen, (uint64_t)chunkIndex,
            (const uint8_t *)cptr, (size_t)clen, pbuf) == 0) {
        res = (*env)->NewByteArray(env, (jsize)plen);
        if (res && plen > 0) (*env)->SetByteArrayRegion(env, res, 0, (jsize)plen, (const jbyte *)pbuf);
    }
    free(pbuf);
    (*env)->ReleaseByteArrayElements(env, key, kptr, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, nonceSeed, nptr, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, entryNameUtf8, eptr, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, cipherWithTag, cptr, JNI_ABORT);
    return res;
}

JNIEXPORT jlong JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeCreateProgressHandle(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return (jlong)(intptr_t)sba_progress_create();
}

JNIEXPORT jlongArray JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeReadProgress(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    sba_progress_t *p = (sba_progress_t *)(intptr_t)handle;
    jlong vals[5] = { 0, 0, 0, 1, -1 };
    if (p) {
        vals[0] = (jlong)atomic_load(&p->bytes_processed);
        vals[1] = (jlong)atomic_load(&p->entries_processed);
        vals[2] = (jlong)atomic_load(&p->warnings);
        vals[3] = (jlong)atomic_load(&p->done);
        vals[4] = (jlong)atomic_load(&p->error_code);
    }
    jlongArray arr = (*env)->NewLongArray(env, 5);
    if (arr) (*env)->SetLongArrayRegion(env, arr, 0, 5, vals);
    return arr;
}

JNIEXPORT jstring JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeReadProgressError(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    sba_progress_t *p = (sba_progress_t *)(intptr_t)handle;
    if (!p || p->error_msg[0] == '\0') return (*env)->NewStringUTF(env, "");
    return (*env)->NewStringUTF(env, p->error_msg);
}

JNIEXPORT void JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeCancelProgress(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    sba_progress_cancel((sba_progress_t *)(intptr_t)handle);
}

JNIEXPORT void JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeDestroyProgressHandle(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    sba_progress_destroy((sba_progress_t *)(intptr_t)handle);
}

static const char **copy_jstring_array(JNIEnv *env, jobjectArray arr, int *out_count) {
    if (!arr) { *out_count = 0; return NULL; }
    int n = (*env)->GetArrayLength(env, arr);
    const char **out = (const char **)calloc((size_t)(n > 0 ? n : 1), sizeof(char *));
    if (!out) { *out_count = 0; return NULL; }
    for (int i = 0; i < n; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        if (s) {
            const char *c = (*env)->GetStringUTFChars(env, s, NULL);
            out[i] = c ? strdup(c) : strdup("");
            if (c) (*env)->ReleaseStringUTFChars(env, s, c);
            (*env)->DeleteLocalRef(env, s);
        } else {
            out[i] = strdup("");
        }
    }
    *out_count = n;
    return out;
}

static void free_cstr_array(const char **arr, int n) {
    if (!arr) return;
    for (int i = 0; i < n; i++) free((void *)arr[i]);
    free(arr);
}

JNIEXPORT jint JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativePackTreeToFd(
    JNIEnv *env, jclass clazz,
    jint outFd,
    jobjectArray sourceDirs,
    jobjectArray entryNames,
    jboolean excludeCache,
    jint zstdLevel,
    jint encMethod,
    jstring passphrase,
    jint argon2Iters,
    jint argon2MemKib,
    jint argon2Par,
    jint chunkSize,
    jstring archiveMetaJson,
    jlong progressHandle
) {
    (void)clazz;
    int sc = 0, ec = 0;
    const char **sdirs = copy_jstring_array(env, sourceDirs, &sc);
    const char **enames = copy_jstring_array(env, entryNames, &ec);
    const char *pass = passphrase ? (*env)->GetStringUTFChars(env, passphrase, NULL) : NULL;
    const char *meta = archiveMetaJson ? (*env)->GetStringUTFChars(env, archiveMetaJson, NULL) : NULL;
    int n = (sc < ec) ? sc : ec;
    int rc = sba_pack_trees_to_fd(
        (int)outFd, sdirs, enames, n,
        excludeCache ? 1 : 0, (int)zstdLevel, (int)encMethod, pass,
        (uint32_t)argon2Iters, (uint32_t)argon2MemKib, (uint32_t)argon2Par,
        (uint32_t)chunkSize, meta,
        (sba_progress_t *)(intptr_t)progressHandle
    );
    if (meta) (*env)->ReleaseStringUTFChars(env, archiveMetaJson, meta);
    if (pass) (*env)->ReleaseStringUTFChars(env, passphrase, pass);
    free_cstr_array(enames, ec);
    free_cstr_array(sdirs, sc);
    return (jint)rc;
}

JNIEXPORT jint JNICALL
Java_com_revbackup_core_sba_RevNativeBridge_nativeUnpackFdToTree(
    JNIEnv *env, jclass clazz,
    jint inFd,
    jobjectArray entryNames,
    jobjectArray targetDirs,
    jstring passphrase,
    jint targetUid,
    jint targetGid,
    jint cacheGid,
    jboolean restoreSelinux,
    jlong progressHandle
) {
    (void)clazz;
    int ec = 0, tc = 0;
    const char **enames = copy_jstring_array(env, entryNames, &ec);
    const char **tdirs = copy_jstring_array(env, targetDirs, &tc);
    const char *pass = passphrase ? (*env)->GetStringUTFChars(env, passphrase, NULL) : NULL;
    int n = (ec < tc) ? ec : tc;
    int rc = sba_unpack_fd_to_trees(
        (int)inFd, enames, tdirs, n, pass,
        (int)targetUid, (int)targetGid, (int)cacheGid,
        restoreSelinux ? 1 : 0,
        (sba_progress_t *)(intptr_t)progressHandle
    );
    if (pass) (*env)->ReleaseStringUTFChars(env, passphrase, pass);
    free_cstr_array(tdirs, tc);
    free_cstr_array(enames, ec);
    return (jint)rc;
}
