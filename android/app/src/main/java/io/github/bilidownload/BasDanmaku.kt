package io.github.bilidownload

import java.util.Locale
import kotlin.math.roundToInt

internal data class BasKeyframe(
    val startMs: Int,
    val endMs: Int,
    val fromAlpha: Float,
    val toAlpha: Float,
    val fromX: Float,
    val toX: Float,
    val xPercent: Boolean,
    val fromY: Float,
    val toY: Float,
    val yPercent: Boolean,
    val fromScale: Float,
    val toScale: Float,
    val fromRotateZ: Float,
    val toRotateZ: Float,
    val fromRotateY: Float,
    val toRotateY: Float,
)

internal data class BasPathSpec(
    val svgPathData: String,
    val viewBoxX: Float,
    val viewBoxY: Float,
    val viewBoxWidth: Float,
    val viewBoxHeight: Float,
    val widthValue: Float,
    val widthPercent: Boolean,
    val heightValue: Float,
    val heightPercent: Boolean,
    val fillColorRgb: Int,
    val fillAlpha: Float,
    val borderColorRgb: Int,
    val borderWidth: Float,
    val borderAlpha: Float,
    val zIndex: Int,
    val keyframes: List<BasKeyframe>,
)

internal data class BasTextSpec(
    val fontSizeValue: Float,
    val fontSizePercent: Boolean,
    val fontFamily: String,
    val bold: Boolean,
    val textShadow: Boolean,
    val anchorX: Float,
    val anchorY: Float,
    val zIndex: Int,
    val keyframes: List<BasKeyframe>,
)

internal data class SvgPathSegment(
    val command: Int, // 0=Move, 1=Line, 2=Cubic, 3=Quad, 4=Close
    val x1: Float,
    val y1: Float,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val x3: Float = 0f,
    val y3: Float = 0f,
)

internal object SvgPathParser {
    const val CMD_MOVE = 0
    const val CMD_LINE = 1
    const val CMD_CUBIC = 2
    const val CMD_QUAD = 3
    const val CMD_CLOSE = 4

