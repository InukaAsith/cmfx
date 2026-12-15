// CMFX for Android — GPL-3.0, see LICENSE.
// TwinDesk's look and building blocks (twindesk android Ui.kt, same owner, GPL-3.0), as CMFX on iOS has them
// (Glass.swift): the palette in light and dark tinted by the accent, Nothing red unless another is picked, the page
// in a rounded sheet, white cards of rows, coloured icon tiles, page headings, pills and notes.
package app.cmfx

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.fmc.companion.R

// ---- colours ----

data class Palette(
    val accent: Color, val accentSoft: Color, val content: Color, val card: Color, val line: Color,
    val text: Color, val muted: Color, val faint: Color, val good: Color, val warn: Color, val bad: Color,
    val trackOff: Color, val chip: Color = Color.Transparent, val sheet: Color = Color.Transparent,
)

private val Light = Palette(
    accent = Color(0xFFD71921), accentSoft = Color(0x1FD71921), content = Color(0xFFF2F2F5), card = Color.White,
    line = Color(0x14000000), text = Color(0xFF1D1D1F), muted = Color(0xFF6E6E73), faint = Color(0xFFA1A1A6),
    good = Color(0xFF30B94D), warn = Color(0xFFE8A10C), bad = Color(0xFFE5373A), trackOff = Color(0x1F000000),
)
private val Dark = Palette(
    accent = Color(0xFFD71921), accentSoft = Color(0x38D71921), content = Color(0xFF1E1E1F), card = Color(0xFF2A2A2C),
    line = Color(0x12FFFFFF), text = Color(0xFFF5F5F7), muted = Color(0xFF98989D), faint = Color(0xFF6C6C70),
    good = Color(0xFF32D74B), warn = Color(0xFFFFB340), bad = Color(0xFFFF453A), trackOff = Color(0x29FFFFFF),
)

val LocalPalette = staticCompositionLocalOf { Light }
val pal: Palette @Composable get() = LocalPalette.current

/** Settings › Appearance (iOS: Glass.swift Accent): the theme, and the accent, 0 for Nothing red. Local only. */
object Look {
    val THEMES = listOf("system", "light", "dark")
    const val NOTHING_RED = 0xFFD71921
    val ACCENTS = listOf(0xFFFFFFFF, 0xFF0A84FF, 0xFF5E5CE6, 0xFFBF5AF2, 0xFFFF375F, 0xFFFF453A, 0xFFFF9F0A, 0xFF30D158, 0xFF00C7BE, 0xFF8E8E93)
    var theme by mutableStateOf("system")
    var accent by mutableLongStateOf(0L)
    private var prefs: android.content.SharedPreferences? = null

    fun load(ctx: android.content.Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("look", android.content.Context.MODE_PRIVATE)
        prefs = p
        theme = p.getString("theme", "system").takeIf { it in THEMES } ?: "system"
        accent = p.getLong("accent", 0L)
    }
    fun pickTheme(v: String) { theme = if (v in THEMES) v else "system"; prefs?.edit()?.putString("theme", theme)?.apply() }
    fun pickAccent(v: Long) { accent = v; prefs?.edit()?.putLong("accent", v)?.apply() }
}

