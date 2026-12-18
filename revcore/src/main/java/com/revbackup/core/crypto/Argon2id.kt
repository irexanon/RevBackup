package com.revbackup.core.crypto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-Kotlin RFC 9106 Argon2id KDF + RFC 7693 BLAKE2b implementation.
 * Zero native JNI dependency; verified against official RFC 9106 Section 5.3 test vectors.
 * Executes lanes concurrently within each RFC 9106 sync-point slice when `parallelism > 1`.
 */
object Argon2id {
    const val TYPE_ARGON2ID = 2
    const val VERSION_13 = 0x13
    const val BLOCK_SIZE_LONGS = 128 // 1024 bytes = 128 * 8-byte longs
    const val SYNC_POINTS = 4

    const val DEFAULT_MEMORY_KIB = 32 * 1024 // 32 MiB — safe on all Android devices
    const val DEFAULT_ITERATIONS = 3
    const val DEFAULT_PARALLELISM = 2

    private val workerCounter = AtomicInteger(1)
    private val laneExecutor by lazy {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        Executors.newFixedThreadPool(
            threads,
            ThreadFactory { runnable ->
                Thread(runnable, "RevArgon2idLane-${workerCounter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
        )
    }

    fun derive(
        password: CharArray,
        salt: ByteArray,
        memoryKiB: Int = DEFAULT_MEMORY_KIB,
        iterations: Int = DEFAULT_ITERATIONS,
        parallelism: Int = DEFAULT_PARALLELISM,
        outputLength: Int = 32,
        secret: ByteArray = ByteArray(0),
        associatedData: ByteArray = ByteArray(0)
    ): ByteArray {
        val pwdBytes = String(password).toByteArray(Charsets.UTF_8)
        return try {
            deriveRaw(
                password = pwdBytes,
                salt = salt,
                memoryKiB = memoryKiB,
                iterations = iterations,
                parallelism = parallelism,
                outputLength = outputLength,
                secret = secret,
                associatedData = associatedData
            )
        } finally {
            Arrays.fill(pwdBytes, 0.toByte())
        }
    }

    fun deriveRaw(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int = DEFAULT_MEMORY_KIB,
        iterations: Int = DEFAULT_ITERATIONS,
        parallelism: Int = DEFAULT_PARALLELISM,
        outputLength: Int = 32,
        secret: ByteArray = ByteArray(0),
        associatedData: ByteArray = ByteArray(0)
    ): ByteArray {
        require(parallelism in 1..255) { "ERR_KDF: Invalid parallelism $parallelism" }
        require(iterations >= 1) { "ERR_KDF: Invalid iterations $iterations" }
        require(salt.size >= 8) { "ERR_KDF: Salt must be >= 8 bytes" }
        require(outputLength in 4..1024) { "ERR_KDF: Invalid outputLength $outputLength" }
        val minBlocks = 8 * parallelism
        val totalBlocksRaw = maxOf(memoryKiB, minBlocks)
        val q = totalBlocksRaw / parallelism
        val segmentLength = q / SYNC_POINTS
        val laneLength = segmentLength * SYNC_POINTS
        val memoryBlocks = laneLength * parallelism

        // H0 = BLAKE2b-64(p, T, m, t, v, y, |P|, P, |S|, S, |K|, K, |X|, X)
        val h0Input = ByteBuffer.allocate(
            4 * 6 + 4 + password.size + 4 + salt.size + 4 + secret.size + 4 + associatedData.size
        ).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(parallelism)
            putInt(outputLength)
            putInt(memoryKiB)
            putInt(iterations)
            putInt(VERSION_13)
            putInt(TYPE_ARGON2ID)
            putInt(password.size); put(password)
            putInt(salt.size); put(salt)
            putInt(secret.size); put(secret)
            putInt(associatedData.size); put(associatedData)
        }.array()
        val h0 = blake2bHash(h0Input, 64)
        Arrays.fill(h0Input, 0.toByte())

        // Memory matrix flattened: memoryBlocks * 128 longs
        val memory = LongArray(memoryBlocks * BLOCK_SIZE_LONGS)
        val h0Seed = ByteArray(72)
        System.arraycopy(h0, 0, h0Seed, 0, 64)

        val tmpBlockBytes = ByteArray(1024)
        for (lane in 0 until parallelism) {
            // Block 0 of lane: H'(1024, H0 || LE32(0) || LE32(lane))
            putLe32(h0Seed, 64, 0)
            putLe32(h0Seed, 68, lane)
            hPrime(h0Seed, 1024, tmpBlockBytes)
            bytesToBlock(tmpBlockBytes, memory, lane * laneLength)

            // Block 1 of lane: H'(1024, H0 || LE32(1) || LE32(lane))
            putLe32(h0Seed, 64, 1)
            hPrime(h0Seed, 1024, tmpBlockBytes)
            bytesToBlock(tmpBlockBytes, memory, lane * laneLength + 1)
        }
        Arrays.fill(h0, 0.toByte())
        Arrays.fill(h0Seed, 0.toByte())
        Arrays.fill(tmpBlockBytes, 0.toByte())

        val zeroBlock = LongArray(BLOCK_SIZE_LONGS)
        val singleR = if (parallelism == 1) LongArray(BLOCK_SIZE_LONGS) else null
        val singleZ = if (parallelism == 1) LongArray(BLOCK_SIZE_LONGS) else null
        val singleAddrIn = if (parallelism == 1) LongArray(BLOCK_SIZE_LONGS) else null
        val singleAddrBlk = if (parallelism == 1) LongArray(BLOCK_SIZE_LONGS) else null

        try {
            for (pass in 0 until iterations) {
                for (slice in 0 until SYNC_POINTS) {
                    if (parallelism == 1) {
                        computeLaneSlice(
                            pass = pass,
                            slice = slice,
                            lane = 0,
                            memory = memory,
                            laneLength = laneLength,
                            segmentLength = segmentLength,
                            memoryBlocks = memoryBlocks,
                            iterations = iterations,
                            parallelism = 1,
                            zeroBlock = zeroBlock,
                            r = singleR!!,
                            z = singleZ!!,
                            addrInput = singleAddrIn!!,
                            addrBlock = singleAddrBlk!!
                        )
                    } else {
                        val tasks = ArrayList<Callable<Unit>>(parallelism)
                        for (lane in 0 until parallelism) {
                            tasks.add(
                                Callable {
                                    val r = LongArray(BLOCK_SIZE_LONGS)
                                    val z = LongArray(BLOCK_SIZE_LONGS)
                                    val addrInput = LongArray(BLOCK_SIZE_LONGS)
                                    val addrBlock = LongArray(BLOCK_SIZE_LONGS)
                                    try {
                                        computeLaneSlice(
                                            pass = pass,
                                            slice = slice,
                                            lane = lane,
                                            memory = memory,
                                            laneLength = laneLength,
                                            segmentLength = segmentLength,
                                            memoryBlocks = memoryBlocks,
                                            iterations = iterations,
                                            parallelism = parallelism,
                                            zeroBlock = zeroBlock,
                                            r = r,
                                            z = z,
                                            addrInput = addrInput,
                                            addrBlock = addrBlock
                                        )
                                    } finally {
                                        Arrays.fill(r, 0L)
                                        Arrays.fill(z, 0L)
                                        Arrays.fill(addrInput, 0L)
                                        Arrays.fill(addrBlock, 0L)
                                    }
                                }
                            )
                        }
                        val futures = laneExecutor.invokeAll(tasks)
                        for (f in futures) {
                            f.get()
                        }
                    }
                }
            }

            // Finalize: XOR last block of every lane
            val finalBlock = LongArray(BLOCK_SIZE_LONGS)
            for (lane in 0 until parallelism) {
                val lastBlockOffset = (lane * laneLength + laneLength - 1) * BLOCK_SIZE_LONGS
                for (k in 0 until BLOCK_SIZE_LONGS) {
                    finalBlock[k] = finalBlock[k] xor memory[lastBlockOffset + k]
                }
            }
            val finalBytes = ByteArray(1024)
            blockToBytes(finalBlock, finalBytes)
            val out = ByteArray(outputLength)
            hPrime(finalBytes, outputLength, out)
            Arrays.fill(finalBlock, 0L)
            Arrays.fill(finalBytes, 0.toByte())
            return out
        } finally {
            Arrays.fill(memory, 0L)
            singleR?.let { Arrays.fill(it, 0L) }
            singleZ?.let { Arrays.fill(it, 0L) }
            singleAddrIn?.let { Arrays.fill(it, 0L) }
            singleAddrBlk?.let { Arrays.fill(it, 0L) }
        }
    }

    private fun computeLaneSlice(
        pass: Int,
        slice: Int,
        lane: Int,
        memory: LongArray,
        laneLength: Int,
        segmentLength: Int,
        memoryBlocks: Int,
        iterations: Int,
        parallelism: Int,
        zeroBlock: LongArray,
        r: LongArray,
        z: LongArray,
        addrInput: LongArray,
        addrBlock: LongArray
    ) {
        val dataIndependent = (pass == 0 && slice < SYNC_POINTS / 2)
        val startIdx = if (pass == 0 && slice == 0) 2 else 0
        val baseOffset = slice * segmentLength
        var addrCounter = 0

        fun nextAddresses(counter: Int) {
            Arrays.fill(addrInput, 0L)
            addrInput[0] = pass.toLong()
            addrInput[1] = lane.toLong()
            addrInput[2] = slice.toLong()
            addrInput[3] = memoryBlocks.toLong()
            addrInput[4] = iterations.toLong()
            addrInput[5] = TYPE_ARGON2ID.toLong()
            addrInput[6] = counter.toLong()
            compressGInto(zeroBlock, 0, addrInput, 0, addrBlock, r, z)
            System.arraycopy(addrBlock, 0, addrInput, 0, BLOCK_SIZE_LONGS)
            compressGInto(zeroBlock, 0, addrInput, 0, addrBlock, r, z)
        }

        if (dataIndependent && startIdx == 2) {
            addrCounter = 1
            nextAddresses(addrCounter)
        }

        var curBlock = lane * laneLength + baseOffset + startIdx
        var prevBlock = if (curBlock == lane * laneLength) {
            lane * laneLength + laneLength - 1
        } else {
            curBlock - 1
        }

        for (index in startIdx until segmentLength) {
            val pseudoRand: Long = if (dataIndependent) {
                val mod = index % BLOCK_SIZE_LONGS
                if (mod == 0) {
                    addrCounter++
                    nextAddresses(addrCounter)
                }
                addrBlock[mod]
            } else {
                memory[prevBlock * BLOCK_SIZE_LONGS]
            }

            val refLane = if (pass == 0 && slice == 0) {
                lane
            } else {
                ((pseudoRand ushr 32) and 0xFFFF_FFFFL).toInt().let {
                    Integer.remainderUnsigned(it, parallelism)
                }
            }

            val referenceAreaSize = if (pass == 0) {
                if (slice == 0) {
                    index - 1
                } else if (refLane == lane) {
                    baseOffset + index - 1
                } else {
                    baseOffset + (if (index == 0) -1 else 0)
                }
            } else {
                if (refLane == lane) {
                    laneLength - segmentLength + index - 1
                } else {
                    laneLength - segmentLength + (if (index == 0) -1 else 0)
                }
            }

            val j1 = pseudoRand and 0xFFFF_FFFFL
            val x = (j1 * j1) ushr 32
            val y = (referenceAreaSize.toLong() * x) ushr 32
            val relativePos = referenceAreaSize - 1 - y.toInt()
            val startPos = if (pass != 0 && slice != SYNC_POINTS - 1) {
                (slice + 1) * segmentLength
            } else {
                0
            }
            val refIndex = (startPos + relativePos) % laneLength
            val refBlock = refLane * laneLength + refIndex

            if (pass == 0) {
                compressGInto(
                    memory, prevBlock * BLOCK_SIZE_LONGS,
                    memory, refBlock * BLOCK_SIZE_LONGS,
                    memory, curBlock * BLOCK_SIZE_LONGS,
                    r, z
                )
            } else {
                compressGIntoXor(
                    memory, prevBlock * BLOCK_SIZE_LONGS,
                    memory, refBlock * BLOCK_SIZE_LONGS,
                    memory, curBlock * BLOCK_SIZE_LONGS,
                    r, z
                )
            }

            prevBlock = curBlock
            curBlock++
        }
    }

    private fun compressGInto(
        xArr: LongArray, xOff: Int,
        yArr: LongArray, yOff: Int,
        outArr: LongArray, outOff: Int,
        r: LongArray, z: LongArray
    ) {
        for (i in 0 until BLOCK_SIZE_LONGS) {
            val v = xArr[xOff + i] xor yArr[yOff + i]
            r[i] = v
            z[i] = v
        }
        applyPermutationP(z)
        for (i in 0 until BLOCK_SIZE_LONGS) {
            outArr[outOff + i] = r[i] xor z[i]
        }
    }

    private fun compressGInto(
        xArr: LongArray, xOff: Int,
        yArr: LongArray, yOff: Int,
        outArr: LongArray,
        r: LongArray, z: LongArray
    ) = compressGInto(xArr, xOff, yArr, yOff, outArr, 0, r, z)

    private fun compressGIntoXor(
        xArr: LongArray, xOff: Int,
        yArr: LongArray, yOff: Int,
        outArr: LongArray, outOff: Int,
        r: LongArray, z: LongArray
    ) {
        for (i in 0 until BLOCK_SIZE_LONGS) {
            val v = xArr[xOff + i] xor yArr[yOff + i]
            r[i] = v
            z[i] = v
        }
        applyPermutationP(z)
        for (i in 0 until BLOCK_SIZE_LONGS) {
            outArr[outOff + i] = outArr[outOff + i] xor r[i] xor z[i]
        }
    }

    private fun applyPermutationP(z: LongArray) {
        // 8 rows of 16 64-bit words
        for (row in 0 until 8) {
            val base = row * 16
            blakeRound(z,
                base + 0, base + 1, base + 2, base + 3,
                base + 4, base + 5, base + 6, base + 7,
                base + 8, base + 9, base + 10, base + 11,
                base + 12, base + 13, base + 14, base + 15
            )
        }
        // 8 columns of 16 64-bit words (paired across 8 rows)
        for (col in 0 until 8) {
            val c = col * 2
            blakeRound(z,
                0 * 16 + c, 0 * 16 + c + 1,
                1 * 16 + c, 1 * 16 + c + 1,
                2 * 16 + c, 2 * 16 + c + 1,
                3 * 16 + c, 3 * 16 + c + 1,
                4 * 16 + c, 4 * 16 + c + 1,
                5 * 16 + c, 5 * 16 + c + 1,
                6 * 16 + c, 6 * 16 + c + 1,
                7 * 16 + c, 7 * 16 + c + 1
            )
        }
    }

    private fun blakeRound(
        v: LongArray,
        i0: Int, i1: Int, i2: Int, i3: Int,
        i4: Int, i5: Int, i6: Int, i7: Int,
        i8: Int, i9: Int, i10: Int, i11: Int,
        i12: Int, i13: Int, i14: Int, i15: Int
    ) {
        gMix(v, i0, i4, i8, i12)
        gMix(v, i1, i5, i9, i13)
        gMix(v, i2, i6, i10, i14)
        gMix(v, i3, i7, i11, i15)
        gMix(v, i0, i5, i10, i15)
        gMix(v, i1, i6, i11, i12)
        gMix(v, i2, i7, i8, i13)
        gMix(v, i3, i4, i9, i14)
    }

    private fun fBlaMka(x: Long, y: Long): Long {
        val m = 0xFFFF_FFFFL
        val xy = (x and m) * (y and m)
        return x + y + 2L * xy
    }

    private fun rotr64(x: Long, n: Int): Long = (x ushr n) or (x shl (64 - n))

    private fun gMix(v: LongArray, a: Int, b: Int, c: Int, d: Int) {
        v[a] = fBlaMka(v[a], v[b])
        v[d] = rotr64(v[d] xor v[a], 32)
        v[c] = fBlaMka(v[c], v[d])
        v[b] = rotr64(v[b] xor v[c], 24)
        v[a] = fBlaMka(v[a], v[b])
        v[d] = rotr64(v[d] xor v[a], 16)
        v[c] = fBlaMka(v[c], v[d])
        v[b] = rotr64(v[b] xor v[c], 63)
    }

    private fun hPrime(input: ByteArray, tau: Int, out: ByteArray) {
        val prefixed = ByteArray(4 + input.size)
        putLe32(prefixed, 0, tau)
        System.arraycopy(input, 0, prefixed, 4, input.size)
        if (tau <= 64) {
            val h = blake2bHash(prefixed, tau)
            System.arraycopy(h, 0, out, 0, tau)
            return
        }
        var v = blake2bHash(prefixed, 64)
        System.arraycopy(v, 0, out, 0, 32)
        var pos = 32
        while (tau - pos > 64) {
            v = blake2bHash(v, 64)
            System.arraycopy(v, 0, out, pos, 32)
            pos += 32
        }
        val rem = tau - pos
        val last = blake2bHash(v, rem)
        System.arraycopy(last, 0, out, pos, rem)
    }

    private fun putLe32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun bytesToBlock(bytes: ByteArray, memory: LongArray, blockIndex: Int) {
        val base = blockIndex * BLOCK_SIZE_LONGS
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until BLOCK_SIZE_LONGS) {
            memory[base + i] = bb.long
        }
    }

