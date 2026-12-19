package com.example.storageanalyzer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

fun fmtSize(b: Long): String = when {
    b >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", b / 1073741824.0)
    b >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", b / 1048576.0)
    b >= 1L shl 10 -> String.format(Locale.US, "%.0f KB", b / 1024.0)
    else -> "$b B"
}

object Pal {
    val bg = 0xFF0E1320.toInt()
    val card = 0xFF182033.toInt()
    val card2 = 0xFF26314B.toInt()
    val text = 0xFFF2F5FA.toInt()
    val sub = 0xFF93A0B8.toInt()
    val accent = 0xFF4DA3FF.toInt()
    val good = 0xFF3DDC97.toInt()
    val warn = 0xFFFFB84D.toInt()
    val bad = 0xFFFF5C6C.toInt()
    val appsColor = 0xFF8D99AE.toInt()
    val freeColor = 0xFF2F3B58.toInt()
    val series = intArrayOf(
        0xFF4DA3FF.toInt(), 0xFFB16CFF.toInt(), 0xFF3DDC97.toInt(), 0xFFFFB84D.toInt(),
        0xFFFF6B8B.toInt(), 0xFF35D0E8.toInt(), 0xFF8D99AE.toInt(), 0xFF6C7BA8.toInt()
    )
    fun at(i: Int) = series[i % series.size]
    fun alpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)
    val catColor: Map<String, Int> = mapOf(
        "Images" to series[0], "Videos" to series[1], "Audio" to series[2],
        "Documents" to series[3], "APK / Archives" to series[4], "Other files" to series[5]
    )
}

abstract class AnimView(c: Context) : View(c) {
    protected var t = 1f
    fun play(ms: Long = 900) {
        t = 0f
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            addUpdateListener { t = it.animatedValue as Float; invalidate() }
            start()
        }
    }
}

class GaugeView(c: Context) : AnimView(c) {
    var frac = 0f
    var label = ""
    var sub = ""
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(cv: Canvas) {
        val s = minOf(width, height).toFloat()
        val sw = s * 0.09f
        val r = RectF(sw, sw, s - sw, s - sw)
        p.style = Paint.Style.STROKE
        p.strokeWidth = sw
        p.strokeCap = Paint.Cap.ROUND
        p.color = 0x33FFFFFF
        cv.drawArc(r, 135f, 270f, false, p)
        p.color = if (frac < 0.7f) Pal.good else if (frac < 0.9f) Pal.warn else Pal.bad
        cv.drawArc(r, 135f, 270f * frac * t, false, p)
        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.color = Color.WHITE
        p.isFakeBoldText = true
        p.textSize = s * 0.22f
        cv.drawText(label, s / 2, s / 2 + s * 0.06f, p)
        p.isFakeBoldText = false
        p.color = 0xFFB8C4DC.toInt()
        p.textSize = s * 0.08f
        cv.drawText(sub, s / 2, s / 2 + s * 0.17f, p)
    }
}

class DonutView(c: Context) : AnimView(c) {
    var data: List<Triple<String, Long, Int>> = emptyList()
    var center1 = ""
    var center2 = ""
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(cv: Canvas) {
        val total = data.sumOf { it.second }.toFloat()
        if (total <= 0f) return
        val s = minOf(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val d = s * 0.94f
        val sw = d * 0.17f
        val r = RectF(cx - d / 2 + sw / 2, cy - d / 2 + sw / 2, cx + d / 2 - sw / 2, cy + d / 2 - sw / 2)
        p.style = Paint.Style.STROKE
        p.strokeWidth = sw
        p.strokeCap = Paint.Cap.BUTT
        var a = -90f
        for (e in data) {
            val sweep = 360f * e.second / total * t
            p.color = e.third
            if (sweep > 3f) cv.drawArc(r, a + 1f, sweep - 2f, false, p)
            a += sweep
        }
        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.color = Pal.text
        p.isFakeBoldText = true
        p.textSize = d * 0.11f
        cv.drawText(center1, cx, cy + d * 0.02f, p)
        p.isFakeBoldText = false
        p.color = Pal.sub
        p.textSize = d * 0.06f
        cv.drawText(center2, cx, cy + d * 0.10f, p)
    }
}

class StackedBarView(c: Context) : AnimView(c) {
    var data: List<Pair<Long, Int>> = emptyList()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()

