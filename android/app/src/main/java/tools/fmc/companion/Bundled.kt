package tools.fmc.companion

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.lifecycle.viewModelScope
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.wire.InstallError
import tools.fmc.companion.wire.LoaderState
import tools.fmc.companion.wire.PackageHeader
import tools.fmc.companion.wire.install
import tools.fmc.companion.wire.parseHeader
import tools.fmc.companion.wire.remove

// What came inside this build of CMFX (iOS: BundledLoader in Firmware.swift, BundledApps in Apps.swift): the App
// Loader and the watch apps from the newest cmf-watch-sdk releases, put in assets/watch/ by android/fetch-watch.sh.
// They install over K with no store or download.

/** The App Loader of this build. Never fmc.tools' one: it lacks the FILE service Photos and Offline Maps use. */
object BundledLoader {
    val pkg: ByteArray? by lazy { asset("watch/loader.wp2app") }
    val header: PackageHeader? by lazy { pkg?.let(::parseHeader) }
    private val tag: String? by lazy { asset("watch/loader.json")?.let { JSONObject(String(it)).optString("tag") } }

    /** "v2 · 2c4fe408 · loader-2-2c4fe408" */
    val label: String get() = header?.let { "v${it.version} · %08x".format(it.crc) + (tag?.let { t -> " · $t" } ?: "") }
        ?: str(R.string.not_in_build)
}

private fun asset(path: String): ByteArray? = runCatching { appContext.assets.open(path).use { it.readBytes() } }.getOrNull()

object BundledApps {
    class App(val name: String, val pkg: ByteArray, val header: PackageHeader)

    enum class State { MISSING, OLDER, CURRENT }

    val all: List<App> by lazy {
        val list = asset("watch/apps.json")?.let { JSONArray(String(it)) } ?: return@lazy emptyList()
        (0 until list.length()).mapNotNull { i ->
            val pkg = asset("watch/" + list.getJSONObject(i).getString("file")) ?: return@mapNotNull null
            parseHeader(pkg)?.let { App(it.name, pkg, it) }
        }.sortedBy { it.name.lowercase() }
    }

    /** name → 0…1 while it installs. */
    val progress = mutableStateMapOf<String, Double>()
    var installingAll by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)

    /**
     * Our build, not a store app of the same name (fmc.tools has a "Notes" too; the watch knows an app by name only):
     * ours count 1, 2, …, store builds are MAJOR.MINOR.PATCH (≥ 1024).
     */
    fun isOurs(h: PackageHeader) = h.version < 1024 && all.any { it.name == h.name }

    fun state(app: App, loader: LoaderState?): State {
        val on = loader?.apps?.values?.firstOrNull { it.name == app.name } ?: return State.MISSING
        if (!isOurs(on)) return State.MISSING // a store app of that name: Install puts ours over it
        return if (on.version < app.header.version) State.OLDER else State.CURRENT
    }

    fun missing(loader: LoaderState?) = all.filter { state(it, loader) == State.MISSING }
    fun older(loader: LoaderState?) = all.filter { state(it, loader) == State.OLDER }

    suspend fun install(context: Context, model: AppModel, app: App) {
        if (progress.containsKey(app.name)) return
        progress[app.name] = 0.0
        try {
            // the FMC store's build of this app (cmfx-notes for Notes …, cut down for the store's older SDK): ours,
            // the full one, takes its place
            val store = model.loader?.apps?.entries?.firstOrNull { (_, h) -> h.name != app.name && tools.fmc.companion.hub.Hub.canonical(h.name) == app.name }
            kRun(context, model) { s ->
                if (store != null) remove(s, store.key)
                install(s, app.pkg) { p -> progress[app.name] = p }
            }
            DevLog.log(context, "${app.name} installed (bundled v${app.header.version})")
        } catch (e: CancellationException) {
            throw e
        } catch (_: InstallError.Busy) {
            error = str(R.string.bundled_busy, app.name)
        } catch (e: InstallError.NoFreeSlot) {
            error = str(R.string.bundled_no_slot, e.slots)
        } catch (e: Exception) {
            error = str(R.string.bundled_failed, app.name, e.message.toString())
        } finally {
            progress.remove(app.name)
        }
    }

    /** These apps one after the other, stopping at the first error; then the watch is read again. */
    suspend fun installAll(context: Context, model: AppModel, apps: List<App>) {
        if (installingAll) return
        installingAll = true
        try {
            for (a in apps) {
                install(context, model, a)
                if (error != null) break
            }
        } finally {
            installingAll = false
        }
        model.check()
    }
}

/**
 * The Watch tab's Setup: what this watch still needs for CMFX, in order (the patched firmware, the App Loader, the
 * bundled apps, their updates), each with its button. Shown while a step is left; gone once all are done.
 */
