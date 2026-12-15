import BackgroundTasks
import Foundation
import HubKit
import UIKit
import ImageIO
import WABridge

// The watch's WhatsApp app (the chats app; cmf-watch-sdk hosts/wahost.py is the reference). CMFX is a WhatsApp
// linked device, like WhatsApp Web: whatsmeow (Go, MPL-2.0) built with gomobile as WABridge (ios/WABridge), its
// session and a small chat store in Application Support/WhatsApp.
// Battery: strictly on demand. It goes online only when the watch app talks (R, o, s; the BLE notify wakes CMFX),
// and offline 60 s after the watch's last message once CMFX is in the background, when the background time runs
// out, or at once when another watch app talks (the watch runs one at a time). No timers or polling while idle.
// Keep chats up to date (a toggle, off by default): short catch-ups so the watch opens on fresh chats instead of
// waiting for a long gap's offline messages. Only when CMFX is awake anyway (a watch BLE wake, another watch app)
// or iOS grants a background refresh (BGAppRefreshTask: iOS picks the time from battery and use), at most every
// 15 minutes, never in Low Power Mode; online until WhatsApp says the offline messages are in (25 s at most), then
// offline again.

/// Go → Swift, on a Go thread.
private final class WAEvents: NSObject, WabridgeListenerProtocol {
    func onMessage(_ jid: String?) {
        guard let jid else { return }
        Task { @MainActor in Hub.shared.whatsapp.incoming(jid) }
    }

    func onState(_ s: String?) {
        guard let s else { return }
        Task { @MainActor in Hub.shared.whatsapp.changed(s) }
    }

    func onReceipt(_ jid: String?) {
        guard let jid else { return }
        Task { @MainActor in Hub.shared.whatsapp.receipts(jid) }
    }

    func onPresence(_ jid: String?, online: Bool) {
        guard let jid else { return }
        Task { @MainActor in Hub.shared.whatsapp.presence(jid, online) }
    }

    func onTyping(_ jid: String?, what: Int) {
        guard let jid else { return }
        Task { @MainActor in Hub.shared.whatsapp.typing(jid, what) }
    }

    func onCatchUp(_ done: Int, total: Int) {
        Task { @MainActor in Hub.shared.whatsapp.catchUp(done, of: total) }
    }
}

private struct WAChat: Decodable { let jid: String, name: String, unread: Int, preview: String }
private struct WAContact: Decodable { let jid: String, name: String }
private struct WAMsg: Decodable {
    let id: String?, fromMe: Bool, state: Int?, kind: Int, text: String, who: String?
    var react: String?
    /// what it replies to: "who\u{1F}text"
    var quote: String?
}

@MainActor @Observable final class WhatsAppService: WatchService {
    static let app = "WhatsApp"
    static let quick = ["OK", "On my way", "Call you later", "Yes", "No", "Thanks!"]
    /// Online this long after the watch's last message (in the background).
    static let idle: Duration = .seconds(60)
    /// The row shown while not linked.
    static let info: UInt8 = 1
    /// The new-chat row: the watch's + button, whom to write to.
    static let newChat: UInt8 = 0
    /// The picker's rows: search (typed on the watch's keyboard) and the next page of contacts.
    static let search: UInt8 = 250, more: UInt8 = 251
    /// Contacts a picker page shows (with its Search and More rows: the watch's 12).
    static let perPage = 10

    /// Linked, as last seen (kept so the Hub row needs no bridge).
    private(set) var linked = UserDefaults.standard.bool(forKey: "wa.linked")
    /// "+<number> <push name>" of the linked account.
    private(set) var me = ""
    /// "unlinked", "disconnected", "connected" or "synced".
    private(set) var connection = "disconnected"
    /// The pairing code to type on the phone, while linking.
    private(set) var code: String?
    private(set) var pairing = false
    var status: String?

