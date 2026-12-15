// Package wabridge makes CMFX a WhatsApp linked device (like WhatsApp Web) with whatsmeow (go.mau.fi/whatsmeow,
// MPL-2.0), for the watch's WhatsApp app. Built for iOS with `gomobile bind`: its API is strings, ints, bools and
// one callback interface. It connects only when CMFX asks (the watch talked) and keeps a small chat store of its
// own, since whatsmeow keeps no history.
package wabridge

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/proto/waWeb"
	wastore "go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
	_ "modernc.org/sqlite" // pure Go: database/sql driver "sqlite"
)

// Listener hears from the bridge, on a Go thread.
type Listener interface {
	// OnMessage: a new message from someone else in jid (live, not from history).
	OnMessage(jid string)
	// OnState: "connected", "synced" (the offline messages are in), "disconnected", "paired", "pair-failed",
	// "logged-out"; "chats": the list changed without a message (a chat archived or unarchived on the phone).
	OnState(s string)
	// OnReceipt: our messages in jid were delivered or read.
	OnReceipt(jid string)
	// OnPresence: jid (watched with Watch) came online or went offline.
	OnPresence(jid string, online bool)
	// OnTyping: jid (watched with Watch) is typing (1), recording a voice message (2) or stopped (0).
	OnTyping(jid string, what int)
	// OnCatchUp: of the `total` events WhatsApp held while we were offline, `done` have come (as it goes, not each
	// one; total from the server's preview right after connecting).
	OnCatchUp(done, total int)
}

const (
	maxChats = 12
	maxMsgs  = 12
	// conversations taken from one history sync blob
	historyChats = 40
	// the offline catch-up keeps only what was sent this recently: after days away WhatsApp hands over every event it
	// held, oldest first, and the watch wants the last few hours, not all of them
	fresh = 6 * time.Hour
)

var (
	mu        sync.Mutex
	container *sqlstore.Container
	cli       *whatsmeow.Client
	own       *store
	listener  Listener
	synced    bool
	// the offline catch-up: events the server said it holds, how many came, the last told
	catchTotal, catchDone, catchTold int
	// a chat with a fresh message from someone else during the catch-up (one buzz when it is done), "" none
	caughtChat string
	// when this connection's catch-up began (unix seconds): its gaps' id
	catchStart int64
)

var errNotOpen = errors.New("the WhatsApp bridge is not open")
var errNotLinked = errors.New("WhatsApp is not linked")

func timeout(d time.Duration) (context.Context, context.CancelFunc) {
	return context.WithTimeout(context.Background(), d)
}

// SetListener: who hears about messages and state (nil for none).
func SetListener(l Listener) {
	mu.Lock()
	listener = l
	mu.Unlock()
}

func state(s string) {
	mu.Lock()
	l := listener
	mu.Unlock()
	if l != nil {
		l.OnState(s)
	}
}

func client() *whatsmeow.Client {
	mu.Lock()
	defer mu.Unlock()
	return cli
}