@Composable
fun SetupSection(model: AppModel, openFirmware: () -> Unit) {
    val context = LocalContext.current
    val state = model.loader
    val stock = state == null
    val noLoader = state != null && state.loader == null
    val loaderOld = state?.loader != null && FirmwareModel.loaderUpdate(state)
    val missing = if (state?.loader != null) BundledApps.missing(state) else BundledApps.all
    val older = if (state?.loader != null) BundledApps.older(state) else emptyList()
    if (!stock && !noLoader && !loaderOld && missing.isEmpty() && older.isEmpty()) return
    val busy = FirmwareModel.flash != null || FirmwareModel.progress != null || BundledApps.installingAll ||
        BundledApps.progress.isNotEmpty() || model.installing

    Section(stringResource(R.string.setup), footer = stringResource(R.string.setup_footer)) {
        // 1. the patched firmware: the stock one has no App Loader
        Step(1, stringResource(R.string.setup_firmware),
            if (stock) stringResource(R.string.setup_firmware_detail) else null, done = !stock,
            action = if (stock) stringResource(R.string.install) else null, enabled = !busy) {
            // the Firmware page has the steps and the warnings (Nothing X closed, the watch charged)
            openFirmware()
        }
        FirmwareModel.flash?.let { f ->
            Text(f.step + (f.percent?.let { " · $it %" } ?: ""), color = Fmc.secondary, style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(progress = { (f.percent ?: 0) / 100f }, modifier = Modifier.fillMaxWidth())
        }
        HorizontalDivider()
        // 2. the App Loader bundled with CMFX
        Step(2, stringResource(R.string.setup_loader), BundledLoader.label, done = !stock && !noLoader && !loaderOld,
            action = when { noLoader -> stringResource(R.string.install); loaderOld -> stringResource(R.string.update); else -> null },
            enabled = !busy && !stock && BundledLoader.pkg != null) {
            model.viewModelScope.launch { FirmwareModel.updateLoader(context, model) }
        }
        FirmwareModel.progress?.let { LinearProgressIndicator(progress = { it.toFloat() }, modifier = Modifier.fillMaxWidth()) }
        HorizontalDivider()
        val ready = state?.loader != null
        // 3. the apps the watch doesn't have
        Step(3, stringResource(R.string.setup_apps),
            if (missing.isEmpty()) null else missing.joinToString(", ") { it.name }, done = ready && missing.isEmpty(),
            action = if (missing.isNotEmpty()) stringResource(R.string.install_n, missing.size) else null,
            enabled = !busy && ready) {
            model.viewModelScope.launch { BundledApps.installAll(context, model, missing) }
        }
        HorizontalDivider()
        // 4. the ones it has older
        Step(4, stringResource(R.string.setup_updates),
            if (older.isEmpty()) null else older.joinToString(", ") { it.name }, done = ready && older.isEmpty(),
            action = if (older.isNotEmpty()) stringResource(R.string.update_n, older.size) else null,
            enabled = !busy && ready) {
            model.viewModelScope.launch { BundledApps.installAll(context, model, older) }
        }
        BundledApps.progress.entries.firstOrNull()?.let { (name, p) ->
            Text(stringResource(R.string.installing_app, name), color = Fmc.secondary, style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(progress = { p.toFloat() }, modifier = Modifier.fillMaxWidth())
        }
        (FirmwareModel.error ?: BundledApps.error)?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Step(n: Int, title: String, detail: String?, done: Boolean, action: String?, enabled: Boolean, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (done) Icon(Icons.Default.CheckCircle, null, Modifier.size(24.dp), tint = Fmc.success)
        else Text("$n", Modifier.width(24.dp), fontWeight = FontWeight.Bold, color = Fmc.secondary)
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fmc.secondary, maxLines = 2) }
        }
        // no button while an earlier step comes first
        if (action != null) Button(onClick, enabled = enabled) { Text(action) }
    }

/** The Apps tab's list of the apps bundled with CMFX: Install, Update or Installed each, and Install all. */
@Composable
fun BundledAppsSection(model: AppModel) {
    val context = LocalContext.current
    val loader = model.listedLoader
    val todo = BundledApps.all.filter { BundledApps.state(it, loader) != BundledApps.State.CURRENT }
    val canInstall = loader?.loader != null && !BundledApps.installingAll && BundledApps.progress.isEmpty()
    Section(stringResource(R.string.bundled_with_cmfx), footer = when {
        loader == null -> stringResource(R.string.connect_to_install_apps)
        loader.loader == null -> stringResource(R.string.bundled_needs_loader)
        else -> stringResource(R.string.bundled_footer)
    }) {
        BundledApps.all.forEachIndexed { i, app ->
            if (i > 0) HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppIcon(app.name)
                Column(Modifier.weight(1f)) {
                    Text(app.name)
                    Text(stringResource(R.string.version_n, versionText(app.header.version)), style = MaterialTheme.typography.bodySmall, color = Fmc.secondary)
                }
                val p = BundledApps.progress[app.name]
                when {
                    p != null -> LinearProgressIndicator(progress = { p.toFloat() }, modifier = Modifier.width(72.dp))
                    else -> when (BundledApps.state(app, loader)) {
                        BundledApps.State.CURRENT -> Text(stringResource(R.string.installed), color = Fmc.secondary, fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodySmall)
                        BundledApps.State.MISSING -> Button({ model.viewModelScope.launch { BundledApps.installAll(context, model, listOf(app)) } },
                            enabled = canInstall) { Text(stringResource(R.string.install)) }
                        BundledApps.State.OLDER -> Button({ model.viewModelScope.launch { BundledApps.installAll(context, model, listOf(app)) } },
                            enabled = canInstall) { Text(stringResource(R.string.update)) }
                    }
                }
            }
        }
        if (todo.size > 1) {
            HorizontalDivider()
            Button({ model.viewModelScope.launch { BundledApps.installAll(context, model, todo) } }, Modifier.fillMaxWidth(), enabled = canInstall) {
                Text(if (BundledApps.installingAll) stringResource(R.string.installing) else stringResource(R.string.install_all, todo.size))
            }
        }
        BundledApps.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}
