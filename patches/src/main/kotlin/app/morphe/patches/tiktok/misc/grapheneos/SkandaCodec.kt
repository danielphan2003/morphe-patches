package app.morphe.patches.tiktok.misc.grapheneos

import app.morphe.patcher.patch.PatchException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class SkclChunk(
    val compOff: Int,
    val compSize: Int,
    val uncompOff: Int,
    val uncompSize: Int,
)

internal data class SkclArchive(
    val totalUncomp: Int,
    val chunks: List<SkclChunk>,
)

internal fun parseSkclV2(bytes: ByteArray): SkclArchive {
    if (bytes.size < 24 ||
        bytes[0] != 'S'.code.toByte() || bytes[1] != 'K'.code.toByte() ||
        bytes[2] != 'C'.code.toByte() || bytes[3] != 'L'.code.toByte() ||
        bytes[4] != 2.toByte()
    ) {
        throw PatchException("GrapheneOS compat: expected SKCL v2 archive")
    }
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val totalUncomp = buf.getLong(8).toInt()
    val nchunks = buf.getLong(16).toInt()
    if (nchunks <= 0 || 24 + nchunks * 32 > bytes.size) {
        throw PatchException("GrapheneOS compat: invalid SKCL chunk count $nchunks")
    }
    val chunks = ArrayList<SkclChunk>(nchunks)
    for (i in 0 until nchunks) {
        val base = 24 + i * 32
        val co = buf.getLong(base).toInt()
        val cs = buf.getLong(base + 8).toInt()
        val uo = buf.getLong(base + 16).toInt()
        val us = buf.getLong(base + 24).toInt()
        if (co < 24 + nchunks * 32 || co + cs > bytes.size || uo < 0 || uo + us > totalUncomp) {
            throw PatchException("GrapheneOS compat: SKCL chunk $i out of bounds")
        }
        chunks += SkclChunk(co, cs, uo, us)
    }
    return SkclArchive(totalUncomp, chunks)
}

private fun u8(buf: ByteArray, pos: Int): Int = buf[pos].toInt() and 0xff

private fun u32Le(buf: ByteArray, pos: Int): Long =
    (buf[pos].toLong() and 0xffL) or
        ((buf[pos + 1].toLong() and 0xffL) shl 8) or
        ((buf[pos + 2].toLong() and 0xffL) shl 16) or
        ((buf[pos + 3].toLong() and 0xffL) shl 24)

private fun u64Le(buf: ByteArray, pos: Int): Long =
    u32Le(buf, pos) or (u32Le(buf, pos + 4) shl 32)

private class Cursor(var pos: Int)

private fun readSkandaVarint(buf: ByteArray, cur: Cursor): Pair<Int, Int> {
    val b0 = u8(buf, cur.pos++)
    val mode = b0 and 3
    var v = b0 ushr 2
    if (b0 >= 0xc0) {
        val b1 = u8(buf, cur.pos++)
        v = (v - 0x30) or (b1 shl 4)
        if (v >= 0xc00) {
            val b2 = u8(buf, cur.pos++)
            v = (v - 0xc00) or (b2 shl 10)
        }
    }
    return v to mode
}

private fun readSkandaExtra(buf: ByteArray, cur: Cursor): Int {
    val b0 = u8(buf, cur.pos++)
    if (b0 < 0xe0) return b0
    val b1 = u8(buf, cur.pos++)
    if (b1 < 0xe0) return b0 + (b1 shl 5)
    val b2 = u8(buf, cur.pos++)
    return b0 + ((b1 + (b2 shl 5)) shl 5)
}

