// CMFX for Android — GPL-3.0, see LICENSE.
// The Navigation tab (iOS: NavigationTab): what the watch's Navigation app shows now, Google Maps' turns, and a
// route of CMFX's own started from here.
package app.cmfx

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tools.fmc.companion.R
import tools.fmc.companion.granted
import tools.fmc.companion.hub.Nav
import tools.fmc.companion.hub.Place

private val TURN = listOf("↑", "↖", "←", "↙", "↗", "→", "↘", "↶")

@Composable
fun NavPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // the service's state, read again each second (it changes off the main thread)
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    var access by remember { mutableStateOf(false) }
    var location by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        access = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
        location = granted(context, Manifest.permission.ACCESS_FINE_LOCATION)
        onPauseOrDispose {}
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        location = granted(context, Manifest.permission.ACCESS_FINE_LOCATION)
    }
    var useGoogle by remember { mutableStateOf(Nav.useGoogle(context)) }
    var query by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<List<Place>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<Place?>(null) }
    var walk by remember { mutableStateOf(Nav.walking) }
    fun search() {
        if (query.isBlank()) return
        searching = true
        scope.launch { found = Nav.search(query.trim()); searching = false; picked = null }
    }

    @Suppress("UNUSED_EXPRESSION") tick
    val source = Nav.source
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 20.dp, bottom = 24.dp)) {
        item { Box(Modifier.padding(horizontal = 22.dp)) { PageHead(stringResource(R.string.navigation), stringResource(R.string.nav_desc)) } }
        // now
        item {
            Card {
                val g = Nav.google
                when (source) {
                    "cmfx" -> {
                        CRow(Nav.destination?.name ?: "", stringResource(R.string.nav_cmfx_on), first = true,
                            leading = { Tile(Ico.nav, pal.accent, 30) }) {
                            Secondary(stringResource(R.string.stop)) { Nav.stopFromPhone() }
                        }
                    }
                    "google" -> if (g != null) {
                        CRow(g.street, stringResource(R.string.nav_google_on, dist(g.distM), g.etaMin), first = true,
                            leading = { Tile(Ico.nav, Color(0xFF34A853), 30) }) {
                            Text(TURN.getOrElse(g.dir) { "↑" }, color = pal.text, fontSize = 26.sp)
                        }
                    }
                    else -> CRow(stringResource(R.string.nav_idle), stringResource(R.string.nav_idle_hint), first = true,
                        leading = { Tile(Ico.nav, pal.faint, 30) })
                }
                Nav.working?.let { CRow(it, "") }
                Nav.status?.let { CRow(it, "") }
                CRow(stringResource(R.string.nav_watch_app), "") {
                    Pill(stringResource(if (Nav.open) R.string.replies_on_watch else R.string.replies_not_on_watch), if (Nav.open) "good" else "muted")
                }
            }
        }
        // Google Maps
        item {
            Card(stringResource(R.string.nav_google), footer = stringResource(R.string.nav_google_footer)) {
                SwitchRow(stringResource(R.string.nav_google_switch), "", useGoogle, first = true) {
                    useGoogle = it; Nav.setUseGoogle(context, it)
                }
                if (useGoogle && !access) CRow(stringResource(R.string.notification_access), stringResource(R.string.restricted_hint),
                    onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) {
                    Pill(stringResource(R.string.notification_access_off), "warn")
                }
            }
        }
        // CMFX's own route
        item {
            Card(stringResource(R.string.nav_route), footer = stringResource(R.string.nav_route_footer)) {
                if (!location) CRow(stringResource(R.string.nav_location), stringResource(R.string.nav_location_hint), first = true) {
                    Secondary(stringResource(R.string.allow)) {
                        ask.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true,
                        placeholder = { Text(stringResource(R.string.nav_where_to)) },
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = pal.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { search() }))
                    Spacer(Modifier.width(10.dp))
                    Primary(stringResource(if (searching) R.string.nav_searching else R.string.nav_search), !searching) { search() }
                }
                Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
                    Choice(stringResource(R.string.nav_walk), walk) { walk = true }
                    Spacer(Modifier.width(8.dp))
                    Choice(stringResource(R.string.nav_drive), !walk) { walk = false }
                }
            }
        }
        val list = found ?: Nav.recent(context)
        if (found != null && list.isEmpty()) item { Box(Modifier.padding(horizontal = 16.dp)) { Note(stringResource(R.string.nav_nothing)) } }
        if (list.isNotEmpty()) item {
            Card(stringResource(if (found != null) R.string.nav_results else R.string.nav_recent)) {
                list.forEachIndexed { i, p ->
                    CRow(p.name, listOfNotNull(Nav.distanceTo(p), p.detail.ifEmpty { null }).joinToString(" · "), first = i == 0,
                        onClick = { picked = if (picked == p) null else p },
                        leading = { Tile(Ico.pin, Color(0xFFFF453A), 30) }) {
                        if (picked == p) Primary(stringResource(R.string.nav_go), location && source != "cmfx") {
                            Nav.startFromPhone(context, p, walk)
                            picked = null
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Choice(label: String, on: Boolean, pick: () -> Unit) =
    if (on) Primary(label) { pick() } else Secondary(label) { pick() }

private fun dist(m: Int) = if (m >= 1000) "%.1f km".format(m / 1000.0) else "$m m"
