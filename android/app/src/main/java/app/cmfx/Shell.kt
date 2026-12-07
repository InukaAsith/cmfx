// CMFX for Android — GPL-3.0, see LICENSE.
// The app's window, as TwinDesk lays out its phone (twindesk android MainActivity.App) and as CMFX on iOS has its tabs
// (CMFXApp RootTabs): the branding on the tinted background, the page in a big rounded sheet under it, TwinDesk's
// floating bar at its bottom with Overview, Watch, Watch faces and More. Pages opened from a tab go over it in the
// same sheet, and Back goes through them, then through the tabs visited.
package app.cmfx

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import tools.fmc.companion.AccountSection
import tools.fmc.companion.AppModel
import tools.fmc.companion.AppScreen
import tools.fmc.companion.AppUpdateSection
import tools.fmc.companion.AppsScreen
import tools.fmc.companion.Bar
import tools.fmc.companion.BundledApps
import tools.fmc.companion.CatalogScreen
import tools.fmc.companion.AuthorScreen
import tools.fmc.companion.DeveloperScreen
import tools.fmc.companion.FaceScreen
import tools.fmc.companion.FacesOnWatchSection
import tools.fmc.companion.FirmwareModel
import tools.fmc.companion.FirmwareScreen
import tools.fmc.companion.LanguageRow
import tools.fmc.companion.Nav
import tools.fmc.companion.Phase
import tools.fmc.companion.R
import tools.fmc.companion.RescueScreen
import tools.fmc.companion.SetupSection
import tools.fmc.companion.SignInScreen
import tools.fmc.companion.WatchStatus
import tools.fmc.companion.hub.Replies
import tools.fmc.companion.hub.RepliesPage
import tools.fmc.companion.withBluetooth

/** The tabs, in the bar's order. */
object Tabs {
    const val OVERVIEW = 0
    const val NAVIGATION = 1
    const val WATCH = 2
    const val FACES = 3
    const val MORE = 4
}