    override fun onDraw(cv: Canvas) {
        val total = data.sumOf { it.first }.toFloat()
        if (total <= 0f) return
        val w = width.toFloat()
        val h = height.toFloat()
        clip.reset()
        clip.addRoundRect(0f, 0f, w, h, h / 2, h / 2, Path.Direction.CW)
        cv.save()
        cv.clipPath(clip)
        p.style = Paint.Style.FILL
        p.color = Pal.freeColor
        cv.drawRect(0f, 0f, w, h, p)
        var x = 0f
        for (e in data) {
            val sw = w * e.first / total * t
            p.color = e.second
            cv.drawRect(x, 0f, x + sw, h, p)
            x += sw
        }
        cv.restore()
    }
}

class TreemapView(c: Context) : View(c) {
    class Item(val label: String, val sub: String, val size: Long, val color: Int, val tag: Any?)

    var items: List<Item> = emptyList()
        set(v) { field = v; rects = null; invalidate() }
    var onTap: ((Item) -> Unit)? = null
    private var rects: List<Pair<RectF, Item>>? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { rects = null }

    private fun layout(list: List<Item>, r: RectF, out: MutableList<Pair<RectF, Item>>) {
        if (list.isEmpty()) return
        if (list.size == 1) { out.add(Pair(r, list[0])); return }
        val total = list.sumOf { it.size }.toDouble().coerceAtLeast(1.0)
        var acc = 0.0
        var k = 0
        while (k < list.size - 1 && acc + list[k].size <= total / 2) { acc += list[k].size; k++ }
        if (k == 0) { k = 1; acc = list[0].size.toDouble() }
        val a = list.subList(0, k)
        val b = list.subList(k, list.size)
        val f = (acc / total).toFloat()
        if (r.width() >= r.height()) {
            val x = r.left + r.width() * f
            layout(a, RectF(r.left, r.top, x, r.bottom), out)
            layout(b, RectF(x, r.top, r.right, r.bottom), out)
        } else {
            val y = r.top + r.height() * f
            layout(a, RectF(r.left, r.top, r.right, y), out)
            layout(b, RectF(r.left, y, r.right, r.bottom), out)
        }
    }

    override fun onDraw(cv: Canvas) {
        if (rects == null) {
            val out = ArrayList<Pair<RectF, Item>>()
            layout(items.filter { it.size > 0 }, RectF(0f, 0f, width.toFloat(), height.toFloat()), out)
            rects = out
        }
        val d = resources.displayMetrics.density
        for (e in rects ?: emptyList()) {
            val rr = RectF(e.first.left + 2 * d, e.first.top + 2 * d, e.first.right - 2 * d, e.first.bottom - 2 * d)
            if (rr.width() <= 0 || rr.height() <= 0) continue
            p.style = Paint.Style.FILL
            p.color = Pal.alpha(e.second.color, 0xE0)
            cv.drawRoundRect(rr, 8 * d, 8 * d, p)
            if (rr.width() > 56 * d && rr.height() > 36 * d) {
                tp.color = Color.WHITE
                tp.isFakeBoldText = true
                tp.textSize = 12 * d
                val avail = rr.width() - 12 * d
                cv.drawText(TextUtils.ellipsize(e.second.label, tp, avail, TextUtils.TruncateAt.END).toString(), rr.left + 6 * d, rr.top + 18 * d, tp)
                tp.isFakeBoldText = false
                tp.textSize = 11 * d
                tp.color = 0xCCFFFFFF.toInt()
                cv.drawText(TextUtils.ellipsize(e.second.sub, tp, avail, TextUtils.TruncateAt.END).toString(), rr.left + 6 * d, rr.top + 33 * d, tp)
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) return true
        if (e.action == MotionEvent.ACTION_UP) {
            rects?.firstOrNull { it.first.contains(e.x, e.y) }?.let { onTap?.invoke(it.second) }
            return true
        }
        return super.onTouchEvent(e)
    }
}

object Thumbs {
    private val cache = LruCache<String, Bitmap>(80)
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    fun load(path: String, iv: ImageView, video: Boolean) {
        iv.tag = path
        val hit = cache.get(path)
        if (hit != null) { iv.setImageBitmap(hit); return }
        iv.setImageDrawable(null)
        pool.execute {
            val bmp = try { if (video) videoThumb(path) else imageThumb(path) } catch (e: Throwable) { null }
            if (bmp != null) {
                cache.put(path, bmp)
                main.post { if (iv.tag == path) iv.setImageBitmap(bmp) }
            }
        }
    }

    private fun imageThumb(path: String): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var s = 1
        while (o.outWidth / s > 256 && o.outHeight / s > 256) s *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = s })
    }

    @Suppress("DEPRECATION")
    private fun videoThumb(path: String): Bitmap? =
        if (Build.VERSION.SDK_INT >= 29) ThumbnailUtils.createVideoThumbnail(File(path), Size(192, 192), null)
        else ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)
}
