package tools.fmc.companion.hub

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.cmfx.CRow
import app.cmfx.Card
import app.cmfx.Note
import app.cmfx.Pill
import app.cmfx.Secondary
import app.cmfx.SwitchRow
import app.cmfx.pal
import kotlinx.coroutines.delay
import tools.fmc.companion.AppModel
import tools.fmc.companion.Bar
import tools.fmc.companion.R

// Watch Replies' page (More › Hub): its state, notification access, the chat apps, quick replies, keyboards, text size.

@Composable
fun RepliesPage(model: AppModel, back: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { RepliesSettings(context) }
    var access by remember { mutableStateOf(false) }
    // the switch is in Android's settings: read again on coming back
    LifecycleResumeEffect(Unit) {
        access = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
        onPauseOrDispose {}
    }
    var open by remember { mutableStateOf(Replies.open) }
    var count by remember { mutableIntStateOf(Replies.count) }
    LaunchedEffect(Unit) {
        while (true) {
            open = Replies.open
            count = Replies.count
            delay(1000)
        }
    }

    Column {
        Bar(stringResource(R.string.replies_title), back)
        LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
            item {
                Box(Modifier.padding(horizontal = 16.dp)) {
                    Note(if (!model.services) stringResource(R.string.replies_no_watch) else stringResource(R.string.replies_about),
                        if (!model.services) "warn" else "info")
                }
            }
            item {
                Card {
                    CRow(stringResource(R.string.replies_title), stringResource(R.string.n_chats, count), first = true) {
                        Pill(stringResource(if (open) R.string.replies_on_watch else R.string.replies_not_on_watch), if (open) "good" else "muted")
                    }
                    CRow(stringResource(R.string.notification_access),
                        if (access) "" else stringResource(R.string.restricted_hint),
                        onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) {
                        Pill(stringResource(if (access) R.string.notification_access_on else R.string.notification_access_off), if (access) "good" else "warn")
                    }
                    // sideloaded apps: Android 13+ greys out notification access until this is allowed
                    if (!access) CRow(stringResource(R.string.app_info), "") {
                        Secondary(stringResource(R.string.open)) {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                        }
                    }
                }
            }
            item {
                var off by remember { mutableStateOf(settings.off) }
                Card(stringResource(R.string.chat_apps)) {
                    RepliesSettings.chatApps.forEachIndexed { i, (pkg, name) ->
                        SwitchRow(name, "", pkg !in off, first = i == 0) { on ->
                            off = if (on) off - pkg else off + pkg
                            settings.off = off
                            Replies.refresh(context)
                        }
                    }
                }
            }
            item {
                var text by remember { mutableStateOf(settings.quickReplies.joinToString("\n")) }
                Card(stringResource(R.string.quick_replies), footer = stringResource(R.string.quick_replies_hint)) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 3, maxLines = 3)
                    }
                    CRow("", "") {
                        Secondary(stringResource(R.string.save)) {
                            settings.quickReplies = text.lines()
                            text = settings.quickReplies.joinToString("\n")
                            Replies.refresh(context)
                        }
                    }
                }
            }
            item {
                var kb1 by remember { mutableIntStateOf(settings.keyboard1) }
                var kb2 by remember { mutableIntStateOf(settings.keyboard2) }
                var size by remember { mutableIntStateOf(settings.textSize) }
                Card(stringResource(R.string.on_the_watch_title), footer = stringResource(R.string.dictation_note)) {
                    Choice(stringResource(R.string.keyboard_first), kb1, listOf(0, 1, 2), first = true) {
                        kb1 = it; settings.keyboard1 = it; kb2 = settings.keyboard2; Replies.refresh(context)
                    }
                    Choice(stringResource(R.string.keyboard_second), kb2, listOf(3) + listOf(0, 1, 2).filter { it != kb1 }) {
                        kb2 = it; settings.keyboard2 = it; Replies.refresh(context)
                    }
                    CRow(stringResource(R.string.text_size), "") { Text("$size %", color = pal.muted, fontSize = 14.sp) }
                    Slider(size.toFloat(), { size = (it / 10).toInt() * 10 }, Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp),
                        valueRange = 70f..150f,
                        colors = SliderDefaults.colors(thumbColor = pal.accent, activeTrackColor = pal.accent, inactiveTrackColor = pal.trackOff),
                        onValueChangeFinished = { settings.textSize = size; settings.bubbleSize = size; Replies.refresh(context) })
                }
            }
        }
    }
}

@Composable
private fun Choice(title: String, value: Int, options: List<Int>, first: Boolean = false, pick: (Int) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    CRow(title, "", first, onClick = { menu = true }) {
        Box {
            Text(RepliesSettings.keyboards[value], color = pal.accent, fontSize = 14.sp)
            DropdownMenu(menu, { menu = false }) {
                options.forEach { o -> DropdownMenuItem({ Text(RepliesSettings.keyboards[o]) }, { menu = false; pick(o) }) }
            }
        }
    }
}
