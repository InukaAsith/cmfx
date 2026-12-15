package wabridge

import (
	"database/sql"
	"fmt"
	"strings"
	"time"
)

// CMFX's own small chat store: whatsmeow keeps keys and contacts, not history. The chat list (names, unread,
// preview) and the last `keep` messages per chat, filled from live messages, a limited history sync and own sends.

const keep = 15

const schema = `
CREATE TABLE IF NOT EXISTS chats (
	jid     TEXT PRIMARY KEY,
	name    TEXT NOT NULL DEFAULT '',
	unread  INTEGER NOT NULL DEFAULT 0,
	preview TEXT NOT NULL DEFAULT '',
	ts      INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS msgs (
	jid     TEXT NOT NULL,
	id      TEXT NOT NULL,
	from_me INTEGER NOT NULL,
	kind    INTEGER NOT NULL,
	text    TEXT NOT NULL,
	sender  TEXT NOT NULL DEFAULT '',
	who     TEXT NOT NULL DEFAULT '',
	ts      INTEGER NOT NULL,
	unread  INTEGER NOT NULL DEFAULT 0,
	PRIMARY KEY (jid, id)
);
CREATE INDEX IF NOT EXISTS msgs_ts ON msgs (jid, ts);
`

type store struct{ db *sql.DB }

type msg struct {
	jid, id     string
	fromMe      bool
	kind        int
	text        string
	sender, who string // sender's JID (groups: for the read receipt) and shown name
	ts          time.Time
	unread      bool
	group       bool
	state       int    // ours: 0 sent, 1 delivered, 2 read
	media       []byte // a sticker's or photo's message (protobuf)
	quote       string // what it replies to: "who\x1Ftext", short (quoteOf)
}

func openStore(path string) (*store, error) {
	db, err := sql.Open("sqlite", "file:"+path+"?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	if _, err = db.Exec(schema); err != nil {
		db.Close()
		return nil, err
	}
	// added later: our messages' state (0 sent, 1 delivered, 2 read), a sticker's or photo's message (to download
	// its picture when the watch asks); an existing store errors "duplicate column", fine
	db.Exec(`ALTER TABLE msgs ADD COLUMN state INTEGER NOT NULL DEFAULT 0`)
	db.Exec(`ALTER TABLE msgs ADD COLUMN media BLOB`)
	// and the reaction on it (an emoji; the latest, theirs or ours)
	db.Exec(`ALTER TABLE msgs ADD COLUMN react TEXT NOT NULL DEFAULT ''`)
	// and what it replies to: "who\x1Ftext" (quote)
	db.Exec(`ALTER TABLE msgs ADD COLUMN quote TEXT NOT NULL DEFAULT ''`)
	// a contact's last seen (unix seconds) as WhatsApp last said it
	db.Exec(`ALTER TABLE chats ADD COLUMN seen INTEGER NOT NULL DEFAULT 0`)
	return &store{db}, nil
}

func preview(m msg) string {
	t := m.text
	if t == "" {
		t = kindName(m.kind)
	}
	switch {
	case m.fromMe:
		return "You: " + t
	case m.group && m.who != "":
		return m.who + ": " + t
	}
	return t
}

// add keeps a message (a repeat of the same id is ignored) and, when it is the chat's newest, its preview.
// live: counts as unread when it is not ours.
func (s *store) add(m msg, live bool) bool {
	unread := live && !m.fromMe
	res, err := s.db.Exec(`INSERT OR IGNORE INTO msgs (jid, id, from_me, kind, text, sender, who, ts, unread, state, media, quote)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`, m.jid, m.id, m.fromMe, m.kind, m.text, m.sender, m.who, m.ts.Unix(),
		unread || m.unread, m.state, m.media, m.quote)
	if err == nil && len(m.media) > 0 {
		// saved before pictures were kept: the sticker or photo can be downloaded now
		s.db.Exec(`UPDATE msgs SET media = ? WHERE jid = ? AND id = ? AND media IS NULL`, m.media, m.jid, m.id)
	}
	if err != nil {
		return false
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return false
	}
	ts := m.ts.Unix()
	s.db.Exec(`INSERT INTO chats (jid, preview, ts) VALUES (?, ?, ?) ON CONFLICT (jid) DO UPDATE SET
		preview = CASE WHEN excluded.ts >= chats.ts THEN excluded.preview ELSE chats.preview END,
		ts = MAX(chats.ts, excluded.ts)`, m.jid, preview(m), ts)
	if unread {
		s.db.Exec(`UPDATE chats SET unread = unread + 1 WHERE jid = ?`, m.jid)
	} else if live && m.fromMe {
		// answered from another device: read there
		s.db.Exec(`UPDATE chats SET unread = 0 WHERE jid = ?`, m.jid)
		s.db.Exec(`UPDATE msgs SET unread = 0 WHERE jid = ?`, m.jid)
	}
	s.db.Exec(`DELETE FROM msgs WHERE jid = ? AND id NOT IN
		(SELECT id FROM msgs WHERE jid = ? ORDER BY ts DESC, rowid DESC LIMIT ?)`, m.jid, m.jid, keep)
	return true
}

