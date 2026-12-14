import Foundation
import HubKit
import UIKit

// The watch's Gemini app (the chats app in assistant mode; hosts/aihost.py is the reference). The user's own
// Gemini API key (aistudio.google.com), streamed answers word by word into the watch's bubbles.

@MainActor @Observable final class GeminiService: WatchService {
    static let app = "Gemini"
    /// The defaults: the fast, small model with as little thinking as it allows.
    static let defaultModel = "gemini-3.5-flash-lite", defaultEffort = Effort.minimal
    /// The page's pickers.
    var model = UserDefaults.standard.string(forKey: "gemini-model") ?? GeminiService.defaultModel {
        didSet { UserDefaults.standard.set(model, forKey: "gemini-model") }
    }
    var effort = UserDefaults.standard.string(forKey: "gemini-effort").flatMap(Effort.init) ?? GeminiService.defaultEffort {
        didSet { UserDefaults.standard.set(effort.rawValue, forKey: "gemini-effort") }
    }
    /// The models the key can stream answers from (`models.list`), for the picker; the chosen one is always in it.
    private(set) var models: [String] = []

    /// Gemini's `thinkingLevel`. A model that refuses a level gets the question again without one.
    enum Effort: String, CaseIterable, Identifiable {
        case minimal = "MINIMAL", low = "LOW", medium = "MEDIUM", high = "HIGH"
        var id: String { rawValue }
        var title: String {
            switch self {
            case .minimal: "Minimal"
            case .low: "Low"
            case .medium: "Medium"
            case .high: "High"
            }
        }
    }

    var status: String?
    private var answering: Task<Void, Never>?
    private var asking: String?

    /// A conversation kept on the phone (the last 3); its id is the watch's row id.
    struct Convo: Codable { var id: UInt8; var turns: [Turn] }
    struct Turn: Codable { var user: Bool; var text: String }
    private static let key = "gemini-convos", keep = 3, newChat: UInt8 = 1
    /// newest first
    private var convos: [Convo] = (UserDefaults.standard.data(forKey: key))
        .flatMap { try? JSONDecoder().decode([Convo].self, from: $0) } ?? []
    /// the conversation answers go to (nil: the watch's New chat, made on its first question)
    private var current: UInt8?

    /// The watch's … menu: a few prompts, then the model and the thinking effort (each opens a picker).
    private func quick() -> [Data] {
        ChatsProto.quick(Array(GeminiProto.prompts.prefix(4)) + ["\u{2022} Model: \(Self.short(model))", "\u{2022} Thinking: \(effort.title)"])
    }

    /// A model's name as the watch's rows fit it.
    private static func short(_ m: String) -> String { m.hasPrefix("gemini-") ? String(m.dropFirst(7)) : m }

    /// A picker open on the watch (from its … menu): which, and the page of models shown.
    private enum Pick { case model, effort }
    private var picking: Pick?
    private var pickPage = 0
    /// Rows a page of models shows (with the More row: the watch's 12); More's id.
    private static let perPage = 11, more: UInt8 = 251

    /// The models to pick from: the key's, else the one in use.
    private var choices: [String] { models.contains(model) ? models : [model] + models }

    private func sendPick() async {
        var rows: [ChatsProto.Row] = []
        switch picking {
        case .model?:
            if models.isEmpty { await loadModels() }
            let all = choices, pages = max(1, (all.count + Self.perPage - 1) / Self.perPage)
            if pickPage >= pages { pickPage = 0 }
            for (k, m) in all.dropFirst(pickPage * Self.perPage).prefix(Self.perPage).enumerated() {
                rows.append(.init(id: UInt8(2 + k), name: Self.short(m), preview: m == model ? "In use" : m))
            }
            if pages > 1 {
                rows.append(.init(id: Self.more, name: pickPage + 1 < pages ? "More\u{2026}" : "Back to the start",
                                  preview: "Page \(pickPage + 1) of \(pages)"))
            }
        case .effort?:
            for (k, e) in Effort.allCases.enumerated() {
                rows.append(.init(id: UInt8(2 + k), name: e.title, preview: e == effort ? "In use" : "Thinking"))
            }
        case nil: return
        }
        try? await Hub.shared.send(Self.app, [ChatsProto.picker(picking == .model ? "Model" : "Thinking")] + ChatsProto.list(rows))
    }

