package tools.fmc.companion.hub

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tools.fmc.companion.hubkit.MapPack
import tools.fmc.companion.hubkit.Quantize
import tools.fmc.companion.hubkit.Rle
import tools.fmc.companion.hubkit.rgb565
import kotlin.math.sqrt

// The watch's Photos app (cmf-watch-sdk sdk/examples/photos; iOS Photos.swift): the newest pictures on the phone as a
// gallery on the watch. The watch asks for each thumbnail once, as it scrolls into view; a picture opened there is
// sent at the panel's size. Nothing runs unless Photos is open on the watch.

object Photos : WatchService {
    override val app = "Photos"
    private const val PANEL = 466
    private const val THUMB = 104
    private const val THUMB_CAP = 12 * 1024
    private const val MAX = 64
    private const val SCALE = 2

    @Volatile var count = 0; private set
    @Volatile var status: String? = null

    private class Pic(val uri: Uri, val name: String, val w: Int, val h: Int)
    private var assets: List<Pic> = emptyList()
    private var galleryDue = false
    private var picture: Int? = null
    private var shown: Int? = null
    private var round = false
    private var sharpDue = false
    private var sharpSent = false
    @Volatile private var gen = 0
    private var gaps = 0
    private var viewing = false
    private val thumbs = ArrayDeque<Int>()
    private var working = false
    private var anyOrder = false
    private val one = Dispatchers.Default.limitedParallelism(1)

    val permission get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
    fun allowed(c: Context) = c.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED ||
        (Build.VERSION.SDK_INT >= 34 && c.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)

    override fun receive(context: Context, m: ByteArray) {
        if (m.isEmpty()) return
        Hub.scope.launch(one) {
            val b = m.map { it.toInt() and 0xFF }
            when (b[0].toChar()) {
                'R' -> { galleryDue = true; thumbs.clear(); viewing = false; anyOrder = b.size >= 2 && b[1] >= 1 }
                'q' -> if (b.size == 2 && b[1] !in thumbs) thumbs.addLast(b[1]) else if (b.size != 2) return@launch
                'o' -> when (b.size) { 2 -> { round = true; open(b[1]) }; 3 -> { round = b[2] == 1; open(b[1]) }; else -> return@launch }
                'h' -> if (shown != null) { sharpDue = true; gen++ }
                'g' -> { viewing = false; picture = null; gen++ }
                'G' -> shown?.let { i -> if (gaps < 2) { gaps++; if (sharpSent) { sharpDue = true; gen++ } else open(i, again = true) } }
                else -> return@launch
            }
            pump()
        }
    }

    private fun open(i: Int, again: Boolean = false) {
        if (!again) gaps = 0
        viewing = true; picture = i; sharpDue = false; sharpSent = false; gen++
    }

    private fun pump() {
        if (working) return
        working = true
        Hub.scope.launch(one) {
            try {
                while (true) {
                    if (galleryDue) { galleryDue = false; sendGallery() }
                    else if (picture != null) { val i = picture!!; picture = null; sendPicture(i, gen) }
                    else if (sharpDue && shown != null) { sharpDue = false; sendSharp(shown!!, gen) }
                    else if (!viewing && thumbs.isNotEmpty()) sendThumb(thumbs.removeFirst())
                    else return@launch
                }
            } finally { working = false }
        }
    }