private fun decodeHuffHeader(
    buf: ByteArray,
    hdrStart: Int,
    hdrEnd: Int,
): Pair<IntArray, Array<IntArray>> {
    var p = hdrEnd - 4
    val w11 = u32Le(buf, p)
    val base = (w11 ushr 16).toInt()
    val nbitsM1 = ((w11 ushr 12) and 0xfL).toInt()
    val nbits = nbitsM1 + 1
    val shift = nbitsM1 xor 31
    var bits = (w11 shl 20) and 0xffffffffL
    var avail: Int
    if (p > hdrStart) {
        val w14 = u32Le(buf, hdrEnd - 8)
        p = hdrEnd - 6
        bits = (bits or (w14 ushr 12)) and 0xffffffffL
        avail = 28
    } else {
        avail = 12
    }

    fun refill() {
        if (p > hdrStart) {
            val w = u32Le(buf, p - 4)
            val adv = (avail ushr 3) xor 3
            p -= adv
            bits = (bits or (w ushr avail)) and 0xffffffffL
            avail = avail or 24
        }
    }

    val streamLens = IntArray(6)
    for (i in 0 until 6) {
        streamLens[i] = (bits ushr shift).toInt() + base
        bits = (bits shl nbits) and 0xffffffffL
        avail -= nbits
        refill()
    }

    val firstSym = (bits ushr 29).toInt() + 1
    if (firstSym >= 8) throw PatchException("GrapheneOS compat: invalid Skanda Huffman header firstSym=$firstSym")
    bits = (bits shl 3) and 0xffffffffL
    avail -= 3

    val metaBuckets = Array(9) { IntArray(16) }
    val metaCounts = IntArray(9)
    var wsum = 0
    var sym = firstSym
    while (wsum < 128 && sym < 13) {
        val code = (bits ushr 29).toInt()
        val mlen = code + 1
        metaBuckets[mlen][metaCounts[mlen]++] = sym
        wsum += (64 ushr code)
        bits = (bits shl 3) and 0xffffffffL
        avail -= 3
        refill()
        sym++
    }
    if (wsum != 128) throw PatchException("GrapheneOS compat: invalid Skanda meta Huffman wsum=$wsum")

    val metaSym = IntArray(128)
    val metaBits = IntArray(128)
    var tidx = 0
    for (mlen in 1..7) {
        val rep = 128 ushr mlen
        val cnt = metaCounts[mlen]
        for (i in 0 until cnt) {
            val s = metaBuckets[mlen][i]
            for (r in 0 until rep) {
                metaSym[tidx] = s
                metaBits[tidx] = mlen
                tidx++
            }
        }
    }
    if (tidx != 128) throw PatchException("GrapheneOS compat: Skanda meta table size $tidx != 128")

    val buckets = Array(13) { IntArray(256) }
    val counts = IntArray(13)
    wsum = 0
    var sIdx = 0
    while (sIdx < 256 && wsum < 2048) {
        for (k in 0 until 3) {
            if (sIdx >= 256 || wsum >= 2048) break
            val e = (bits ushr 25).toInt()
            val blen = metaSym[e]
            val mbits = metaBits[e]
            buckets[blen][counts[blen]++] = sIdx
            wsum += (2048 ushr blen)
            bits = (bits shl mbits) and 0xffffffffL
            avail -= mbits
            sIdx++
        }
        refill()
    }
    if (wsum != 2048) throw PatchException("GrapheneOS compat: invalid Skanda main Huffman wsum=$wsum")
    val trimmed = Array(13) { b -> buckets[b].copyOf(counts[b]) }
    return streamLens to trimmed
}

private fun decodeHuff6Stream(
    buf: ByteArray,
    start: Int,
    streamLens: IntArray,
    buckets: Array<IntArray>,
    outLen: Int,
): ByteArray {
    val tblSym = ByteArray(2048)
    val tblLen = IntArray(2048)
    var idx = 0
    for (blen in 1..11) {
        val rep = 2048 ushr blen
        for (s in buckets[blen]) {
            val sb = s.toByte()
            for (r in 0 until rep) {
                tblSym[idx] = sb
                tblLen[idx] = blen
                idx++
            }
        }
    }
    if (idx != 2048) throw PatchException("GrapheneOS compat: Skanda main table size $idx != 2048")

    val ptrs = IntArray(6)
    val states = LongArray(6)
    var cur = start
    for (k in 0 until 6) {
        cur += streamLens[k]
        val p = cur - 7
        ptrs[k] = p
        states[k] = (u64Le(buf, p) shl 8) or 0x100L
    }

    val out = ByteArray(outLen + 32)
    val n30 = (outLen / 30) * 30
    var op = 0
    while (op < n30) {
        for (r in 0 until 5) {
            val base = op + r * 6
            for (k in 0 until 6) {
                val e = (states[k] ushr 53).toInt()
                out[base + k] = tblSym[e]
                states[k] = states[k] shl tblLen[e]
            }
        }
        for (k in 0 until 6) {
            if (ptrs[k] >= start) {
                val ctz = java.lang.Long.numberOfTrailingZeros(states[k])
                val np = ptrs[k] - (ctz ushr 3)
                ptrs[k] = np
                states[k] = (u64Le(buf, np) or 1L) shl (ctz and 7)
            }
        }
        op += 30
    }
    while (op < outLen) {
        for (k in 0 until 6) {
            val e = (states[k] ushr 53).toInt()
            out[op + k] = tblSym[e]
            states[k] = states[k] shl tblLen[e]
        }
        op += 6
    }
    return out.copyOf(outLen)
}

