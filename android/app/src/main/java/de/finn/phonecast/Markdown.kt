package de.finn.phonecast

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView

/** Splits a model's answer into blocks (pure, tested on the JVM). */
object MdParse {
    enum class Kind { TEXT, HEADING, CODE, TABLE, RULE }
    data class Block(val kind: Kind, val text: String, val info: String = "")

    private val fence = Regex("^\\s*(`{3,}|~{3,})\\s*([^`]*)$")
    private val divider = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$")
    private val rule = Regex("^\\s*(-{3,}|\\*{3,}|_{3,})\\s*$")
    private val heading = Regex("^(#{1,6})\\s+(.*)$")

    fun blocks(src: String): List<Block> {
        val out = ArrayList<Block>()
        val para = ArrayList<String>()
        fun flush() { if (para.isNotEmpty()) { out += Block(Kind.TEXT, para.joinToString("\n")); para.clear() } }
        val lines = src.replace("\r\n", "\n").split('\n')
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val f = fence.find(line)
            val h = heading.find(line)
            when {
                f != null -> {
                    flush()
                    val mark = f.groupValues[1]
                    val code = ArrayList<String>()
                    i++
                    // an answer that is still being written has no closing fence yet: everything so far is code
                    while (i < lines.size && !(lines[i].trim().let { it.startsWith(mark) && it.all { c -> c == mark[0] } })) code += lines[i++]
                    out += Block(Kind.CODE, code.joinToString("\n").trimEnd(), f.groupValues[2].trim())
                }
                '|' in line && i + 1 < lines.size && '|' in lines[i + 1] && divider.matches(lines[i + 1]) -> {
                    flush()
                    val rows = arrayListOf(line)
                    i += 2
                    while (i < lines.size && '|' in lines[i]) rows += lines[i++]
                    out += Block(Kind.TABLE, rows.joinToString("\n"))
                    i--
                }
                h != null -> { flush(); out += Block(Kind.HEADING, h.groupValues[2].trim().trimEnd('#').trim(), h.groupValues[1].length.toString()) }
                rule.matches(line) -> { flush(); out += Block(Kind.RULE, "") }
                line.isBlank() -> flush()
                else -> para += line
            }
            i++
        }
        flush()
        return out
    }

    /** The dashboard counts whole characters, Kotlin counts UTF-16 halves (an emoji is two). */
    fun cut(s: String, chars: Int): Int = if (chars >= s.codePointCount(0, s.length)) s.length else s.offsetByCodePoints(0, maxOf(0, chars))

    /** The cells of one table line; `\|` stays a bar. */
    fun cells(row: String): List<String> = row.trim().removePrefix("|").removeSuffix("|")
        .replace("\\|", "\u0001").split('|').map { it.replace('\u0001', '|').trim() }
}

/** Draws a model's answer with the app's own widgets. [update] only rebuilds what changed, so a long answer can stream. */
class Markdown(private val a: Activity, private val u: Ui) {
    private fun dp(v: Int) = u.dp(v)

