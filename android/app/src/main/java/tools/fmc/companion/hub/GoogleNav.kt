package tools.fmc.companion.hub

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import tools.fmc.companion.wire.NavWire
import java.time.LocalTime
import kotlin.math.abs
import kotlin.math.roundToInt

// Google Maps' turn by turn, read from its navigation notification (Android only: iOS has no way to). Its words say
// the turn, how far, the street, and the time and distance left; the arrow picture says the turn when the words
// don't (another language, a street name only).

/** One turn as Google Maps shows it. */
data class GoogleStep(
    val kind: Int, val dir: Int, val distM: Int, val street: String,
    val etaMin: Int, val leftM: Int, val arriveH: Int, val arriveM: Int,
)

object GoogleNav {
    const val MAPS = "com.google.android.apps.maps"

    /** Google Maps' navigation notification (not its other ones: a place, a review ask). */
    fun isNavigation(sbn: StatusBarNotification): Boolean =
        sbn.packageName == MAPS && (sbn.notification.category == Notification.CATEGORY_NAVIGATION ||
            (sbn.isOngoing && sbn.notification.channelId?.contains("nav", ignoreCase = true) == true))

    fun read(context: Context, sbn: StatusBarNotification): GoogleStep? {
        val e = sbn.notification.extras
        fun t(k: String) = e.getCharSequence(k)?.toString()?.trim().orEmpty()
        val title = t(Notification.EXTRA_TITLE)
        val text = t(Notification.EXTRA_TEXT).ifEmpty { t(Notification.EXTRA_BIG_TEXT) }
        val sub = listOf(t(Notification.EXTRA_SUB_TEXT), t(Notification.EXTRA_INFO_TEXT), t(Notification.EXTRA_SUMMARY_TEXT))
            .filter { it.isNotEmpty() }.joinToString(" · ")
        if (title.isEmpty() && text.isEmpty()) return null
        val arrow = runCatching { arrowDir(context, sbn.notification) }.getOrNull()
        return parse(title, text, sub, arrow, LocalTime.now())
    }

    private val DIST = Regex("""(\d+(?:[.,]\d+)?)\s*(km|mi|ft|yd|m)\b""", RegexOption.IGNORE_CASE)
    private val HOURS = Regex("""(\d+)\s*(?:h|hr|hrs|hour|hours)\b""", RegexOption.IGNORE_CASE)
    private val MINS = Regex("""(\d+)\s*(?:min|mins|minute|minutes)\b""", RegexOption.IGNORE_CASE)
    private val CLOCK = Regex("""\b(\d{1,2}):(\d{2})\s*([AaPp]\.?\s?[Mm]\.?)?""")

    fun metres(n: String, unit: String): Int {
        val v = n.replace(',', '.').toDoubleOrNull() ?: return 0
        return when (unit.lowercase()) {
            "km" -> v * 1000; "mi" -> v * 1609.34; "ft" -> v * 0.3048; "yd" -> v * 0.9144; else -> v
        }.roundToInt()
    }

    /** The words (and the arrow's way, when there is one) as a turn for the watch. */
    fun parse(title: String, text: String, sub: String, arrow: Int?, now: LocalTime): GoogleStep {
        // the distance to the turn: in the title (Google puts it first), else the text
        val d = DIST.find(title) ?: DIST.find(text)
        val dist = d?.let { metres(it.groupValues[1], it.groupValues[2]) } ?: 0
        val words = listOf(title, text).joinToString(" ").let { if (d != null) it.replace(d.value, " ") else it }
        // the street: what's left of the instruction (the text, or the title when the text is the "toward" line)
        val street = listOf(title, text).map { s -> (if (d != null) s.replace(d.value, "") else s).trim(' ', '·', '-', ',') }
            .filter { it.isNotEmpty() }.let { parts ->
                parts.firstOrNull { NavWire.maneuver(it) != null } ?: parts.firstOrNull() ?: ""
            }
        val (kind, dir) = NavWire.maneuver(words) ?: arrow?.let { a -> (if (a == 0) NavWire.Kind.STRAIGHT else NavWire.Kind.TURN) to a }
            ?: (NavWire.Kind.STRAIGHT to 0)
        // what's left: "15 min · 5.2 km · 10:42 ETA" in some order (the line Google keeps under the turn)
        val mins = (HOURS.find(sub)?.groupValues?.get(1)?.toInt() ?: 0) * 60 + (MINS.find(sub)?.groupValues?.get(1)?.toInt() ?: 0)
        val left = DIST.find(sub)?.let { metres(it.groupValues[1], it.groupValues[2]) } ?: 0
        val clock = CLOCK.find(sub)?.let { m ->
            var h = m.groupValues[1].toInt()
            val pm = m.groupValues[3].lowercase().startsWith("p")
            val am = m.groupValues[3].lowercase().startsWith("a")
            if (pm && h < 12) h += 12
            if (am && h == 12) h = 0
            h % 24 to m.groupValues[2].toInt()
        }
        val eta = when {
            mins > 0 -> mins
            clock != null -> ((clock.first * 60 + clock.second) - (now.hour * 60 + now.minute) + 1440) % 1440
            else -> 0
        }
        val at = clock ?: now.plusMinutes(eta.toLong()).let { it.hour to it.minute }
        return GoogleStep(kind, dir, dist, street.ifEmpty { "Google Maps" }, eta, left, at.first, at.second)
    }

    /**
     * The turn arrow's way, from the notification's picture: where the top of the arrow (its head) leans from the
     * middle. 0 straight, 1/2 slight/left, 4/5 slight/right; null without a picture.
     */
    private fun arrowDir(context: Context, n: Notification): Int? {
        val icon: Icon = n.getLargeIcon() ?: return null
        val d = icon.loadDrawable(context) ?: return null
        val b = (d as? BitmapDrawable)?.bitmap ?: Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).also {
            d.setBounds(0, 0, 64, 64); d.draw(Canvas(it))
        }
        val s = Bitmap.createScaledBitmap(b, 48, 48, true)
        val bg = s.getPixel(0, 0)
        fun ink(p: Int): Boolean {
            val a = p ushr 24
            if ((bg ushr 24) < 64) return a > 128
            // an opaque background: what differs from the corner
            val dr = abs(((p shr 16) and 0xFF) - ((bg shr 16) and 0xFF))
            val dg = abs(((p shr 8) and 0xFF) - ((bg shr 8) and 0xFF))
            val db = abs((p and 0xFF) - (bg and 0xFF))
            return dr + dg + db > 120
        }
        var sum = 0.0; var count = 0
        for (y in 0 until 20) for (x in 0 until 48) if (ink(s.getPixel(x, y))) { sum += x; count++ }
        if (count < 10) return null
        val lean = (sum / count - 23.5) / 48
        return when {
            lean < -0.18 -> 2; lean < -0.07 -> 1
            lean > 0.18 -> 5; lean > 0.07 -> 4
            else -> 0
        }
    }
}