@Composable
fun Theme(content: @Composable () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Look.load(ctx)
    val dark = when (Look.theme) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
    val a = Color(if (Look.accent != 0L) Look.accent else Look.NOTHING_RED)
    val base = if (dark) Dark else Light
    // TwinDesk's phone: the background behind the branding a touch of the accent, the sheet a lighter version of it,
    // the cards lighter again, the inner parts a step above those.
    val outer = lerp(if (dark) Color(0xFF0B0B0E) else Color(0xFFEDEDF2), a, if (dark) 0.10f else 0.09f)
    val up = { c: Color, f: Float -> lerp(c, Color.White, f) }
    val sheet = if (dark) up(outer, 0.05f) else up(outer, 0.65f)
    val card = if (dark) up(sheet, 0.06f) else Color.White
    // white as the accent: dark text on it in light mode
    val onAccent = if (a == Color.White && !dark) Color(0xFF1D1D1F) else if (a == Color.White) Color.Black else Color.White
    val p = base.copy(
        accent = if (a == Color.White && !dark) Color(0xFF1D1D1F) else a,
        accentSoft = a.copy(alpha = if (dark) 0.22f else 0.12f).let { if (a == Color.White && !dark) Color(0x141D1D1F) else it },
        content = outer, sheet = sheet, card = card,
        chip = if (dark) up(card, 0.07f) else lerp(sheet, Color.Black, 0.03f),
        line = if (dark) Color(0x14FFFFFF) else Color(0x0F000000),
    )
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = p.accent, onPrimary = onAccent, surface = p.card, background = p.sheet,
        onSurface = p.text, onBackground = p.text, onSurfaceVariant = p.muted, outline = p.faint, surfaceContainer = p.card,
        surfaceVariant = p.chip, primaryContainer = p.accentSoft, onPrimaryContainer = p.accent,
        secondaryContainer = p.accentSoft, onSecondaryContainer = p.accent, error = p.bad,
    )
    // text with no colour of its own takes the theme's (LocalContentColor is black outside a Surface: dark mode's
    // words came out black)
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme) {
            CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides p.text, content = content)
        }
    }
}

// ---- icons: TwinDesk's 20×20 line drawings, and CMFX's own ----

internal fun lineIcon(name: String, d: String): ImageVector = ImageVector.Builder(name, 24.dp, 24.dp, 20f, 20f).apply {
    addPath(
        pathData = PathParser().parsePathString(d).toNodes(), fill = null, stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    )
}.build()

