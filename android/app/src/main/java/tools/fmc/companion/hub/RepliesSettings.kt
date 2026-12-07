package tools.fmc.companion.hub

import android.content.Context

/** Watch Replies' settings: a few fixed values, nothing that grows. */
class RepliesSettings(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("replies", Context.MODE_PRIVATE)

    /** Chat apps turned off (packages). */
    var off: Set<String>
        get() = p.getStringSet("off", emptySet()).orEmpty()
        set(v) = p.edit().putStringSet("off", v).apply()

    /** Other answerable apps the user added (shown with the generic icon). */
    var otherApps: Set<String>
        get() = p.getStringSet("other", emptySet()).orEmpty()
        set(v) = p.edit().putStringSet("other", v.take(8).toSet()).apply()

    var quickReplies: List<String>
        get() = p.getString("quick", null)?.split('\n')?.filter { it.isNotBlank() } ?: listOf("Ok", "On my way", "Thanks!")
        set(v) = p.edit().putString("quick", v.map { it.replace('\n', ' ').trim() }.filter { it.isNotEmpty() }.take(3).joinToString("\n")).apply()

    /** Text and bubble size on the watch, percent. */
    var textSize: Int
        get() = p.getInt("text", 100)
        set(v) = p.edit().putInt("text", v.coerceIn(50, 200)).apply()
    var bubbleSize: Int
        get() = p.getInt("bubble", 100)
        set(v) = p.edit().putInt("bubble", v.coerceIn(50, 200)).apply()

    /** The watch keyboard's two layouts (hold Space to switch): 0 English, 1 Arabic, 2 Hindi; the second may be 3, none. */
    var keyboard1: Int
        get() = p.getInt("kb1", 0).coerceIn(0, 2)
        set(v) = p.edit().putInt("kb1", v.coerceIn(0, 2)).apply()
    var keyboard2: Int
        get() = p.getInt("kb2", 1).coerceIn(0, 3).let { if (it == keyboard1) 3 else it }
        set(v) = p.edit().putInt("kb2", v.coerceIn(0, 3)).apply()

    companion object {
        val keyboards = listOf("English", "Arabic", "Hindi", "None")
        /** The chat apps Watch Replies knows, with their names. */
        val chatApps = listOf(
            "com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp Business", "com.facebook.orca" to "Messenger",
            "org.telegram.messenger" to "Telegram", "com.instagram.android" to "Instagram", "com.twitter.android" to "X",
            "com.discord" to "Discord",
        )
    }
}
