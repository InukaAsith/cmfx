package tools.fmc.companion

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.Image


// CMFX: FMC Companion's pages kept in CMFX draw with TwinDesk's look (app/cmfx/Ui.kt): its theme, palette and cards.

object Fmc {
    val success @Composable get() = app.cmfx.pal.good
    val warning @Composable get() = app.cmfx.pal.warn
    val danger @Composable get() = app.cmfx.pal.bad
    val secondary @Composable get() = app.cmfx.pal.muted
}

@Composable
fun FmcTheme(content: @Composable () -> Unit) = app.cmfx.Theme(content)

/** A titled group of rows on a card: TwinDesk's card, rows spaced inside it. */
@Composable
fun Section(title: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.padding(top = 4.dp)) {
        app.cmfx.Card(title ?: "", footer) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
        }
    }

/** A filled rounded square with a symbol or a number in it: the watch tile (64) and the day badge (44). */
@Composable
fun Badge(side: Dp = 44.dp, filled: Boolean = true, content: @Composable () -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.size(side), shape = RoundedCornerShape(side * 0.31f),
        color = if (filled) c.primary else c.surfaceVariant, contentColor = if (filled) c.onPrimary else c.onSurfaceVariant,
    ) { Box(contentAlignment = Alignment.Center) { content() } }
}

/** A big number with its label under it. (workout-companion Metric) */
@Composable
fun Metric(value: String, unit: String, modifier: Modifier = Modifier) = Column(modifier) {
    Text(value, fontSize = 28.sp, fontWeight = FontWeight.Bold)
    Text(unit, style = MaterialTheme.typography.bodyMedium, color = Fmc.secondary)
}

private val capsule = PaddingValues(horizontal = 20.dp, vertical = 15.dp)

/** Zeron's primary button: a full-width capsule in the accent (fmc.tools .kind__primary). */
@Composable
fun PrimaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth(), enabled = enabled, contentPadding = capsule, shape = RoundedCornerShape(50)) {
        Text(text, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
    }

/** Zeron's secondary button: a quiet capsule under the primary one. */
@Composable
fun SecondaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    FilledTonalButton(onClick, Modifier.fillMaxWidth(), enabled = enabled, contentPadding = capsule, shape = RoundedCornerShape(50),
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = app.cmfx.pal.chip, contentColor = app.cmfx.pal.text)) { Text(text, fontWeight = FontWeight.Medium, fontSize = 17.sp) }

// decoded pictures in memory, by their size in bytes; the files themselves on disk (ImageCache)
private val images = object : LruCache<String, ImageBitmap>(32 shl 20) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
}

/** The watch's 466×466 round panel. */
@Composable
fun FacePreview(url: String?, modifier: Modifier = Modifier) {
    val bitmap = rememberImage(url)
    Box(modifier.aspectRatio(1f).clip(CircleShape).background(Color.Black)) {
        bitmap?.let { Image(it, null, Modifier.matchParentSize(), contentScale = ContentScale.Fit) }
    }
}

/** A picture from the web, from disk after the first time; null while loading, on failure or for a format Android can't decode. */
@Composable
fun rememberImage(url: String?): ImageBitmap? {
    // keyed by url: the same call site showing another picture starts over
    var bitmap by remember(url) { mutableStateOf(url?.let(images::get)) }
    val context = LocalContext.current
    LaunchedEffect(url) {
        if (bitmap == null && url != null) {
            ImageCache.init(context.cacheDir)
            bitmap = runCatching {
                val raw = ImageCache.bytes(url)
                withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(raw, 0, raw.size).asImageBitmap() }
                    .also { images.put(url, it) }
            }.getOrNull()
        }
    }
    return bitmap
}
