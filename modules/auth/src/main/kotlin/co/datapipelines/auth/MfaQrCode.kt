package co.datapipelines.auth

import java.util.Base64

/**
 * Pure-Kotlin ISO/IEC 18004 QR Code (Model 2, Byte mode, EC Level L, versions 1–10) SVG renderer
 * (#1237). Emits a `data:image/svg+xml;base64,...` URI admitted by `img-src 'self' data:` with
 * zero external dependencies and zero inline scripts or styles.
 */
@Suppress("MagicNumber")
object MfaQrCode {
    private val VERSION_DATA_BYTES = intArrayOf(0, 19, 34, 55, 80, 108, 136, 156, 194, 232, 274)
    private val VERSION_EC_PER_BLOCK = intArrayOf(0, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18)
    private val VERSION_BLOCKS = intArrayOf(0, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4)
    private val ALIGN_POSITIONS =
        arrayOf(
            intArrayOf(),
            intArrayOf(),
            intArrayOf(6, 18),
            intArrayOf(6, 22),
            intArrayOf(6, 26),
            intArrayOf(6, 30),
            intArrayOf(6, 34),
            intArrayOf(6, 22, 38),
            intArrayOf(6, 24, 42),
            intArrayOf(6, 26, 46),
            intArrayOf(6, 28, 50),
        )

    /** Returns a `data:image/svg+xml;base64,...` data URI encoding [payload] as a scannable QR code. */
    fun toSvgDataUri(payload: String): String {
        val svg = toSvg(payload)
        val b64 = Base64.getEncoder().encodeToString(svg.toByteArray(Charsets.UTF_8))
        return "data:image/svg+xml;base64,$b64"
    }