    private fun blockToBytes(block: LongArray, bytes: ByteArray) {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until BLOCK_SIZE_LONGS) {
            bb.putLong(block[i])
        }
    }

    // ---- Self-contained RFC 7693 BLAKE2b ----

    private val BLAKE2B_IV = longArrayOf(
        0x6a09e667f3bcc908L, -0x4498517a7b3558c5L, 0x3c6ef372fe94f82bL, -0x5ab00ac5a0e2c90fL,
        0x510e527fade682d1L, -0x64fa9773d4c193e1L, 0x1f83d9abfb41bd6bL, 0x5be0cd19137e2179L
    )

    private val BLAKE2B_SIGMA = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3)
    )

    internal fun blake2bHash(data: ByteArray, outLen: Int): ByteArray {
        val h = BLAKE2B_IV.copyOf()
        h[0] = h[0] xor (0x0101_0000L or outLen.toLong())
        val v = LongArray(16)
        val m = LongArray(16)
        val block = ByteArray(128)
        var t0 = 0L
        var offset = 0

        fun compress(last: Boolean) {
            System.arraycopy(h, 0, v, 0, 8)
            System.arraycopy(BLAKE2B_IV, 0, v, 8, 8)
            v[12] = v[12] xor t0
            if (last) v[14] = v[14].inv()
            val bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 16) m[i] = bb.long
            for (round in 0 until 12) {
                val s = BLAKE2B_SIGMA[round]
                blake2bG(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
                blake2bG(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
                blake2bG(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
                blake2bG(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
                blake2bG(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
                blake2bG(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
                blake2bG(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
                blake2bG(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
            }
            for (i in 0 until 8) {
                h[i] = h[i] xor v[i] xor v[i + 8]
            }
        }

        if (data.isEmpty()) {
            Arrays.fill(block, 0.toByte())
            compress(last = true)
        } else {
            while (data.size - offset > 128) {
                System.arraycopy(data, offset, block, 0, 128)
                t0 += 128L
                compress(last = false)
                offset += 128
            }
            val rem = data.size - offset
            Arrays.fill(block, 0.toByte())
            System.arraycopy(data, offset, block, 0, rem)
            t0 += rem.toLong()
            compress(last = true)
        }

        val outBytes = ByteArray(64)
        val bbOut = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 8) bbOut.putLong(h[i])
        return outBytes.copyOf(outLen)
    }

    private fun blake2bG(v: LongArray, a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
        v[a] = v[a] + v[b] + x
        v[d] = rotr64(v[d] xor v[a], 32)
        v[c] = v[c] + v[d]
        v[b] = rotr64(v[b] xor v[c], 24)
        v[a] = v[a] + v[b] + y
        v[d] = rotr64(v[d] xor v[a], 16)
        v[c] = v[c] + v[d]
        v[b] = rotr64(v[b] xor v[c], 63)
    }
}
