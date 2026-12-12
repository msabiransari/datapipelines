package co.datapipelines.auth

import java.util.Base64

/**
 * Pure-Kotlin ISO/IEC 18004 QR Code (Model 2, Byte mode, EC Level L, versions 1–21) SVG renderer
 * (#1237). Emits a `data:image/svg+xml;base64,...` URI admitted by `img-src 'self' data:` with
 * zero external dependencies and zero inline scripts or styles.
 */
@Suppress("MagicNumber")
object MfaQrCode {
    // ISO/IEC 18004:2006, Table E.1. Index 0 is unused.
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
            intArrayOf(6, 30, 54),
            intArrayOf(6, 32, 58),
            intArrayOf(6, 34, 62),
            intArrayOf(6, 26, 46, 66),
            intArrayOf(6, 26, 48, 70),
            intArrayOf(6, 26, 50, 74),
            intArrayOf(6, 30, 54, 78),
            intArrayOf(6, 30, 56, 82),
            intArrayOf(6, 30, 58, 86),
            intArrayOf(6, 34, 62, 90),
            intArrayOf(6, 28, 50, 72, 94),
        )

    /** Encodes [payload] as an SVG data URI, or returns null if it exceeds version 21-L. */
    fun toSvgDataUri(payload: String): String? {
        // A UTF-8 payload cannot use fewer bytes than the number of UTF-16 code units.
        if (MfaQrCodewords.selectVersion(payload.length) == null) return null
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val version = MfaQrCodewords.selectVersion(bytes.size) ?: return null
        val svg = toSvg(encode(version, bytes))
        val b64 = Base64.getEncoder().encodeToString(svg.toByteArray(Charsets.UTF_8))
        return "data:image/svg+xml;base64,$b64"
    }

    private fun toSvg(matrix: Array<BooleanArray>): String {
        val size = matrix.size
        val quiet = 4
        val dim = size + quiet * 2
        val displayPixels = dim * 3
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
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $dim $dim\" " +
            "width=\"$displayPixels\" height=\"$displayPixels\" shape-rendering=\"crispEdges\">" +
            "<rect width=\"$dim\" height=\"$dim\" fill=\"#ffffff\"/>" +
            "<path d=\"$path\" fill=\"#000000\"/></svg>"
    }

    private fun encode(
        version: Int,
        data: ByteArray,
    ): Array<BooleanArray> {
        val codewords = MfaQrCodewords.build(version, data)
        val size = version * 4 + 17
        val modules = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }
        drawFunctionPatterns(version, size, modules, isFunction)
        placeCodewords(size, modules, isFunction, codewords)
        applyMask0(size, modules, isFunction)
        return modules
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
        drawAlignments(version, modules, isFunction)
        drawFormatBits(size, modules, isFunction)
        if (version >= 7) drawVersionBits(version, size, modules, isFunction)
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
        isFunction: Array<BooleanArray>,
    ) {
        // Level L and mask 0, with BCH correction and the format mask applied.
        val bits = 0x77C4

        fun place(
            x: Int,
            y: Int,
            index: Int,
        ) {
            setFn(modules, isFunction, x, y, ((bits ushr index) and 1) != 0)
        }

        // First copy around the top-left finder. Skip the timing tracks at x/y = 6.
        for (i in 0..5) place(8, i, i)
        place(8, 7, 6)
        place(8, 8, 7)
        place(7, 8, 8)
        for (i in 9 until 15) place(14 - i, 8, i)

        // Second copy by the other two finders, plus the fixed dark module.
        for (i in 0 until 8) place(size - 1 - i, 8, i)
        for (i in 8 until 15) place(8, size - 15 + i, i)
        setFn(modules, isFunction, 8, size - 8, true)
    }

    private fun drawVersionBits(
        version: Int,
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
    ) {
        var rem = version
        repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
        val bits = (version shl 12) or rem
        for (i in 0 until 18) {
            val bit = ((bits ushr i) and 1) != 0
            val a = size - 11 + i % 3
            val b = i / 3
            setFn(modules, isFunction, a, b, bit)
            setFn(modules, isFunction, b, a, bit)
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
}
