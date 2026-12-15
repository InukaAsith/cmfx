package wabridge

import (
	"strings"
	"testing"
	"time"

	"go.mau.fi/whatsmeow/proto/waE2E"
	"google.golang.org/protobuf/proto"
)

func TestOpenAndStore(t *testing.T) {
	if err := Open(t.TempDir()); err != nil {
		t.Fatal(err)
	}
	if Linked() || State() != "unlinked" {
		t.Fatal("a fresh store is not linked")
	}
	now := time.Now()
	for i := 0; i < 60; i++ {
		own.add(msg{jid: "1@s.whatsapp.net", id: string(rune('A' + i)), text: "hi", ts: now.Add(time.Duration(i) * time.Second)}, true)
	}
	own.add(msg{jid: "1@s.whatsapp.net", id: string(rune('A' + 59)), text: "dup", ts: now}, true)
	own.add(msg{jid: "2@g.us", id: "x", kind: kindPhoto, who: "Sam", ts: now.Add(-time.Hour), group: true}, false)
	own.setName("2@g.us", "Team")
	c := Chats()
	if !strings.Contains(c, `"unread":60`) || !strings.Contains(c, `"preview":"Sam: Photo"`) || strings.Index(c, `"1@`) > strings.Index(c, `"2@`) {
		t.Fatal(c)
	}
	if m := Messages("1@s.whatsapp.net"); strings.Count(m, "fromMe") != 12 {
		t.Fatal(m)
	}
	var n int
	own.db.QueryRow(`SELECT COUNT(*) FROM msgs WHERE jid = '1@s.whatsapp.net'`).Scan(&n)
	if n != keep {
		t.Fatal(n)
	}
	own.edit("1@s.whatsapp.net", string(rune('A'+59)), deleted)
	MarkRead("1@s.whatsapp.net")
	if c := Chats(); !strings.Contains(c, `"unread":0,"preview":"`+deleted+`"`) {
		t.Fatal(c)
	}
}

func TestGapSitsBetween(t *testing.T) {
	if err := Open(t.TempDir()); err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	jid := "3@s.whatsapp.net"
	own.add(msg{jid: jid, id: "old", text: "yesterday", ts: now.Add(-30 * time.Hour)}, false)
	// two messages of the night left out by one catch-up: one marker, at the newer
	own.gap(jid, 100, now.Add(-10*time.Hour))
	own.gap(jid, 100, now.Add(-9*time.Hour))
	own.add(msg{jid: jid, id: "new", text: "morning", ts: now.Add(-time.Hour)}, true)
	m := Messages(jid)
	if strings.Count(m, gapText) != 1 || !(strings.Index(m, "yesterday") < strings.Index(m, gapText) && strings.Index(m, gapText) < strings.Index(m, "morning")) {
		t.Fatal(m)
	}
	if _, _, _, _, ok := own.quoted(jid, "gap-100"); ok {
		t.Fatal("a gap is never quoted")
	}
	if c := Chats(); !strings.Contains(c, `"preview":"morning"`) {
		t.Fatal(c)
	}
	// only a gap after the last kept message: the list says so
	own.gap("4@s.whatsapp.net", 100, now.Add(-8*time.Hour))
	if c := Chats(); !strings.Contains(c, `"preview":"`+gapText+`"`) {
		t.Fatal(c)
	}
}

func TestStaleOnlyWhileCatchingUp(t *testing.T) {
	mu.Lock()
	synced = false
	mu.Unlock()
	if !stale(time.Now().Add(-fresh-time.Minute)) || stale(time.Now().Add(-time.Hour)) || stale(time.Time{}) {
		t.Fatal("catching up: older than fresh is stale, the last hours are not")
	}
	mu.Lock()
	synced = true
	mu.Unlock()
	if stale(time.Now().Add(-48 * time.Hour)) {
		t.Fatal("synced: a live event is never stale")
	}
}

func TestQuoteLineIsShort(t *testing.T) {
	q := quoteLine("Alexandra Montgomery-Smith", "a very long message that goes on and on past what the watch shows")
	who, text, ok := strings.Cut(q, "\x1f")
	if !ok || len([]rune(who)) > 16 || len([]rune(text)) > 32 || !strings.HasSuffix(text, "…") {
		t.Fatalf("quoteLine = %q", q)
	}
}

func TestQuoteOfReply(t *testing.T) {
	m := &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{Text: proto.String("yes"),
		ContextInfo: &waE2E.ContextInfo{QuotedMessage: &waE2E.Message{Conversation: proto.String("coming?")}}}}
	if q := quoteOf(nil, m); q != "\x1fcoming?" {
		t.Fatalf("quoteOf = %q", q)
	}
	if q := quoteOf(nil, &waE2E.Message{Conversation: proto.String("hi")}); q != "" {
		t.Fatalf("not a reply: %q", q)
	}
}