object Ico {
    val overview = lineIcon("overview", "M3 9.5 10 4l7 5.5V17H3z M8 17v-4h4v4")
    val watch = lineIcon("watch", "M7 2.5h6l.6 3A5.5 5.5 0 0 1 15.5 10a5.5 5.5 0 0 1-1.9 4.5l-.6 3H7l-.6-3A5.5 5.5 0 0 1 4.5 10a5.5 5.5 0 0 1 1.9-4.5z M10 7.5V10l1.7 1.2")
    val faces = lineIcon("faces", "M3 3h6v6H3z M11 3h6v6h-6z M3 11h6v6H3z M11 11h6v6h-6z")
    val more = lineIcon("more", "M4.5 10h.1 M10 10h.1 M15.5 10h.1")
    val apps = lineIcon("apps", "M4 4h3v3H4z M8.5 4h3v3h-3z M13 4h3v3h-3z M4 8.5h3v3H4z M8.5 8.5h3v3h-3z M13 8.5h3v3h-3z M4 13h3v3H4z M8.5 13h3v3h-3z M13 13h3v3h-3z")
    val message = lineIcon("message", "M3 4.5h14v9H8.5L5 16.5v-3H3z")
    val general = lineIcon("general", "M10 7a3 3 0 1 0 0 6 3 3 0 0 0 0-6z M10 2.5v2 M10 15.5v2 M2.5 10h2 M15.5 10h2 M4.7 4.7l1.4 1.4 M13.9 13.9l1.4 1.4 M4.7 15.3l1.4-1.4 M13.9 6.1l1.4-1.4")
    val about = lineIcon("about", "M10 2.5a7.5 7.5 0 1 0 0 15 7.5 7.5 0 0 0 0-15z M10 9v5 M10 6.2v.1")
    val chip = lineIcon("chip", "M5.5 5.5h9v9h-9z M8 2.5v3 M12 2.5v3 M8 14.5v3 M12 14.5v3 M2.5 8h3 M2.5 12h3 M14.5 8h3 M14.5 12h3")
    val shield = lineIcon("shield", "M10 2.5l6 2.5v4.5c0 4-2.7 6.7-6 8-3.3-1.3-6-4-6-8V5z M7.5 10l2 2 3.5-3.5")
    val wrench = lineIcon("wrench", "M12.5 3a4 4 0 0 0-3.8 5.3L3.5 13.5l3 3 5.2-5.2A4 4 0 0 0 17 7.5l-2.3 2.3-2.5-.7-.7-2.5L13.8 4.3A4 4 0 0 0 12.5 3z")
    val globe = lineIcon("globe", "M10 2.5a7.5 7.5 0 1 0 0 15 7.5 7.5 0 0 0 0-15z M2.5 10h15 M10 2.5c2.2 2.2 2.2 12.8 0 15 M10 2.5c-2.2 2.2-2.2 12.8 0 15")
    val person = lineIcon("person", "M10 3.5a3 3 0 1 0 0 6 3 3 0 0 0 0-6z M4 17a6 6 0 0 1 12 0")
    val bell = lineIcon("bell", "M5.5 13.5V9a4.5 4.5 0 0 1 9 0v4.5l1.5 1.5h-12z M8.5 16.5a1.5 1.5 0 0 0 3 0")
    val download = lineIcon("download", "M10 3v9.5 M6 9l4 4 4-4 M4 16.5h12")
    val refresh = lineIcon("refresh", "M16 10a6 6 0 1 1-1.8-4.3 M16 3.5v3.5h-3.5")
    val right = lineIcon("right", "M7.5 4.5 13 10l-5.5 5.5")
    val left = lineIcon("left", "M12.5 4.5 7 10l5.5 5.5")
    val check = lineIcon("check", "M4.5 10.5l3.5 3.5 7.5-8")
    val nav = lineIcon("nav", "M10 2.5 16 17l-6-3.2L4 17z")
    val pin = lineIcon("pin", "M10 17.5s5.5-5 5.5-9.5a5.5 5.5 0 0 0-11 0c0 4.5 5.5 9.5 5.5 9.5z M10 6a2 2 0 1 0 0 4 2 2 0 0 0 0-4z")
    val music = lineIcon("music", "M8 15.5V4.5l8-1.5v11 M8 15.5a2 2 0 1 1-4 0 2 2 0 0 1 4 0z M16 14a2 2 0 1 1-4 0 2 2 0 0 1 4 0z")
    val play = lineIcon("play", "M10 2.5a7.5 7.5 0 1 0 0 15 7.5 7.5 0 0 0 0-15z M8.5 7v6l5-3z")
    val wave = lineIcon("wave", "M3 10h1.5 M6 7v6 M8.5 4.5v11 M11 7v6 M13.5 5.5v9 M16 8.5v3")
    val sparkle = lineIcon("sparkle", "M10 2.5c.6 3.8 2.7 5.9 6.5 6.5-3.8.6-5.9 2.7-6.5 6.5-.6-3.8-2.7-5.9-6.5-6.5 3.8-.6 5.9-2.7 6.5-6.5z M15.5 13.5v3 M14 15h3")
    val map = lineIcon("map", "M3 5l4.5-1.5 5 2L17 4v11l-4.5 1.5-5-2L3 16z M7.5 3.5v11 M12.5 5.5v11")
    val photo = lineIcon("photo", "M3 4.5h14v11H3z M3 13l4-4 3 3 2-2 5 5 M13 7.5h.1")
    val mail = lineIcon("mail", "M3 5h14v10H3z M3 5.5l7 5 7-5")
    val note = lineIcon("note", "M5 3h10v14H5z M7.5 7h5 M7.5 10h5 M7.5 13h3")
    val search = lineIcon("search", "M8.5 3.5a5 5 0 1 0 0 10 5 5 0 0 0 0-10z M12.2 12.2 16.5 16.5")
}

/** A tile: the icon in white on a gradient of its colour. */
@Composable
fun Tile(icon: ImageVector, color: Color, size: Int = 30) {
    Box(
        Modifier.size(size.dp).clip(RoundedCornerShape((size * 0.27f).dp))
            .background(Brush.verticalGradient(listOf(lerp(color, Color.White, 0.18f), color))),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = Color.White, modifier = Modifier.size((size * 0.62f).dp)) }
}

