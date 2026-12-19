package com.revbackup.core.sba

import java.security.MessageDigest

/**
 * Test-only pure-Kotlin RFC 9502 AEGIS-256 (32B key, 32B nonce, 16B tag) matching libaegis byte-for-byte.
 * Lives exclusively under src/test so it can never be packaged into release APKs.
 */
internal object SbaAegis256 {
    private val C0 = byteArrayOf(
        0x00, 0x01, 0x01, 0x02, 0x03, 0x05, 0x08, 0x0d,
        0x15, 0x22, 0x37, 0x59.toByte(), 0x90.toByte(), 0xe9.toByte(), 0x79, 0x62
    )
    private val C1 = byteArrayOf(
        0xdb.toByte(), 0x3d, 0x18, 0x55, 0x6d, 0xc2.toByte(), 0x2f, 0xf1.toByte(),
        0x20, 0x11, 0x31, 0x42, 0x73, 0xb5.toByte(), 0x28, 0xdd.toByte()
    )

    private val SBOX = intArrayOf(
        0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
        0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
        0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
        0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
        0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
        0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
        0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
        0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
        0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
        0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
        0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
        0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
        0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
        0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
        0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
        0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16
    )

    private fun xtime(b: Int): Int = ((b shl 1) xor (if ((b and 0x80) != 0) 0x1b else 0)) and 0xFF

    private fun aesEnc(state: ByteArray, roundKey: ByteArray): ByteArray {
        val s = IntArray(16) { SBOX[state[it].toInt() and 0xFF] }
        val t = IntArray(16)
        t[0] = s[0];  t[1] = s[5];  t[2] = s[10]; t[3] = s[15]
        t[4] = s[4];  t[5] = s[9];  t[6] = s[14]; t[7] = s[3]
        t[8] = s[8];  t[9] = s[13]; t[10] = s[2]; t[11] = s[7]
        t[12] = s[12]; t[13] = s[1]; t[14] = s[6]; t[15] = s[11]
        val out = ByteArray(16)
        for (c in 0 until 4) {
            val i = c * 4
            val a0 = t[i]; val a1 = t[i + 1]; val a2 = t[i + 2]; val a3 = t[i + 3]
            val x = a0 xor a1 xor a2 xor a3
            out[i]     = (a0 xor xtime(a0 xor a1) xor x xor (roundKey[i].toInt() and 0xFF)).toByte()
            out[i + 1] = (a1 xor xtime(a1 xor a2) xor x xor (roundKey[i + 1].toInt() and 0xFF)).toByte()
            out[i + 2] = (a2 xor xtime(a2 xor a3) xor x xor (roundKey[i + 2].toInt() and 0xFF)).toByte()
            out[i + 3] = (a3 xor xtime(a3 xor a0) xor x xor (roundKey[i + 3].toInt() and 0xFF)).toByte()
        }
        return out
    }

    private fun xor16(a: ByteArray, b: ByteArray): ByteArray =
        ByteArray(16) { (a[it].toInt() xor b[it].toInt()).toByte() }

    private fun and16(a: ByteArray, b: ByteArray): ByteArray =
        ByteArray(16) { (a[it].toInt() and b[it].toInt()).toByte() }

    private fun le64(v: Long): ByteArray = ByteArray(8) { ((v ushr (it * 8)) and 0xFFL).toByte() }

    private class State(key: ByteArray, nonce: ByteArray) {
        val s = Array(6) { ByteArray(16) }

        init {
            val k0 = key.copyOfRange(0, 16)
            val k1 = key.copyOfRange(16, 32)
            val n0 = nonce.copyOfRange(0, 16)
            val n1 = nonce.copyOfRange(16, 32)
            val k0n0 = xor16(k0, n0)
            val k1n1 = xor16(k1, n1)
            s[0] = k0n0
            s[1] = k1n1
            s[2] = C1.copyOf()
            s[3] = C0.copyOf()
            s[4] = xor16(k0, C0)
            s[5] = xor16(k1, C1)
            repeat(4) {
                update(k0)
                update(k1)
                update(k0n0)
                update(k1n1)
            }
        }

        fun update(m: ByteArray) {
            val tmp = s[5]
            s[5] = aesEnc(s[4], s[5])
            s[4] = aesEnc(s[3], s[4])
            s[3] = aesEnc(s[2], s[3])
            s[2] = aesEnc(s[1], s[2])
            s[1] = aesEnc(s[0], s[1])
            s[0] = xor16(aesEnc(tmp, s[0]), m)
        }

        fun keystream(): ByteArray = xor16(xor16(s[1], s[4]), xor16(s[5], and16(s[2], s[3])))

        fun mac(adLenBits: Long, msgLenBits: Long): ByteArray {
            val t = xor16(s[3], le64(adLenBits) + le64(msgLenBits))
            repeat(7) { update(t) }
            return xor16(xor16(xor16(s[0], s[1]), xor16(s[2], s[3])), xor16(s[4], s[5]))
        }
    }

    fun encrypt(key: ByteArray, nonce: ByteArray, ad: ByteArray, plain: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == 32)
        val st = State(key, nonce)
        var off = 0
        while (off < ad.size) {
            val blk = ByteArray(16)
            val take = minOf(16, ad.size - off)
            System.arraycopy(ad, off, blk, 0, take)
            st.update(blk)
            off += 16
        }
        val out = ByteArray(plain.size + 16)
        off = 0
        while (off < plain.size) {
            val z = st.keystream()
            val blk = ByteArray(16)
            val take = minOf(16, plain.size - off)
            System.arraycopy(plain, off, blk, 0, take)
            for (i in 0 until take) {
                out[off + i] = (blk[i].toInt() xor z[i].toInt()).toByte()
            }
            st.update(blk)
            off += 16
        }
        val tag = st.mac(ad.size.toLong() * 8L, plain.size.toLong() * 8L)
        System.arraycopy(tag, 0, out, plain.size, 16)
        return out
    }

    fun decrypt(key: ByteArray, nonce: ByteArray, ad: ByteArray, cipherWithTag: ByteArray): ByteArray? {
        if (key.size != 32 || nonce.size != 32 || cipherWithTag.size < 16) return null
        val plainLen = cipherWithTag.size - 16
        val st = State(key, nonce)
        var off = 0
        while (off < ad.size) {
            val blk = ByteArray(16)
            val take = minOf(16, ad.size - off)
            System.arraycopy(ad, off, blk, 0, take)
            st.update(blk)
            off += 16
        }
        val plain = ByteArray(plainLen)
        off = 0
        while (off < plainLen) {
            val z = st.keystream()
            val blk = ByteArray(16)
            val take = minOf(16, plainLen - off)
            for (i in 0 until take) {
                val p = (cipherWithTag[off + i].toInt() xor z[i].toInt()).toByte()
                blk[i] = p
                plain[off + i] = p
            }
            st.update(blk)
            off += 16
        }
        val expected = st.mac(ad.size.toLong() * 8L, plainLen.toLong() * 8L)
        val actual = cipherWithTag.copyOfRange(plainLen, cipherWithTag.size)
        return if (MessageDigest.isEqual(expected, actual)) plain else null
    }
}