private fun decodeSubstream(buf: ByteArray, cur: Cursor): ByteArray {
    val (length, mode) = readSkandaVarint(buf, cur)
    return when (mode) {
        0 -> {
            val slice = buf.copyOfRange(cur.pos, cur.pos + length)
            cur.pos += length
            slice
        }
        2 -> {
            val fill = buf[cur.pos++]
            ByteArray(length) { fill }
        }
        1 -> {
            val hdrLen = u8(buf, cur.pos++) and 0x7f
            val (streamLens, buckets) = decodeHuffHeader(buf, cur.pos, cur.pos + hdrLen)
            cur.pos += hdrLen
            val data = decodeHuff6Stream(buf, cur.pos, streamLens, buckets, length)
            var totalStreamBytes = 0
            for (sl in streamLens) totalStreamBytes += sl
            cur.pos += totalStreamBytes
            data
        }
        else -> throw PatchException("GrapheneOS compat: unknown Skanda substream mode $mode")
    }
}

internal fun skandaDecompressChunk(src: ByteArray, start: Int, len: Int, uncompSize: Int): ByteArray {
    val out = ByteArray(uncompSize + 64)
    val cur = Cursor(start)
    val end = start + len
    var op = 0
    var lastOff = 1
    while (cur.pos < end && op < uncompSize) {
        val (blen, mode) = readSkandaVarint(src, cur)
        if (mode == 1) {
            System.arraycopy(src, cur.pos, out, op, blen)
            op += blen
            cur.pos += blen
            break
        }
        if (mode != 0) throw PatchException("GrapheneOS compat: unknown Skanda block mode $mode")
        val lits = decodeSubstream(src, cur)
        val offs = decodeSubstream(src, cur)
        val toks = decodeSubstream(src, cur)
        val ext = decodeSubstream(src, cur)
        val blockEnd = op + blen
        var lp = 0
        var ofp = 0
        var tp = 0
        val extCur = Cursor(0)
        while (op < blockEnd) {
            val tok = u8(toks, tp++)
            var ll = tok ushr 5
            if (ll == 7) {
                ll = 7 + readSkandaExtra(ext, extCur)
            }
            if (ll > 0) {
                System.arraycopy(lits, lp, out, op, ll)
                op += ll
                lp += ll
            }
            val ob = (tok ushr 3) and 3
            if (ob != 0) {
                var v = 0
                for (j in 0 until ob) {
                    v = v or (u8(offs, ofp + j) shl (8 * j))
                }
                ofp += ob
                lastOff = v
            }
            var ml = tok and 7
            ml = if (ml == 7) 9 + readSkandaExtra(ext, extCur) else ml + 2
            var s = op - lastOff
            if (lastOff >= ml) {
                System.arraycopy(out, s, out, op, ml)
                op += ml
            } else {
                for (i in 0 until ml) {
                    out[op++] = out[s++]
                }
            }
        }
        op = blockEnd
    }
    return out.copyOf(uncompSize)
}

private fun encodeRawSkandaChunk(data: ByteArray, offset: Int, len: Int): ByteArray {
    if (len < 0xc00 || len > 0x3ffff) {
        throw PatchException("GrapheneOS compat: raw Skanda chunk length $len out of [0xc00, 0x3ffff]")
    }
    val out = ByteArray(3 + len)
    out[0] = (((0x30 + (len and 0xf)) shl 2) or 1).toByte()
    out[1] = (0xc0 + ((len ushr 4) and 0x3f)).toByte()
    out[2] = ((len ushr 10) and 0xff).toByte()
    System.arraycopy(data, offset, out, 3, len)
    return out
}

/**
 * Extracts [rangeStart, rangeStart + rangeLen) from a SKCL v2 archive, calls [patch] on that slice,
 * and repacks the archive by keeping untouched chunks compressed verbatim while splitting any
 * modified chunk into raw (mode 1) sub-chunks <= 262143 bytes.
 * Returns (paddedArchiveBytes, newCompressedEnd, patchedSlice).
 */