@Composable
fun CmfxApp(model: AppModel, nav: Nav) {
    val states = rememberSaveableStateHolder()
    // Back: the page on top first, then the tabs visited, in order; with none left, Android's own Back.
    val visited = remember { mutableStateListOf<Int>() }
    fun go(t: Int) {
        if (nav.tab != t) {
            visited.add(nav.tab)
            if (visited.size > 20) visited.removeAt(0)
        }
        nav.tab = t
        nav.root()
    }
    val over = nav.signingIn || nav.app != null || nav.developer || nav.firmware || nav.rescue || nav.face != null || nav.sub != null
    BackHandler(over || visited.isNotEmpty()) {
        when {
            nav.signingIn -> nav.signingIn = false
            nav.app != null -> nav.app = null
            nav.developer -> nav.developer = false
            nav.firmware -> nav.firmware = false
            nav.rescue -> nav.rescue = false
            nav.face != null -> nav.face = null
            nav.sub != null -> nav.sub = null
            else -> { nav.tab = visited.removeAt(visited.lastIndex); nav.root() }
        }
    }
    // the Navigation tab only while the watch has the app (iOS: RootTabs); off it, to Overview
    val available = rememberAvailable(model)
    val navShown = available(tools.fmc.companion.hub.NavService.NAVIGATION)
    LaunchedEffect(navShown) { if (!navShown && nav.tab == Tabs.NAVIGATION) { nav.tab = Tabs.OVERVIEW; nav.root() } }
    // the watch is usually there: read it on opening, wherever the app opens
    val check = withBluetooth { model.check() }
    LaunchedEffect(Unit) { if (model.phase is Phase.Idle) check() }

    Box(Modifier.fillMaxSize().background(pal.content)) {
        Column(Modifier.safeDrawingPadding()) {
            if (nav.tab == Tabs.OVERVIEW && !over) TopIdentity(model) else Spacer(Modifier.height(10.dp))
            Column(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)).background(pal.sheet)) {
                val key = when {
                    nav.signingIn -> "signin"
                    nav.app != null -> "app:${nav.app}"
                    nav.developer -> "developer"
                    nav.firmware -> "firmware"
                    nav.rescue -> "rescue"
                    nav.face != null -> "face:${nav.face}"
                    nav.sub != null -> "sub:${nav.sub}"
                    else -> "tab:${nav.tab}"
                }
                Box(Modifier.weight(1f)) {
                    states.SaveableStateProvider(key) {
                        when {
                            nav.signingIn -> SignInScreen(model) { nav.signingIn = false }
                            nav.app != null -> AppScreen(model, nav.app!!, { nav.app = it }) { nav.app = null }
                            nav.developer -> DeveloperScreen { nav.developer = false }
                            nav.firmware -> FirmwareScreen(model) { nav.firmware = false }
                            nav.rescue -> RescueScreen(model.store) { nav.rescue = false }
                            nav.face?.startsWith("user:") == true -> AuthorScreen(model, nav.face!!.removePrefix("user:"), { nav.face = it }) { nav.face = null }
                            nav.face != null -> FaceScreen(model, nav.face!!, { nav.face = "user:$it" }) { nav.face = null }
                            nav.sub == "apps" -> AppsScreen(model, { nav.sub = null }) { nav.app = it }
                            nav.sub == "replies" -> RepliesPage(model) { nav.sub = null }
                            nav.sub == "settings" -> SettingsPage(model) { nav.sub = null }
                            nav.sub?.startsWith("hub:") == true -> HubPage(model, nav.sub!!.removePrefix("hub:"), { nav.sub = "hub:$it" }) {
                                // a note or list goes back to Notes; a page opened from another (Spotify from its player) to More
                                nav.sub = if (nav.sub!!.startsWith("hub:note:") || nav.sub!!.startsWith("hub:list:")) "hub:notes" else null
                            }
                            nav.tab == Tabs.NAVIGATION -> NavPage()
                            nav.tab == Tabs.WATCH -> WatchPage(model, nav)
                            nav.tab == Tabs.FACES -> CatalogScreen(model) { nav.face = it }
                            nav.tab == Tabs.MORE -> MorePage(model, nav) { go(it) }
                            else -> OverviewPage(model, nav) { go(it) }
                        }
                    }
                }
                val setupLeft = setupSteps(model)
                PhoneBottomChrome(listOfNotNull(
                    BottomDest(stringResource(R.string.overview), Ico.overview, nav.tab == Tabs.OVERVIEW, false) { go(Tabs.OVERVIEW) },
                    if (!navShown) null else
                    BottomDest(stringResource(R.string.navigation), Ico.nav, nav.tab == Tabs.NAVIGATION, false) { go(Tabs.NAVIGATION) },
                    BottomDest(stringResource(R.string.watch), Ico.watch, nav.tab == Tabs.WATCH, setupLeft > 0) { go(Tabs.WATCH) },
                    BottomDest(stringResource(R.string.watch_faces), Ico.faces, nav.tab == Tabs.FACES, false) { go(Tabs.FACES) },
                    BottomDest(stringResource(R.string.more), Ico.more, nav.tab == Tabs.MORE, false) { go(Tabs.MORE) },
                ))
            }
        }
    }
}

/** How many of Setup's steps are left (Bundled.kt SetupSection), 0 before the watch is read. */
@Composable
fun setupSteps(model: AppModel): Int {
    if (model.phase !is Phase.Checked) return 0
    val s = model.loader ?: return 4
    if (s.loader == null) return 3
    return (if (FirmwareModel.loaderUpdate(s)) 1 else 0) +
        (if (BundledApps.missing(s).isNotEmpty()) 1 else 0) + (if (BundledApps.older(s).isNotEmpty()) 1 else 0)
}

/** CMFX and the watch's state, over the Overview (TwinDesk's TopIdentity). */
@Composable
private fun TopIdentity(model: AppModel) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(R.drawable.ic_launcher_art), "CMFX", Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)))
        Column(Modifier.padding(start = 12.dp)) {
            Text("CMFX", fontWeight = FontWeight.Bold, fontSize = 19.sp, color = pal.text)
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (color, text) = watchLine(model)
                Dot(color, 7)
                Text(text, color = pal.muted, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 6.dp))
            }
        }
    }
}

@Composable
private fun watchLine(model: AppModel): Pair<Color, String> = when (val p = model.phase) {
    Phase.Checking -> pal.warn to stringResource(R.string.status_connecting)
    is Phase.Checked -> pal.good to "CMF Watch Pro 2 · " + stringResource(if (p.state?.loader != null) R.string.status_loader_found else R.string.status_connected)
    is Phase.Failed -> pal.bad to stringResource(R.string.status_failed)
    Phase.Idle -> pal.faint to stringResource(R.string.status_not_connected)
}

/** A page of cards that scrolls; the title as TwinDesk's page heading. */
@Composable
private fun Page(title: String, desc: String = "", content: LazyListScope.() -> Unit) =
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 20.dp, bottom = 24.dp)) {
        item { Box(Modifier.padding(horizontal = 22.dp)) { PageHead(title, desc) } }
        content()
    }