func (s *store) setName(jid, name string) {
	if name = strings.TrimSpace(name); name == "" {
		return
	}
	s.db.Exec(`INSERT INTO chats (jid, name) VALUES (?, ?) ON CONFLICT (jid) DO UPDATE SET name = excluded.name`, jid, name)
}

// setSeen: jid's last seen, kept for the next time its chat opens.
func (s *store) setSeen(jid string, t int64) {
	s.db.Exec(`INSERT INTO chats (jid, seen) VALUES (?, ?) ON CONFLICT (jid) DO UPDATE SET seen = excluded.seen`, jid, t)
}

func (s *store) lastSeen(jid string) int64 {
	var t int64
	s.db.QueryRow(`SELECT seen FROM chats WHERE jid = ?`, jid).Scan(&t)
	return t
}

func (s *store) name(jid string) string {
	var n string
	s.db.QueryRow(`SELECT name FROM chats WHERE jid = ?`, jid).Scan(&n)
	return n
}

func (s *store) setUnread(jid string, n int) {
	s.db.Exec(`UPDATE chats SET unread = ? WHERE jid = ?`, n, jid)
}

type chatRow struct {
	JID     string `json:"jid"`
	Name    string `json:"name"`
	Unread  int    `json:"unread"`
	Preview string `json:"preview"`
	Time    int64  `json:"time"`
}

// chats: the newest n; kind 0 all, 1 people only (no groups), 2 groups only.
func (s *store) chats(n, kind int) []chatRow {
	out := []chatRow{}
	where := ""
	switch kind {
	case 1:
		where = ` AND jid NOT LIKE '%@g.us'`
	case 2:
		where = ` AND jid LIKE '%@g.us'`
	}
	rows, err := s.db.Query(`SELECT jid, name, unread, preview, ts FROM chats WHERE ts > 0`+where+` ORDER BY ts DESC LIMIT ?`, n)
	if err != nil {
		return out
	}
	defer rows.Close()
	for rows.Next() {
		var c chatRow
		if rows.Scan(&c.JID, &c.Name, &c.Unread, &c.Preview, &c.Time) == nil {
			out = append(out, c)
		}
	}
	return out
}

type msgRow struct {
	ID     string `json:"id"`
	FromMe bool   `json:"fromMe"`
	State  int    `json:"state"`
	Kind   int    `json:"kind"`
	Text   string `json:"text"`
	Who    string `json:"who,omitempty"`
	Time   int64  `json:"time"`
	React  string `json:"react,omitempty"`
	// what it replies to: "who\x1Ftext" (the phone puts it before the text for the watch's bubble)
	Quote string `json:"quote,omitempty"`
}

// react: the reaction on a message (empty: taken back).
func (s *store) react(jid, id, emoji string) {
	s.db.Exec(`UPDATE msgs SET react = ? WHERE jid = ? AND id = ?`, emoji, jid, id)
}

// remove: a message deleted for me (the chat's preview then the one before it).
func (s *store) remove(jid, id string) {
	s.db.Exec(`DELETE FROM msgs WHERE jid = ? AND id = ?`, jid, id)
	var m msg
	if s.db.QueryRow(`SELECT id, from_me, kind, text, who FROM msgs WHERE jid = ? ORDER BY ts DESC, rowid DESC LIMIT 1`, jid).
		Scan(&m.id, &m.fromMe, &m.kind, &m.text, &m.who) == nil {
		m.group = strings.HasSuffix(jid, "@g.us")
		s.db.Exec(`UPDATE chats SET preview = ? WHERE jid = ?`, preview(m), jid)
	} else {
		s.db.Exec(`UPDATE chats SET preview = '' WHERE jid = ?`, jid)
	}
}

// gap: messages of jid up to ts left out by the offline catch-up `catch` (its start, unix seconds): one marker for
// the catch-up, at the newest message left out, so it sits between what was kept before and what comes after. The
// chat goes where that message puts it in the list, its preview the note.
func (s *store) gap(jid string, catch int64, ts time.Time) {
	id := fmt.Sprintf("gap-%d", catch)
	s.db.Exec(`INSERT INTO msgs (jid, id, from_me, kind, text, ts) VALUES (?, ?, 0, ?, ?, ?)
		ON CONFLICT (jid, id) DO UPDATE SET ts = MAX(msgs.ts, excluded.ts)`, jid, id, kindGap, gapText, ts.Unix())
	s.db.Exec(`INSERT INTO chats (jid, preview, ts) VALUES (?, ?, ?) ON CONFLICT (jid) DO UPDATE SET
		preview = CASE WHEN excluded.ts >= chats.ts THEN excluded.preview ELSE chats.preview END,
		ts = MAX(chats.ts, excluded.ts)`, jid, gapText, ts.Unix())
	s.db.Exec(`DELETE FROM msgs WHERE jid = ? AND id NOT IN
		(SELECT id FROM msgs WHERE jid = ? ORDER BY ts DESC, rowid DESC LIMIT ?)`, jid, jid, keep)
}