@Composable
fun Dot(color: Color, size: Int = 8) = Box(Modifier.size(size.dp).clip(CircleShape).background(color))

@Composable
fun PageHead(title: String, desc: String = "", trailing: (@Composable () -> Unit)? = null) {
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.padding(bottom = 14.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = pal.text)
            if (desc.isNotEmpty()) Text(desc, color = pal.muted, fontSize = 14.sp, modifier = Modifier.padding(top = 2.dp))
        }
        trailing?.invoke()
    }
}

@Composable
fun CSwitch(on: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) = Switch(
    checked = on, onCheckedChange = onChange, enabled = enabled,
    colors = SwitchDefaults.colors(
        checkedTrackColor = pal.accent, checkedThumbColor = Color.White, checkedBorderColor = Color.Transparent,
        uncheckedTrackColor = pal.trackOff, uncheckedThumbColor = Color.White, uncheckedBorderColor = Color.Transparent,
    ),
)

/** A card with an optional title above it and a footer under it. */
@Composable
fun Card(title: String = "", footer: String? = null, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null,
         content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).then(modifier)) {
        if (title.isNotEmpty() || action != null) Row(Modifier.fillMaxWidth().padding(start = 6.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = pal.text, modifier = Modifier.weight(1f))
            action?.invoke()
        }
        Column(
            Modifier.fillMaxWidth()
                .shadow(6.dp, RoundedCornerShape(22.dp), ambientColor = Color.Black.copy(alpha = 0.06f), spotColor = Color.Black.copy(alpha = 0.06f))
                .clip(RoundedCornerShape(22.dp)).background(pal.card),
            content = content,
        )
        footer?.let { Text(it, color = pal.muted, fontSize = 12.5.sp, modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 6.dp)) }
    }
}

/** A row: label and hint on the left, controls on the right; a hairline between rows. Wide controls go under it. */
@Composable
fun CRow(label: String, hint: String = "", first: Boolean = false, onClick: (() -> Unit)? = null,
         leading: (@Composable () -> Unit)? = null, controls: @Composable RowScope.() -> Unit = {}) {
    Column {
        if (!first) Box(Modifier.padding(start = if (leading != null) 62.dp else 20.dp, end = 20.dp).fillMaxWidth().height(0.5.dp).background(pal.line))
        Row(Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(onClick = onClick) else it }.padding(horizontal = 20.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (leading != null) Box(Modifier.padding(end = 12.dp)) { leading() }
            Layout(
                content = {
                    Column {
                        Text(label, color = pal.text, fontSize = 15.sp)
                        if (hint.isNotEmpty()) Text(hint, color = pal.muted, fontSize = 12.5.sp, modifier = Modifier.padding(top = 1.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), content = controls)
                },
                modifier = Modifier.weight(1f),
            ) { ms, c ->
                val w = c.maxWidth
                val ctl = ms[1].measure(Constraints(maxWidth = w))
                val gap = if (ctl.width > 0) 12.dp.roundToPx() else 0
                if (w - ctl.width - gap >= w * 0.45f) {
                    val lbl = ms[0].measure(Constraints(maxWidth = w - ctl.width - gap))
                    val h = maxOf(lbl.height, ctl.height)
                    layout(w, h) {
                        lbl.place(0, (h - lbl.height) / 2)
                        ctl.place(w - ctl.width, (h - ctl.height) / 2)
                    }
                } else {
                    val lbl = ms[0].measure(Constraints(maxWidth = w))
                    val v = 10.dp.roundToPx()
                    layout(w, lbl.height + v + ctl.height) {
                        lbl.place(0, 0)
                        ctl.place(w - ctl.width, lbl.height + v)
                    }
                }
            }
        }
    }
}

/** A row that opens a page: tile, title, detail, a chevron. */
@Composable
fun NavRow(title: String, detail: String = "", icon: ImageVector, color: Color, first: Boolean = false, value: String? = null,
           dot: Boolean = false, onClick: () -> Unit) =
    CRow(title, detail, first, onClick, leading = { Tile(icon, color, 30) }) {
        if (dot) Dot(pal.good, 7)
        value?.let { Text(it, color = pal.muted, fontSize = 14.sp) }
        Icon(Ico.right, null, tint = pal.faint, modifier = Modifier.size(18.dp))
    }

@Composable
fun SwitchRow(label: String, hint: String, on: Boolean, first: Boolean = false, enabled: Boolean = true, onChange: (Boolean) -> Unit) =
    CRow(label, hint, first) { CSwitch(on, onChange, enabled) }

/** A note in a tinted box: info, warn or bad. */
@Composable
fun Note(text: String, kind: String = "info") {
    if (text.isEmpty()) return
    val bg = when (kind) { "bad" -> pal.bad.copy(alpha = 0.12f); "warn" -> pal.warn.copy(alpha = 0.14f); else -> pal.accentSoft }
    Text(text, color = pal.text, fontSize = 13.5.sp, modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp).clip(RoundedCornerShape(14.dp)).background(bg).padding(12.dp))
}