    /// A picker's row tapped: the choice kept, and the watch back in the conversation.
    private func picked(_ p: Pick, _ id: UInt8) {
        if id == Self.more {
            pickPage += 1
            Task { await sendPick() }
            return
        }
        let k = Int(id) - 2
        switch p {
        case .model:
            let all = choices, i = pickPage * Self.perPage + k
            if all.indices.contains(i) { model = all[i] }
        case .effort:
            if Effort.allCases.indices.contains(k) { effort = Effort.allCases[k] }
        }
        picking = nil
        if let id = current, let c = convos.first(where: { $0.id == id }) { send(chat(c) + quick()) }
        else { send([ChatsProto.open(Self.newChat, title: "Gemini")] + quick()) }
    }

    func receive(_ m: Data) {
        guard let ask = ChatsProto.parse(m) else { return }
        if case .open(let id) = ask, let p = picking { return picked(p, id) }
        switch ask {
        case .ready:
            picking = nil
            send(list())
        case .open(let id):
            current = id == Self.newChat ? nil : id
            if let c = convos.first(where: { $0.id == id }) { send(chat(c)) }
            else { send([ChatsProto.open(Self.newChat, title: "Gemini")]) }
        case .send(_, let text) where text.hasPrefix("\u{2022} Model") || text.hasPrefix("\u{2022} Thinking"):
            picking = text.hasPrefix("\u{2022} Model") ? .model : .effort
            pickPage = 0
            Task { await sendPick() }
        case .send(let id, let text):
            // the watch asks again when it heard nothing for a while: the same question still being answered is kept
            if text == asking, answering != nil { return send(quick()) }
            if id != Self.newChat, convos.contains(where: { $0.id == id }) { current = id }
            answering?.cancel()
            asking = text
            answering = Task { await answer(text); self.answering = nil; self.asking = nil }
        case .remove(let id):
            // a conversation deleted on the watch
            convos.removeAll { $0.id == id }
            if current == id { current = nil }
            save()
            send(list())
        case .tap, .credit, .stop, .filter, .react, .replyTo, .delete, .ownItem, .ownDelete, .ownHave: break
        }
    }

    /// The page's "Check the key": one tiny question.
    func check() async {
        status = nil
        var req = URLRequest(url: URL(string: "https://generativelanguage.googleapis.com/v1beta/models/\(model)")!)
        req.timeoutInterval = 15
        req.setValue(Secrets.geminiKey, forHTTPHeaderField: "x-goog-api-key")
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            if code == 200 { status = "The key works: \(model) answers." }
            else {
                let msg = ((try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["error"] as? [String: Any])?["message"] as? String
                status = "Gemini \(code): \(msg ?? "the key was refused")"
            }
        } catch { status = error.localizedDescription }
    }

    private func send(_ msgs: [Data]) { Task { try? await Hub.shared.send(Self.app, msgs) } }

    private func list() -> [Data] {
        var new = ChatsProto.Row(id: Self.newChat, name: "New chat", preview: "Ask anything")
        new.isNew = true // the watch's + button
        var rows = [new]
        for c in convos {
            rows.append(.init(id: c.id, name: c.turns.first { $0.user }?.text ?? "Chat",
                              preview: c.turns.last { !$0.user }?.text ?? ""))
        }
        return ChatsProto.list(rows) + quick()
    }

    /// `H` and the conversation's last 10 bubbles.
    private func chat(_ c: Convo) -> [Data] {
        let bubbles = c.turns.flatMap { t in ChatsProto.chunks(GeminiProto.clean(t.text), GeminiProto.bubble).map { (me: t.user, kind: ChatsProto.plain, text: $0) } }
        return ChatsProto.chat(c.id, title: "Gemini", Array(bubbles.suffix(10)))
    }

    private func save() {
        if let d = try? JSONEncoder().encode(convos) { UserDefaults.standard.set(d, forKey: Self.key) }
    }

