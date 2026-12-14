package tools.fmc.companion.hub

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.BuildConfig
import tools.fmc.companion.SecureStore
import tools.fmc.companion.hubkit.ChatsProto
import tools.fmc.companion.hubkit.GeminiProto
import java.net.HttpURLConnection
import java.net.URL

/** Keys: one typed in the app (SecureStore) wins; else the one built in (CI secrets). iOS: Secrets. */
object Secrets {
    private fun store() = SecureStore(Hub.context)
    private fun get(k: String, built: String) = store()[k]?.takeIf { it.isNotEmpty() } ?: built
    var spotifyClient: String
        get() = get("spotify-client", BuildConfig.SPOTIFY_CLIENT_ID)
        set(v) { store()["spotify-client"] = v.ifEmpty { null } }
    var geminiKey: String
        get() = get("gemini-key", BuildConfig.GEMINI_KEY)
        set(v) { store()["gemini-key"] = v.ifEmpty { null } }
    var googleClient: String
        get() = get("google-client", BuildConfig.GOOGLE_CLIENT_ID)
        set(v) { store()["google-client"] = v.ifEmpty { null } }
    val spotifyBuilt get() = BuildConfig.SPOTIFY_CLIENT_ID.isNotEmpty()
    val geminiBuilt get() = BuildConfig.GEMINI_KEY.isNotEmpty()
    val googleBuilt get() = BuildConfig.GOOGLE_CLIENT_ID.isNotEmpty()
}

// The watch's Gemini app (the chats app in assistant mode; iOS Gemini.swift). The user's own Gemini API key
// (aistudio.google.com), streamed answers word by word into the watch's bubbles.

object Gemini : WatchService {
    override val app = "Gemini"
    const val defaultModel = "gemini-3.5-flash-lite"
    val efforts = listOf("MINIMAL" to "Minimal", "LOW" to "Low", "MEDIUM" to "Medium", "HIGH" to "High")
    private const val NEW_CHAT = 1
    private const val KEEP = 3

    private fun prefs() = Hub.context.getSharedPreferences("gemini", Context.MODE_PRIVATE)
    var model: String
        get() = prefs().getString("model", defaultModel)!!
        set(v) = prefs().edit().putString("model", v).apply()
    var effort: String
        get() = prefs().getString("effort", "MINIMAL")!!
        set(v) = prefs().edit().putString("effort", v).apply()

    @Volatile var models: List<String> = emptyList(); private set
    @Volatile var status: String? = null; private set

    private val one = Dispatchers.Default.limitedParallelism(1)
    private var answering: Job? = null
    private var asking: String? = null
    private var current: Int? = null

    private class Turn(val user: Boolean, val text: String)
    private class Convo(val id: Int, val turns: MutableList<Turn>)