@Composable
fun Pill(text: String, kind: String = "") {
    val c = when (kind) { "good" -> pal.good; "bad" -> pal.bad; "warn" -> pal.warn; "muted" -> pal.muted; else -> pal.accent }
    Text(text, color = c, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(c.copy(alpha = 0.14f)).padding(horizontal = 9.dp, vertical = 2.dp))
}

/** The accent pill button (TwinDesk's Primary). */
@Composable
fun Primary(label: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Button(onClick, modifier.height(40.dp), enabled = enabled, shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(containerColor = pal.accent, contentColor = MaterialTheme.colorScheme.onPrimary),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp)) {
        Text(label, fontSize = 14.sp, maxLines = 1, fontWeight = FontWeight.SemiBold)
    }

/** The tonal pill (TwinDesk's Secondary). */
@Composable
fun Secondary(label: String, enabled: Boolean = true, color: Color = Color.Unspecified, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Button(onClick, modifier.height(40.dp), enabled = enabled, shape = RoundedCornerShape(50), elevation = null,
        colors = ButtonDefaults.buttonColors(containerColor = pal.chip, contentColor = if (color == Color.Unspecified) pal.text else color),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp)) {
        Text(label, fontSize = 14.sp, maxLines = 1, fontWeight = FontWeight.Medium)
    }

/** Settings › Appearance: the theme (System, Light, Dark) and the accent swatches, Nothing red first. */
@Composable
fun AppearanceCard() {
    Card(stringResource(R.string.appearance)) {
        CRow(stringResource(R.string.theme), stringResource(R.string.theme_hint), first = true) {
            Row(Modifier.clip(RoundedCornerShape(10.dp)).background(pal.trackOff).padding(2.dp)) {
                for ((v, label) in listOf("system" to R.string.theme_system, "light" to R.string.theme_light, "dark" to R.string.theme_dark)) {
                    val on = Look.theme == v
                    Text(stringResource(label), color = if (on) pal.text else pal.muted, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(if (on) pal.card else Color.Transparent)
                            .clickable { Look.pickTheme(v) }.padding(horizontal = 12.dp, vertical = 6.dp))
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.accent_colour), color = pal.text, fontSize = 15.sp)
            Row(Modifier.padding(top = 10.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (c in listOf(0L) + Look.ACCENTS) {
                    val color = Color(if (c == 0L) Look.NOTHING_RED else c)
                    val on = Look.accent == c
                    Box(
                        Modifier.size(28.dp).clip(CircleShape)
                            .border(BorderStroke(2.dp, if (on) pal.text.copy(alpha = 0.6f) else Color.Transparent), CircleShape).padding(4.dp).clip(CircleShape)
                            .background(color).border(BorderStroke(0.5.dp, pal.line), CircleShape)
                            .clickable { Look.pickAccent(c) },
                    )
                }
            }
        }
    }
}

/** Disabled-looking content. */
fun Modifier.dim(on: Boolean) = alpha(if (on) 0.4f else 1f)
