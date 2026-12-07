package tools.fmc.companion.hub

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.AudioManager
import android.content.Context
import kotlin.math.max
import kotlin.math.roundToInt

/** Pictures → RGB bytes for HubKit's encoders (iOS Hub.swift Pixels). */
object Pixels {
    /** [img] filled into side × side, centred, within a rounded square ([corner]) or a circle ([round]); black outside. */
    fun rgb(img: Bitmap, side: Int, corner: Float = 0f, round: Boolean = false): ByteArray {
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.BLACK)
        val r = RectF(0f, 0f, side.toFloat(), side.toFloat())
        val clip = Path().apply { if (round) addOval(r, Path.Direction.CW) else addRoundRect(r, corner, corner, Path.Direction.CW) }
        c.clipPath(clip)
        val k = max(side.toFloat() / max(img.width, 1), side.toFloat() / max(img.height, 1))
        val w = img.width * k; val h = img.height * k
        c.drawBitmap(img, null, RectF((side - w) / 2, (side - h) / 2, (side + w) / 2, (side + h) / 2), Paint(Paint.FILTER_BITMAP_FLAG))
        return bytes(out)
    }

    /** [img] inside side × side, centred, on black (nothing cut off), RGB. */
    fun fit(img: Bitmap, side: Int): ByteArray {
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.BLACK)
        val k = kotlin.math.min(side.toFloat() / max(img.width, 1), side.toFloat() / max(img.height, 1))
        val w = img.width * k; val h = img.height * k
        c.drawBitmap(img, null, RectF((side - w) / 2, (side - h) / 2, (side + w) / 2, (side + h) / 2), Paint(Paint.FILTER_BITMAP_FLAG))
        return bytes(out).also { out.recycle() }
    }

    /** A picture's first frame, at most [max] px on its long side (an HD photo is not decoded whole). */
    fun firstFrame(data: ByteArray, max: Int = 512): Bitmap? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, o)
        var sample = 1
        while (max(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2
        return android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** A bitmap's RGB, row by row. */
    fun bytes(b: Bitmap): ByteArray {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val out = ByteArray(px.size * 3)
        for (i in px.indices) {
            out[3 * i] = (px[i] shr 16).toByte(); out[3 * i + 1] = (px[i] shr 8).toByte(); out[3 * i + 2] = px[i].toByte()
        }
        return out
    }

    /** RGBA, side × side (the chats' little pictures). */
    fun rgba(img: Bitmap, side: Int, round: Boolean = true): ByteArray {
        val rgb = rgb(img, side, round = round)
        val out = ByteArray(side * side * 4)
        for (i in 0 until side * side) { out[4 * i] = rgb[3 * i]; out[4 * i + 1] = rgb[3 * i + 1]; out[4 * i + 2] = rgb[3 * i + 2]; out[4 * i + 3] = -1 }
        return out
    }

    fun decode(data: ByteArray): Bitmap? = runCatching { BitmapFactory.decodeByteArray(data, 0, data.size) }.getOrNull()
}

/** The phone's media volume (iOS can only reach the system volume through a trick: Android sets it). */
object SystemVolume {
    private fun am(c: Context) = c.getSystemService(AudioManager::class.java)
    fun percent(c: Context): Int {
        val a = am(c); val maxV = a.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return a.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / maxV
    }
    fun set(c: Context, percent: Int) {
        val a = am(c); val maxV = a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        runCatching { a.setStreamVolume(AudioManager.STREAM_MUSIC, (percent.coerceIn(0, 100) * maxV / 100.0).roundToInt(), 0) }
    }
}