    /** The last 3 conversations, newest first (kept on the phone, as on iOS). */
    private val convos: MutableList<Convo> by lazy {
        runCatching {
            val a = JSONArray(prefs().getString("convos", "[]"))
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i); val t = o.getJSONArray("turns")
                Convo(o.getInt("id"), (0 until t.length()).map { Turn(t.getJSONObject(it).getBoolean("user"), t.getJSONObject(it).getString("text")) }.toMutableList())
            }.toMutableList()
        }.getOrDefault(mutableListOf())
    }

    private fun save() {
        val a = JSONArray()
        for (c in convos) a.put(JSONObject().put("id", c.id).put("turns", JSONArray().apply {
            c.turns.forEach { put(JSONObject().put("user", it.user).put("text", it.text)) }
        }))
        prefs().edit().putString("convos", a.toString()).apply()
    }

    override fun receive(context: Context, m: ByteArray) {
        val ask = ChatsProto.parse(m) ?: return
        Hub.scope.launch(one) {
            val p = picking
            if (ask is ChatsProto.Ask.Open && p != null) return@launch picked(p, ask.id)
            when (ask) {
                ChatsProto.Ask.Ready -> { picking = null; send(list()) }
                is ChatsProto.Ask.Open -> {
                    current = if (ask.id == NEW_CHAT) null else ask.id
                    val c = convos.firstOrNull { it.id == ask.id }
                    send(if (c != null) chat(c) else listOf(ChatsProto.open(NEW_CHAT, "Gemini")))
                }
                is ChatsProto.Ask.Send -> {
                    // the … menu's model and thinking: a picker
                    if (ask.text.startsWith("\u2022 Model") || ask.text.startsWith("\u2022 Thinking")) {
                        picking = if (ask.text.startsWith("\u2022 Model")) Pick.MODEL else Pick.EFFORT
                        pickPage = 0
                        return@launch sendPick()
                    }
                    // the watch asks again when it heard nothing for a while: the same question still answering is kept
                    if (ask.text == asking && answering != null) return@launch send(quick())
                    if (ask.id != NEW_CHAT && convos.any { it.id == ask.id }) current = ask.id
                    answering?.cancel()
                    asking = ask.text
                    answering = Hub.scope.launch(one) { answer(ask.text); answering = null; asking = null }
                }
                is ChatsProto.Ask.Remove -> {
                    convos.removeAll { it.id == ask.id }
                    if (current == ask.id) current = null
                    save()
                    send(list())
                }
                else -> {}
            }
        }
    }

    private suspend fun send(msgs: List<ByteArray>) { runCatching { Hub.send(app, msgs) } }

    /** The watch's … menu: a few prompts, then the model and the thinking effort (each opens a picker). */
    private fun quick(): List<ByteArray> = ChatsProto.quick(GeminiProto.prompts.take(4) +
        listOf("\u2022 Model: ${short(model)}", "\u2022 Thinking: ${efforts.firstOrNull { it.first == effort }?.second ?: effort}"))

    /** A model's name as the watch's rows fit it. */
    private fun short(m: String) = m.removePrefix("gemini-")

    /** A picker open on the watch (from its … menu): which, and the page of models shown. */
    private enum class Pick { MODEL, EFFORT }
    private var picking: Pick? = null
    private var pickPage = 0
    /** Rows a page of models shows (with the More row: the watch's 12); More's id. */
    private const val PER_PAGE = 11
    private const val MORE = 251

    /** The models to pick from: the key's, else the one in use. */
    private val choices get() = if (model in models) models else listOf(model) + models

    private suspend fun sendPick() {
        val rows = mutableListOf<ChatsProto.Row>()
        when (picking) {
            Pick.MODEL -> {
                if (models.isEmpty()) loadModels()
                val all = choices
                val pages = maxOf(1, (all.size + PER_PAGE - 1) / PER_PAGE)
                if (pickPage >= pages) pickPage = 0
                all.drop(pickPage * PER_PAGE).take(PER_PAGE).forEachIndexed { k, m ->
                    rows += ChatsProto.Row(2 + k, name = short(m), preview = if (m == model) "In use" else m)
                }
                if (pages > 1) rows += ChatsProto.Row(MORE, name = if (pickPage + 1 < pages) "More\u2026" else "Back to the start",
                    preview = "Page ${pickPage + 1} of $pages")
            }
            Pick.EFFORT -> efforts.forEachIndexed { k, (v, t) ->
                rows += ChatsProto.Row(2 + k, name = t, preview = if (v == effort) "In use" else "Thinking")
            }
            null -> return
        }
        send(listOf(ChatsProto.picker(if (picking == Pick.MODEL) "Model" else "Thinking")) + ChatsProto.list(rows))
    }

    /** A picker's row tapped: the choice kept, and the watch back in the conversation. */
    private suspend fun picked(p: Pick, id: Int) {
        if (id == MORE) { pickPage++; return sendPick() }
        val k = id - 2
        when (p) {
            Pick.MODEL -> choices.getOrNull(pickPage * PER_PAGE + k)?.let { model = it }
            Pick.EFFORT -> efforts.getOrNull(k)?.let { effort = it.first }
        }
        picking = null
        val c = current?.let { cid -> convos.firstOrNull { it.id == cid } }
        send((if (c != null) chat(c) else listOf(ChatsProto.open(NEW_CHAT, "Gemini"))) + quick())
    }

    private fun list(): List<ByteArray> {
        val rows = mutableListOf(ChatsProto.Row(NEW_CHAT, name = "New chat", preview = "Ask anything", isNew = true))
        for (c in convos) rows += ChatsProto.Row(c.id, name = c.turns.firstOrNull { it.user }?.text ?: "Chat",
            preview = c.turns.lastOrNull { !it.user }?.text ?: "")
        return ChatsProto.list(rows) + quick()
    }

    private fun chat(c: Convo): List<ByteArray> {
        val bubbles = c.turns.flatMap { t -> ChatsProto.chunks(GeminiProto.clean(t.text), GeminiProto.bubble).map { ChatsProto.Bubble(t.user, ChatsProto.plain, it) } }
        return ChatsProto.chat(c.id, "Gemini", bubbles.takeLast(10))
    }

    private suspend fun answer(prompt: String) {
        val s = GeminiProto.Streamer()
        val c: Convo = current?.let { id -> convos.firstOrNull { it.id == id } }?.also { convos.remove(it) }
            ?: Convo((2..250).first { id -> convos.none { it.id == id } }, mutableListOf())
        val fresh = c.turns.isEmpty()
        c.turns += Turn(true, prompt)
        convos.add(0, c)
        while (convos.size > KEEP) convos.removeAt(convos.lastIndex)
        current = c.id
        save()
        try {
            Hub.send(app, if (fresh) chat(c) else quick())
            if (Secrets.geminiKey.isEmpty()) { Hub.send(app, s.feed("Add your Gemini API key in CMFX on the phone.")); return }
            val full = StringBuilder()
            stream(c.turns) { piece ->
                full.append(piece)
                Hub.send(app, s.feed(piece))
            }
            Hub.send(app, s.finish())
            c.turns += Turn(false, full.toString().ifEmpty { "(no answer)" })
            while (c.turns.size > 20) c.turns.removeAt(0)
            save()
            runCatching { Hub.send(app, list()) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            status = e.message
            runCatching { Hub.send(app, s.feed(" (error: ${e.message})")) }
        }
    }

    private fun request(turns: List<Turn>, quick: Boolean): HttpURLConnection {
        val body = JSONObject()
            .put("contents", JSONArray().apply { turns.forEach { put(JSONObject().put("role", if (it.user) "user" else "model").put("parts", JSONArray().put(JSONObject().put("text", it.text)))) } })
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text",
                "You answer on a small round watch. Plain sentences, no markdown, no lists, no emoji. At most 60 words."))))
        if (quick) body.put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingLevel", effort)))
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.connectTimeout = 15_000; c.readTimeout = 30_000; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", Secrets.geminiKey)
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        return c
    }

    private suspend fun stream(turns: List<Turn>, piece: suspend (String) -> Unit) {
        val c = withContext(Dispatchers.IO) {
            var c = request(turns, true)
            // a model without that thinking setting: ask again without it
            if (c.responseCode == 400) { c.disconnect(); c = request(turns, false) }
            c
        }
        try {
            if (withContext(Dispatchers.IO) { c.responseCode } != 200) throw HubError("Gemini ${c.responseCode}")
            val r = c.inputStream.bufferedReader()
            while (true) {
                val line = withContext(Dispatchers.IO) { r.readLine() } ?: break
                if (!line.startsWith("data: ")) continue
                val j = runCatching { JSONObject(line.substring(6)) }.getOrNull() ?: continue
                val cands = j.optJSONArray("candidates") ?: continue
                for (i in 0 until cands.length()) {
                    val parts = cands.getJSONObject(i).optJSONObject("content")?.optJSONArray("parts") ?: continue
                    for (k in 0 until parts.length()) {
                        val p = parts.getJSONObject(k)
                        if (p.optBoolean("thought")) continue
                        p.optString("text").takeIf { it.isNotEmpty() }?.let { piece(it) }
                    }
                }
            }
        } finally { c.disconnect() }
    }

    /** The page's "Check the key": one tiny request. */
    suspend fun check() {
        status = null
        status = withContext(Dispatchers.IO) {
            runCatching {
                val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$model").openConnection() as HttpURLConnection
                c.setRequestProperty("x-goog-api-key", Secrets.geminiKey)
                c.connectTimeout = 15_000
                val code = c.responseCode
                if (code == 200) "The key works: $model answers." else {
                    val msg = runCatching { JSONObject(c.errorStream.bufferedReader().readText()).getJSONObject("error").getString("message") }.getOrNull()
                    "Gemini $code: ${msg ?: "the key was refused"}"
                }
            }.getOrElse { it.message }
        }
    }

    /** The models the key may use that answer with generateContent, newest names first. */
    suspend fun loadModels() {
        if (Secrets.geminiKey.isEmpty()) return
        models = withContext(Dispatchers.IO) {
            runCatching {
                val c = URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200").openConnection() as HttpURLConnection
                c.setRequestProperty("x-goog-api-key", Secrets.geminiKey)
                val a = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("models")
                (0 until a.length()).mapNotNull { i ->
                    val m = a.getJSONObject(i)
                    val name = m.optString("name").removePrefix("models/")
                    val methods = m.optJSONArray("supportedGenerationMethods")?.let { ms -> (0 until ms.length()).map { ms.getString(it) } }.orEmpty()
                    name.takeIf { it.isNotEmpty() && "embedding" !in it && "aqa" !in it && "tts" !in it && "image" !in it && "generateContent" in methods }
                }.sortedDescending()
            }.getOrDefault(emptyList())
        }
    }
}
