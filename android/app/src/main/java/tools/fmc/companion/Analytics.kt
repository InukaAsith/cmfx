package tools.fmc.companion

import android.content.Context

// CMFX sends no usage data anywhere (as on iOS). FMC Companion's Aptabase counts are gone; the calls stay as no-ops,
// so the code taken from it reads the same.
object Analytics {
    fun start(context: Context) {}
    fun track(name: String, props: Map<String, String> = emptyMap()) {}
}