    fun view(src: String): LinearLayout = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; update(this, src) }

    fun update(box: LinearLayout, src: String) {
        val blocks = MdParse.blocks(src)
        var same = 0
        while (same < blocks.size && same < box.childCount && box.getChildAt(same).tag == blocks[same]) same++
        // the usual case while streaming: the last paragraph or code block grew
        if (same == blocks.size - 1 && same == box.childCount - 1) {
            val v = box.getChildAt(same)
            val b = blocks[same]
            val old = v.tag as? MdParse.Block
            if (old?.kind == b.kind && b.kind == MdParse.Kind.TEXT) { setInline(v as TextView, b.text); v.tag = b; return }
            if (old?.kind == b.kind && b.kind == MdParse.Kind.CODE && old.info == b.info) {
                v.findViewWithTag<TextView>("code")?.let { it.text = b.text; v.tag = b; return }
            }
        }
        while (box.childCount > same) box.removeViewAt(box.childCount - 1)
        for (b in blocks.drop(same)) box.addView(block(b).apply { tag = b })
    }

    private fun block(b: MdParse.Block): View = when (b.kind) {
        MdParse.Kind.CODE -> code(b)
        MdParse.Kind.TABLE -> table(b.text)
        MdParse.Kind.RULE -> View(a).apply { setBackgroundColor(u.divider); layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(0, dp(12), 0, dp(8)) } }
        MdParse.Kind.HEADING -> text(if (b.info.toInt() <= 2) 18f else 16f).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setInline(this, b.text); setPadding(0, dp(12), 0, dp(2))
        }
        MdParse.Kind.TEXT -> text(15f).apply { setInline(this, b.text); setPadding(0, dp(4), 0, dp(4)) }
    }

    private fun text(size: Float) = u.label("", size).apply { setTextIsSelectable(true); setLineSpacing(0f, 1.2f) }

    private fun setInline(v: TextView, s: String) {
        val t = inline(s)
        v.text = t
        if (t.getSpans(0, t.length, URLSpan::class.java).isNotEmpty()) { v.movementMethod = LinkMovementMethod.getInstance(); v.setLinkTextColor(u.accent) }
    }

    private fun code(b: MdParse.Block): View = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(if (u.dark) 0xFF101114.toInt() else 0xFFE8E9EE.toInt()) }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(6), 0, dp(6)) }
        val body = u.mono("").apply { text = b.text; tag = "code"; setTextColor(u.text); textSize = 12.5f; setPadding(dp(12), 0, dp(12), dp(12)); setTextIsSelectable(false) }
        val copy = { a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Pockdoor", body.text)) }
        body.setOnLongClickListener { copy(); true }
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(u.label("", 12f, secondary = true).apply { text = b.info; setPadding(dp(12), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(u.label("Copy", 12.5f, bold = true).apply {
                setTextColor(u.accent); gravity = Gravity.CENTER; minimumHeight = dp(40); setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { copy(); text = tr("Copied"); postDelayed({ text = tr("Copy") }, 1500) }
            })
        })
        addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(body) })
    }

    private fun table(src: String): View = HorizontalScrollView(a).apply {
        isHorizontalScrollBarEnabled = false
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(6), 0, dp(6)) }
        addView(TableLayout(a).apply {
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setStroke(dp(1), u.divider) }
            src.split('\n').forEachIndexed { r, line ->
                if (r > 0) addView(View(a).apply { setBackgroundColor(u.divider) }, TableLayout.LayoutParams(-1, dp(1)))
                addView(TableRow(a).apply {
                    MdParse.cells(line).forEach { c ->
                        addView(u.label("", 14f, bold = r == 0).apply { setInline(this, c); maxWidth = dp(220); setPadding(dp(12), dp(8), dp(12), dp(8)) })
                    }
                })
            }
        })
    }

    /** One paragraph: line starts (lists, quotes) and **bold**, *italic*, ~~struck~~, `code`, [links](…) and bare addresses. */
    fun inline(t: String): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        t.split('\n').forEachIndexed { li, raw ->
            if (li > 0) sb.append('\n')
            val start = sb.length
            var line = raw
            var hang = 0
            BULLET.find(line)?.let { m ->
                hang = 16 + m.groupValues[1].length * 5
                line = m.groupValues[1] + (when (m.groupValues[2].lowercase()) { "[ ] " -> "☐  "; "[x] " -> "☑  "; else -> "•  " }) + line.substring(m.range.last + 1)
            }
            NUMBER.find(line)?.let { hang = 20 + it.groupValues[1].length * 5 }
            if (line.startsWith("> ")) { line = "▏ " + line.substring(2); hang = 10 }
            spans(sb, line)
            if (hang > 0) sb.setSpan(LeadingMarginSpan.Standard(0, dp(hang)), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun spans(sb: SpannableStringBuilder, line: String) {
        fun mark(s: Int, vararg what: Any) = what.forEach { sb.setSpan(it, s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        var i = 0
        while (i < line.length) {
            val c = line[i]
            val s = sb.length
            if (c == '\\' && i + 1 < line.length && line[i + 1] in "\\`*_{}[]()#+-.!|~>") { sb.append(line[i + 1]); i += 2; continue }
            if (c == '`') {
                val e = line.indexOf('`', i + 1)
                if (e > i + 1) { sb.append(line, i + 1, e); mark(s, TypefaceSpan("monospace"), BackgroundColorSpan(if (u.dark) 0x33FFFFFF else 0x14000000)); i = e + 1; continue }
            }
            val pair = PAIRS.firstOrNull { line.startsWith(it, i) }
            if (pair != null) {
                val e = line.indexOf(pair, i + pair.length)
                val inner = if (e > i + pair.length) line.substring(i + pair.length, e) else ""
                // a lone * or _ is only emphasis when it hugs a word: 2 * 3, snake_case and the like stay as they are
                val before = line.getOrNull(i - 1)
                val hugs = inner.isNotEmpty() && !inner.first().isWhitespace() && !inner.last().isWhitespace()
                val word = pair[0] != '_' || ((before == null || !before.isLetterOrDigit()) && line.getOrNull(e + pair.length)?.isLetterOrDigit() != true)
                if (hugs && word) {
                    spans(sb, inner)
                    mark(s, when (pair) { "~~" -> StrikethroughSpan(); "**", "__" -> StyleSpan(Typeface.BOLD); else -> StyleSpan(Typeface.ITALIC) })
                    i = e + pair.length; continue
                }
            }
            if (c == '[') LINK.matchAt(line, i)?.let { m -> spans(sb, m.groupValues[1]); mark(s, URLSpan(m.groupValues[2])); i = m.range.last + 1 }
            if (sb.length > s) continue
            if (c == 'h') URL.matchAt(line, i)?.let { m -> val url = m.value.trimEnd('.', ',', ')', ';', ':'); sb.append(url); mark(s, URLSpan(url)); i += url.length }
            if (sb.length > s) continue
            sb.append(c); i++
        }
    }

    private companion object {
        val BULLET = Regex("^(\\s*)[-*+]\\s+(\\[[ xX]] )?")
        val NUMBER = Regex("^(\\s*)\\d{1,3}[.)]\\s+")
        val PAIRS = listOf("**", "__", "~~", "*", "_")
        val LINK = Regex("\\[([^\\]\\[]+)]\\((https?://[^\\s)]+)[^)]*\\)")
        val URL = Regex("https?://[^\\s<>\"|]+")
    }
}
