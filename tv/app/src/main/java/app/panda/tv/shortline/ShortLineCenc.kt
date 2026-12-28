package app.panda.tv.shortline

import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 短剧内置线路 B 用：MP4 CENC（cenc-aes-ctr）解密 + 去加密信令的最小实现。
 *
 * 输入：openhongguo 返回的受保护明文形态 MP4（ftyp + moov + mdat，moov 在前）。
 * 输出：普通可播 MP4——样本数据已用内容密钥 AES-128-CTR 解密，
 *       senc / saio / saiz 与样本条目内的 sinf 全部剥离，encv/enca 改回 frma 原类型，
 *       同步修正各级盒尺寸与 stco chunk 偏移。
 *
 * 与 hongguo-web 的 server/src/core/mp4.js 思路一致（整文件内存版，验证用）。
 */
object ShortLineCenc {

    private class Box(val type: String, val start: Int, val header: Int, val size: Int) {
        val end: Int get() = start + size
        val payload: Int get() = start + header
    }

    private fun u32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun u64(b: ByteArray, o: Int): Long =
        (u32(b, o).toLong() shl 32) or u32(b, o + 4).toLong()

    private fun w32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte()
        b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte()
        b[o + 3] = v.toByte()
    }

    private fun type4(b: ByteArray, o: Int): String = String(b, o + 4, 4, Charsets.ISO_8859_1)

    private fun parseBoxes(b: ByteArray, start: Int, end: Int): List<Box> {
        val out = ArrayList<Box>()
        var p = start
        while (p + 8 <= end) {
            var size = u32(b, p)
            val t = type4(b, p)
            var hdr = 8
            if (size == 1) {
                size = u64(b, p + 8).toInt()
                hdr = 16
            } else if (size == 0) {
                size = end - p
            }
            require(size >= hdr && p + size <= end) { "bad box $t @$p size=$size end=$end" }
            out.add(Box(t, p, hdr, size))
            p += size
        }
        require(p == end) { "boxes not aligned: $p != $end" }
        return out
    }

    private fun hexToBytes(hex: String): ByteArray {
        val h = hex.trim()
        require(h.length % 2 == 0) { "bad hex len ${h.length}" }
        return ByteArray(h.length / 2) { i ->
            ((Character.digit(h[i * 2], 16) shl 4) or Character.digit(h[i * 2 + 1], 16)).toByte()
        }
    }

    data class Result(
        val bytes: ByteArray,
        val videoSamples: Int,
        val audioSamples: Int,
        val delta: Int,
        val strippedBoxes: Int,
        val renamedEntries: List<String>
    )

    fun decryptAndStrip(input: ByteArray, keyHex: String): Result {
        val b = input.copyOf()
        val key = hexToBytes(keyHex)
        require(key.size == 16) { "content key must be 16 bytes, got ${key.size}" }

        val top = parseBoxes(b, 0, b.size)
        val moov = top.firstOrNull { it.type == "moov" } ?: error("no moov")
        val mdat = top.firstOrNull { it.type == "mdat" } ?: error("no mdat")
        require(mdat.start >= moov.end) { "moov must precede mdat" }

        val removals = ArrayList<IntArray>()
        val shrink = HashMap<Int, Int>()
        fun addShrink(start: Int, n: Int) { shrink[start] = (shrink[start] ?: 0) + n }
        val chunkFieldPos = ArrayList<Int>()
        val chunkOldVal = ArrayList<Int>()
        val renamed = ArrayList<String>()
        var videoSamples = 0
        var audioSamples = 0

        val traks = parseBoxes(b, moov.payload, moov.end).filter { it.type == "trak" }
        for (trak in traks) {
            val mdia = parseBoxes(b, trak.payload, trak.end).firstOrNull { it.type == "mdia" } ?: continue
            val minf = parseBoxes(b, mdia.payload, mdia.end).firstOrNull { it.type == "minf" } ?: continue
            val stbl = parseBoxes(b, minf.payload, minf.end).firstOrNull { it.type == "stbl" } ?: continue
            val kids = parseBoxes(b, stbl.payload, stbl.end)
            fun kid(n: String) = kids.firstOrNull { it.type == n }
            val stsd = kid("stsd") ?: continue
            val stsz = kid("stsz") ?: continue
            val stsc = kid("stsc") ?: continue
            val stco = kid("stco") ?: continue
            val senc = kid("senc")
            val saio = kid("saio")
            val saiz = kid("saiz")

            // stsd 首个样本条目
            val es = stsd.payload + 8
            val entryType = type4(b, es)
            val entrySize = u32(b, es)
            val visual = entryType == "encv"
            val entryKidsStart = es + 8 + if (visual) 78 else 28
            val entryKids = parseBoxes(b, entryKidsStart, es + entrySize)
            val sinf = entryKids.firstOrNull { it.type == "sinf" }
            var frma: String? = null
            var ivSize = 8
            if (sinf != null) {
                val sk = parseBoxes(b, sinf.payload, sinf.end)
                val f = sk.firstOrNull { it.type == "frma" }
                if (f != null) frma = String(b, f.payload, 4, Charsets.ISO_8859_1)
                val schi = sk.firstOrNull { it.type == "schi" }
                if (schi != null) {
                    val tk = parseBoxes(b, schi.payload, schi.end)
                    val tenc = tk.firstOrNull { it.type == "tenc" }
                    if (tenc != null) ivSize = b[tenc.payload + 7].toInt() and 0xFF
                }
            }

            // stsz
            val p = stsz.payload + 4
            val uniform = u32(b, p)
            val count = u32(b, p + 4)
            val sizes = IntArray(count) { if (uniform > 0) uniform else u32(b, p + 8 + it * 4) }

            // stsc
            val sp = stsc.payload + 4
            val n = u32(b, sp)
            val stscFirst = IntArray(n)
            val stscPer = IntArray(n)
            for (i in 0 until n) {
                val q = sp + 4 + i * 12
                stscFirst[i] = u32(b, q)
                stscPer[i] = u32(b, q + 4)
            }

            // stco（验证样本均为 32 位）
            val cp = stco.payload + 4
            val cn = u32(b, cp)
            val chunkVal = IntArray(cn) { u32(b, cp + 4 + it * 4) }

            // 样本文件偏移
            val offsets = IntArray(count)
            var szIdx = 0
            for (e in 0 until n) {
                val last = if (e + 1 < n) stscFirst[e + 1] - 1 else cn
                var ch = stscFirst[e]
                while (ch <= last && ch <= cn) {
                    var off = chunkVal[ch - 1]
                    var s = 0
                    while (s < stscPer[e] && szIdx < count) {
                        offsets[szIdx] = off
                        off += sizes[szIdx]
                        szIdx++
                        s++
                    }
                    ch++
                }
            }

            // senc 逐样本 IV
            val ivs = ArrayList<ByteArray>(count)
            if (senc != null) {
                var q = senc.payload
                val flags = u32(b, q) and 0xFFFFFF
                q += 4
                val c = u32(b, q)
                q += 4
                val ivLen = if (ivSize == 16) 16 else 8
                for (i in 0 until c) {
                    val iv = b.copyOfRange(q, q + ivLen)
                    q += ivLen
                    if ((flags and 0x2) != 0) {
                        val subCount = ((b[q].toInt() and 0xFF) shl 8) or (b[q + 1].toInt() and 0xFF)
                        q += 2 + subCount * 6
                    }
                    ivs.add(iv)
                }
            }

            // 逐样本 AES-128-CTR 解密（cenc：8 字节 IV 位于计数器高 64 位，低 64 位补零）
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val keySpec = SecretKeySpec(key, "AES")
            var decrypted = 0
            for (i in 0 until count) {
                val off = offsets[i]
                val size = sizes[i]
                if (off <= 0 || size <= 0 || off + size > b.size) continue
                val iv = if (i < ivs.size) ivs[i] else ByteArray(8)
                val ctr = ByteArray(16)
                System.arraycopy(iv, 0, ctr, 0, minOf(8, iv.size))
                cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(ctr))
                val plain = cipher.doFinal(b, off, size)
                System.arraycopy(plain, 0, b, off, plain.size)
                decrypted++
            }
            val handler = runCatching {
                parseBoxes(b, mdia.payload, mdia.end).firstOrNull { it.type == "hdlr" }?.let {
                    String(b, it.payload + 8, 4, Charsets.ISO_8859_1)
                }
            }.getOrNull()
            if (handler == "vide") videoSamples = decrypted else if (handler == "soun") audioSamples = decrypted

            // 剥离信令盒
            for (x in listOfNotNull(senc, saio, saiz)) {
                removals.add(intArrayOf(x.start, x.end))
                addShrink(stbl.start, x.size)
                addShrink(minf.start, x.size)
                addShrink(mdia.start, x.size)
                addShrink(trak.start, x.size)
                addShrink(moov.start, x.size)
            }
            if (sinf != null) {
                removals.add(intArrayOf(sinf.start, sinf.end))
                addShrink(stsd.start, sinf.size)
                addShrink(stbl.start, sinf.size)
                addShrink(minf.start, sinf.size)
                addShrink(mdia.start, sinf.size)
                addShrink(trak.start, sinf.size)
                addShrink(moov.start, sinf.size)
                w32(b, es, entrySize - sinf.size)
                val ft = frma ?: error("sinf without frma")
                for (k in 0 until 4) b[es + 4 + k] = ft[k].code.toByte()
                renamed.add("$entryType->$ft")
            }
            for (i in 0 until cn) {
                chunkFieldPos.add(cp + 4 + i * 4)
                chunkOldVal.add(chunkVal[i])
            }
        }

        val delta = removals.sumOf { it[1] - it[0] }
        require(delta > 0) { "no encryption signaling found" }

        for ((start, n) in shrink) w32(b, start, u32(b, start) - n)
        for (i in chunkFieldPos.indices) w32(b, chunkFieldPos[i], chunkOldVal[i] - delta)

        removals.sortBy { it[0] }
        val headEnd = mdat.start + mdat.header
        val out = ByteArrayOutputStream(b.size - delta)
        var cur = 0
        for (r in removals) {
            out.write(b, cur, r[0] - cur)
            cur = r[1]
        }
        out.write(b, cur, headEnd - cur)
        out.write(b, headEnd, b.size - headEnd)

        return Result(out.toByteArray(), videoSamples, audioSamples, delta, removals.size, renamed)
    }
}
