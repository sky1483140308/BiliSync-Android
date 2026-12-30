package top.bilisync.clean

/**
 * 外挂字幕解析：SRT / WebVTT / ASS(SSA) 统一转成与 B 站字幕一致的 SubtitleCue 时间轴。
 * 文件可能为 UTF-8（带/不带 BOM）、UTF-16（BOM）或 GBK/GB18030，按字节自动识别。
 */
object SubtitleParser {
    private val HTML_TAG = Regex("<[^>]+>")
    private val ASS_TAG = Regex("\\{[^}]*\\}")
    private val WHITESPACE = Regex("\\s+")

    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) {
                val cs = if (b0 == 0xFF) Charsets.UTF_16LE else Charsets.UTF_16BE
                return String(bytes, cs).removePrefix("\uFEFF").removePrefix("\uFFFE")
            }
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8.removePrefix("\uFEFF")
        return try {
            String(bytes, charset("GB18030")).removePrefix("\uFEFF")
        } catch (_: Exception) {
            String(bytes, Charsets.ISO_8859_1)
        }
    }

    fun parse(text: String, hintName: String = ""): List<BiliParser.SubtitleCue> {
        val t = text.replace("\r\n", "\n").replace('\r', '\n')
        val lower = hintName.lowercase()
        val isAss = lower.endsWith(".ass") || lower.endsWith(".ssa") || t.contains("[Events]")
        val list = if (isAss) parseAss(t) else parseBlocks(t)
        return list.sortedBy { it.from }
    }

    private fun parseBlocks(t: String): List<BiliParser.SubtitleCue> {
        val out = ArrayList<BiliParser.SubtitleCue>()
        val lines = t.split('\n')
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val arrow = line.indexOf("-->")
            if (arrow < 0) {
                i++
                continue
            }
            val from = parseTime(line.substring(0, arrow))
            val right = line.substring(arrow + 3).trim().split(WHITESPACE).firstOrNull().orEmpty()
            val to = parseTime(right)
            if (from == null || to == null) {
                i++
                continue
            }
            var j = i + 1
            val textLines = ArrayList<String>()
            while (j < lines.size && lines[j].trim().isNotEmpty()) {
                val cleaned = cleanText(lines[j])
                if (cleaned.isNotEmpty()) textLines.add(cleaned)
                j++
            }
            val content = textLines.joinToString("\n")
            if (content.isNotBlank() && to > from) {
                out.add(BiliParser.SubtitleCue(from, to, content))
            }
            i = j
        }
        return out
    }

    private fun parseAss(t: String): List<BiliParser.SubtitleCue> {
        val out = ArrayList<BiliParser.SubtitleCue>()
        var inEvents = false
        for (raw in t.split('\n')) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val body = line.substring("Dialogue:".length).trim()
            val f = body.split(",", limit = 10)
            if (f.size < 10) continue
            val from = parseTime(f[1]) ?: continue
            val to = parseTime(f[2]) ?: continue
            val content = cleanText(f[9].replace(ASS_TAG, ""))
            if (content.isNotBlank() && to > from) {
                out.add(BiliParser.SubtitleCue(from, to, content))
            }
        }
        return out
    }

    private fun cleanText(raw: String): String {
        var s = raw
        s = s.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
        s = s.replace(HTML_TAG, "")
        return s.split('\n').joinToString("\n") { it.trim() }.trim()
    }

    /** 解析时间戳：00:00:31,440 / 00:00:31.440 / 0:00:31.44 / 00:01.500 */
    private fun parseTime(token: String): Double? {
        val s = token.trim().replace(',', '.')
        if (s.isEmpty()) return null
        val parts = s.split(':')
        if (parts.size < 2 || parts.size > 3) return null
        val nums = ArrayList<Double>(parts.size)
        for (p in parts) {
            val m = Regex("^\\d+(?:\\.\\d+)?").find(p.trim()) ?: return null
            val v = m.value.toDoubleOrNull() ?: return null
            nums.add(v)
        }
        return if (nums.size == 3) nums[0] * 3600 + nums[1] * 60 + nums[2] else nums[0] * 60 + nums[1]
    }
}