internal fun patchSkclMember(
    orig: ByteArray,
    rangeStart: Int,
    rangeLen: Int,
    patch: (ByteArray) -> ByteArray,
): Triple<ByteArray, Long, ByteArray> {
    val archive = parseSkclV2(orig)
    val rangeEnd = rangeStart + rangeLen
    if (rangeStart < 0 || rangeEnd > archive.totalUncomp) {
        throw PatchException("GrapheneOS compat: SKCL member range [$rangeStart, $rangeEnd) out of bounds")
    }

    // Decompress chunks overlapping the member range and assemble the original member bytes.
    val decompressedChunks = linkedMapOf<Int, ByteArray>()
    val origMember = ByteArray(rangeLen)
    for ((idx, ch) in archive.chunks.withIndex()) {
        val chStart = ch.uncompOff
        val chEnd = chStart + ch.uncompSize
        if (chEnd <= rangeStart || chStart >= rangeEnd) continue
        val dec = skandaDecompressChunk(orig, ch.compOff, ch.compSize, ch.uncompSize)
        decompressedChunks[idx] = dec
        val copyStart = maxOf(chStart, rangeStart)
        val copyEnd = minOf(chEnd, rangeEnd)
        System.arraycopy(dec, copyStart - chStart, origMember, copyStart - rangeStart, copyEnd - copyStart)
    }

    val patchedMember = patch(origMember)
    if (patchedMember.size != rangeLen) {
        throw PatchException("GrapheneOS compat: patched SKCL member changed size (${patchedMember.size} != $rangeLen)")
    }

    // Rebuild chunks: keep untouched chunks verbatim, split modified chunks into <= 262143-byte raw chunks.
    data class OutChunk(val payload: ByteArray, val uncompOff: Int, val uncompSize: Int)
    val outChunks = mutableListOf<OutChunk>()
    val maxRaw = 0x3ffff
    for ((idx, ch) in archive.chunks.withIndex()) {
        val dec = decompressedChunks[idx]
        if (dec == null) {
            outChunks += OutChunk(orig.copyOfRange(ch.compOff, ch.compOff + ch.compSize), ch.uncompOff, ch.uncompSize)
            continue
        }
        val chStart = ch.uncompOff
        val chEnd = chStart + ch.uncompSize
        val copyStart = maxOf(chStart, rangeStart)
        val copyEnd = minOf(chEnd, rangeEnd)
        val updated = dec.copyOf()
        System.arraycopy(patchedMember, copyStart - rangeStart, updated, copyStart - chStart, copyEnd - copyStart)
        if (updated.contentEquals(dec)) {
            outChunks += OutChunk(orig.copyOfRange(ch.compOff, ch.compOff + ch.compSize), ch.uncompOff, ch.uncompSize)
        } else {
            val nSub = (updated.size + maxRaw - 1) / maxRaw
            val baseSz = updated.size / nSub
            val rem = updated.size % nSub
            var curU = ch.uncompOff
            var curP = 0
            for (s in 0 until nSub) {
                val sz = baseSz + if (s < rem) 1 else 0
                outChunks += OutChunk(encodeRawSkandaChunk(updated, curP, sz), curU, sz)
                curP += sz
                curU += sz
            }
        }
    }

    val hdrSize = 24 + outChunks.size * 32
    var compressedEnd = hdrSize
    for (c in outChunks) compressedEnd += c.payload.size
    val paddedSize = (compressedEnd + 0x3fff) and -0x4000
    val out = ByteArray(paddedSize)
    val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
    out[0] = 'S'.code.toByte()
    out[1] = 'K'.code.toByte()
    out[2] = 'C'.code.toByte()
    out[3] = 'L'.code.toByte()
    buf.putInt(4, 2)
    buf.putLong(8, archive.totalUncomp.toLong())
    buf.putLong(16, outChunks.size.toLong())
    var compOff = hdrSize
    for ((i, c) in outChunks.withIndex()) {
        val base = 24 + i * 32
        buf.putLong(base, compOff.toLong())
        buf.putLong(base + 8, c.payload.size.toLong())
        buf.putLong(base + 16, c.uncompOff.toLong())
        buf.putLong(base + 24, c.uncompSize.toLong())
        System.arraycopy(c.payload, 0, out, compOff, c.payload.size)
        compOff += c.payload.size
    }
    return Triple(out, compressedEnd.toLong(), patchedMember)
}