    private fun load(c: Context) {
        if (!allowed(c)) { assets = emptyList(); count = 0; return }
        val out = mutableListOf<Pic>()
        val cols = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT)
        runCatching {
            c.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cols, null, null,
                "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { cur ->
                while (cur.moveToNext() && out.size < MAX) {
                    val id = cur.getLong(0)
                    out += Pic(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id),
                        (cur.getString(1) ?: "Photo").substringBeforeLast('.'), cur.getInt(2), cur.getInt(3))
                }
            }
        }.onFailure { status = it.message }
        assets = out; count = out.size
    }

    private suspend fun sendGallery() {
        withContext(Dispatchers.IO) { load(Hub.context) }
        var key = 2166136261L.toInt()
        for (b in assets.joinToString("\n") { it.uri.toString() }.toByteArray()) key = (key xor (b.toInt() and 0xFF)) * 16777619
        val l = byteArrayOf('L'.code.toByte(), assets.size.toByte()) + ByteArray(4) { (key shr (8 * it)).toByte() }
        val msgs = listOf(l) + assets.mapIndexed { i, p -> val n = p.name.toByteArray(); byteArrayOf('l'.code.toByte(), i.toByte()) + n.copyOf(minOf(n.size, 40)) }
        try { Hub.send(app, msgs) } catch (e: Exception) { status = e.message }
    }

    private suspend fun image(i: Int, side: Int): Bitmap? = withContext(Dispatchers.IO) {
        val p = assets.getOrNull(i) ?: return@withContext null
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) Hub.context.contentResolver.loadThumbnail(p.uri, Size(side, side), null)
            else Hub.context.contentResolver.openInputStream(p.uri)?.use { BitmapFactory.decodeStream(it) }
        }.getOrNull()
    }

    private suspend fun sendThumb(i: Int) {
        val img = image(i, THUMB * 2) ?: return
        var file = ByteArray(0)
        for ((side, scale) in listOf(THUMB to 1, THUMB / 2 to 2)) {
            val rgb = Pixels.rgb(img, side, corner = 14f / scale)
            val (palette, idx) = Quantize.medianCut(rgb, 16)
            val pal = palette.map { rgb565(it[0], it[1], it[2]) }
            file = Rle.header(side, side, scale, palette = pal) + Rle.tokens(idx, side, side)
            if (file.size <= THUMB_CAP) break
        }
        try { Hub.send(app, MapPack.fileMessages("th$i", file)) } catch (e: Exception) { status = e.message }
    }

    private suspend fun sendPicture(i: Int, g: Int) {
        val f = framed(i) ?: return
        if (g != gen) return
        shown = i
        out(Rle.bandedPicture(f.rgb, f.w, f.h, SCALE, f.x0, f.y0), g)
    }

    private suspend fun sendSharp(i: Int, g: Int) {
        val f = framed(i) ?: return
        if (g != gen) return
        sharpSent = true
        val msgs = withContext(Dispatchers.Default) { Rle.sharpPicture(f.rgb, f.w, f.h, SCALE, f.x0, f.y0, anyOrder = anyOrder) }
        if (!anyOrder) return out(msgs, g)
        val head = msgs.takeWhile { it[0] != 'y'.code.toByte() }
        out(head, g)
        window(msgs.drop(head.size), g)
    }

    /** Over the sliding window (4 in flight); refused or lost ones go again. Ends on another picture, or after 30 s. */
    private suspend fun window(msgs: List<ByteArray>, g: Int) {
        val queue = ArrayDeque(msgs)
        val start = System.currentTimeMillis()
        while (g == gen && queue.isNotEmpty() && System.currentTimeMillis() - start < 30_000) {
            try {
                val again = Hub.stream(app) { if (gen == g) queue.removeFirstOrNull() else null }
                if (g != gen) return
                if (again.isNotEmpty()) { again.reversed().forEach { queue.addFirst(it) }; delay(40) }
            } catch (e: Exception) { status = e.message; return }
        }
    }

    private suspend fun out(msgs: List<ByteArray>, g: Int) {
        try { for (m in msgs) { if (g != gen) return; Hub.send(app, m) } } catch (e: Exception) { status = e.message }
    }

    private class Framed(val rgb: ByteArray, val w: Int, val h: Int, val x0: Int, val y0: Int)

    private suspend fun framed(i: Int): Framed? {
        val a = assets.getOrNull(i) ?: return null
        val (w, h) = if (round) (PANEL / SCALE) to (PANEL / SCALE) else {
            val k = maxOf(a.w, 1).toDouble() / maxOf(a.h, 1); val r = 226.0
            (2 * r * k / sqrt(1 + k * k)).toInt() / SCALE to (2 * r / sqrt(1 + k * k)).toInt() / SCALE
        }
        val img = image(i, maxOf(w, h) * 2) ?: return null
        return Framed(draw(img, w, h, round), w, h, (PANEL - w * SCALE) / 2, (PANEL - h * SCALE) / 2)
    }

    private fun draw(img: Bitmap, width: Int, height: Int, round: Boolean): ByteArray {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.BLACK)
        val r = RectF(0f, 0f, width.toFloat(), height.toFloat())
        c.clipPath(Path().apply { if (round) addOval(r, Path.Direction.CW) else addRoundRect(r, 12f, 12f, Path.Direction.CW) })
        val k = maxOf(width.toFloat() / maxOf(img.width, 1), height.toFloat() / maxOf(img.height, 1))
        val w = img.width * k; val h = img.height * k
        c.drawBitmap(img, null, RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2), Paint(Paint.FILTER_BITMAP_FLAG))
        return Pixels.bytes(out)
    }
}