// ---- Overview (iOS: OverviewTab) ----

private class Feature(val title: String, val detail: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val color: Color, val open: () -> Unit)

@Composable
private fun OverviewPage(model: AppModel, nav: Nav, go: (Int) -> Unit) {
    val available = rememberAvailable(model)
    var repliesOpen by remember { mutableStateOf(Replies.open) }
    var chats by remember { mutableIntStateOf(Replies.count) }
    LaunchedEffect(Unit) { while (true) { repliesOpen = Replies.open; chats = Replies.count; delay(1000) } }
    val left = setupSteps(model)
    Page(stringResource(R.string.overview)) {
        item {
            // the watch: tap for its tab
            Card(modifier = Modifier.clickable { go(Tabs.WATCH) }) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tile(Ico.watch, pal.accent, 48)
                    Column(Modifier.padding(start = 14.dp).weight(1f)) {
                        Text("CMF Watch Pro 2", color = pal.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val (c, t) = watchLine(model)
                            Dot(c, 8)
                            Text(t.substringAfter(" · "), color = pal.muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                    if (repliesOpen) Pill(stringResource(R.string.replies_title))
                    Spacer(Modifier.width(6.dp))
                    androidx.compose.material3.Icon(Ico.right, null, tint = pal.faint, modifier = Modifier.size(18.dp))
                }
            }
        }
        // Navigation and recent notes as cards (iOS: OverviewTab navCard, notesCard)
        if (available(tools.fmc.companion.hub.NavService.NAVIGATION)) item { NavCard { go(Tabs.NAVIGATION) } }
        if (available("Notes")) item { NotesCard({ nav.sub = "hub:notes" }) { nav.sub = "hub:note:$it" } }
        // Setup's steps left, one tap from the start
        if (left > 0) item {
            Card(modifier = Modifier.clickable { go(Tabs.WATCH) }) {
                CRow(stringResource(R.string.setup), stringResource(R.string.setup_left, left), first = true,
                    leading = { Tile(Ico.download, pal.warn, 30) }) {
                    androidx.compose.material3.Icon(Ico.right, null, tint = pal.faint, modifier = Modifier.size(18.dp))
                }
            }
        }
        item {
            val features = listOfNotNull(
                Feature(stringResource(R.string.replies_title), if (repliesOpen) stringResource(R.string.n_chats, chats) else stringResource(R.string.replies_short),
                    Ico.message, Color(0xFF25D366)) { nav.sub = "replies" },
            ) + hubEntries.filter { available(it.app) && it.sub != "notes" }.map { e -> Feature(e.title, "", e.icon, e.color) { nav.sub = "hub:${e.sub}" } } + listOf(
                Feature(stringResource(R.string.apps), stringResource(R.string.apps_short), Ico.apps, Color(0xFF0A84FF)) { nav.sub = "apps" },
                Feature(stringResource(R.string.watch_faces), stringResource(R.string.faces_short), Ico.faces, Color(0xFFBF5AF2)) { go(Tabs.FACES) },
                Feature(stringResource(R.string.firmware), stringResource(R.string.firmware_short), Ico.chip, Color(0xFF8E8E93)) { nav.firmware = true },
                Feature(stringResource(R.string.settings), "", Ico.general, Color(0xFF636366)) { nav.sub = "settings" },
            )
            // iOS's grid of feature icons, four to a row
            Card(footer = stringResource(R.string.overview_footer)) {
                features.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp)) {
                        row.forEach { f ->
                            Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(onClick = f.open).padding(vertical = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Tile(f.icon, f.color, 52)
                                Text(f.title, color = pal.text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

// ---- Watch (iOS: ContentView) ----

@Composable
private fun WatchPage(model: AppModel, nav: Nav) {
    val check = withBluetooth { model.check() }
    Page(stringResource(R.string.watch)) {
        item { AppUpdateSection() }
        item {
            Card(footer = stringResource(R.string.watch_footer)) {
                Box(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) { WatchStatus(model) { check() } }
            }
        }
        // what the watch still needs for CMFX: firmware, App Loader, the bundled apps (Bundled.kt)
        if (model.phase is Phase.Checked) item { SetupSection(model) { nav.firmware = true } }
        if (model.phase is Phase.Checked) item { FacesOnWatchSection(model) }
        item {
            // updates are checked right after each connect: the Firmware row shows them
            LaunchedEffect(model.phase) { if (model.phase is Phase.Checked) FirmwareModel.refresh(model.account.token) }
            Card {
                val updates = FirmwareModel.updates(model.loader)
                NavRow(stringResource(R.string.firmware_loader), stringResource(R.string.firmware_short), Ico.chip, Color(0xFF8E8E93), first = true,
                    value = if (updates > 0) "$updates" else null) { nav.firmware = true }
                NavRow(stringResource(R.string.apps), stringResource(R.string.apps_short), Ico.apps, Color(0xFF0A84FF)) { nav.sub = "apps" }
                // reachable without a connected watch: it is for one that can't connect
                NavRow(stringResource(R.string.rescue_title), "", Ico.shield, pal.bad) { nav.rescue = true }
                NavRow(stringResource(R.string.developer_options), "", Ico.wrench, Color(0xFF636366)) { nav.developer = true }
            }
        }
    }
}

// ---- More (iOS: HubTab and Settings) ----

@Composable
private fun MorePage(model: AppModel, nav: Nav, go: (Int) -> Unit) {
    val available = rememberAvailable(model)
    var repliesOpen by remember { mutableStateOf(Replies.open) }
    LaunchedEffect(Unit) { while (true) { repliesOpen = Replies.open; delay(1000) } }
    Page(stringResource(R.string.more)) {
        item { HubServicesCard(model) { nav.sub = "hub:$it" } }
        item {
            Card(stringResource(R.string.watch)) {
                NavRow(stringResource(R.string.apps), stringResource(R.string.apps_short), Ico.apps, Color(0xFF0A84FF), first = true) { nav.sub = "apps" }
                NavRow(stringResource(R.string.firmware_loader), stringResource(R.string.firmware_short), Ico.chip, Color(0xFF8E8E93)) { nav.firmware = true }
            }
        }
        item {
            Card {
                NavRow(stringResource(R.string.settings), stringResource(R.string.settings_short), Ico.general, Color(0xFF636366), first = true) { nav.sub = "settings" }
            }
        }
        item { AccountSection(model) { nav.signingIn = true } }
        item {
            Card(stringResource(R.string.hub), footer = stringResource(R.string.hub_footer)) {
                NavRow(stringResource(R.string.replies_title), stringResource(R.string.replies_short), Ico.message, Color(0xFF25D366),
                    first = true, dot = repliesOpen) { nav.sub = "replies" }
                if (available(tools.fmc.companion.hub.NavService.NAVIGATION))
                NavRow(stringResource(R.string.navigation), stringResource(R.string.nav_desc), Ico.nav, Color(0xFF30D158),
                    dot = tools.fmc.companion.hub.Nav.source.isNotEmpty()) { go(Tabs.NAVIGATION) }
            }
        }
    }
}

@Composable
private fun SettingsPage(model: AppModel, back: () -> Unit) {
    val context = LocalContext.current
    // the ASK notifications need POST_NOTIFICATIONS; the services run without it
    val notify = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
        model.switchServices(true)
    }
    val startServices = withBluetooth { notify.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
    Column {
        Bar(stringResource(R.string.settings), back)
        LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 8.dp, bottom = 24.dp)) {
            item {
                Card(footer = stringResource(R.string.services_footer)) {
                    SwitchRow(stringResource(R.string.services_switch), "", model.services, first = true) { on ->
                        if (on) startServices() else model.switchServices(false)
                    }
                }
            }
            // FMC Companion installed too (Coexist): who answers the watch apps' service requests
            if (tools.fmc.companion.Coexist.fmcInstalled(context)) item {
                var fmc by remember { mutableStateOf(tools.fmc.companion.Coexist.fmcAnswers(context)) }
                Card("FMC Companion", footer = "Both apps hear the watch. Only one may answer its apps' requests (weather, calendar, notifications, web), " +
                    "or the watch gets two answers. CMFX keeps its own apps (Spotify, Maps, WhatsApp, Watch Replies …) either way. Turn this off only " +
                    "if FMC Companion's services are off.") {
                    SwitchRow("FMC Companion answers the watch apps", "", fmc, first = true) {
                        fmc = it; tools.fmc.companion.Coexist.setFmcAnswers(context, it)
                    }
                }
            }
            item { AppearanceCard() }
            item {
                Card {
                    Box(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) { LanguageRow() }
                }
            }
            item {
                val version = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() }
                Card(stringResource(R.string.about), footer = stringResource(R.string.about_footer)) {
                    CRow("CMFX", stringResource(R.string.version_n, version ?: "?"), first = true)
                }
            }
        }
    }
}
