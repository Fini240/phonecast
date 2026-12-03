package de.finn.phonecast.quest

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.text.DateFormat
import java.util.Date

/**
 * The headset's widget kit (no AndroidX), made for pointing with a controller ray or a pinch:
 * big targets (48 dp and up), high contrast on a dark ground that sits well in passthrough,
 * no decorative motion.
 */
class Ui(val a: Activity) {
    val bg = 0xFF111317.toInt()
    val surface = 0xFF1C1F25.toInt()
    val surface2 = 0xFF262A32.toInt()
    val text = 0xFFECEDF0.toInt()
    val text2 = 0xFF9CA0AA.toInt()
    val accent = 0xFF8FB8FF.toInt()
    val onAccent = 0xFF0B2350.toInt()
    val green = 0xFF4ADE80.toInt()
    val orange = 0xFFFBBF24.toInt()
    val red = 0xFFF87171.toInt()
    val grey = 0xFF6B6E76.toInt()
    val divider = 0x22FFFFFF

    fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), a.resources.displayMetrics).toInt()
    fun dpf(v: Int) = dp(v).toFloat()

    fun rounded(color: Int, radius: Int, stroke: Int = 0) = GradientDrawable().apply {
        cornerRadius = dpf(radius); setColor(color); if (stroke != 0) setStroke(dp(1), stroke)
    }
    private fun ripple(content: android.graphics.drawable.Drawable?, radius: Int) =
        RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), content, rounded(Color.WHITE, radius))

    fun label(s: String = "", size: Float = 16f, bold: Boolean = false, secondary: Boolean = false) = TextView(a).apply {
        text = s; textSize = size
        setTextColor(if (secondary) text2 else this@Ui.text)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(0f, 1.15f)
    }
    fun title(s: String) = label(s, 19f, bold = true).apply { setPadding(0, 0, 0, dp(8)) }
    fun h1(s: String) = label(s, 26f, bold = true)
    fun hint(s: String) = label(s, 14f, secondary = true).apply { setPadding(0, dp(6), 0, 0) }

    fun vbox(vararg v: View, gap: Int = 12) = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        v.forEachIndexed { i, x -> addView(x, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = dp(gap) }) }
    }
    fun hbox(vararg v: View, gap: Int = 10) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        v.forEachIndexed { i, x ->
            // keep a size the view brings along (dots, weighted fields); else wrap the content
            val lp = (x.layoutParams as? LinearLayout.LayoutParams)?.let { LinearLayout.LayoutParams(it) } ?: LinearLayout.LayoutParams(-2, -2)
            addView(x, lp.apply { if (i > 0) leftMargin = dp(gap) })
        }
    }
    fun weighted(v: View, w: Float = 1f) = v.also { it.layoutParams = LinearLayout.LayoutParams(0, -2, w) }
    fun space() = View(a).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }

    fun card(vararg views: View) = vbox(*views, gap = 10).apply {
        setPadding(dp(22), dp(18), dp(22), dp(18)); background = rounded(surface, 22)
    }

    fun scroll(content: View) = ScrollView(a).apply {
        isFillViewport = true; addView(content); isVerticalScrollBarEnabled = true
    }

    fun button(s: String, filled: Boolean = false, onTap: () -> Unit) = TextView(a).apply {
        text = s; textSize = 16f; gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minHeight = dp(48); minWidth = dp(48)
        setPadding(dp(20), dp(10), dp(20), dp(10))
        setTextColor(if (filled) onAccent else this@Ui.text)
        background = ripple(rounded(if (filled) accent else surface2, 24), 24)
        isClickable = true; isFocusable = true
        setOnClickListener { onTap() }
    }

    /** A small square icon-like button with a text glyph (toolbars). */
    fun tool(glyph: String, desc: String, onTap: (TextView) -> Unit) = TextView(a).apply {
        text = glyph; textSize = 18f; gravity = Gravity.CENTER; contentDescription = desc; tooltipText = desc
        setTextColor(this@Ui.text); minWidth = dp(52); minHeight = dp(52)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = ripple(null, 26)
        isClickable = true; setOnClickListener { onTap(this) }
    }

    fun switch(s: String, on: Boolean, sub: String? = null, changed: (Boolean) -> Unit): View {
        val sw = Switch(a).apply { isChecked = on; setOnCheckedChangeListener { _, v -> changed(v) } }
        val texts = vbox(label(s), *(if (sub != null) arrayOf(hint(sub).apply { setPadding(0, 0, 0, 0) }) else emptyArray()), gap = 2)
        return LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(56)
            addView(texts, LinearLayout.LayoutParams(0, -2, 1f)); addView(sw)
            setOnClickListener { sw.toggle() }
        }
    }

    fun field(hint: String, value: String = "", number: Boolean = false, multi: Boolean = false) = EditText(a).apply {
        this.hint = hint; setText(value); textSize = 16f
        setTextColor(this@Ui.text); setHintTextColor(text2)
        background = rounded(surface2, 14); setPadding(dp(16), dp(12), dp(16), dp(12))
        inputType = when { number -> InputType.TYPE_CLASS_NUMBER; multi -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            else -> InputType.TYPE_CLASS_TEXT }
        minHeight = dp(48)
    }

    /** A list row: optional picture, title, subtitle, optional trailing views; tap = [onTap]. */
    fun row(title: String, sub: String? = null, pic: Bitmap? = null, glyph: String? = null, trailing: List<View> = emptyList(), onTap: (() -> Unit)? = null): View {
        val l = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10)); minimumHeight = dp(60)
            background = ripple(rounded(surface, 16), 16)
            if (onTap != null) { isClickable = true; setOnClickListener { onTap() } }
        }
        if (pic != null || glyph != null) {
            val box = FrameLayout(a).apply { background = rounded(surface2, 12) }
            if (pic != null) box.addView(ImageView(a).apply { setImageBitmap(pic); scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; outlineProvider = android.view.ViewOutlineProvider.BACKGROUND; background = rounded(surface2, 12) }, FrameLayout.LayoutParams(-1, -1))
            else box.addView(label(glyph!!, 20f).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
            l.addView(box, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(14) })
        }
        val texts = vbox(label(title, 16f, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
            *(if (!sub.isNullOrEmpty()) arrayOf(label(sub, 14f, secondary = true).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END }) else emptyArray()), gap = 2)
        l.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        trailing.forEach { l.addView(it, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) }) }
        return l
    }

    fun dot(color: Int) = View(a).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }; layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)) }

    fun gone(v: View, g: Boolean) { v.visibility = if (g) View.GONE else View.VISIBLE }

    fun clear(g: ViewGroup) = g.removeAllViews()

    fun time(ms: Long): String {
        if (ms <= 0) return ""
        val today = System.currentTimeMillis() - ms < 20 * 3600_000L
        return if (today) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))
        else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))
    }
}