    fun parse(d: String?, maxSegments: Int = 40_000): List<SvgPathSegment> {
        val result = ArrayList<SvgPathSegment>()
        if (d.isNullOrBlank()) return result

        var idx = 0
        val len = d.length
        var cmd = '\u0000'
        var curX = 0f
        var curY = 0f
        var startX = 0f
        var startY = 0f
        var lastCtrlX = 0f
        var lastCtrlY = 0f
        var lastCmd = '\u0000'

        fun skipSep() {
            while (idx < len && (d[idx].isWhitespace() || d[idx] == ',')) idx++
        }

        fun hasNumber(): Boolean {
            skipSep()
            if (idx >= len) return false
            val c = d[idx]
            return c in '0'..'9' || c == '+' || c == '-' || c == '.'
        }

        fun nextFloat(): Float? {
            skipSep()
            if (idx >= len) return null
            val start = idx
            if (d[idx] == '+' || d[idx] == '-') idx++
            var hasDigit = false
            while (idx < len && d[idx] in '0'..'9') { idx++; hasDigit = true }
            if (idx < len && d[idx] == '.') {
                idx++
                while (idx < len && d[idx] in '0'..'9') { idx++; hasDigit = true }
            }
            if (hasDigit && idx < len && (d[idx] == 'e' || d[idx] == 'E')) {
                val expStart = idx++
                if (idx < len && (d[idx] == '+' || d[idx] == '-')) idx++
                var expDigits = false
                while (idx < len && d[idx] in '0'..'9') { idx++; expDigits = true }
                if (!expDigits) idx = expStart
            }
            if (!hasDigit) { idx = start; return null }
            return d.substring(start, idx).toFloatOrNull()?.takeIf { it.isFinite() }
        }

        while (idx < len && result.size < maxSegments) {
            skipSep()
            if (idx >= len) break
            if (d[idx] in 'A'..'Z' || d[idx] in 'a'..'z') {
                cmd = d[idx++]
            } else if (cmd == '\u0000' || !hasNumber()) {
                break
            }

            when (cmd) {
                'M', 'm' -> {
                    var x = nextFloat() ?: break
                    var y = nextFloat() ?: break
                    if (cmd == 'm') { x += curX; y += curY }
                    curX = x; curY = y; startX = x; startY = y
                    lastCtrlX = curX; lastCtrlY = curY
                    result += SvgPathSegment(CMD_MOVE, curX, curY)
                    lastCmd = cmd
                    cmd = if (cmd == 'M') 'L' else 'l'
                }
                'L', 'l' -> {
                    var x = nextFloat() ?: break
                    var y = nextFloat() ?: break
                    if (cmd == 'l') { x += curX; y += curY }
                    curX = x; curY = y
                    lastCtrlX = curX; lastCtrlY = curY
                    result += SvgPathSegment(CMD_LINE, curX, curY)
                    lastCmd = cmd
                }
                'H', 'h' -> {
                    val x = nextFloat() ?: break
                    curX = if (cmd == 'h') curX + x else x
                    lastCtrlX = curX; lastCtrlY = curY
                    result += SvgPathSegment(CMD_LINE, curX, curY)
                    lastCmd = cmd
                }
                'V', 'v' -> {
                    val y = nextFloat() ?: break
                    curY = if (cmd == 'v') curY + y else y
                    lastCtrlX = curX; lastCtrlY = curY
                    result += SvgPathSegment(CMD_LINE, curX, curY)
                    lastCmd = cmd
                }
                'C', 'c' -> {
                    var x1 = nextFloat() ?: break
                    var y1 = nextFloat() ?: break
                    var x2 = nextFloat() ?: break
                    var y2 = nextFloat() ?: break
                    var x3 = nextFloat() ?: break
                    var y3 = nextFloat() ?: break
                    if (cmd == 'c') {
                        x1 += curX; y1 += curY
                        x2 += curX; y2 += curY
                        x3 += curX; y3 += curY
                    }
                    result += SvgPathSegment(CMD_CUBIC, x1, y1, x2, y2, x3, y3)
                    lastCtrlX = x2; lastCtrlY = y2
                    curX = x3; curY = y3
                    lastCmd = cmd
                }
                'S', 's' -> {
                    var x2 = nextFloat() ?: break
                    var y2 = nextFloat() ?: break
                    var x3 = nextFloat() ?: break
                    var y3 = nextFloat() ?: break
                    val x1 = if (lastCmd == 'C' || lastCmd == 'c' || lastCmd == 'S' || lastCmd == 's') 2f * curX - lastCtrlX else curX
                    val y1 = if (lastCmd == 'C' || lastCmd == 'c' || lastCmd == 'S' || lastCmd == 's') 2f * curY - lastCtrlY else curY
                    if (cmd == 's') {
                        x2 += curX; y2 += curY
                        x3 += curX; y3 += curY
                    }
                    result += SvgPathSegment(CMD_CUBIC, x1, y1, x2, y2, x3, y3)
                    lastCtrlX = x2; lastCtrlY = y2
                    curX = x3; curY = y3
                    lastCmd = cmd
                }
                'Q', 'q' -> {
                    var x1 = nextFloat() ?: break
                    var y1 = nextFloat() ?: break
                    var x2 = nextFloat() ?: break
                    var y2 = nextFloat() ?: break
                    if (cmd == 'q') {
                        x1 += curX; y1 += curY
                        x2 += curX; y2 += curY
                    }
                    result += SvgPathSegment(CMD_QUAD, x1, y1, x2, y2)
                    lastCtrlX = x1; lastCtrlY = y1
                    curX = x2; curY = y2
                    lastCmd = cmd
                }
                'T', 't' -> {
                    var x2 = nextFloat() ?: break
                    var y2 = nextFloat() ?: break
                    val x1 = if (lastCmd == 'Q' || lastCmd == 'q' || lastCmd == 'T' || lastCmd == 't') 2f * curX - lastCtrlX else curX
                    val y1 = if (lastCmd == 'Q' || lastCmd == 'q' || lastCmd == 'T' || lastCmd == 't') 2f * curY - lastCtrlY else curY
                    if (cmd == 't') { x2 += curX; y2 += curY }
                    result += SvgPathSegment(CMD_QUAD, x1, y1, x2, y2)
                    lastCtrlX = x1; lastCtrlY = y1
                    curX = x2; curY = y2
                    lastCmd = cmd
                }
                'Z', 'z' -> {
                    result += SvgPathSegment(CMD_CLOSE, startX, startY)
                    curX = startX; curY = startY
                    lastCtrlX = curX; lastCtrlY = curY
                    lastCmd = cmd
                    cmd = '\u0000'
                }
                'A', 'a' -> {
                    nextFloat() ?: break
                    nextFloat() ?: break
                    nextFloat() ?: break
                    nextFloat() ?: break
                    nextFloat() ?: break
                    var ax = nextFloat() ?: break
                    var ay = nextFloat() ?: break
                    if (cmd == 'a') { ax += curX; ay += curY }
                    curX = ax; curY = ay
                    lastCtrlX = curX; lastCtrlY = curY
                    result += SvgPathSegment(CMD_LINE, curX, curY)
                    lastCmd = cmd
                }
                else -> break
            }
        }
        return result
    }
}