    internal fun toSvg(payload: String): String {
        val matrix = encode(payload.toByteArray(Charsets.UTF_8))
        val size = matrix.size
        val quiet = 4
        val dim = size + quiet * 2
        val path = StringBuilder(size * size * 4)
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (matrix[y][x]) {
                    path
                        .append('M')
                        .append(x + quiet)
                        .append(',')
                        .append(y + quiet)
                        .append("h1v1h-1z")
                }
            }
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $dim $dim\" shape-rendering=\"crispEdges\">" +
            "<rect width=\"$dim\" height=\"$dim\" fill=\"#ffffff\"/>" +
            "<path d=\"$path\" fill=\"#000000\"/></svg>"
    }

    internal fun encode(data: ByteArray): Array<BooleanArray> {
        val version = selectVersion(data.size)
        val codewords = buildCodewords(version, data)
        val size = version * 4 + 17
        val modules = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }
        drawFunctionPatterns(version, size, modules, isFunction)
        placeCodewords(size, modules, isFunction, codewords)
        applyMask0(size, modules, isFunction)
        drawFormatBits(size, modules)
        if (version >= 7) drawVersionBits(version, size, modules)
        return modules
    }

    private fun selectVersion(dataLen: Int): Int {
        for (v in 1..10) {
            val headerBits = 4 + (if (v <= 9) 8 else 16)
            val capacityBytes = VERSION_DATA_BYTES[v]
            if (headerBits + dataLen * 8 <= capacityBytes * 8) return v
        }
        error("QR payload length $dataLen exceeds supported version 10 capacity")
    }

    private fun buildCodewords(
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

    private fun drawFunctionPatterns(
        version: Int,
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
    ) {
        for (i in 0 until size) {
            setFn(modules, isFunction, 6, i, i % 2 == 0)
            setFn(modules, isFunction, i, 6, i % 2 == 0)
        }
        drawFinder(modules, isFunction, 3, 3)
        drawFinder(modules, isFunction, size - 4, 3)
        drawFinder(modules, isFunction, 3, size - 4)
        drawAlignments(version, size, modules, isFunction)
        reserveFormatAndVersion(version, size, modules, isFunction)
    }

    private fun drawFinder(
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        cx: Int,
        cy: Int,
    ) {
        val size = modules.size
        for (dy in -4..4) {
            for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x in 0 until size && y in 0 until size) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    setFn(modules, isFunction, x, y, dist != 2 && dist != 4)
                }
            }
        }
    }

    private fun drawAlignments(
        version: Int,
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
    ) {
        val pos = ALIGN_POSITIONS[version]
        for (i in pos.indices) {
            for (j in pos.indices) {
                val isCorner = (i == 0 && j == 0) || (i == 0 && j == pos.lastIndex) || (i == pos.lastIndex && j == 0)
                if (!isCorner) drawAlignment(modules, isFunction, pos[i], pos[j])
            }
        }
        // Dark module
        setFn(modules, isFunction, 8, size - 8, true)
    }

    private fun drawAlignment(
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        cx: Int,
        cy: Int,
    ) {
        for (dy in -2..2) {
            for (dx in -2..2) {
                setFn(modules, isFunction, cx + dx, cy + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
            }
        }
    }

    private fun reserveFormatAndVersion(
        version: Int,
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
    ) {
        for (i in 0..8) {
            if (i != 6) {
                setFn(modules, isFunction, 8, i, false)
                setFn(modules, isFunction, i, 8, false)
            }
        }
        for (i in 0 until 8) {
            setFn(modules, isFunction, size - 1 - i, 8, false)
            setFn(modules, isFunction, 8, size - 1 - i, false)
        }
        if (version >= 7) {
            for (i in 0 until 18) {
                val a = size - 11 + i % 3
                val b = i / 3
                setFn(modules, isFunction, a, b, false)
                setFn(modules, isFunction, b, a, false)
            }
        }
    }

    private fun placeCodewords(
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        codewords: ByteArray,
    ) {
        var bitIdx = 0
        var upward = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right--
            for (vert in 0 until size) {
                val y = if (upward) size - 1 - vert else vert
                bitIdx = placePair(right, y, bitIdx, modules, isFunction, codewords)
            }
            upward = !upward
            right -= 2
        }
    }

    private fun placePair(
        right: Int,
        y: Int,
        startBitIdx: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        codewords: ByteArray,
    ): Int {
        var bitIdx = startBitIdx
        for (dx in 0..1) {
            val x = right - dx
            if (!isFunction[y][x]) {
                modules[y][x] = bitAt(codewords, bitIdx)
                bitIdx++
            }
        }
        return bitIdx
    }

    private fun applyMask0(
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
    ) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (!isFunction[y][x] && (x + y) % 2 == 0) {
                    modules[y][x] = !modules[y][x]
                }
            }
        }
    }

    private fun drawFormatBits(
        size: Int,
        modules: Array<BooleanArray>,
    ) {
        // EC Level L (01) + Mask 0 (000) -> data = 0b01000, BCH(15,5) + mask 0x5412 = 0x77C4
        val bits = 0x77C4
        for (i in 0..5) modules[8][i] = ((bits ushr i) and 1) != 0
        modules[8][7] = ((bits ushr 6) and 1) != 0
        modules[8][8] = ((bits ushr 7) and 1) != 0
        modules[7][8] = ((bits ushr 8) and 1) != 0
        for (i in 9 until 15) modules[14 - i][8] = ((bits ushr i) and 1) != 0
        for (i in 0 until 8) modules[size - 1 - i][8] = ((bits ushr i) and 1) != 0
        for (i in 8 until 15) modules[8][size - 15 + i] = ((bits ushr i) and 1) != 0
    }

    private fun drawVersionBits(
        version: Int,
        size: Int,
        modules: Array<BooleanArray>,
    ) {
        var rem = version
        repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
        val bits = (version shl 12) or rem
        for (i in 0 until 18) {
            val bit = ((bits ushr i) and 1) != 0
            val a = size - 11 + i % 3
            val b = i / 3
            modules[a][b] = bit
            modules[b][a] = bit
        }
    }

    private fun bitAt(
        codewords: ByteArray,
        bitIdx: Int,
    ): Boolean =
        if (bitIdx < codewords.size * 8) {
            ((codewords[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
        } else {
            false
        }

    private fun setFn(
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        x: Int,
        y: Int,
        dark: Boolean,
    ) {
        modules[y][x] = dark
        isFunction[y][x] = true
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
