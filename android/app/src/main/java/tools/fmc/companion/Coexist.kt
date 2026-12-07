package tools.fmc.companion

import android.content.Context

// CMFX next to FMC Companion (fmctools/companion, package tools.fmc.companion): both hold the same Bluetooth link and
// both hear every message the watch apps send. Two answers to one service request (weather, calendar, http …) would
// reach the watch, the second read as the answer to its next request. So while FMC Companion answers them, CMFX
// leaves the service requests and background jobs to it and keeps only its own: the Hub's apps (Spotify, Maps,
// WhatsApp …) and Watch Replies, which FMC Companion doesn't know.

object Coexist {
    const val FMC_COMPANION = "tools.fmc.companion"

    fun fmcInstalled(c: Context) = runCatching { c.packageManager.getPackageInfo(FMC_COMPANION, 0); true }.getOrDefault(false)

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("coexist", Context.MODE_PRIVATE)

    /** FMC Companion answers the watch apps' service requests (by default while it is installed). */
    fun fmcAnswers(c: Context): Boolean = fmcInstalled(c) && prefs(c).getBoolean("fmcAnswers", true)

    fun setFmcAnswers(c: Context, on: Boolean) = prefs(c).edit().putBoolean("fmcAnswers", on).apply()
}
