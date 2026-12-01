package com.brick.launcher

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The material of the brick: flat skin colour, plus (optionally) a faint texture that reads as
 * hardware: LCD skins get the ghost pixel grid of an unlit dot-matrix panel, CRT skins get
 * scanlines. The same surface is used for the launcher, the system wallpaper and the lock screen,
 * so the phone looks like one object from the lock screen to the app list.
 */
object Surface {

    /** One repeat of the texture, in pixels. [px] is the size of one "LCD pixel". */
    fun tile(skin: Skin, px: Int): Bitmap? {
        val p = max(2, px)
        return if (skin.crt) {
            Bitmap.createBitmap(1, 3, Bitmap.Config.ARGB_8888).apply { setPixel(0, 0, Color.argb(70, 0, 0, 0)) }
        } else {
            // unlit pixel: a square a shade off the background, 1px gap
            Bitmap.createBitmap(p, p, Bitmap.Config.ARGB_8888).apply {
                val c = Canvas(this)
                val paint = Paint().apply { color = (skin.fg and 0x00FFFFFF) or (0x0B shl 24) }
                c.drawRect(0f, 0f, (p - 1).toFloat(), (p - 1).toFloat(), paint)
            }
        }
    }

    /**
     * Wallpaper for home and lock screen. Every element spans the full width or sits on the
     * centre line, so any crop (cover screen 21:9, inner screen near-square) keeps it intact:
     *  - the texture,
     *  - a thin "panel" rule under the status bar and a matching one near the bottom,
     *  - a tiny model plate centred on the bottom rule, like the print on a calculator.
     */
    fun wallpaper(context: Context, skin: Skin, font: Typeface, texture: Boolean): Bitmap {
        val dm = context.resources.displayMetrics
        val (w, h) = if (Build.VERSION.SDK_INT >= 30) {
            val b = context.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
            // big enough for both screens of a fold: cover is tall, inner is wide
            max(b.width(), b.height() * 9 / 10) to max(b.height(), b.width())
        } else dm.widthPixels to dm.heightPixels
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(skin.bg)
        val d = dm.density
        if (texture) tile(skin, (3 * d).roundToInt())?.let { t ->
            val p = Paint().apply { shader = android.graphics.BitmapShader(t, android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT) }
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        }
        val line = Paint().apply { color = (skin.dim and 0x00FFFFFF) or (0x90 shl 24); strokeWidth = max(1f, d) }
        val topY = h * 0.055f
        val botY = h * 0.955f
        c.drawLine(0f, topY, w.toFloat(), topY, line)
        c.drawLine(0f, botY, w.toFloat(), botY, line)
        // model plate: inverted tag on the bottom rule
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = font; textSize = 10 * d; color = skin.bg; textAlign = Paint.Align.CENTER
            letterSpacing = 0.35f
        }
        val label = "BRICK · ${skin.label}"
        val tw = tp.measureText(label) + 16 * d
        val th = 16 * d
        val plate = Paint().apply { color = skin.dim }
        c.drawRect(w / 2f - tw / 2f, botY - th / 2f, w / 2f + tw / 2f, botY + th / 2f, plate)
        c.drawText(label, w / 2f, botY - (tp.descent() + tp.ascent()) / 2f, tp)
        return bmp
    }

    /** Sets home + lock wallpaper. Runs off the main thread; [done] gets null or an error. */
    fun applyWallpaper(context: Context, skin: Skin, font: Typeface, texture: Boolean, done: (String?) -> Unit) {
        val app = context.applicationContext
        Thread {
            val err = runCatching {
                val bmp = wallpaper(context, skin, font, texture)
                val wm = WallpaperManager.getInstance(app)
                wm.setBitmap(bmp, null, true, WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK)
            }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            android.os.Handler(android.os.Looper.getMainLooper()).post { done(err) }
        }.start()
    }
}
