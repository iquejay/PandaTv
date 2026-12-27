package app.panda.tv.quarkspider

/**
 * 插件内纯 Kotlin 编解码/解析工具（不依赖 Android 框架，可在 JVM 单测里直接跑）。
 *
 * 对应设计 §3.1 的 id 约定：
 *  - 已转存/我网盘：`own:<fid>|<base64url(name)>|<isFolder:1/0>`
 *  - 公开分享：    `share:<shareId>|<pwd>|<fid>|<base64url(name)>`（fid 为空表示分享根目录）
 */
internal object QuarkCodec {

    class OwnRef(val fid: String, val name: String, val isFolder: Boolean)

    class ShareRef(val shareId: String, val pwd: String, val fid: String, val name: String)

    // ------------------------------------------------------------ base64url（UTF-8，无填充）

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun b64UrlEncode(text: String): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val out = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i + 2 < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            val b2 = bytes[i + 2].toInt() and 0xFF
            out.append(ALPHABET[b0 shr 2])
            out.append(ALPHABET[((b0 and 0x03) shl 4) or (b1 shr 4)])
            out.append(ALPHABET[((b1 and 0x0F) shl 2) or (b2 shr 6)])
            out.append(ALPHABET[b2 and 0x3F])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val b0 = bytes[i].toInt() and 0xFF
                out.append(ALPHABET[b0 shr 2])
                out.append(ALPHABET[(b0 and 0x03) shl 4])
            }
            2 -> {
                val b0 = bytes[i].toInt() and 0xFF
                val b1 = bytes[i + 1].toInt() and 0xFF
                out.append(ALPHABET[b0 shr 2])
                out.append(ALPHABET[((b0 and 0x03) shl 4) or (b1 shr 4)])
                out.append(ALPHABET[(b1 and 0x0F) shl 2])
            }
        }
        return out.toString()
    }

    fun b64UrlDecode(text: String): String {
        val clean = text.trim()
        if (clean.isEmpty()) return ""
        val out = ArrayList<Byte>(clean.length * 3 / 4 + 3)
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '-', '+' -> 62
                '_', '/' -> 63
                '=' -> continue
                else -> return ""
            }
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer shr bits) and 0xFF).toByte())
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    // ------------------------------------------------------------ id 编解码

    fun encodeOwnId(fid: String, name: String, isFolder: Boolean): String =
        "own:${fid.trim()}|${b64UrlEncode(name)}|${if (isFolder) "1" else "0"}"

    fun parseOwnId(raw: String): OwnRef? {
        if (!raw.startsWith("own:")) return null
        val parts = raw.removePrefix("own:").split('|')
        if (parts.size < 3) return null
        val fid = parts[0].trim()
        if (fid.isEmpty()) return null
        return OwnRef(fid, b64UrlDecode(parts[1]), parts[2].trim() == "1")
    }

    fun encodeShareId(shareId: String, pwd: String, fid: String, name: String): String =
        "share:${shareId.trim()}|${pwd.trim()}|${fid.trim()}|${b64UrlEncode(name)}"

    fun parseShareId(raw: String): ShareRef? {
        if (!raw.startsWith("share:")) return null
        val parts = raw.removePrefix("share:").split('|', limit = 4)
        if (parts.size < 4) return null
        val shareId = parts[0].trim()
        if (shareId.isEmpty()) return null
        return ShareRef(shareId, parts[1].trim(), parts[2].trim(), b64UrlDecode(parts[3]))
    }

    // ------------------------------------------------------------ Cookie 合并

    /** 把 Set-Cookie 里的新值（如 `Video-Auth` / 轮换后的 `__puus`）合并进基准 Cookie 串。 */
    fun mergeCookies(base: String, setCookies: List<String>): String {
        val map = LinkedHashMap<String, String>()
        fun put(pair: String) {
            val p = pair.trim()
            val i = p.indexOf('=')
            if (i > 0) map[p.substring(0, i).trim()] = p.substring(i + 1).trim()
        }
        base.split(';').forEach(::put)
        setCookies.forEach { put(it.substringBefore(';')) }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}