// Open loads the session and the chat store from dir (the app's Application Support); nothing goes online.
func Open(dir string) error {
	mu.Lock()
	defer mu.Unlock()
	if cli != nil {
		return nil
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	wastore.SetOSInfo("CMFX", [3]uint32{1, 0, 0})
	// a watch shows 12 chats of 12 messages: ask the phone for little history
	h := wastore.DeviceProps.HistorySyncConfig
	h.FullSyncDaysLimit = proto.Uint32(1)
	h.FullSyncSizeMbLimit = proto.Uint32(5)
	h.RecentSyncDaysLimit = proto.Uint32(1)
	h.StorageQuotaMb = proto.Uint32(100)
	h.InitialSyncMaxMessagesPerChat = proto.Uint32(keep)
	h.ThumbnailSyncDaysLimit = proto.Uint32(0)

	ctx, cancel := timeout(30 * time.Second)
	defer cancel()
	dsn := "file:" + filepath.Join(dir, "session.db") + "?_pragma=foreign_keys(1)&_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)"
	c, err := sqlstore.New(ctx, "sqlite", dsn, nil)
	if err != nil {
		return err
	}
	dev, err := c.GetFirstDevice(ctx)
	if err != nil {
		c.Close()
		return err
	}
	s, err := openStore(filepath.Join(dir, "chats.db"))
	if err != nil {
		c.Close()
		return err
	}
	container, own = c, s
	cli = newClient(dev)
	return nil
}

func newClient(dev *wastore.Device) *whatsmeow.Client {
	c := whatsmeow.NewClient(dev, nil)
	c.AddEventHandler(func(evt any) { handle(c, evt) })
	return c
}

// Linked: a device is paired.
func Linked() bool {
	c := client()
	return c != nil && c.Store.ID != nil
}

// Me: the linked account, "<number> <push name>" (empty when not linked).
func Me() string {
	c := client()
	if c == nil || c.Store.ID == nil {
		return ""
	}
	return strings.TrimSpace("+" + c.Store.ID.User + " " + c.Store.PushName)
}

// State: "unlinked", "disconnected", "connected" or "synced".
func State() string {
	c := client()
	switch {
	case c == nil || c.Store.ID == nil:
		return "unlinked"
	case !c.IsConnected():
		return "disconnected"
	}
	mu.Lock()
	defer mu.Unlock()
	if synced {
		return "synced"
	}
	return "connected"
}

// Connect goes online (returns once the socket is up; "synced" follows when the offline messages are in).
func Connect() error {
	c := client()
	if c == nil {
		return errNotOpen
	}
	if c.Store.ID == nil {
		return errNotLinked
	}
	if c.IsConnected() {
		return nil
	}
	mu.Lock()
	synced, caughtChat, catchStart = false, "", time.Now().Unix()
	mu.Unlock()
	return c.Connect()
}

// Disconnect goes offline.
func Disconnect() {
	if c := client(); c != nil {
		c.Disconnect()
	}
}

// PairPhone starts linking by phone number (E.164, "+" and spaces allowed) and returns the 8-character code to
// type in WhatsApp › Linked devices › Link with phone number instead. "paired" or "pair-failed" follows.
func PairPhone(phone string) (string, error) {
	c := client()
	if c == nil {
		return "", errNotOpen
	}
	if c.Store.ID != nil {
		return "", errors.New("already linked: unlink first")
	}
	c.Disconnect()
	// whatsmeow wants the QR channel and its first code before a pairing code (the login socket is up then)
	qr, err := c.GetQRChannel(context.Background())
	if err != nil {
		return "", err
	}
	if err = c.Connect(); err != nil {
		return "", err
	}
	select {
	case evt := <-qr:
		if evt.Event != "code" {
			c.Disconnect()
			if evt.Error != nil {
				return "", evt.Error
			}
			return "", errors.New("pairing: " + evt.Event)
		}
	case <-time.After(30 * time.Second):
		c.Disconnect()
		return "", errors.New("WhatsApp did not answer")
	}
	go func() {
		for evt := range qr {
			switch evt.Event {
			case "code":
			case "success":
				state("paired")
			default:
				state("pair-failed")
			}
		}
	}()
	ctx, cancel := timeout(30 * time.Second)
	defer cancel()
	code, err := c.PairPhone(ctx, phone, true, whatsmeow.PairClientChrome, "Chrome (Linux)")
	if err != nil {
		c.Disconnect()
		return "", err
	}
	return code, nil
}

// Logout unlinks this device (on WhatsApp too when it can reach it) and forgets the chats.
func Logout() error {
	c := client()
	if c == nil {
		return errNotOpen
	}
	if c.Store.ID != nil {
		ctx, cancel := timeout(20 * time.Second)
		defer cancel()
		if !c.IsConnected() {
			_ = c.Connect()
			for i := 0; i < 50 && !c.IsLoggedIn(); i++ {
				time.Sleep(100 * time.Millisecond)
			}
		}
		if err := c.Logout(ctx); err != nil {
			// offline or refused: forget it here anyway (WhatsApp › Linked devices can remove it there)
			c.Disconnect()
			_ = c.Store.Delete(ctx)
		}
	}
	reset()
	return nil
}

// reset: a fresh unpaired device and an empty chat store.
func reset() {
	mu.Lock()
	defer mu.Unlock()
	if cli != nil {
		cli.Disconnect()
	}
	if own != nil {
		own.clear()
	}
	synced = false
	if container != nil {
		cli = newClient(container.NewDevice())
	}
}

// Chats: the newest 12 chats as JSON, [{jid, name, unread, preview, time}].
func Chats() string {
	return ChatsOf(0)
}

// ChatsOf: as Chats, of one kind: 0 all, 1 chats with people (no groups), 2 groups (the watch's All / Chats / Groups).
func ChatsOf(kind int) string {
	c := client()
	mu.Lock()
	s := own
	mu.Unlock()
	if s == nil {
		return "[]"
	}
	// archived chats stay off the watch, as in WhatsApp's own list
	rows := []chatRow{}
	for _, r := range s.chats(maxChats+24, kind) {
		if len(rows) == maxChats {
			break
		}
		if archived(c, r.JID) {
			continue
		}
		if n := displayName(c, r.JID, r.Name); n != "" {
			r.Name = n
		}
		rows = append(rows, r)
	}
	b, _ := json.Marshal(rows)
	return string(b)
}

// Messages: the last 12 of jid as JSON, oldest first, [{fromMe, kind, text, who, time}].
func Messages(jid string) string {
	mu.Lock()
	s := own
	mu.Unlock()
	if s == nil {
		return "[]"
	}
	b, _ := json.Marshal(s.messages(jid, maxMsgs))
	return string(b)
}

// Send sends text to jid and keeps it (the watch shows its own bubble).
func Send(jid, text string) error {
	c := client()
	if c == nil {
		return errNotOpen
	}
	to, err := types.ParseJID(jid)
	if err != nil {
		return err
	}
	ctx, cancel := timeout(30 * time.Second)
	defer cancel()
	resp, err := c.SendMessage(ctx, to, &waE2E.Message{Conversation: proto.String(text)})
	if err != nil {
		return err
	}
	own.add(msg{jid: jid, id: resp.ID, fromMe: true, kind: kindText, text: text, ts: resp.Timestamp,
		group: to.Server == types.GroupServer}, true)
	return nil
}

// MarkRead: read receipts for jid's unread messages, and its unread count to 0.
func MarkRead(jid string) {
	c := client()
	mu.Lock()
	s := own
	mu.Unlock()
	if s == nil {
		return
	}
	chat, err := types.ParseJID(jid)
	if c != nil && err == nil && c.IsConnected() {
		bySender, last := s.unreadIDs(jid)
		ctx, cancel := timeout(15 * time.Second)
		defer cancel()
		for sender, ids := range bySender {
			from := types.EmptyJID
			if sender != "" {
				from, _ = types.ParseJID(sender)
			}
			_ = c.MarkRead(ctx, ids, time.Unix(last, 0), chat, from)
		}
	}
	s.markRead(jid)
}

// MARK: events

func handle(c *whatsmeow.Client, evt any) {
	switch evt.(type) {
	case *events.Message, *events.Receipt, *events.DeleteForMe:
		countCatchUp()
	}
	switch e := evt.(type) {
	case *events.Connected:
		state("connected")
	case *events.OfflineSyncPreview:
		mu.Lock()
		catchTotal, catchDone, catchTold = e.Messages+e.Receipts+e.Notifications, 0, 0
		mu.Unlock()
		caughtUp()
	case *events.ChatPresence:
		chat := chatOf(c, e.Chat)
		if chat.IsEmpty() || e.IsFromMe {
			return
		}
		what := 0
		if e.State == types.ChatPresenceComposing {
			what = 1
			if e.Media == types.ChatPresenceMediaAudio {
				what = 2
			}
		}
		if l := current(); l != nil {
			l.OnTyping(chat.String(), what)
		}
	case *events.OfflineSyncCompleted:
		mu.Lock()
		synced = true
		jid := caughtChat
		caughtChat = ""
		l := listener
		mu.Unlock()
		state("synced")
		// one buzz for what came while away (the list went with "synced"), not one per message
		if jid != "" && l != nil {
			l.OnMessage(jid)
		}
	case *events.Disconnected, *events.StreamReplaced:
		mu.Lock()
		synced = false
		mu.Unlock()
		state("disconnected")
	case *events.PairSuccess:
		state("paired")
	case *events.LoggedOut:
		// whatsmeow deletes the session itself
		go func() {
			reset()
			state("logged-out")
		}()
	case *events.Archive:
		// the list without it (or with it again); its messages come from now on
		if l := current(); l != nil && !e.FromFullSync {
			l.OnState("chats")
		}
	case *events.Message:
		if stale(e.Info.Timestamp) {
			// caught up after a long gap: older than the last few hours, not kept; the chat shows where it was
			// left out (a gap bar on the watch), so older messages before it aren't taken for the latest
			markGap(c, e)
			return
		}
		if archived(c, chatOf(c, e.Info.Chat).String()) {
			// an archived chat isn't synced: nothing kept, nothing on the watch
			return
		}
		if e.Message.GetReactionMessage() != nil {
			keepMessage(c, e, true)
			// the open chat's bubbles again, as for a receipt
			if l := current(); l != nil {
				l.OnReceipt(chatOf(c, e.Info.Chat).String())
			}
			return
		}
		if m, ok := keepMessage(c, e, true); ok && !m.fromMe {
			mu.Lock()
			l := listener
			if !synced {
				// still catching up: told once it is done
				caughtChat, l = m.jid, nil
			}
			mu.Unlock()
			if l != nil {
				l.OnMessage(m.jid)
			}
		}
	case *events.HistorySync:
		history(c, e.Data)
	case *events.DeleteForMe:
		// deleted for me on the phone (or another device)
		own.remove(chatOf(c, e.ChatJID).String(), e.MessageID)
	case *events.Receipt:
		st := 0
		switch e.Type {
		case types.ReceiptTypeDelivered:
			st = 1
		case types.ReceiptTypeRead, types.ReceiptTypePlayed:
			st = 2
		}
		if st == 0 || e.IsFromMe || stale(e.Timestamp) {
			return
		}
		chat := chatOf(c, e.Chat)
		if chat.IsEmpty() || !own.raise(chat.String(), e.MessageIDs, st) {
			return
		}
		if l := current(); l != nil {
			l.OnReceipt(chat.String())
		}
	case *events.MediaRetry:
		retried(e)
	case *events.Presence:
		chat := chatOf(c, e.From)
		if !chat.IsEmpty() && e.Unavailable && !e.LastSeen.IsZero() {
			seenMu.Lock()
			seen[chat.String()] = e.LastSeen.Unix()
			seenMu.Unlock()
			// kept: the next time the chat opens (after a relaunch too) it shows before WhatsApp answers again
			mu.Lock()
			s := own
			mu.Unlock()
			if s != nil {
				s.setSeen(chat.String(), e.LastSeen.Unix())
			}
		}
		if l := current(); !chat.IsEmpty() && l != nil {
			l.OnPresence(chat.String(), !e.Unavailable)
		}
	}
}

// markGap: a stale message with something to show (not an edit, a deletion or a reaction) leaves a gap in its chat.
func markGap(c *whatsmeow.Client, e *events.Message) {
	if e.Message == nil || e.IsEdit || e.Message.GetProtocolMessage() != nil || e.Message.GetReactionMessage() != nil {
		return
	}
	if _, _, ok := content(e.Message); !ok {
		return
	}
	chat := chatOf(c, e.Info.Chat)
	if chat.IsEmpty() || archived(c, chat.String()) {
		return
	}
	mu.Lock()
	catch := catchStart
	mu.Unlock()
	own.gap(chat.String(), catch, e.Info.Timestamp)
}

// stale: an event the offline catch-up brings that is older than `fresh` (live ones always count).
func stale(ts time.Time) bool {
	mu.Lock()
	catching := !synced
	mu.Unlock()
	return catching && !ts.IsZero() && time.Since(ts) > fresh
}

// countCatchUp: one more of the offline events (while catching up).
func countCatchUp() {
	mu.Lock()
	on := !synced && catchTotal > 0
	if on {
		catchDone++
	}
	mu.Unlock()
	if on {
		caughtUp()
	}
}

// caughtUp tells how far the catch-up is, each 2% of it (and at the start).
func caughtUp() {
	mu.Lock()
	done, total, l := min(catchDone, catchTotal), catchTotal, listener
	tell := total > 0 && (done == 0 || (done-catchTold)*50 >= total || done == total)
	if tell {
		catchTold = done
	}
	mu.Unlock()
	if tell && l != nil {
		l.OnCatchUp(done, total)
	}
}

func current() Listener {
	mu.Lock()
	defer mu.Unlock()
	return listener
}

// Watch: CMFX shows as online and asks for jid's online state (WhatsApp tells only those online themselves; while
// online, the phone's own WhatsApp may hold its notifications back, as with WhatsApp Web open). Unwatch ends it.
func Watch(jid string) {
	c := client()
	j, err := types.ParseJID(jid)
	if c == nil || err != nil || j.Server == types.GroupServer || !c.IsConnected() {
		return
	}
	ctx, cancel := timeout(10 * time.Second)
	defer cancel()
	// asked even when our own presence can't go (no push name yet): WhatsApp may still answer with their last seen
	_ = c.SendPresence(ctx, types.PresenceAvailable)
	_ = c.SubscribePresence(ctx, j)
	// and under their LID too: WhatsApp now sends many contacts' presence from that
	if c.Store.LIDs != nil {
		if lid, err := c.Store.LIDs.GetLIDForPN(ctx, j); err == nil && !lid.IsEmpty() {
			_ = c.SubscribePresence(ctx, lid)
		}
	}
}

func Unwatch() {
	c := client()
	if c == nil || !c.IsConnected() {
		return
	}
	ctx, cancel := timeout(10 * time.Second)
	defer cancel()
	c.SendPresence(ctx, types.PresenceUnavailable)
}

// chatOf: the chat's JID as CMFX keys it (a phone number rather than a LID when known), "" for chats not shown
// (status, broadcast lists, channels).
// archived: jid (as chatOf gives it) is archived on WhatsApp, as whatsmeow's app state keeps it (under the phone
// number, or the chat's LID).
func archived(c *whatsmeow.Client, jid string) bool {
	if c == nil || c.Store.ChatSettings == nil {
		return false
	}
	j, err := types.ParseJID(jid)
	if err != nil {
		return false
	}
	ctx, cancel := timeout(5 * time.Second)
	defer cancel()
	if s, err := c.Store.ChatSettings.GetChatSettings(ctx, j); err == nil && s.Found {
		return s.Archived
	}
	if j.Server == types.DefaultUserServer && c.Store.LIDs != nil {
		if lid, err := c.Store.LIDs.GetLIDForPN(ctx, j); err == nil && !lid.IsEmpty() {
			if s, err := c.Store.ChatSettings.GetChatSettings(ctx, lid); err == nil {
				return s.Archived
			}
		}
	}
	return false
}

func chatOf(c *whatsmeow.Client, j types.JID) types.JID {
	j = j.ToNonAD()
	switch j.Server {
	case types.DefaultUserServer, types.GroupServer:
		return j
	case types.HiddenUserServer:
		if c.Store.LIDs == nil {
			return j
		}
		ctx, cancel := timeout(5 * time.Second)
		defer cancel()
		if pn, err := c.Store.LIDs.GetPNForLID(ctx, j); err == nil && !pn.IsEmpty() {
			return pn.ToNonAD()
		}
		return j
	}
	return types.EmptyJID
}

func keepMessage(c *whatsmeow.Client, e *events.Message, live bool) (msg, bool) {
	chat := chatOf(c, e.Info.Chat)
	if chat.IsEmpty() || e.Message == nil {
		return msg{}, false
	}
	jid := chat.String()
	if pm := e.Message.GetProtocolMessage(); pm != nil {
		switch pm.GetType() {
		case waE2E.ProtocolMessage_MESSAGE_EDIT:
			if _, text, ok := content(pm.GetEditedMessage()); ok {
				own.edit(jid, pm.GetKey().GetID(), text)
			}
		case waE2E.ProtocolMessage_REVOKE:
			own.edit(jid, pm.GetKey().GetID(), deleted)
		}
		return msg{}, false
	}
	if r := e.Message.GetReactionMessage(); r != nil {
		// a reaction: on the message it is for (shown on the watch's bubble)
		own.react(jid, r.GetKey().GetID(), r.GetText())
		return msg{}, false
	}
	if e.IsEdit {
		if _, text, ok := content(e.Message); ok {
			own.edit(jid, e.Info.ID, text)
		}
		return msg{}, false
	}
	kind, text, ok := content(e.Message)
	if !ok {
		return msg{}, false
	}
	m := msg{jid: jid, id: e.Info.ID, fromMe: e.Info.IsFromMe, kind: kind, text: text, ts: e.Info.Timestamp,
		group: chat.Server == types.GroupServer}
	if kind == kindSticker || kind == kindPhoto || kind == kindVoice {
		// kept to download the picture (the voice note) if the watch asks
		m.media, _ = proto.Marshal(e.Message)
	}
	if m.group && !m.fromMe {
		m.sender = e.Info.Sender.ToNonAD().String()
		m.who = shortName(displayName(c, chatOf(c, e.Info.Sender).String(), e.Info.PushName))
	}
	m.quote = quoteOf(c, e.Message)
	if !own.add(m, live) {
		return msg{}, false
	}
	if own.name(jid) == "" {
		own.setName(jid, nameFor(c, chat, e.Info.PushName, m.fromMe))
	}
	return m, true
}

// nameFor: a new chat's name: the group's subject, else the contact's or push name, else the number.
func nameFor(c *whatsmeow.Client, chat types.JID, push string, fromMe bool) string {
	if chat.Server == types.GroupServer {
		ctx, cancel := timeout(10 * time.Second)
		defer cancel()
		if g, err := c.GetGroupInfo(ctx, chat); err == nil && g.Name != "" {
			return g.Name
		}
		return "Group"
	}
	if n := displayName(c, chat.String(), ""); n != "" {
		return n
	}
	if push != "" && !fromMe {
		return push
	}
	return "+" + chat.User
}

// displayName: the address book's name for a person, else their business or push name, else `fallback`.
func displayName(c *whatsmeow.Client, jid, fallback string) string {
	j, err := types.ParseJID(jid)
	if c == nil || c.Store.Contacts == nil || err != nil || j.Server == types.GroupServer {
		return fallback
	}
	ctx, cancel := timeout(5 * time.Second)
	defer cancel()
	ci, err := c.Store.Contacts.GetContact(ctx, j)
	if err != nil || !ci.Found {
		return fallback
	}
	for _, n := range []string{ci.FullName, ci.FirstName, ci.BusinessName, ci.PushName} {
		if n = strings.TrimSpace(n); n != "" {
			return n
		}
	}
	return fallback
}

// shortName: a sender's first name in a group's bubbles.
func shortName(n string) string {
	if f := strings.Fields(n); len(f) > 0 && !strings.HasPrefix(n, "+") {
		return f[0]
	}
	return n
}

// history keeps the newest conversations of a history sync blob (a few dozen, the last `keep` messages each).
func history(c *whatsmeow.Client, h *waHistorySync.HistorySync) {
	if h == nil {
		return
	}
	// archived chats aren't synced (WhatsApp's own list hides them too)
	convs := slices.DeleteFunc(h.GetConversations(), func(conv *waHistorySync.Conversation) bool { return conv.GetArchived() })
	sort.Slice(convs, func(i, j int) bool { return stamp(convs[i]) > stamp(convs[j]) })
	if len(convs) > historyChats {
		convs = convs[:historyChats]
	}
	for _, conv := range convs {
		raw, err := types.ParseJID(conv.GetID())
		if err != nil {
			continue
		}
		chat := chatOf(c, raw)
		if chat.IsEmpty() {
			continue
		}
		jid := chat.String()
		if n := conv.GetName(); n != "" {
			own.setName(jid, n)
		}
		msgs := conv.GetMessages()
		if len(msgs) > keep {
			msgs = msgs[:keep]
		}
		push := ""
		for _, hm := range msgs {
			e, err := c.ParseWebMessage(raw, hm.GetMessage())
			if err != nil {
				continue
			}
			if !e.Info.IsFromMe && push == "" {
				push = e.Info.PushName
			}
			keepMessage(c, e, false)
			if e.Info.IsFromMe {
				// how far it got, as of the sync
				switch st := hm.GetMessage().GetStatus(); {
				case st >= waWeb.WebMessageInfo_READ:
					own.raise(jid, []string{e.Info.ID}, 2)
				case st == waWeb.WebMessageInfo_DELIVERY_ACK:
					own.raise(jid, []string{e.Info.ID}, 1)
				}
			}
		}
		if own.name(jid) == "" && !stampless(conv) {
			own.setName(jid, nameFor(c, chat, push, false))
		}
		if n := int(conv.GetUnreadCount()); n >= 0 {
			own.historyUnread(jid, n)
		}
	}
}

func stamp(c *waHistorySync.Conversation) uint64 {
	return max(c.GetConversationTimestamp(), c.GetLastMsgTimestamp())
}

func stampless(c *waHistorySync.Conversation) bool { return stamp(c) == 0 && len(c.GetMessages()) == 0 }

// MARK: who the open chat is

var (
	seenMu sync.Mutex
	// when each watched contact was last online (unix seconds), from their presence
	seen = map[string]int64{}
)

// LastSeen: when jid was last online (unix seconds), 0 if WhatsApp hasn't said (it tells only while watched, and
// not for those who hide it).
func LastSeen(jid string) int64 {
	seenMu.Lock()
	t := seen[jid]
	seenMu.Unlock()
	if t > 0 {
		return t
	}
	mu.Lock()
	s := own
	mu.Unlock()
	if s == nil {
		return 0
	}
	return s.lastSeen(jid)
}

// Avatar: jid's profile picture, the small preview WhatsApp keeps (a jpeg of ~96 px), nil without one.
func Avatar(jid string) ([]byte, error) {
	c := client()
	j, err := types.ParseJID(jid)
	if c == nil || err != nil {
		return nil, errNotOpen
	}
	ctx, cancel := timeout(15 * time.Second)
	defer cancel()
	info, err := c.GetProfilePictureInfo(ctx, j, &whatsmeow.GetProfilePictureParams{Preview: true})
	if err != nil || info == nil || info.URL == "" {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, info.URL, nil)
	if err != nil {
		return nil, err
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, errors.New(resp.Status)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 256<<10))
}

