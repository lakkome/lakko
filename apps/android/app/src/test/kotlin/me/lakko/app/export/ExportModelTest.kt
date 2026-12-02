// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.export

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.lakko.app.chat.PersistedAttachment
import me.lakko.app.chat.PersistedMessage
import me.lakko.app.chat.PersistedReaction
import me.lakko.app.chat.PersistedReply
import me.lakko.app.export.ExportModel.Part
import me.lakko.app.ui.settings.SettingsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.lakko_ffi_uniffi.AttachmentRef
import uniffi.lakko_ffi_uniffi.ExportParts

/** `docs/ux/settings.md` sections 1 and 9 — the export JSON and the order of Settings. */
class ExportModelTest {

    private fun row(id: Long, direction: String = "incoming", text: String = "hi", deleted: Boolean = false) =
        ExportModel.SourceMessage(
            id = id,
            createdAt = "2026-12-02T13:45:30.123Z",
            direction = direction,
            authorKeyB64 = "KEY",
            text = text,
            deleted = deleted,
        )

    @Test
    fun `the sections are the ten of the spec in order, with no Account`() {
        assertEquals(
            listOf(
                "settings.section.profile", "settings.section.privacy", "settings.section.security",
                "settings.section.devices", "settings.section.notifications", "settings.section.folders",
                "settings.section.appearance", "settings.language.title", "settings.section.media",
                "settings.section.about",
            ),
            SettingsSection.entries.map { it.titleKey },
        )
    }

    @Test
    fun `the parts are in the page's order and only media starts off`() {
        assertEquals(listOf("profile", "contacts", "chats", "media", "settings"), Part.entries.map { it.key })
        assertEquals(setOf(Part.MEDIA), Part.entries.filterNot { it.defaultOn }.toSet())
        assertEquals("export.part.media.sub", Part.MEDIA.subKey)
    }

    @Test
    fun `a message carries the spec's field names and leaves absent fields out`() {
        val m = ExportModel.messages(listOf(row(7)), ownName = "Me", author = { "Anna" })
        val json = Json.parseToJsonElement(ExportModel.encodeChat(ExportModel.Chat("Anna", ExportModel.ChatKind.ONE_TO_ONE, m)))
            .jsonObject
        assertEquals("one_to_one", json["kind"]!!.jsonPrimitive.content)
        val msg = json["messages"]!!.jsonArray.single().jsonObject
        assertEquals(
            setOf("id", "sent_at", "author", "author_is_me", "text", "edited", "reactions", "attachments"),
            msg.keys,
        )
        assertEquals("2026-12-02T13:45:30Z", msg["sent_at"]!!.jsonPrimitive.content)
        assertEquals("Anna", msg["author"]!!.jsonPrimitive.content)
    }

    @Test
    fun `deleted messages and bookkeeping rows are left out`() {
        val rows = listOf(
            row(1),
            row(2, deleted = true),
            row(3, direction = "system").copy(bookkeeping = true),
            row(4, direction = "system").copy(serviceLine = "Call, 2 min", call = true),
        )
        val out = ExportModel.messages(rows, "Me", { "A" })
        assertEquals(listOf(1L, 4L), out.map { it.id })
        val call = out.last()
        assertEquals("call", call.kind)
        assertEquals("Call, 2 min", call.line)
        assertEquals("", call.author)
        assertEquals("", call.text)
    }

    @Test
    fun `own rows name the person and replies and forwards are carried`() {
        val r = row(5, direction = "outgoing").copy(replyTo = 3, forwardedFrom = "Ivan", edited = true)
        val m = ExportModel.messages(listOf(r), "Me", { "A" }).single()
        assertTrue(m.authorIsMe)
        assertEquals("Me", m.author)
        assertEquals(3L, m.replyTo)
        assertEquals("Ivan", m.forwardedFrom)
        assertTrue(m.edited)
    }