/**
 * Parser for Bilibili Mode 9 BAS (Bilibili Animation Script) danmaku:
 * Supports def/let path & text objects, SVG d + viewBox, and set / then set keyframe timelines.
 */
internal object BasDanmakuParser {
    private class BasObject(
        val name: String,
        val kind: String,
        val props: MutableMap<String, String>,
    ) {
        val chains = ArrayList<List<Pair<Map<String, String>, Int>>>()
    }

    fun parseScript(elemId: Long, baseProgressMs: Int, script: String, maxObjects: Int = 4096): List<DanmakuComment> {
        val output = ArrayList<DanmakuComment>()
        if (script.isBlank() || baseProgressMs < 0) return output

        val objects = HashMap<String, BasObject>()
        val order = ArrayList<BasObject>()
        var idx = 0
        val len = script.length

        fun skipWsAndComments() {
            while (idx < len) {
                val c = script[idx]
                if (c.isWhitespace() || c == ';') { idx++; continue }
                if (c == '/' && idx + 1 < len) {
                    if (script[idx + 1] == '/') {
                        idx += 2
                        while (idx < len && script[idx] != '\n') idx++
                        continue
                    }
                    if (script[idx + 1] == '*') {
                        idx += 2
                        while (idx + 1 < len && !(script[idx] == '*' && script[idx + 1] == '/')) idx++
                        idx = (idx + 2).coerceAtMost(len)
                        continue
                    }
                }
                break
            }
        }

        fun readIdent(): String {
            skipWsAndComments()
            val start = idx
            while (idx < len && (script[idx].isLetterOrDigit() || script[idx] == '_' || script[idx] == '-')) idx++
            return script.substring(start, idx)
        }

        fun readQuotedString(): String? {
            skipWsAndComments()
            if (idx >= len || (script[idx] != '"' && script[idx] != '\'')) return null
            val quote = script[idx++]
            val sb = StringBuilder()
            while (idx < len) {
                val c = script[idx++]
                if (c == quote) return sb.toString()
                if (c == '\\' && idx < len) {
                    sb.append(
                        when (val esc = script[idx++]) {
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            '\\' -> '\\'
                            '"' -> '"'
                            '\'' -> '\''
                            else -> esc
                        },
                    )
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        fun readPropBlock(): MutableMap<String, String>? {
            skipWsAndComments()
            if (idx >= len || script[idx] != '{') return null
            idx++
            val map = LinkedHashMap<String, String>()
            while (idx < len) {
                skipWsAndComments()
                if (idx >= len) break
                if (script[idx] == '}') { idx++; return map }
                if (script[idx] == ',') { idx++; continue }
                val key = readIdent()
                if (key.isEmpty()) { idx++; continue }
                skipWsAndComments()
                if (idx >= len || script[idx] != '=') {
                    if (idx < len && script[idx] == '{') readPropBlock()
                    continue
                }
                idx++
                skipWsAndComments()
                if (idx >= len) break
                val value = when {
                    script[idx] == '"' || script[idx] == '\'' -> readQuotedString().orEmpty()
                    script[idx] == '{' -> { readPropBlock(); "" }
                    else -> {
                        val vStart = idx
                        while (idx < len && script[idx] != '\r' && script[idx] != '\n' &&
                            script[idx] != '}' && script[idx] != ',' && script[idx] != ';'
                        ) {
                            if (script[idx] == '/' && idx + 1 < len && (script[idx + 1] == '/' || script[idx + 1] == '*')) break
                            idx++
                        }
                        script.substring(vStart, idx).trim()
                    }
                }
                map[key.lowercase(Locale.ROOT)] = value
            }
            return map
        }

        fun readOptionalDurationMs(): Int {
            skipWsAndComments()
            val save = idx
            val start = idx
            if (idx < len && (script[idx] == '+' || script[idx] == '-')) idx++
            var hasDigit = false
            while (idx < len && (script[idx] in '0'..'9' || script[idx] == '.')) { idx++; hasDigit = true }
            if (!hasDigit) { idx = save; return 0 }
            val numStr = script.substring(start, idx)
            val unitStart = idx
            while (idx < len && (script[idx] in 'a'..'z' || script[idx] in 'A'..'Z')) idx++
            val unit = script.substring(unitStart, idx).lowercase(Locale.ROOT)
            val value = numStr.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return 0
            val ms = when (unit) {
                "ms" -> value.roundToInt()
                else -> (value * 1000.0).roundToInt()
            }
            skipWsAndComments()
            if (idx < len && (script[idx] == '"' || script[idx] == '\'')) {
                readQuotedString()
            } else {
                val easeSave = idx
                val maybeEase = readIdent()
                if (maybeEase != "linear" && maybeEase != "ease" && maybeEase != "ease-in" &&
                    maybeEase != "ease-out" && maybeEase != "ease-in-out"
                ) {
                    idx = easeSave
                }
            }
            return ms.coerceIn(0, 600_000)
        }

        while (idx < len) {
            skipWsAndComments()
            if (idx >= len) break
            val kw = readIdent()
            if (kw.isEmpty()) { idx++; continue }

            if (kw == "let" || kw == "def") {
                val first = readIdent()
                skipWsAndComments()
                val name: String
                val kind: String
                if (idx < len && script[idx] == '=') {
                    idx++
                    name = first
                    kind = readIdent().lowercase(Locale.ROOT)
                } else {
                    kind = first.lowercase(Locale.ROOT)
                    name = readIdent()
                }
                val props = readPropBlock()
                if (props != null && name.isNotEmpty() && (kind == "path" || kind == "text")) {
                    val obj = BasObject(name, kind, props)
                    objects[name] = obj
                    if (order.size < maxObjects) order += obj
                }
            } else if (kw == "set") {
                val target = readIdent()
                val props = readPropBlock()
                val durMs = readOptionalDurationMs()
                val obj = objects[target]
                if (props == null || obj == null) continue
                val chain = ArrayList<Pair<Map<String, String>, Int>>()
                chain += props to durMs
                while (idx < len) {
                    skipWsAndComments()
                    val save = idx
                    if (readIdent() != "then") { idx = save; break }
                    skipWsAndComments()
                    val save2 = idx
                    if (readIdent() == "set") {
                        val nextTarget = readIdent()
                        val nextProps = readPropBlock()
                        val nextDur = readOptionalDurationMs()
                        if (nextProps != null && nextTarget == target) chain += nextProps to nextDur
                    } else {
                        idx = save2
                        val nextProps = readPropBlock()
                        val nextDur = readOptionalDurationMs()
                        if (nextProps != null) chain += nextProps to nextDur
                    }
                }
                obj.chains += chain
            }
        }

        var objIndex = 0
        for (obj in order) {
            objIndex++
            if (obj.kind == "path") {
                val d = obj.props["d"]?.trim().orEmpty()
                if (d.isEmpty()) continue
                val (kf, visStart, visEnd) = buildKeyframes(obj, baseProgressMs)
                if (kf.isEmpty() || visEnd <= visStart) continue

                val vb = parseViewBox(obj.props["viewbox"])
                val (wVal, wPct) = parseLength(obj.props["width"], 0f, false)
                val (hVal, hPct) = parseLength(obj.props["height"], 0f, false)
                val fillRgb = parseColor(obj.props["fillcolor"], 0xFFFFFF)
                val fillAlpha = parseFloat(obj.props["fillalpha"], 1f, 0f, 1f)
                val borderRgb = parseColor(obj.props["bordercolor"], 0xFFFFFF)
                val borderW = parseFloat(obj.props["borderwidth"], 0f, 0f, 100f)
                val borderAlpha = parseFloat(obj.props["borderalpha"], 1f, 0f, 1f)
                val zIndex = parseFloat(obj.props["zindex"], 0f, -1000f, 1000f).roundToInt()

                val synthId = (elemId shl 14) xor objIndex.toLong()
                output += DanmakuComment(
                    id = synthId,
                    timeMs = visStart,
                    motion = DanmakuMotion.BasPath,
                    fontSize = 25,
                    rgbColor = fillRgb,
                    text = "BAS",
                    weight = 10,
                    basPath = BasPathSpec(
                        svgPathData = d,
                        viewBoxX = vb[0], viewBoxY = vb[1], viewBoxWidth = vb[2], viewBoxHeight = vb[3],
                        widthValue = wVal, widthPercent = wPct,
                        heightValue = hVal, heightPercent = hPct,
                        fillColorRgb = fillRgb, fillAlpha = fillAlpha,
                        borderColorRgb = borderRgb, borderWidth = borderW, borderAlpha = borderAlpha,
                        zIndex = zIndex,
                        keyframes = kf,
                    ),
                )
            } else if (obj.kind == "text") {
                val content = obj.props["content"]?.replace("\r\n", "\n")?.replace('\r', '\n')?.trimEnd().orEmpty()
                if (content.isEmpty()) continue
                val (kf, visStart, visEnd) = buildKeyframes(obj, baseProgressMs)
                if (kf.isEmpty() || visEnd <= visStart) continue

                val colorRgb = parseColor(obj.props["color"], 0xFFFFFF)
                val (fsVal, fsPct) = parseLength(obj.props["fontsize"], 25f, false)
                val fontFamily = DanmakuProtobuf.cleanFontFamily(obj.props["fontfamily"].orEmpty())
                val bold = parseBool(obj.props["bold"], true)
                val shadow = parseBool(obj.props["textshadow"], true)
                val anchorX = parseFloat(obj.props["anchorx"], 0f, 0f, 1f)
                val anchorY = parseFloat(obj.props["anchory"], 0f, 0f, 1f)
                val zIndex = parseFloat(obj.props["zindex"], 0f, -1000f, 1000f).roundToInt()

                val synthId = (elemId shl 14) xor objIndex.toLong()
                output += DanmakuComment(
                    id = synthId,
                    timeMs = visStart,
                    motion = DanmakuMotion.BasText,
                    fontSize = fsVal.roundToInt().coerceIn(8, 200),
                    rgbColor = colorRgb,
                    text = content,
                    weight = 10,
                    basText = BasTextSpec(
                        fontSizeValue = fsVal, fontSizePercent = fsPct,
                        fontFamily = fontFamily, bold = bold, textShadow = shadow,
                        anchorX = anchorX, anchorY = anchorY, zIndex = zIndex,
                        keyframes = kf,
                    ),
                )
            }
        }
        return output
    }

    private fun buildKeyframes(obj: BasObject, baseProgressMs: Int): Triple<List<BasKeyframe>, Int, Int> {
        var curAlpha = parseFloat(obj.props["alpha"], 1f, 0f, 1f)
        var (curX, xPct) = parseLength(obj.props["x"], 0f, false)
        var (curY, yPct) = parseLength(obj.props["y"], 0f, false)
        var curScale = parseFloat(obj.props["scale"], 1f, 0.01f, 20f)
        var curRotZ = parseFloat(obj.props["rotatez"], 0f, -3600f, 3600f)
        var curRotY = parseFloat(obj.props["rotatey"], 0f, -3600f, 3600f)

        val frames = ArrayList<BasKeyframe>()
        if (obj.chains.isEmpty()) {
            val durMs = parseDurationProp(obj.props["duration"], 4000)
            if (curAlpha > 0.002f && durMs > 0) {
                frames += BasKeyframe(
                    baseProgressMs, baseProgressMs + durMs,
                    curAlpha, curAlpha,
                    curX, curX, xPct,
                    curY, curY, yPct,
                    curScale, curScale,
                    curRotZ, curRotZ,
                    curRotY, curRotY,
                )
            }
        } else {
            var tMs = baseProgressMs
            for ((stepProps, stepDur) in obj.chains.first()) {
                val nextAlpha = stepProps["alpha"]?.let { parseFloat(it, curAlpha, 0f, 1f) } ?: curAlpha
                val (nextX, nextXPct) = stepProps["x"]?.let { parseLength(it, curX, xPct) } ?: (curX to xPct)
                val (nextY, nextYPct) = stepProps["y"]?.let { parseLength(it, curY, yPct) } ?: (curY to yPct)
                val nextScale = stepProps["scale"]?.let { parseFloat(it, curScale, 0.01f, 20f) } ?: curScale
                val nextRotZ = stepProps["rotatez"]?.let { parseFloat(it, curRotZ, -3600f, 3600f) } ?: curRotZ
                val nextRotY = stepProps["rotatey"]?.let { parseFloat(it, curRotY, -3600f, 3600f) } ?: curRotY

                if (stepDur > 0) {
                    if (curAlpha > 0.002f || nextAlpha > 0.002f) {
                        frames += BasKeyframe(
                            tMs, tMs + stepDur,
                            curAlpha, nextAlpha,
                            curX, nextX, nextXPct,
                            curY, nextY, nextYPct,
                            curScale, nextScale,
                            curRotZ, nextRotZ,
                            curRotY, nextRotY,
                        )
                    }
                    tMs += stepDur
                }
                curAlpha = nextAlpha
                curX = nextX; xPct = nextXPct
                curY = nextY; yPct = nextYPct
                curScale = nextScale
                curRotZ = nextRotZ
                curRotY = nextRotY
            }
        }
        if (frames.isEmpty()) return Triple(frames, 0, 0)
        return Triple(frames, frames.first().startMs, frames.last().endMs)
    }

    private fun parseViewBox(raw: String?): FloatArray {
        if (raw.isNullOrBlank()) return floatArrayOf(0f, 0f, 0f, 0f)
        val parts = raw.trim().split(Regex("[\\s,]+"))
        if (parts.size >= 4) {
            val x = parts[0].toFloatOrNull()
            val y = parts[1].toFloatOrNull()
            val w = parts[2].toFloatOrNull()
            val h = parts[3].toFloatOrNull()
            if (x != null && y != null && w != null && h != null &&
                x.isFinite() && y.isFinite() && w.isFinite() && h.isFinite() && w > 0f && h > 0f
            ) {
                return floatArrayOf(x, y, w, h)
            }
        }
        return floatArrayOf(0f, 0f, 0f, 0f)
    }

    private fun parseLength(raw: String?, defaultVal: Float, defaultPct: Boolean): Pair<Float, Boolean> {
        if (raw.isNullOrBlank()) return defaultVal to defaultPct
        val s = raw.trim()
        if (s.endsWith('%')) {
            val p = s.dropLast(1).toFloatOrNull()
            if (p != null && p.isFinite()) return (p / 100f) to true
        } else {
            val trimmed = if (s.endsWith("px", ignoreCase = true)) s.dropLast(2) else s
            val v = trimmed.toFloatOrNull()
            if (v != null && v.isFinite()) return v to false
        }
        return defaultVal to defaultPct
    }

    private fun parseFloat(raw: String?, defaultVal: Float, minVal: Float, maxVal: Float): Float {
        if (raw.isNullOrBlank()) return defaultVal
        val v = raw.trim().toFloatOrNull() ?: return defaultVal
        return if (v.isFinite()) v.coerceIn(minVal, maxVal) else defaultVal
    }

    private fun parseColor(raw: String?, defaultRgb: Int): Int {
        if (raw.isNullOrBlank()) return defaultRgb
        var s = raw.trim()
        when {
            s.startsWith("0x", ignoreCase = true) -> s = s.substring(2)
            s.startsWith('#') -> s = s.substring(1)
        }
        if (s.length == 6) {
            s.toIntOrNull(16)?.let { return it and 0xFFFFFF }
        }
        raw.trim().toIntOrNull()?.takeIf { it in 0..0xFFFFFF }?.let { return it }
        return defaultRgb
    }

    private fun parseBool(raw: String?, defaultVal: Boolean): Boolean = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "1", "true", "yes" -> true
        "0", "false", "no" -> false
        else -> defaultVal
    }

    private fun parseDurationProp(raw: String?, defaultMs: Int): Int {
        if (raw.isNullOrBlank()) return defaultMs
        val s = raw.trim().lowercase(Locale.ROOT)
        return when {
            s.endsWith("ms") -> s.dropLast(2).toDoubleOrNull()?.roundToInt()?.coerceIn(50, 600_000) ?: defaultMs
            s.endsWith('s') -> s.dropLast(1).toDoubleOrNull()?.let { (it * 1000.0).roundToInt().coerceIn(50, 600_000) } ?: defaultMs
            else -> s.toDoubleOrNull()?.let { (it * 1000.0).roundToInt().coerceIn(50, 600_000) } ?: defaultMs
        }
    }
}
