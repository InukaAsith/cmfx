import Foundation
import HubKit
import UIKit

// The watch's Gemini app (the chats app in assistant mode; hosts/aihost.py is the reference). The user's own
// Gemini API key (aistudio.google.com), streamed answers word by word into the watch's bubbles.

@MainActor @Observable final class GeminiService: WatchService {
    static let app = "Gemini"
    /// The free tier's models (aistudio.google.com/docs/pricing, December 2026), best first: id, the watch's name.
    static let free: [(id: String, name: String)] = [
        ("gemini-4-hydrogen", "4 Hydrogen"), ("gemini-3.8-flash", "3.8 Flash"),
        ("gemini-3.6-flash", "3.6 Flash"), ("gemini-3.5-flash-lite", "3.5 Flash-Lite"),
    ]
    /// The defaults: the newest free Flash, thinking a little.
    static let defaultModel = "gemini-3.8-flash", defaultEffort = Effort.low
    /// The page's pickers. A model no longer on the free tier goes back to the default; an effort the model does not
    /// take moves to the nearest it does.
    var model = UserDefaults.standard.string(forKey: "gemini-model")
        .flatMap { m in GeminiService.free.contains { $0.id == m } ? m : nil } ?? GeminiService.defaultModel {
        didSet {
            UserDefaults.standard.set(model, forKey: "gemini-model")
            effort = Self.fit(effort, model)
        }
    }
    var effort = GeminiService.fit(UserDefaults.standard.string(forKey: "gemini-effort").flatMap(Effort.init) ?? GeminiService.defaultEffort,
                                   UserDefaults.standard.string(forKey: "gemini-model") ?? GeminiService.defaultModel) {
        didSet { UserDefaults.standard.set(effort.rawValue, forKey: "gemini-effort") }
    }
    /// The models to pick from: the free ones.
    var models: [String] { Self.free.map(\.id) }

    /// Gemini's `thinkingLevel`. A model that refuses a level gets the question again without one.
    enum Effort: String, CaseIterable, Identifiable {
        case minimal = "MINIMAL", low = "LOW", medium = "MEDIUM", high = "HIGH", xhigh = "XHIGH"
        var id: String { rawValue }
        var title: String {
            switch self {
            case .minimal: "Minimal"
            case .low: "Low"
            case .medium: "Medium"
            case .high: "High"
            case .xhigh: "Extra high"
            }
        }
    }

    /// The levels a model takes (aistudio.google.com/docs/thinking): Hydrogen low to extra high, 3.8 Flash no minimal.
    static func efforts(_ model: String) -> [Effort] {
        switch model {
        case "gemini-4-hydrogen": [.low, .medium, .high, .xhigh]
        case "gemini-3.8-flash": [.low, .medium, .high]
        default: [.minimal, .low, .medium, .high]
        }
    }

    /// `e`, or the nearest level `model` takes.
    static func fit(_ e: Effort, _ model: String) -> Effort {
        let ok = efforts(model), all = Effort.allCases
        if ok.contains(e) { return e }
        let i = all.firstIndex(of: e)!
        return ok.min { abs(all.firstIndex(of: $0)! - i) < abs(all.firstIndex(of: $1)! - i) } ?? e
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

    /// The watch's … menu: the model and the thinking effort (each opens a picker), nothing else.
    private func quick() -> [Data] {
        ChatsProto.quick(["\u{2022} Model: \(Self.short(model))", "\u{2022} Thinking: \(effort.title)"])
    }

    /// A model's name as the watch's rows fit it.
    static func short(_ m: String) -> String {
        free.first { $0.id == m }?.name ?? (m.hasPrefix("gemini-") ? String(m.dropFirst(7)) : m)
    }

    /// A picker open on the watch (from its … menu): which.
    private enum Pick { case model, effort }
    private var picking: Pick?

    private func sendPick() async {
        var rows: [ChatsProto.Row] = []
        switch picking {
        case .model?:
            for (k, m) in models.enumerated() {
                rows.append(.init(id: UInt8(2 + k), name: Self.short(m), preview: m == model ? "In use" : "Free"))
            }
        case .effort?:
            for (k, e) in Self.efforts(model).enumerated() {
                rows.append(.init(id: UInt8(2 + k), name: e.title, preview: e == effort ? "In use" : "Thinking"))
            }
        case nil: return
        }
        try? await Hub.shared.send(Self.app, [ChatsProto.picker(picking == .model ? "Model" : "Thinking")] + ChatsProto.list(rows))
    }

    /// A picker's row tapped: the choice kept, and the watch back in the conversation.
    private func picked(_ p: Pick, _ id: UInt8) {
        let k = Int(id) - 2
        switch p {
        case .model:
            if models.indices.contains(k) { model = models[k] }
        case .effort:
            let ok = Self.efforts(model)
            if ok.indices.contains(k) { effort = ok[k] }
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
