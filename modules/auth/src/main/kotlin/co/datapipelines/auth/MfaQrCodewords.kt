package co.datapipelines.auth

/** Builds the level-L data and Reed–Solomon codewords of a QR Code, in placement order. */
@Suppress("MagicNumber")
internal object MfaQrCodewords {
    // ISO/IEC 18004:2006, Table 9. Index 0 is unused.
    private val VERSION_DATA_BYTES =
        intArrayOf(0, 19, 34, 55, 80, 108, 136, 156, 194, 232, 274, 324, 370, 428, 461, 523, 589, 647, 721, 795, 861, 932)
    private val VERSION_EC_PER_BLOCK =
        intArrayOf(0, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28, 28)
    private val VERSION_BLOCKS = intArrayOf(0, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8, 8)

    fun selectVersion(dataLength: Int): Int? =
        (1..VERSION_DATA_BYTES.lastIndex).firstOrNull { version ->
            val headerBytes = if (version <= 9) 2 else 3
            dataLength <= VERSION_DATA_BYTES[version] - headerBytes
        }

    fun build(
        version: Int,
        data: ByteArray,
    ): ByteArray {
        val totalData = VERSION_DATA_BYTES[version]
        val bits = BitBuffer()
        bits.append(0b0100, 4) // Byte mode
        bits.append(data.size, if (version <= 9) 8 else 16)
        data.forEach { b -> bits.append(b.toInt() and 0xFF, 8) }
        val maxBits = totalData * 8
        bits.append(0, minOf(4, maxBits - bits.size))
        bits.padToByte()
        var padToggle = false
        while (bits.size < maxBits) {
            bits.append(if (padToggle) 0x11 else 0xEC, 8)
            padToggle = !padToggle
        }
        val raw = bits.toByteArray()
        return interleaveBlocks(version, raw)
    }

    private fun interleaveBlocks(
        version: Int,
        raw: ByteArray,
    ): ByteArray {
        val numBlocks = VERSION_BLOCKS[version]
        val ecLen = VERSION_EC_PER_BLOCK[version]
        val shortDataLen = raw.size / numBlocks
        val numLong = raw.size % numBlocks
        val numShort = numBlocks - numLong
        val dataBlocks = ArrayList<ByteArray>(numBlocks)
        val ecBlocks = ArrayList<ByteArray>(numBlocks)
        var offset = 0
        for (i in 0 until numBlocks) {
            val len = shortDataLen + if (i >= numShort) 1 else 0
            val block = raw.copyOfRange(offset, offset + len)
            offset += len
            dataBlocks.add(block)
            ecBlocks.add(rsRemainder(block, ecLen))
        }
        val out = ByteArray(raw.size + numBlocks * ecLen)
        var pos = 0
        val maxData = shortDataLen + if (numLong > 0) 1 else 0
        for (i in 0 until maxData) {
            for (b in dataBlocks) {
                if (i < b.size) out[pos++] = b[i]
            }
        }
        for (i in 0 until ecLen) {
            for (ec in ecBlocks) {
                out[pos++] = ec[i]
            }
        }
        return out
    }

    private fun rsRemainder(
        data: ByteArray,
        degree: Int,
    ): ByteArray {
        val gen = rsGenerator(degree)
        val rem = IntArray(degree)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, degree - 1)
            rem[degree - 1] = 0
            for (j in 0 until degree) {
                rem[j] = rem[j] xor gfMul(gen[j], factor)
            }
        }
        return ByteArray(degree) { rem[it].toByte() }
    }

    private fun rsGenerator(degree: Int): IntArray {
        val poly = IntArray(degree)
        poly[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                poly[j] = gfMul(poly[j], root)
                if (j + 1 < degree) poly[j] = poly[j] xor poly[j + 1]
            }
            root = gfMul(root, 2)
        }
        return poly
    }

    private fun gfMul(
        a: Int,
        b: Int,
    ): Int {
        var x = a
        var y = b
        var r = 0
        repeat(8) {
            if ((y and 1) != 0) r = r xor x
            val hi = x and 0x80
            x = (x shl 1) and 0xFF
            if (hi != 0) x = x xor 0x1D
            y = y ushr 1
        }
        return r
    }

    private class BitBuffer {
        private val bytes = ArrayList<Byte>()
        var size: Int = 0
            private set

        fun append(
            value: Int,
            length: Int,
        ) {
            for (i in length - 1 downTo 0) {
                val bit = (value ushr i) and 1
                val byteIndex = size ushr 3
                if (byteIndex == bytes.size) bytes.add(0)
                if (bit != 0) {
                    bytes[byteIndex] = (bytes[byteIndex].toInt() or (1 shl (7 - (size and 7)))).toByte()
                }
                size++
            }
        }

        fun padToByte() {
            val rem = size and 7
            if (rem != 0) append(0, 8 - rem)
        }

        fun toByteArray(): ByteArray = bytes.toByteArray()
    }
}