// Contacts: the address book WhatsApp shares with linked devices, as JSON [{jid, name}] sorted by name (saved
// names only: those the phone knows by a name you gave them), for the watch's new-chat picker.
func Contacts() string {
	c := client()
	if c == nil {
		return "[]"
	}
	ctx, cancel := timeout(10 * time.Second)
	defer cancel()
	all, err := c.Store.Contacts.GetAllContacts(ctx)
	if err != nil {
		return "[]"
	}
	type contact struct {
		JID  string `json:"jid"`
		Name string `json:"name"`
	}
	out := []contact{}
	seen := map[string]bool{}
	for j, info := range all {
		// the address book's name, else a business's (not a push name: everyone met in a group has one)
		name := ""
		for _, n := range []string{info.FullName, info.FirstName, info.BusinessName} {
			if n = strings.TrimSpace(n); n != "" {
				name = n
				break
			}
		}
		if name == "" {
			continue
		}
		// newer accounts keep many contacts under their LID: as a chat is keyed (the number when known)
		chat := chatOf(c, j)
		if chat.IsEmpty() || chat.Server == types.GroupServer || seen[chat.String()] {
			continue
		}
		seen[chat.String()] = true
		out = append(out, contact{chat.String(), name})
	}
	sort.Slice(out, func(a, b int) bool { return strings.ToLower(out[a].Name) < strings.ToLower(out[b].Name) })
	b, _ := json.Marshal(out)
	return string(b)
}

// quoteOf: what a message replies to, as quoteLine has it ("" not a reply): who wrote it ("You": us) and its text.
func quoteOf(c *whatsmeow.Client, m *waE2E.Message) string {
	ci := contextOf(m)
	if ci == nil || ci.GetQuotedMessage() == nil {
		return ""
	}
	kind, text, ok := content(ci.GetQuotedMessage())
	if !ok {
		return ""
	}
	if text == "" {
		text = kindName(kind)
	}
	who := ""
	if p, err := types.ParseJID(ci.GetParticipant()); err == nil && !p.IsEmpty() {
		p = p.ToNonAD()
		switch {
		case c != nil && c.Store.ID != nil && p.User == c.Store.ID.User,
			c != nil && !c.Store.LID.IsEmpty() && p.User == c.Store.LID.User:
			who = "You"
		case c != nil:
			pn := chatOf(c, p)
			who = shortName(displayName(c, pn.String(), ""))
			if who == "" && pn.Server == types.DefaultUserServer {
				who = "+" + pn.User
			}
		}
	}
	return quoteLine(who, text)
}