    /// Keep chats up to date between watch openings (off by default).
    var keepSynced = UserDefaults.standard.bool(forKey: "wa.keepSynced") {
        didSet {
            UserDefaults.standard.set(keepSynced, forKey: "wa.keepSynced")
            if keepSynced { Self.scheduleRefresh() } else {
                BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.refreshID)
            }
        }
    }
    /// The last catch-up that got WhatsApp's offline messages in.
    private(set) var lastSync = UserDefaults.standard.object(forKey: "wa.lastSync") as? Date
    static let refreshID = "app.cmfx.ios.whatsapp-sync"
    static let syncEvery: TimeInterval = 15 * 60
    private var catchingUp = false
    /// The last catch-up tried (done or not): the 15 minutes count from it, so a bad connection never retries
    /// at every wake (no burst of logins WhatsApp could find odd).
    private var lastTry: Date?

    private var opened = false
    private let events = WAEvents()
    private var ids = ChatsProto.Ids(first: 2, last: 249)
    private var names: [String: String] = [:]
    /// The chat open on the watch.
    private var open: UInt8?
    /// The watch app is open: it talked, and the last message to it went through.
    private(set) var live = false
    private var chain: Task<Void, Never>?
    private var idleTask: Task<Void, Never>?
    private var bg: UIBackgroundTaskIdentifier = .invalid
    private var syncWaiters: [CheckedContinuation<Void, Never>] = []
    /// The link page is on screen (online there while CMFX is in front).
    private var pageShown = false

    init() {
        NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil,
                                               queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                // nothing from the watch lately: offline now
                guard let self, self.idleTask == nil, !self.pairing else { return }
                self.goOffline()
            }
        }
    }

    // MARK: bridge

    /// Go's calls block (the network): off the main actor.
    private nonisolated static func go<T: Sendable>(_ f: @escaping @Sendable () -> T) async -> T {
        await Task.detached(priority: .userInitiated) { f() }.value
    }

    /// Opens the session and chat store (nothing goes online).
    @discardableResult
    func openBridge() -> Bool {
        if opened { return true }
        let dir = URL.applicationSupportDirectory.appending(path: "WhatsApp", directoryHint: .isDirectory)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var e: NSError?
        WabridgeOpen(dir.path, &e)
        if let e {
            status = e.localizedDescription
            return false
        }
        WabridgeSetListener(events)
        opened = true
        refresh()
        return true
    }

    private func refresh() {
        linked = WabridgeLinked()
        UserDefaults.standard.set(linked, forKey: "wa.linked")
        me = WabridgeMe()
        connection = WabridgeState()
    }

    /// From Go.
    fileprivate func changed(_ s: String) {
        switch s {
        case "connected":
            // the watch's sync bar: online, the offline messages coming (the list again: its Syncing row, which the
            // bar goes with, whatever the list had before)
            if live {
                enqueue {
                    await self.out([ChatsProto.sync(55)])
                    if self.open != Self.newChat { await self.sendList() }
                }
            }
        case "synced":
            let w = syncWaiters
            syncWaiters.removeAll()
            w.forEach { $0.resume() }
            // the watch already shows what the phone had: now the fresh list, and the open chat read
            if live {
                enqueue {
                    await self.out([ChatsProto.sync(100)])
                    // (not over the picker: it goes on choosing)
                    if self.open != Self.newChat { await self.sendList() }
                    if let id = self.open, id != Self.info, let jid = self.ids.key(id) {
                        await self.out(self.opened(id, jid))
                        // its picture and last seen again too (fresh now that WhatsApp is online)
                        await self.who(id, jid)
                        await Self.go { WabridgeMarkRead(jid) }
                        Task.detached { WabridgeWatch(jid) }
                    }
                }
            }
        case "paired":
            code = nil
            pairing = false
            status = "Linked. Your recent chats are coming in."
            touch() // the first sync, then offline as usual
        case "pair-failed":
            if pairing {
                pairing = false
                code = nil
                status = "Linking did not finish (the code is good for about 2 minutes). Try again."
                goOffline()
            }
        case "logged-out":
            status = "Unlinked from WhatsApp on the phone."
            names.removeAll()
        case "chats":
            // a chat archived or unarchived on the phone: the watch's list without it (not over the picker)
            if live { enqueue { if self.open != Self.newChat { await self.sendList() } } }
        default: break
        }
        refresh()
    }

    /// The connect under way, if any: nothing waits on it longer than it chooses to.
    private var connecting: Task<Bool, Never>?

    /// Starts connecting (once) without waiting.
    private func startConnect() {
        guard connecting == nil, openBridge(), linked, WabridgeState() != "synced" else { return }
        if live { enqueue { await self.out([ChatsProto.sync(15)]) } }
        connecting = Task {
            let ok = await self.connectNow()
            self.connecting = nil
            return ok
        }
    }

    /// Online within `limit`, else false (the connect goes on; "synced" updates the watch when it comes).
    private func online(_ limit: Duration = .seconds(12)) async -> Bool {
        guard openBridge(), linked else { return false }
        if WabridgeState() == "synced" { return true }
        startConnect()
        guard let t = connecting else { return WabridgeState() != "disconnected" }
        let once = FirstWins()
        return await withCheckedContinuation { c in
            Task { @MainActor in let v = await t.value; if once.take() { c.resume(returning: v) } }
            Task { @MainActor in try? await Task.sleep(for: limit); if once.take() { c.resume(returning: false) } }
        }
    }

    /// Connects and waits for the offline messages (8 s at most). false: not linked or no connection.
    private func connectNow() async -> Bool {
        guard openBridge(), linked else { return false }
        if WabridgeState() == "synced" { return true }
        let err = await Self.go { () -> String? in
            var e: NSError?
            WabridgeConnect(&e)
            return e?.localizedDescription
        }
        refresh()
        if let err {
            status = err
            return false
        }
        if WabridgeState() != "synced" {
            await withCheckedContinuation { c in
                syncWaiters.append(c)
                Task {
                    try? await Task.sleep(for: .seconds(8))
                    let w = self.syncWaiters
                    self.syncWaiters.removeAll()
                    w.forEach { $0.resume() }
                }
            }
        }
        return WabridgeState() != "disconnected"
    }

    func goOffline() {
        idleTask?.cancel()
        idleTask = nil
        if opened, connection != "disconnected", connection != "unlinked" {
            Task.detached {
                WabridgeUnwatch()
                WabridgeDisconnect()
            }
        }
        if opened { connection = linked ? "disconnected" : "unlinked" }
        if bg != .invalid {
            UIApplication.shared.endBackgroundTask(bg)
            bg = .invalid
        }
    }

    /// A watch message: background time from now, and offline `idle` after it.
    private func touch() {
        let old = bg
        bg = UIApplication.shared.beginBackgroundTask(withName: "whatsapp") { [weak self] in
            // out of background time: offline (the next watch message brings it back)
            MainActor.assumeIsolated { self?.goOffline() }
        }
        if old != .invalid { UIApplication.shared.endBackgroundTask(old) }
        idleTask?.cancel()
        idleTask = Task {
            try? await Task.sleep(for: Self.idle)
            guard !Task.isCancelled else { return }
            idleTask = nil
            if pageShown, UIApplication.shared.applicationState == .active { return }
            live = false
            goOffline()
        }
    }

    /// Hub: another watch app talked; this one is closed.
    func otherApp() {
        guard live || idleTask != nil else { return }
        live = false
        if !pairing, !(pageShown && UIApplication.shared.applicationState == .active) { goOffline() }
    }

    // MARK: keeping chats up to date

    /// Asks iOS for a background refresh, not before `syncEvery` (iOS decides when, or not at all).
    static func scheduleRefresh() {
        let r = BGAppRefreshTaskRequest(identifier: refreshID)
        r.earliestBeginDate = .now.addingTimeInterval(syncEvery)
        try? BGTaskScheduler.shared.submit(r)
    }

    /// Registered at launch: iOS's refresh runs one catch-up and asks for the next.
    static func registerRefresh() {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: refreshID, using: .main) { task in
            MainActor.assumeIsolated {
                let w = Hub.shared.whatsapp
                guard w.keepSynced else { return task.setTaskCompleted(success: true) }
                scheduleRefresh()
                let job = Task { @MainActor in
                    let ok = await w.catchUp()
                    task.setTaskCompleted(success: ok)
                }
                task.expirationHandler = {
                    job.cancel()
                    Task { @MainActor in if !w.live { w.goOffline() } }
                }
            }
        }
    }

    /// One short catch-up when it's on and due: online until the offline messages are in (25 s at most), then
    /// offline unless the watch app opened meanwhile. Free to call often: it does nothing until due.
    @discardableResult
    func catchUp() async -> Bool {
        guard keepSynced, linked, !live, !pairing, !catchingUp, idleTask == nil,
              !ProcessInfo.processInfo.isLowPowerModeEnabled,
              lastSync.map({ Date.now.timeIntervalSince($0) >= Self.syncEvery }) ?? true,
              lastTry.map({ Date.now.timeIntervalSince($0) >= Self.syncEvery }) ?? true else { return false }
        catchingUp = true
        lastTry = .now
        defer { catchingUp = false }
        let bgTask = UIApplication.shared.beginBackgroundTask(withName: "whatsapp-sync") { }
        defer { UIApplication.shared.endBackgroundTask(bgTask) }
        guard openBridge() else { return false }
        if WabridgeState() != "synced" {
            startConnect()
            let deadline = ContinuousClock.now + .seconds(25)
            while WabridgeState() != "synced", ContinuousClock.now < deadline, !Task.isCancelled {
                await withCheckedContinuation { c in
                    syncWaiters.append(c)
                    Task { try? await Task.sleep(for: .seconds(2)); self.wakeWaiters() }
                }
            }
        }
        let ok = WabridgeState() == "synced"
        if ok {
            lastSync = .now
            UserDefaults.standard.set(lastSync, forKey: "wa.lastSync")
        }
        // nobody uses it: offline at once
        if !live, idleTask == nil, !pairing, !(pageShown && UIApplication.shared.applicationState == .active) {
            goOffline()
        }
        refresh()
        return ok
    }

    private func wakeWaiters() {
        let w = syncWaiters
        syncWaiters.removeAll()
        w.forEach { $0.resume() }
    }

    // MARK: link page

    func pageAppeared(_ shown: Bool) {
        pageShown = shown
        if shown {
            openBridge()
        } else if idleTask == nil, !pairing {
            goOffline()
        }
    }

    func pair(_ phone: String) async {
        guard openBridge() else { return }
        status = nil
        code = nil
        pairing = true
        let (c, err) = await Self.go { () -> (String, String?) in
            var e: NSError?
            let c = WabridgePairPhone(phone, &e)
            return (c, e?.localizedDescription)
        }
        if let err {
            pairing = false
            status = err
            goOffline()
        } else if c.count == 8 {
            code = String(c.prefix(4)) + "-" + String(c.suffix(4))
        } else {
            code = c
        }
        refresh()
    }

    func cancelPairing() {
        pairing = false
        code = nil
        goOffline()
    }

    func unlink() async {
        guard openBridge() else { return }
        let err = await Self.go { () -> String? in
            var e: NSError?
            WabridgeLogout(&e)
            return e?.localizedDescription
        }
        status = err ?? "Unlinked. The chats on this iPhone are gone."
        names.removeAll()
        ids = ChatsProto.Ids(first: 2, last: 249)
        refresh()
        goOffline()
    }

    // MARK: watch

    func receive(_ m: Data) {
        guard let ask = ChatsProto.parse(m) else { return }
        live = true
        touch()
        enqueue { await self.handle(ask) }
    }

    /// One job at a time: a chat's H and M messages must not interleave with another's.
    private func enqueue(_ job: @escaping @MainActor () async -> Void) {
        let prev = chain
        chain = Task { await prev?.value; await job() }
    }

    private func handle(_ ask: ChatsProto.Ask) async {
        switch ask {
        case .ready:
            // at once, from the chats on the phone; fresh ones follow when WhatsApp has synced
            startConnect()
            facesSent = []
            kind = 0
            await sendList(quick: true)
        case .open(let id): await show(id)
        case .send(let id, let text): await send(id, text)
        case .tap(let idx):
            // beside the queue: a download can take a while, messages go on meanwhile
            if idx < shown.count, shown[idx].kind == Int(ChatsProto.voice) {
                Task { await self.playVoice(idx) }
            } else {
                Task { await self.picture(idx) }
            }
        case .credit(let next, let room):
            guard var v = voice else { return }
            v.setCredit(next: next, room: room)
            let batch = v.take()
            voice = v
            if !batch.isEmpty { await out(batch) }
        case .stop:
            voice = nil
        case .filter(let k):
            // the watch's All / Chats / Groups
            kind = min(max(k, 0), 2)
            await sendList()
        case .replyTo(let idx):
            replyID = idx.flatMap { $0 < shown.count ? shown[$0].id : nil }
        case .react(let idx, let emoji):
            guard let id = open, let jid = ids.key(id), idx < shown.count, let mid = shown[idx].id else { return }
            let err = await Self.go { () -> String? in
                var e: NSError?
                WabridgeReact(jid, mid, ChatsProto.fromWatch(emoji), &e)
                return e?.localizedDescription
            }
            guard open == id else { return }
            if let err { return await out([ChatsProto.reaction(idx, shown[idx].react ?? ""), ChatsProto.append("Not sent: \(err)")]) }
            shown[idx].react = ChatsProto.fromWatch(emoji)
            await out([ChatsProto.reaction(idx, emoji)])
        case .remove, .ownItem, .ownDelete, .ownHave: break
        case .delete(let idx, let everyone):
            guard let id = open, let jid = ids.key(id), idx < shown.count, let mid = shown[idx].id else { return }
            let err = await Self.go { () -> String? in
                var e: NSError?
                WabridgeDelete(jid, mid, everyone, &e)
                return e?.localizedDescription
            }
            guard open == id else { return }
            if let err {
                // not deleted: the watch gets it back
                let b = bubble(shown[idx])
                return await out([ChatsProto.message(idx, me: b.me, state: shown[idx].state ?? 0, kind: b.kind, b.text),
                                  ChatsProto.append("Not deleted: \(err)")])
            }
            await sendList()
        }
    }

    private func chats() -> [WAChat] {
        guard opened else { return [] }
        return (try? JSONDecoder().decode([WAChat].self, from: Data(WabridgeChats().utf8))) ?? []
    }

    /// The watch's list filter: 0 all, 1 chats with people, 2 groups.
    private var kind = 0

    /// The chats the watch's list shows: of its filter's kind.
    private func listed() -> [WAChat] {
        guard opened else { return [] }
        return (try? JSONDecoder().decode([WAChat].self, from: Data(WabridgeChatsOf(kind).utf8))) ?? []
    }

    private func messages(_ jid: String) -> [WAMsg] {
        (try? JSONDecoder().decode([WAMsg].self, from: Data(WabridgeMessages(jid).utf8))) ?? []
    }

    /// Connecting, or online and still taking in what WhatsApp held while we were offline ("synced" ends it).
    private var watchSyncing: Bool {
        let st = WabridgeState()
        return st == "connected" || (st != "synced" && connecting != nil)
    }

    private func sendList(quick: Bool = false) async {
        var rows: [ChatsProto.Row] = []
        if !linked {
            rows = [.init(id: Self.info, name: "WhatsApp", preview: "Link it in CMFX on the iPhone")]
        } else {
            var new = ChatsProto.Row(id: Self.newChat, name: "New chat", preview: "Choose a contact")
            new.isNew = true
            rows.append(new)
            // the saved chats show at once; while WhatsApp connects and then catches up on what it held while we
            // were offline, the top row says so (the watch's sync bar)
            if watchSyncing {
                var row = ChatsProto.Row(id: Self.info, name: "Syncing...", preview: "Saved chats below")
                row.status = true
                rows.append(row)
            }
            for c in listed() {
                names[c.jid] = c.name
                rows.append(.init(id: ids.id(c.jid), unreadCount: c.unread, name: c.name, preview: c.preview))
            }
            if rows.allSatisfy({ $0.id == Self.info || $0.id == Self.newChat }) {
                let syncing = watchSyncing
                var row = ChatsProto.Row(id: Self.info, name: syncing ? "Syncing..." : "WhatsApp",
                                         preview: syncing ? "Getting your chats" : connection == "disconnected" ? "Offline" : kind == 2 ? "No groups yet" : "No chats yet")
                row.status = syncing
                rows = [rows[0], row]
            }
        }
        // (a picker the watch shows ends with the usual list)
        await out([ChatsProto.picker("")] + ChatsProto.list(rows) + (quick ? ChatsProto.quick(Self.quick) : []))
        if linked { sendFaces(listed().prefix(ChatsProto.maxRows).map(\.jid)) }
    }

    /// The + button's picker: what was searched for (empty: everyone) and the page shown.
    private var query = ""
    private var page = 0

    /// The + button: the address book's people by name, a page at a time (More), or those matching a search typed on
    /// the watch (Search: its keyboard; name or number).
    private func sendPicker() async {
        let all = opened ? (try? JSONDecoder().decode([WAContact].self, from: Data(WabridgeContacts().utf8))) ?? [] : []
        guard !all.isEmpty else {
            return await out([ChatsProto.open(Self.newChat, title: "New chat"),
                              ChatsProto.message(0, "No contacts yet: WhatsApp shares them once it has synced.")])
        }
        let q = query.lowercased().filter { !$0.isWhitespace }
        let found = q.isEmpty ? all : all.filter {
            $0.name.lowercased().filter { !$0.isWhitespace }.contains(q) || $0.jid.prefix { $0 != "@" }.contains(q)
        }
        let pages = max(1, (found.count + Self.perPage - 1) / Self.perPage)
        if page >= pages { page = 0 }
        var rows = [ChatsProto.Row(id: Self.search, name: "Search\u{2026}",
                                   preview: q.isEmpty ? "\(all.count) contacts" : "\(found.count) for \u{201C}\(query)\u{201D}")]
        for p in found.dropFirst(page * Self.perPage).prefix(Self.perPage) {
            names[p.jid] = p.name
            let number = p.jid.hasSuffix("@s.whatsapp.net") ? "+" + p.jid.prefix { $0 != "@" } : ""
            rows.append(.init(id: ids.id(p.jid), name: p.name, preview: number))
        }
        if pages > 1 {
            rows.append(.init(id: Self.more, name: page + 1 < pages ? "More\u{2026}" : "Back to the start",
                              preview: "Page \(page + 1) of \(pages)"))
        }
        let title = q.isEmpty ? "New chat" : "\u{201C}\(query)\u{201D}"
        await out([ChatsProto.picker(title)] + ChatsProto.list(rows))
    }

    /// The watch shows a group's sender before the text.
    private func bubble(_ m: WAMsg) -> (me: Bool, kind: UInt8, text: String) {
        let who = m.who ?? ""
        var text = m.fromMe || who.isEmpty ? m.text : (m.text.isEmpty ? who : who + ": " + m.text)
        // a reply: what it answers first, for the watch's quote box (`\u{1E}who\u{1F}text\u{1E}`; a text bubble)
        if let q = m.quote, !q.isEmpty, m.kind == 0 { text = "\u{1E}" + q + "\u{1E}" + text }
        return (m.fromMe, UInt8(clamping: m.kind), text)
    }

    /// The open chat's messages as the watch has them (its idx is the place in here).
    private var shown: [WAMsg] = []
    /// The message the next send replies to (the watch's swipe or hold menu).
    private var replyID: String?
    /// The voice note playing on the watch.
    private var voice: ChatsProto.VoiceStream?

    /// `H` and the last messages, with our messages' states; `shown` follows.
    private func opened(_ id: UInt8, _ jid: String) -> [Data] {
        shown = Array(messages(jid).suffix(ChatsProto.maxMsgs))
        // newest first: the watch shows the end of the chat at once, the older ones above as they come
        return [ChatsProto.open(id, title: names[jid] ?? "Chat")] + shown.enumerated().reversed().map { i, m in
            let b = bubble(m)
            return ChatsProto.message(i, me: b.me, state: m.state ?? 0, kind: b.kind, b.text)
        } + shown.enumerated().compactMap { i, m in m.react.flatMap { $0.isEmpty ? nil : ChatsProto.reaction(i, $0) } }
    }

    private func show(_ id: UInt8) async {
        open = id
        shown = []
        replyID = nil
        if id == Self.newChat, linked {
            (query, page) = ("", 0)
            return await sendPicker()
        }
        if id == Self.more, linked {
            page += 1
            return await sendPicker()
        }
        if id == Self.search, linked {
            return await out([ChatsProto.open(Self.search, title: "Search contacts"),
                              ChatsProto.message(0, "Type a name or a number and send it: the matches come as a list.")])
        }
        guard id != Self.info, let jid = ids.key(id) else {
            let text = linked ? "Your chats show here once WhatsApp is reachable." :
                "Open CMFX on the iPhone › Hub › WhatsApp, and link it with a pairing code."
            return await out([ChatsProto.open(id, title: "WhatsApp"), ChatsProto.message(0, text)])
        }
        await out(opened(id, jid))
        await who(id, jid)
        // online: a green dot on the watch while this chat is open (see WabridgeWatch)
        if WabridgeState() != "disconnected" { Task.detached { WabridgeWatch(jid) } }
        if WabridgeState() == "synced" {
            await Self.go { WabridgeMarkRead(jid) }
            await sendList()
        } else {
            startConnect() // "synced" sends this chat again and marks it read
        }
    }

    /// The watch shows its own bubble: no echo, only the list (or why it failed).
    private func send(_ id: UInt8, _ text: String) async {
        if id == Self.search {
            (query, page) = (text.trimmingCharacters(in: .whitespacesAndNewlines), 0)
            return await sendPicker()
        }
        guard let jid = ids.key(id) else { return }
        guard await online() else {
            return await out([ChatsProto.append("Not sent: \(linked ? "WhatsApp is offline" : "not linked")")])
        }
        let quote = replyID
        replyID = nil
        let err = await Self.go { () -> String? in
            var e: NSError?
            if let quote { WabridgeSendReply(jid, text, quote, &e) } else { WabridgeSend(jid, text, &e) }
            return e?.localizedDescription
        }
        if let err {
            status = err
            await out([ChatsProto.append("Not sent: \(err)")])
        } else if open == id {
            // the watch added its own bubble at the end; it is in the store now, with its id for receipts
            shown = Array(messages(jid).suffix(ChatsProto.maxMsgs))
            // a reply: the watch's bubble has no quote of its own; it gets what it answers
            if quote != nil, let i = shown.indices.last, shown[i].fromMe, !(shown[i].quote ?? "").isEmpty {
                let b = bubble(shown[i])
                await out([ChatsProto.message(i, me: b.me, state: shown[i].state ?? 0, kind: b.kind, b.text)])
            }
        }
        await sendList()
    }

    /// From Go: a new message from someone while online: buzz, the list, and the bubble when its chat is open.
    fileprivate func incoming(_ jid: String) {
        guard live else { return }
        let id = ids.id(jid)
        enqueue {
            await self.out([ChatsProto.buzz(id)])
            await self.sendList()
            if self.open == id, let last = self.messages(jid).last {
                let b = self.bubble(last)
                self.shown = Array((self.shown + [last]).suffix(ChatsProto.maxMsgs))
                await self.out([ChatsProto.append(me: b.me, state: last.state ?? 0, kind: b.kind, b.text)])
            }
        }
    }

    /// From Go: our messages in jid were delivered or read: the open chat's dots.
    fileprivate func receipts(_ jid: String) {
        guard live, let id = open, ids.key(id) == jid else { return }
        enqueue {
            guard self.open == id else { return }
            let now = self.messages(jid)
            var msgs: [Data] = []
            for (i, m) in self.shown.enumerated() {
                guard let new = now.first(where: { $0.id != nil && $0.id == m.id }) else { continue }
                if m.fromMe, (new.state ?? 0) > (m.state ?? 0) {
                    msgs.append(ChatsProto.state(i, new.state ?? 0))
                }
                // a reaction came (or went)
                if (new.react ?? "") != (m.react ?? "") { msgs.append(ChatsProto.reaction(i, new.react ?? "")) }
                self.shown[i] = new
            }
            if !msgs.isEmpty { await self.out(msgs) }
        }
    }

    /// From Go: the open chat's contact is typing (1), recording (2) or stopped (0): the dots on the watch.
    fileprivate func typing(_ jid: String, _ what: Int) {
        guard live, let id = open, ids.key(id) == jid else { return }
        enqueue { await self.out([ChatsProto.typing(what)]) }
    }

    /// From Go: how far the catch-up of what WhatsApp held while offline is: the watch's sync bar fills with it
    /// (55 % once online, 100 % at "synced").
    fileprivate func catchUp(_ done: Int, of total: Int) {
        guard live, total > 0, WabridgeState() != "synced" else { return }
        let pct = 55 + 44 * min(done, total) / total
        enqueue { await self.out([ChatsProto.sync(pct)]) }
    }

    /// From Go: the open chat's contact came online or went offline (then when, if they show it).
    fileprivate func presence(_ jid: String, _ on: Bool) {
        guard live, let id = open, ids.key(id) == jid else { return }
        enqueue { await self.out([ChatsProto.online(on)] + (on ? [] : self.seenLine(jid))) }
    }

    // MARK: the open chat's top: its picture and last seen

    /// Pictures fetched this run (12 × 12 RGBA, nil: none), by jid; memory only.
    private var dps: [String: [UInt8]?] = [:]
    /// The chats whose picture the watch's list has (since it last asked for the list from the start).
    private var facesSent: Set<String> = []
    private var facesBusy = false

    /// The list's pictures the watch lacks, one chat after another, beside the queue (a download takes a while).
    private func sendFaces(_ jids: [String]) {
        guard !facesBusy, WabridgeState() != "disconnected" else { return }
        let want = jids.filter { !facesSent.contains($0) }
        guard !want.isEmpty else { return }
        facesBusy = true
        Task {
            defer { facesBusy = false }
            for jid in want {
                facesSent.insert(jid)
                let px: [UInt8]?
                if let known = dps[jid] {
                    px = known
                } else {
                    let data = await Self.go { () -> Data? in
                        var e: NSError?
                        let d = WabridgeAvatar(jid, &e)
                        return e == nil ? d : nil
                    }
                    px = data.flatMap { Self.firstFrame($0) }.map { Self.tiny($0, ChatsProto.dpSide) }
                    dps[jid] = px
                }
                guard live, let px else { continue }
                await out(ChatsProto.face(ids.id(jid), rgba: px))
            }
        }
    }

    private func seenLine(_ jid: String) -> [Data] {
        let t = WabridgeLastSeen(jid)
        return t > 0 ? [ChatsProto.seen(ChatsProto.lastSeen(Date(timeIntervalSince1970: TimeInterval(t))))] : []
    }

    /// The picture (fetched once, after the messages) and the last-seen line WhatsApp gave.
    private func who(_ id: UInt8, _ jid: String) async {
        await out(seenLine(jid))
        if let known = dps[jid] {
            if let px = known { await out(ChatsProto.dp(rgba: px)) }
            return
        }
        guard WabridgeState() != "disconnected" else { return }
        let data = await Self.go { () -> Data? in
            var e: NSError?
            let d = WabridgeAvatar(jid, &e)
            return e == nil ? d : nil
        }
        let px = data.flatMap { Self.firstFrame($0) }.map { Self.tiny($0, ChatsProto.dpSide) }
        dps[jid] = px
        guard open == id, let px else { return }
        await out(ChatsProto.dp(rgba: px))
    }

    /// The picture as side × side RGBA, averaged down (a face still reads at 12 px).
    private nonisolated static func tiny(_ img: UIImage, _ side: Int) -> [UInt8] {
        var px = [UInt8](repeating: 0, count: side * side * 4)
        guard let cg = img.cgImage else { return px }
        px.withUnsafeMutableBytes { buf in
            guard let ctx = CGContext(data: buf.baseAddress, width: side, height: side, bitsPerComponent: 8,
                                      bytesPerRow: side * 4, space: CGColorSpaceCreateDeviceRGB(),
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return }
            ctx.interpolationQuality = .high
            // the middle square, as WhatsApp crops it
            let s = min(cg.width, cg.height)
            let crop = cg.cropping(to: CGRect(x: (cg.width - s) / 2, y: (cg.height - s) / 2, width: s, height: s)) ?? cg
            ctx.draw(crop, in: CGRect(x: 0, y: 0, width: side, height: side))
        }
        return px
    }

    /// A tap on a voice note: downloaded, decoded (Ogg Opus), shaped for the speaker, and streamed to the watch at
    /// its credit's pace. Anything wrong: an empty one (`O E`), the watch stops.
    private func playVoice(_ idx: Int) async {
        voice = nil
        let nothing = [ChatsProto.voiceOpen, ChatsProto.voiceEnd]
        guard let id = open, let jid = ids.key(id), idx < shown.count, let mid = shown[idx].id else { return }
        idleTask?.cancel()
        defer { if live { touch() } }
        guard await online() else { return await out(nothing) }
        let data = await Self.go { () -> Data? in
            var e: NSError?
            let d = WabridgeMedia(jid, mid, &e)
            return e == nil ? d : nil
        }
        guard open == id, let data else { return await out(nothing) }
        let blocks = await Task.detached(priority: .userInitiated) { () -> [Data]? in
            guard let f = try? OggOpus.decode(data, rate: Double(ChatsProto.voiceRate)), !f.isEmpty else { return nil }
            let pcm = f.map { Int16(max(-1, min(1, $0)) * 32767) }
            return ChatsProto.voiceBlocks(SpeakerTune.forSpeaker(pcm, rate: ChatsProto.voiceRate, level: true))
        }.value
        guard open == id, let blocks else { return await out(nothing) }
        var v = ChatsProto.VoiceStream(blocks)
        // until the watch's first credit: a few to start with
        v.setCredit(next: 0, room: 8)
        let first = v.take()
        voice = v
        await out([ChatsProto.voiceOpen] + first)
    }

    /// A voice note recorded on the watch (Dictation's record mode, WhatsApp open): Ogg Opus to the open chat.
    /// What the watch says when it is done.
    func sendVoice(_ samples: [Float], rate: Double) async -> String {
        guard let id = open, let jid = ids.key(id) else { return "No chat open" }
        let secs = Int((Double(samples.count) / rate).rounded())
        guard secs >= 1 else { return "Too short" }
        idleTask?.cancel()
        defer { if live { touch() } }
        guard await online() else { return "Not sent: WhatsApp is offline" }
        guard let ogg = try? await Task.detached(priority: .userInitiated, operation: { try OggOpus.encode(samples, rate: rate) }).value
        else { return "Not sent: could not encode it" }
        let err = await Self.go { () -> String? in
            var e: NSError?
            WabridgeSendVoice(jid, ogg, Int64(secs), &e)
            return e?.localizedDescription
        }
        if let err { return "Not sent: \(err)" }
        // the chat again, with the note in it (a tap plays it back)
        if open == id { await out(opened(id, jid)) }
        return "Sent"
    }

    /// A tap on a sticker or photo: its picture, downloaded from WhatsApp, into the bubble.
    private func picture(_ idx: Int) async {
        guard let id = open, let jid = ids.key(id), idx < shown.count, [1, 2].contains(shown[idx].kind) else { return }
        // `e` alone: the watch says "No picture"
        let none = [Data([UInt8(ascii: "e"), UInt8(idx & 0xFF)])]
        guard let mid = shown[idx].id else { return await out(none) }
        let sticker = shown[idx].kind == 1
        // no going offline during the download (the sender's phone may be asked to upload it again)
        idleTask?.cancel()
        defer { if live { touch() } }
        guard await online() else { return await out(none) }
        let data = await Self.go { () -> Data? in
            var e: NSError?
            let d = WabridgeMedia(jid, mid, &e)
            return e == nil ? d : nil
        }
        guard open == id else { return }
        guard let data, let img = Self.firstFrame(data) else { return await out(none) }
        // a sticker 120 px as it is, a photo 96 px drawn doubled
        let side = sticker ? 120 : 96
        let rgb = await Task.detached { Self.fitted(img, side: side) }.value
        await out(ChatsProto.picture(idx, rgb: rgb, width: side, height: side, scale: sticker ? 1 : 2))
    }

    /// The first frame (an animated sticker's too), at most 512 px: an HD photo is not decoded whole.
    private nonisolated static func firstFrame(_ data: Data) -> UIImage? {
        guard let src = CGImageSourceCreateWithData(data as CFData, nil) else { return UIImage(data: data) }
        let opts: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                     kCGImageSourceCreateThumbnailWithTransform: true,
                                     kCGImageSourceThumbnailMaxPixelSize: 512]
        if let cg = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) { return UIImage(cgImage: cg) }
        return UIImage(data: data)
    }

    /// The picture inside side×side on black (a sticker's see-through parts black too), RGB.
    private nonisolated static func fitted(_ img: UIImage, side: Int) -> [UInt8] {
        let f = UIGraphicsImageRendererFormat()
        f.scale = 1
        let s = CGFloat(side)
        let r = UIGraphicsImageRenderer(size: CGSize(width: s, height: s), format: f).image { ctx in
            UIColor.black.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: s, height: s))
            let k = min(s / max(img.size.width, 1), s / max(img.size.height, 1))
            let (w, h) = (img.size.width * k, img.size.height * k)
            img.draw(in: CGRect(x: (s - w) / 2, y: (s - h) / 2, width: w, height: h))
        }
        guard let cg = r.cgImage else { return [UInt8](repeating: 0, count: side * side * 3) }
        return Pixels.bytes(cg, side: side)
    }

    private func out(_ msgs: [Data]) async {
        guard live else { return }
        do {
            try await Hub.shared.send(Self.app, msgs)
        } catch {
            // the watch app closed, or the watch went away
            live = false
            if !pairing, !(pageShown && UIApplication.shared.applicationState == .active) { goOffline() }
        }
    }
}

/// The first of two racing callers wins.
@MainActor private final class FirstWins {
    private var done = false
    func take() -> Bool { defer { done = true }; return !done }
}