// sentAt: a message's time (unix seconds), 0 unknown.
func (s *store) sentAt(jid, id string) (ts int64) {
	s.db.QueryRow(`SELECT ts FROM msgs WHERE jid = ? AND id = ?`, jid, id).Scan(&ts)
	return
}

// quoted: a message's text, whether ours, and its sender (groups), for a reply or a reaction.
func (s *store) quoted(jid, id string) (text string, kind int, fromMe bool, sender string, ok bool) {
	ok = s.db.QueryRow(`SELECT text, kind, from_me, sender FROM msgs WHERE jid = ? AND id = ? AND kind != 6`, jid, id).
		Scan(&text, &kind, &fromMe, &sender) == nil
	return
}

// messages: the last n, oldest first.
func (s *store) messages(jid string, n int) []msgRow {
	out := []msgRow{}
	rows, err := s.db.Query(`SELECT id, from_me, state, kind, text, who, ts, react, quote FROM
		(SELECT id, from_me, state, kind, text, who, ts, react, quote, rowid r FROM msgs WHERE jid = ? ORDER BY ts DESC, rowid DESC LIMIT ?)
		ORDER BY ts, r`, jid, n)
	if err != nil {
		return out
	}
	defer rows.Close()
	for rows.Next() {
		var m msgRow
		if rows.Scan(&m.ID, &m.FromMe, &m.State, &m.Kind, &m.Text, &m.Who, &m.Time, &m.React, &m.Quote) == nil {
			out = append(out, m)
		}
	}
	return out
}

// unreadIDs: the unread messages of jid, by sender (groups need one receipt per sender).
func (s *store) unreadIDs(jid string) (map[string][]string, int64) {
	out := map[string][]string{}
	var last int64
	rows, err := s.db.Query(`SELECT id, sender, ts FROM msgs WHERE jid = ? AND unread = 1 AND from_me = 0`, jid)
	if err != nil {
		return out, 0
	}
	defer rows.Close()
	for rows.Next() {
		var id, sender string
		var ts int64
		if rows.Scan(&id, &sender, &ts) == nil {
			out[sender] = append(out[sender], id)
			last = max(last, ts)
		}
	}
	return out, last
}

func (s *store) markRead(jid string) {
	s.db.Exec(`UPDATE msgs SET unread = 0 WHERE jid = ?`, jid)
	s.setUnread(jid, 0)
}

// historyUnread: a history sync's unread count, the newest n messages from others marked unread (for receipts).
func (s *store) historyUnread(jid string, n int) {
	s.setUnread(jid, n)
	if n > 0 {
		s.db.Exec(`UPDATE msgs SET unread = 1 WHERE jid = ? AND id IN
			(SELECT id FROM msgs WHERE jid = ? AND from_me = 0 ORDER BY ts DESC LIMIT ?)`, jid, jid, n)
	}
}

// edit: an edited or deleted message's new text, and the chat's preview when it is the newest.
func (s *store) edit(jid, id, text string) {
	s.db.Exec(`UPDATE msgs SET text = ?, kind = 0 WHERE jid = ? AND id = ?`, text, jid, id)
	var m msg
	var ts int64
	if s.db.QueryRow(`SELECT id, from_me, kind, text, who, ts FROM msgs WHERE jid = ? ORDER BY ts DESC, rowid DESC LIMIT 1`, jid).
		Scan(&m.id, &m.fromMe, &m.kind, &m.text, &m.who, &ts) == nil && m.id == id {
		m.group = strings.HasSuffix(jid, "@g.us")
		s.db.Exec(`UPDATE chats SET preview = ? WHERE jid = ?`, preview(m), jid)
	}
}

func (s *store) clear() {
	s.db.Exec(`DELETE FROM msgs`)
	s.db.Exec(`DELETE FROM chats`)
}

// raise: our messages ids in jid are now at least `state` (receipts come in any order). Whether any changed.
func (s *store) raise(jid string, ids []string, state int) bool {
	changed := false
	for _, id := range ids {
		res, err := s.db.Exec(`UPDATE msgs SET state = ? WHERE jid = ? AND id = ? AND from_me = 1 AND state < ?`,
			state, jid, id, state)
		if err == nil {
			if n, _ := res.RowsAffected(); n > 0 {
				changed = true
			}
		}
	}
	return changed
}

// mediaInfo: a sticker's or photo's stored message, whether ours, and its sender (groups).
func (s *store) mediaInfo(jid, id string) (media []byte, fromMe bool, sender string) {
	s.db.QueryRow(`SELECT media, from_me, sender FROM msgs WHERE jid = ? AND id = ?`, jid, id).Scan(&media, &fromMe, &sender)
	return
}

// setMedia: the stored message again (a new download path after the sender uploaded it again).
func (s *store) setMedia(jid, id string, media []byte) {
	s.db.Exec(`UPDATE msgs SET media = ? WHERE jid = ? AND id = ?`, media, jid, id)
}

// mediaOf: the stored message of a sticker or photo.
func (s *store) mediaOf(jid, id string) []byte {
	var b []byte
	s.db.QueryRow(`SELECT media FROM msgs WHERE jid = ? AND id = ?`, jid, id).Scan(&b)
	return b
}