    private func answer(_ prompt: String) async {
        // the answer may take a while; iOS gives a woken app a few seconds unless it asks for more
        let bg = UIApplication.shared.beginBackgroundTask(withName: "gemini")
        defer { UIApplication.shared.endBackgroundTask(bg) }
        var s = GeminiProto.Streamer()
        // the conversation, moved to the front (a new one for New chat; the oldest beyond 3 goes)
        var c: Convo
        if let id = current, let i = convos.firstIndex(where: { $0.id == id }) {
            c = convos.remove(at: i)
        } else {
            let used = Set(convos.map(\.id))
            c = Convo(id: (2...250).map(UInt8.init).first { !used.contains($0) } ?? 2, turns: [])
        }
        let fresh = c.turns.isEmpty
        c.turns.append(Turn(user: true, text: prompt))
        convos.insert(c, at: 0)
        convos = Array(convos.prefix(Self.keep))
        current = c.id
        save()
        do {
            // the watch hears at once that the phone has it: a New chat takes its id, else a harmless Q
            if fresh { try await Hub.shared.send(Self.app, chat(c)) }
            else { try await Hub.shared.send(Self.app, quick()) }
            guard !Secrets.geminiKey.isEmpty else {
                try await Hub.shared.send(Self.app, s.feed("Add your Gemini API key in CMFX on the iPhone."))
                return
            }
            var full = ""
            for try await piece in stream(c.turns) {
                full += piece
                try await Hub.shared.send(Self.app, s.feed(piece))
            }
            try await Hub.shared.send(Self.app, s.finish())
            if let i = convos.firstIndex(where: { $0.id == c.id }) {
                convos[i].turns.append(Turn(user: false, text: full.isEmpty ? "(no answer)" : full))
                convos[i].turns = Array(convos[i].turns.suffix(20))
                save()
            }
            // the list on the watch: this conversation first
            try? await Hub.shared.send(Self.app, list())
        } catch is CancellationError {
        } catch {
            status = error.localizedDescription
            try? await Hub.shared.send(Self.app, s.feed(" (error: \(error.localizedDescription))"))
        }
    }

    /// The models the key may use that answer with `generateContent`, newest names first.
    func loadModels() async {
        guard !Secrets.geminiKey.isEmpty else { return }
        var req = URLRequest(url: URL(string: "https://generativelanguage.googleapis.com/v1beta/models?pageSize=200")!)
        req.timeoutInterval = 15
        req.setValue(Secrets.geminiKey, forHTTPHeaderField: "x-goog-api-key")
        guard let (data, _) = try? await URLSession.shared.data(for: req),
              let list = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["models"] as? [[String: Any]]
        else { return }
        let names = list.compactMap { m -> String? in
            guard let name = (m["name"] as? String)?.replacingOccurrences(of: "models/", with: ""),
                  !name.contains("embedding"), !name.contains("aqa"), !name.contains("tts"), !name.contains("image"),
                  (m["supportedGenerationMethods"] as? [String])?.contains("generateContent") == true else { return nil }
            return name
        }
        models = names.sorted { $0.localizedStandardCompare($1) == .orderedDescending }
    }

    private func request(_ turns: [Turn], quick: Bool) -> URLRequest {
        var body: [String: Any] = [
            "contents": turns.map { ["role": $0.user ? "user" : "model", "parts": [["text": $0.text]]] },
            "systemInstruction": ["parts": [["text":
                "You answer on a small round watch. Plain sentences, no markdown, no lists, no emoji. At most 60 words."]]],
        ]
        // the page's effort (minimal by default: quick answers); without it when the model refused it
        if quick { body["generationConfig"] = ["thinkingConfig": ["thinkingLevel": effort.rawValue]] }
        var req = URLRequest(url: URL(string:
            "https://generativelanguage.googleapis.com/v1beta/models/\(model):streamGenerateContent?alt=sse")!)
        req.httpMethod = "POST"
        req.timeoutInterval = 30
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(Secrets.geminiKey, forHTTPHeaderField: "x-goog-api-key")
        req.httpBody = try? JSONSerialization.data(withJSONObject: body)
        return req
    }

    private func stream(_ turns: [Turn]) -> AsyncThrowingStream<String, Error> {
        AsyncThrowingStream { c in
            let t = Task {
                do {
                    var (bytes, resp) = try await URLSession.shared.bytes(for: self.request(turns, quick: true))
                    var code = (resp as? HTTPURLResponse)?.statusCode ?? 0
                    if code == 400 {
                        // a model without that thinking setting: ask again without it
                        (bytes, resp) = try await URLSession.shared.bytes(for: self.request(turns, quick: false))
                        code = (resp as? HTTPURLResponse)?.statusCode ?? 0
                    }
                    guard code == 200 else { throw HubError.failed("Gemini \(code)") }
                    for try await line in bytes.lines where line.hasPrefix("data: ") {
                        guard let j = try? JSONSerialization.jsonObject(with: Data(line.dropFirst(6).utf8)) as? [String: Any]
                        else { continue }
                        for cand in j["candidates"] as? [[String: Any]] ?? [] {
                            for p in ((cand["content"] as? [String: Any])?["parts"] as? [[String: Any]]) ?? [] {
                                // thought summaries are not the answer
                                if p["thought"] as? Bool == true { continue }
                                if let t = p["text"] as? String { c.yield(t) }
                            }
                        }
                    }
                    c.finish()
                } catch { c.finish(throwing: error) }
            }
            c.onTermination = { _ in t.cancel() }
        }
    }
}