    @Test
    fun `a gone attachment is listed with gone and no file`() {
        val r = row(9).copy(
            attachments = listOf(
                ExportModel.SourceAttachment("image/jpeg", 100, "a.jpg"),
                ExportModel.SourceAttachment(null, 5, null),
            ),
        )
        val m = ExportModel.messages(
            listOf(r), "Me", { "A" },
            attachmentFile = { _, i -> if (i == 0) "9-1-a.jpg" else null },
            attachmentGone = { _, i -> i == 1 },
        ).single()
        assertEquals("9-1-a.jpg", m.attachments[0].file)
        assertNull(m.attachments[0].gone)
        assertNull(m.attachments[1].file)
        assertEquals(true, m.attachments[1].gone)
        assertEquals("application/octet-stream", m.attachments[1].mime)
        val encoded = Json.parseToJsonElement(
            ExportModel.encodeChat(ExportModel.Chat("x", ExportModel.ChatKind.GROUP, listOf(m))),
        ).jsonObject["messages"]!!.jsonArray[0].jsonObject["attachments"]!!.jsonArray
        assertFalse("gone" in encoded[0].jsonObject)
        assertEquals("true", encoded[1].jsonObject["gone"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a stored row is reduced with its reactions, reply and system line`() {
        val p = PersistedMessage(
            messageId = 11,
            direction = "incoming",
            text = "t",
            attachments = listOf(PersistedAttachment("AA==", "AA==", "AA==", "text/plain", 3uL, "n.txt")),
            createdAt = "2026-01-01T00:00:00Z",
            authorKeyB64 = "K",
            reactions = listOf(
                PersistedReaction("A", "+1"),
                PersistedReaction("B", "+1"),
                PersistedReaction("A", "+1"),
                PersistedReaction(null, "x"),
            ),
            reply = PersistedReply(target = 4),
        )
        val s = ExportModel.source(p, serviceLine = null)
        assertEquals(mapOf("+1" to 2L), s.reactions)
        assertEquals(4L, s.replyTo)
        assertFalse(s.bookkeeping)
        assertEquals(3L, s.attachments.single().size)
        val commit = p.copy(direction = "system", text = "[mls commit]")
        assertTrue(ExportModel.source(commit, serviceLine = null).bookkeeping)
        val deleted = p.copy(deleted = true)
        assertFalse(ExportModel.isExported(ExportModel.source(deleted, null)))
    }

    @Test
    fun `the segments of one conversation merge in time order with history ids for older segments`() {
        val old = ExportModel.Segment(
            distanceFromHead = 1,
            rows = listOf(
                row(10).copy(createdAt = "2026-01-01T10:00:00Z", text = "a"),
                row(11).copy(createdAt = "2026-01-01T12:00:00Z", text = "c", replyTo = 10),
            ),
            refs = listOf("r10", "r11"),
        )
        // The head's ids restart; its rows interleave by time and keep their ids.
        val head = ExportModel.Segment(
            distanceFromHead = 0,
            rows = listOf(
                row(1).copy(createdAt = "2026-01-01T11:00:00Z", text = "b"),
                row(2).copy(createdAt = "2026-01-01T12:00:00Z", text = "d", replyTo = 1),
            ),
            refs = listOf("r1", "r2"),
        )
        // Passed head first: order does not depend on it.
        val (rows, refs) = ExportModel.mergeSegments(listOf(head, old))
        assertEquals(listOf("a", "b", "c", "d"), rows.map { it.text })
        assertEquals(listOf("r10", "r1", "r11", "r2"), refs)
        val h10 = me.lakko.app.chat.historyRowId(10, 1)
        assertEquals(listOf(h10, 1L, me.lakko.app.chat.historyRowId(11, 1), 2L), rows.map { it.id })
        assertTrue(h10 < 0)
        // A tie at 12:00 puts the older segment first; replies follow the renumbering.
        assertEquals(h10, rows[2].replyTo)
        assertEquals(1L, rows[3].replyTo)
    }

    @Test
    fun `a time that does not parse keeps its place after the row before it`() {
        val older = ExportModel.Segment(
            1,
            listOf(
                row(1).copy(createdAt = "2026-01-01T10:00:00Z", text = "a"),
                row(2).copy(createdAt = "garbled", text = "a2"),
            ),
            listOf(0, 0),
        )
        val head = ExportModel.Segment(
            0,
            listOf(
                row(1).copy(createdAt = "garbled", text = "b0"),
                row(2).copy(createdAt = "2026-01-01T09:00:00Z", text = "b"),
                row(3).copy(createdAt = "2026-01-01T11:00:00Z", text = "c"),
            ),
            listOf(0, 0, 0),
        )
        val (rows, _) = ExportModel.mergeSegments(listOf(older, head))
        assertEquals(listOf("b0", "b", "a", "a2", "c"), rows.map { it.text })
    }

    @Test
    fun `a post of a channel this account publishes is the person's own`() {
        val own = ExportModel.channelPostRow(7, 0, "hi", emptyList(), "News", own = true)
        val other = ExportModel.channelPostRow(8, 0, "yo", emptyList(), "News", own = false)
        val out = ExportModel.messages(listOf(own, other), ownName = "Me", author = { "?" })
        assertTrue(out[0].authorIsMe)
        assertEquals("Me", out[0].author)
        assertFalse(out[1].authorIsMe)
        assertEquals("News", out[1].author)
        assertEquals("1970-01-01T00:00:00Z", out[0].sentAt)
    }

    @Test
    fun `merged segments with a reused message id keep their attachments and media names apart`() = runTest {
        val a = row(5).copy(createdAt = "2026-01-01T10:00:00Z",
            attachments = listOf(ExportModel.SourceAttachment("image/jpeg", 3, "p.jpg")))
        val b = row(5).copy(createdAt = "2026-01-01T11:00:00Z",
            attachments = listOf(ExportModel.SourceAttachment("image/jpeg", 3, "p.jpg")))
        val source = object : DataExportSource by FakeSource() {
            override fun conversations() = listOf(
                DataExportSource.Conversation("head", ExportModel.ChatKind.GROUP, "G", listOf(a, b), listOf(listOf(ref(1)), listOf(ref(2)))),
            )
        }
        val sink = FakeSink()
        writer(source, sink, ByteArrayOutputStream()).write(setOf(Part.CHATS, Part.MEDIA)) {}
        assertEquals(listOf("media/1/5-1-p.jpg", "media/1/2-5-1-p.jpg"), sink.entries.filter { it.startsWith("media/") })
        val msgs = Json.parseToJsonElement(sink.bytes.getValue("chats/1-G.json").toString()).jsonObject["messages"]!!.jsonArray
        assertEquals(2, msgs.size)
        assertEquals("2-5-1-p.jpg", msgs[1].jsonObject["attachments"]!!.jsonArray[0].jsonObject["file"]!!.jsonPrimitive.content)
        val index = Json.parseToJsonElement(sink.bytes.getValue("chats/index.json").toString()).jsonObject["chats"]!!.jsonArray
        assertEquals(1, index.size)
        assertEquals("head", index[0].jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the archive name is ascii with the local date`() {
        val d = java.time.LocalDate.of(2026, 12, 2)
        assertEquals("lakko-export-anna_1-2026-12-02.zip", ExportModel.archiveName("anna_1", d))
        assertEquals("lakko-export-account-2026-12-02.zip", ExportModel.archiveName(null, d))
        assertEquals("lakko-export-account-2026-12-02.zip", ExportModel.archiveName("ÄÖ", d))
    }

    @Test
    fun `media names keep the message id and place`() {
        assertEquals("12-1-a.jpg", ExportModel.mediaFileName(12, 0, "a.jpg") { it })
        assertEquals("12-2-file", ExportModel.mediaFileName(12, 1, null) { it })
        assertEquals("12-3-file", ExportModel.mediaFileName(12, 2, "x") { "" })
    }

    @Test
    fun `settings carry their field names`() {
        val s = ExportModel.Settings(
            folders = listOf(ExportModel.Folder("Work", listOf("aa"), emptyList())),
            pinned = listOf("aa"),
            muted = emptyList(),
            archived = emptyList(),
            blocked = listOf(ExportModel.Blocked("K", "2026-01-01T00:00:00Z")),
            whoCanFindMe = ExportModel.WhoCanFindMe("some", true),
        )
        val json = Json.parseToJsonElement(ExportModel.encodeSettings(s)).jsonObject
        assertEquals(setOf("folders", "pinned", "muted", "archived", "blocked", "who_can_find_me"), json.keys)
        assertEquals("K", json["blocked"]!!.jsonArray[0].jsonObject["account_key"]!!.jsonPrimitive.content)
        assertTrue("contacts_of_contacts" in json["who_can_find_me"]!!.jsonObject)
        val contacts = Json.parseToJsonElement(
            ExportModel.encodeContacts(ExportModel.Contacts(listOf(ExportModel.Contact("A", null, "K")))),
        ).jsonObject["contacts"]!!.jsonArray[0] as JsonObject
        assertEquals(setOf("name", "account_key"), contacts.keys)
    }

    // ----- The writer --------------------------------------------------------

    private class FakeSink : ExportSink {
        val entries = mutableListOf<String>()
        val bytes = HashMap<String, ByteArrayOutputStream>()
        private var open: String? = null
        override fun beginEntry(path: String, modifiedUnixMs: Long): ByteArray {
            entries += path
            open = path
            bytes[path] = ByteArrayOutputStream()
            return "<$path>".toByteArray()
        }
        override fun update(chunk: ByteArray) {
            bytes.getValue(open!!).write(chunk)
        }
        override fun endEntry(): ByteArray {
            open = null
            return "</>".toByteArray()
        }
        override fun finish(): ByteArray = "END".toByteArray()
    }

    private fun ref(b: Byte) = AttachmentRef(
        blobId = ByteArray(32) { b }, key = ByteArray(32), nonce = ByteArray(12),
        mime = "image/jpeg", size = 3uL, name = "p.jpg",
    )

    private inner class FakeSource(val goneBlob: Byte? = null) : DataExportSource {
        val fetched = mutableListOf<Byte>()
        override suspend fun accountJson() = "{\"account_id_b64\":\"x\"}"
        override fun ownName() = "Me"
        override fun username() = "me"
        override suspend fun photo(): ByteArray? = null
        override fun contacts() = listOf(ExportModel.Contact("A", null, "K"))
        override fun settings() = ExportModel.Settings(
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), ExportModel.WhoCanFindMe("nobody", false),
        )
        override fun conversations() = listOf(
            DataExportSource.Conversation(
                id = "ab",
                kind = ExportModel.ChatKind.GROUP,
                title = "Book club",
                rows = listOf(
                    row(1).copy(attachments = listOf(ExportModel.SourceAttachment("image/jpeg", 3, "p.jpg"))),
                    row(2, deleted = true).copy(attachments = listOf(ExportModel.SourceAttachment("image/jpeg", 3, "q.jpg"))),
                    row(3).copy(attachments = listOf(ExportModel.SourceAttachment("image/jpeg", 3, "p.jpg"))),
                ),
                refs = listOf(listOf(ref(1)), listOf(ref(2)), listOf(ref(3))),
            ),
        )
        override fun authorName(keyB64: String?) = "A"
        override suspend fun fetchAttachment(ref: AttachmentRef): ByteArray? {
            fetched += ref.blobId[0]
            return if (ref.blobId[0] == goneBlob) null else byteArrayOf(1, 2, 3)
        }
        override fun appVersion() = "1.0 (1)"
    }

    private fun writer(source: DataExportSource, sink: ExportSink, out: ByteArrayOutputStream) = DataExportWriter(
        source = source,
        sink = sink,
        out = out,
        nowMs = { 1_000L },
        readme = { _, _, p: ExportParts -> "README media=${p.media}" },
        stem = { n, title -> "$n-${title.replace(' ', '_')}" },
        renderHtml = { json, _, _ -> "<html>${json.length}</html>" },
        safeName = { it },
    )

    @Test
    fun `without media the archive has the parts and the chats, and no media folder`() = runTest {
        val sink = FakeSink()
        val out = ByteArrayOutputStream()
        val source = FakeSource()
        val size = writer(source, sink, out).write(Part.entries.filter { it.defaultOn }.toSet()) {}
        assertEquals(
            listOf(
                "README.txt", "account.json", "profile.json", "contacts.json", "settings.json",
                "chats/1-Book_club.json", "chats/1-Book_club.html", "chats/index.json",
            ),
            sink.entries,
        )
        assertTrue(source.fetched.isEmpty())
        assertEquals(out.size().toLong(), size)
        assertTrue(out.toString().endsWith("END"))
        val chat = Json.parseToJsonElement(sink.bytes.getValue("chats/1-Book_club.json").toString()).jsonObject
        assertEquals(listOf(1L, 3L), chat["messages"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content.toLong() })
        val index = Json.parseToJsonElement(sink.bytes.getValue("chats/index.json").toString()).jsonObject
        assertEquals(
            "chats/1-Book_club.html",
            index["chats"]!!.jsonArray[0].jsonObject["html"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `with media, kept files are written and a gone file is listed as gone`() = runTest {
        val sink = FakeSink()
        val source = FakeSource(goneBlob = 3)
        writer(source, sink, ByteArrayOutputStream()).write(setOf(Part.CHATS, Part.MEDIA)) {}
        assertEquals(listOf<Byte>(1, 3), source.fetched)
        assertTrue("media/1/1-1-p.jpg" in sink.entries)
        assertFalse(sink.entries.any { it.startsWith("media/1/3-") })
        val msgs = Json.parseToJsonElement(sink.bytes.getValue("chats/1-Book_club.json").toString())
            .jsonObject["messages"]!!.jsonArray
        assertEquals("1-1-p.jpg", msgs[0].jsonObject["attachments"]!!.jsonArray[0].jsonObject["file"]!!.jsonPrimitive.content)
        assertEquals("true", msgs[1].jsonObject["attachments"]!!.jsonArray[0].jsonObject["gone"]!!.jsonPrimitive.content)
    }

    @Test
    fun `media alone writes the files but no chat pages`() = runTest {
        val sink = FakeSink()
        writer(FakeSource(), sink, ByteArrayOutputStream()).write(setOf(Part.MEDIA)) {}
        assertEquals(listOf("README.txt", "account.json", "media/1/1-1-p.jpg", "media/1/3-1-p.jpg"), sink.entries)
    }

    @Test
    fun `a cancelled export stops`() = runTest {
        val sink = FakeSink()
        var thrown: Throwable? = null
        val job = launch {
            try {
                writer(FakeSource(), sink, ByteArrayOutputStream()).write(setOf(Part.CHATS)) { step ->
                    if (step is ExportStep.Chats) throw CancellationException("stop")
                }
            } catch (e: CancellationException) {
                thrown = e
            }
        }
        job.join()
        assertTrue(thrown != null)
        assertFalse("chats/index.json" in sink.entries)
    }
}
