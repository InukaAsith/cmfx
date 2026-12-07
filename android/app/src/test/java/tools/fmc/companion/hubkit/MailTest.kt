package tools.fmc.companion.hubkit

import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** CMFX iOS HubKit's mail checks (Checks.swift: mime, imap) for the Kotlin port. */
class MailTest {
    private fun crlf(s: String) = s.trimIndent().replace("\n", "\r\n").toByteArray()

    @Test fun mime() {
        val alt = crlf("""
            From: =?UTF-8?B?Wm/DqyBNw7xsbGVy?= <zoe@example.com>
            To: Sam <sam@example.org>
            Subject: =?iso-8859-1?Q?R=E9union_de?=
             =?iso-8859-1?Q?_lundi?= ok
            Message-ID: <abc@example.com>
            MIME-Version: 1.0
            Content-Type: multipart/alternative;
             boundary="b1=_x"

            This is a multi-part message.
            --b1=_x
            Content-Type: text/plain; charset="utf-8"
            Content-Transfer-Encoding: quoted-printable

            Caf=C3=A9 at 10? It's a long line that goes on and on and gets a soft =
            break.
            --b1=_x
            Content-Type: text/html; charset="utf-8"

            <p>HTML version</p>
            --b1=_x--
            """)
        val m = Mime.parse(alt)
        assertEquals("Zoë Müller <zoe@example.com>", m.header("From"))
        assertEquals("Zoë Müller", MailText.name(m.header("From") ?: ""))
        assertEquals("Réunion de lundi ok", m.header("subject"))
        assertEquals("<abc@example.com>", m.header("message-id"))
        assertEquals("Café at 10? It's a long line that goes on and on and gets a soft break.", Mime.text(m))
        val html = "<html><head><style>p{}</style></head><body><p>Price – €5</p><p>See you&nbsp;soon</p></body></html>"
        val b64 = java.util.Base64.getMimeEncoder(76, "\n".toByteArray()).encodeToString(html.toByteArray(charset("windows-1252")))
        val h = ("From: shop@example.com\nSubject: Order\nContent-Type: text/html; charset=windows-1252\nContent-Transfer-Encoding: base64\n\n$b64\n")
            .replace("\n", "\r\n").toByteArray()
        assertEquals("Price – €5 See you soon", Mime.text(h)?.let(MailText::body))
        val nested = """
            From: "Doe, Jane" <jane@example.com>
            Subject: =?utf-8?q?Caf=C3=A9_?= =?utf-8?b?4pyT?=
            Content-Type: multipart/mixed; boundary=outer

            --outer
            Content-Type: multipart/alternative; boundary="inner"

            --inner
            Content-Type: text/plain; charset=utf-8
            Content-Transfer-Encoding: 8bit

            Hello ✓ ünïcode
            --inner
            Content-Type: text/html

            <b>no</b>
            --inner--

            --outer
            Content-Type: text/plain; name="notes.txt"
            Content-Disposition: attachment; filename="notes.txt"

            not this
            --outer--
            """.trimIndent().toByteArray()
        val n = Mime.parse(nested)
        assertEquals("Hello ✓ ünïcode", Mime.text(n))
        assertEquals("Café ✓", n.header("subject"))
        assertEquals("Doe, Jane", MailText.name(n.header("from") ?: ""))
        assertEquals("éé x", Mime.words("=?UTF-8?B?w6k=?= =?UTF-8?B?w6k=?= x"))
        assertEquals("✓", Mime.words("=?UTF-8?B?4pw=?= =?UTF-8?B?kw==?="))
        assertEquals("Re: hello Jörg there", Mime.words("Re: hello =?ISO-8859-1?Q?J=F6rg?= there"))
        assertEquals("=?bogus", Mime.words("=?bogus"))
        assertEquals("Grüße", Mime.text("Content-Type: text/plain; charset=ISO-8859-1\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\nGr=FC=DFe".toByteArray()))
        val cutB = java.util.Base64.getEncoder().encodeToString("Hello there, general.".toByteArray()).dropLast(3)
        val cut = ("Content-Type: multipart/mixed; boundary=zz\n\n--zz\nContent-Type: text/plain\nContent-Transfer-Encoding: base64\n\n$cutB").replace("\n", "\r\n").toByteArray()
        assertEquals("Hello there, gener", Mime.text(cut))
        assertEquals("Just text", Mime.text("Subject: x\n\nJust text".toByteArray()))
        assertEquals("naïve.txt", Mime.param("attachment; filename*=UTF-8''na%C3%AFve.txt", "filename"))
        val r = String(MailText.reply("\"Doe, Jane\" <jane@example.com>", "Café ✓", "<m@x>", "", "ok", "me@example.org",
            ZonedDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC), "<id@example.org>"))
        for (want in listOf("From: me@example.org\r\n", "To: \"Doe, Jane\" <jane@example.com>\r\n", "Subject: =?UTF-8?B?",
            "Date: Thu, 01 Jan 1970", "Message-ID: <id@example.org>\r\n", "References: <m@x>\r\n")) assertTrue(r.contains(want), want)
        assertTrue(MailText.newID("Me <me@example.org>").endsWith("@example.org>"))
    }

    @Test fun imap() {
        val r = Imap.Reader()
        val env = "* 7 FETCH (UID 4242 FLAGS (\\Answered) ENVELOPE (\"Thu, 19 Nov 2026 10:00:00 +0000\" {26}\r\n=?UTF-8?Q?Caf=C3=A9_time?= " +
            "((\"Priya \\\"P\\\" Perera\" NIL \"priya\" \"example.com\")) NIL NIL ((NIL NIL \"me\" \"example.org\")) NIL NIL NIL \"<id1@example.com>\"))\r\n"
        val whole = env.toByteArray() + "* 8 FETCH (UID 4243 FLAGS (\\Seen) BODY[]<0> {5}\r\nHi)\r\n)\r\nA4 OK Fetch completed\r\n".toByteArray()
        r.feed(whole.copyOf(60))
        assertNull(r.next())
        r.feed(whole.copyOfRange(60, whole.size))
        val first = r.next(); val second = r.next(); val third = r.next()
        assertEquals(env, first?.let { String(it) })
        val f = Imap.fetch(first!!)!!
        val s = Imap.summary(f.second)!!
        assertTrue(f.first == 7 && s.uid == 4242L && !s.seen)
        assertEquals("Café time", s.subject)
        assertEquals("Priya P Perera <priya@example.com>", s.from)
        assertEquals("<id1@example.com>", s.messageID)
        val f2 = Imap.fetch(second!!)!!
        with(Imap) { assertEquals("Hi)\r\n", f2.second["BODY[]<0>"]?.text) }
        assertEquals(true, Imap.summary(f2.second)?.seen)
        assertEquals(true, Imap.status(third!!, "A4")?.ok)
        assertNull(r.next())
        val no = Imap.status("A1 NO [AUTHENTICATIONFAILED] Invalid credentials (Failure)\r\n".toByteArray(), "A1")
        assertEquals(Imap.Status(false, "NO", "Invalid credentials (Failure)"), no)
        assertNull(Imap.status("A10 OK x".toByteArray(), "A1"))
        assertEquals(listOf("\\hasnochildren", "\\all") to "[Gmail]/All Mail", Imap.list("* LIST (\\HasNoChildren \\All) \"/\" \"[Gmail]/All Mail\"\r\n".toByteArray()))
        assertEquals("INBOX", Imap.list("* LIST () \".\" INBOX\r\n".toByteArray())?.second)
        assertEquals(listOf("\\archive"), Imap.list("* LIST (\\Archive) \"/\" {7}\r\nArchive\r\n".toByteArray())?.first)
        assertEquals(listOf(3L, 9L, 12L), Imap.search("* SEARCH 3 9 12\r\n".toByteArray()))
        assertEquals(23, Imap.exists("* 23 EXISTS\r\n".toByteArray()))
        assertEquals("3857529045", Imap.code("* OK [UIDVALIDITY 3857529045] UIDs valid\r\n".toByteArray(), "UIDVALIDITY"))
        assertEquals(listOf("IMAP4REV1", "MOVE", "UIDPLUS", "LITERAL+"), Imap.capabilities("* CAPABILITY IMAP4rev1 MOVE UIDPLUS literal+\r\n".toByteArray()))
        assertEquals("\"pa\\\"ss\\\\word\"", Imap.quote("pa\"ss\\word"))
        assertNull(Imap.quote("pässword")); assertNull(Imap.quote("a\r\nb"))
        with(Imap) {
            assertEquals("BODY[HEADER.FIELDS (FROM)]", values("* 1 FETCH (BODY[HEADER.FIELDS (FROM)] \"x\")".toByteArray()).last().list?.first()?.atom)
        }
        assertNotNull(Imap.values("* OK [ALERT] don't \"unbalanced ( {99}\r\nab".toByteArray()))
        assertNull(Smtp.reply(listOf("250-smtp.example.com", "250-AUTH PLAIN LOGIN")))
        assertEquals(250 to "smtp.example.com\nAUTH PLAIN LOGIN\nSTARTTLS", Smtp.reply(listOf("250-smtp.example.com", "250-AUTH PLAIN LOGIN", "250 STARTTLS")))
        assertEquals(535, Smtp.reply(listOf("535 5.7.8 Bad credentials"))?.first)
        assertEquals("a\r\n..b\r\n...\r\nc\r\n.\r\n", String(Smtp.data("a\n.b\r\n..\nc\n".toByteArray())))
        assertEquals("AHVAeABw", Smtp.plain("u@x", "p"))
    }
}
