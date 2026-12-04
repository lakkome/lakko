// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.chat

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * `docs/ux/storage.md` section 8 — the message log stored one sealed file per
 * conversation, and the one-time conversion of the old whole-account file.
 *
 * Plain JVM: the sealer is a fake that marks its output and counts what it
 * sealed, so which files a write touched can be observed without a Keystore.
 */
class ConversationLogFilesTest {

    /** "SEAL" + the plaintext; [open] refuses anything else as permanent,
     *  or everything as transient while [unavailable] is set. */
    private class FakeSealer : LogSealer {
        val sealed = mutableListOf<String>()
        var unavailable = false
        var failSealsAfter = Int.MAX_VALUE

        override fun seal(plaintext: ByteArray): ByteArray {
            if (sealed.size >= failSealsAfter) error("seal refused")
            sealed += String(plaintext, Charsets.UTF_8)
            return MAGIC + plaintext
        }

        override fun open(blob: ByteArray): ByteArray {
            if (unavailable) throw LogOpenException(permanent = false)
            if (blob.size < MAGIC.size || !blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
                throw LogOpenException(permanent = true)
            }
            return blob.copyOfRange(MAGIC.size, blob.size)
        }

        companion object {
            val MAGIC = "SEAL".toByteArray()
        }
    }

    private lateinit var root: File
    private val sealer = FakeSealer()
    private val account = "acct/with+slash=="

    @Before
    fun setUp() {
        root = Files.createTempDirectory("conv-log").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun files() = ConversationLogFiles(root, account, sealer)

    private fun row(id: Long, text: String = "m$id") = PersistedMessage(
        messageId = id,
        direction = "incoming",
        text = text,
        attachments = emptyList(),
        createdAt = "2026-12-03T10:00:${"%02d".format(id % 60)}Z",
    )

    private fun group(cursor: Long, vararg ids: Long) =
        PersistedGroup(cursor = cursor, messages = ids.map { row(it) })

    private val g1 = "aa".repeat(32)
    private val g2 = "bb".repeat(32)
    private val g3 = "cc".repeat(32)

    private fun writeLegacy(payload: MessageLogPayload) {
        val json = messageLogJson.encodeToString(MessageLogPayload.serializer(), payload)
        files().legacyFile.writeBytes(FakeSealer.MAGIC + json.toByteArray())
    }

    private fun conversationFile(hex: String) =
        File(files().conversationDir, ConversationLogFiles.fileNameOf(hex))

    @Test
    fun `a change to one conversation writes that file and the index only`() {
        val store = files()
        assertTrue(store.putAll(mapOf(g1 to group(1, 1), g2 to group(2, 2), g3 to group(3, 3))).ok)
        val before2 = conversationFile(g2).readBytes()
        val before3 = conversationFile(g3).readBytes()
        val stamp2 = conversationFile(g2).lastModified()
        sealer.sealed.clear()

        val result = store.putAll(mapOf(g1 to group(5, 1, 4), g2 to group(2, 2), g3 to group(3, 3)))
        assertTrue(result.ok)
        assertEquals(1, result.written)
        assertEquals(0, result.cursorOnly)

        // One conversation file and the index were sealed, nothing else.
        assertEquals(2, sealer.sealed.size)
        assertTrue(sealer.sealed[0].contains("\"groupIdHex\":\"$g1\""))
        assertTrue(sealer.sealed[1].contains("\"conversations\""))
        assertArrayEquals(before2, conversationFile(g2).readBytes())
        assertArrayEquals(before3, conversationFile(g3).readBytes())
        assertEquals(stamp2, conversationFile(g2).lastModified())
        assertEquals(listOf(1L, 4L), store.readOne(g1)!!.messages.map { it.messageId })
    }

    @Test
    fun `an unchanged log writes nothing`() {
        val store = files()
        store.putAll(mapOf(g1 to group(1, 1)))
        sealer.sealed.clear()
        assertTrue(store.putAll(mapOf(g1 to group(1, 1))).ok)
        assertTrue(sealer.sealed.isEmpty())
    }

    @Test
    fun `a moved cursor alone rewrites the file and is counted as such`() {
        val store = files()
        store.putAll(mapOf(g1 to group(1, 1), g2 to group(2, 2)))
        val result = store.putAll(mapOf(g1 to group(8, 1), g2 to group(2, 2)))
        assertEquals(1, result.written)
        assertEquals(1, result.cursorOnly)
        assertEquals(8L, files().readOne(g1)!!.cursor)
    }

    @Test
    fun `a conversation left out of a whole write is deleted, the others kept`() {
        val store = files()
        store.putAll(mapOf(g1 to group(1, 1), g2 to group(2, 2)))
        assertEquals(1, store.putAll(mapOf(g1 to group(1, 1))).deleted)
        assertFalse(conversationFile(g2).exists())
        assertEquals(setOf(g1), files().readAll()!!.groups.keys)
        assertEquals(setOf(g1), files().summaries().keys)
    }

    @Test
    fun `the whole log reads back from the files, without the index`() {
        files().putAll(mapOf(g1 to group(1, 1, 2), g2 to group(9, 9)))
        files().indexFile.delete()
        val back = files().readAll()!!
        assertEquals(group(1, 1, 2), back.groups[g1])
        assertEquals(group(9, 9), back.groups[g2])
        // The summaries are rebuilt from the files.
        val summaries = files().summaries()
        assertEquals(2, summaries[g1]!!.messageCount)
        assertEquals(2L, summaries[g1]!!.newestMessageId)
        assertEquals(9L, summaries[g2]!!.cursor)
    }

    @Test
    fun `the summaries come from the index without opening a conversation file`() {
        files().putAll(mapOf(g1 to group(7, 3, 5)))
        // A conversation file that no longer opens does not matter to them.
        conversationFile(g1).writeBytes("garbage".toByteArray())
        val summary = files().summaries()[g1]!!
        assertEquals(7L, summary.cursor)
        assertEquals(2, summary.messageCount)
        assertEquals(5L, summary.newestMessageId)
        assertNull(summary.savedThroughMessageId)
    }

    @Test
    fun `no log on disk reads as none`() {
        assertNull(files().readAll())
        assertNull(files().readOne(g1))
    }

    @Test
    fun `deleting one conversation removes its file and index entry only`() {
        val store = files()
        store.putAll(mapOf(g1 to group(1, 1), g2 to group(2, 2)))
        assertTrue(store.deleteOne(g1))
        assertFalse(store.deleteOne(g1))
        assertNull(files().readOne(g1))
        assertEquals(setOf(g2), files().summaries().keys)
        assertEquals(group(2, 2), files().readOne(g2))
    }

    @Test
    fun `the wipe removes the old file and every conversation file`() {
        writeLegacy(MessageLogPayload(groups = mapOf(g3 to group(3, 3))))
        files().putAll(mapOf(g1 to group(1, 1)))
        files().deleteAll()
        assertFalse(files().legacyFile.exists())
        assertFalse(files().accountDir.exists())
        assertNull(files().readAll())
    }

    // ---- the conversion ------------------------------------------------

    @Test
    fun `the old file is split into conversation files, verified, then deleted`() {
        val old = MessageLogPayload(groups = mapOf(g1 to group(1, 1, 2), g2 to group(4, 4)))
        writeLegacy(old)
        assertEquals(LegacyConversion.CONVERTED, files().convertLegacy())
        assertFalse(files().legacyFile.exists())
        assertEquals(old.groups, files().readAll()!!.groups)
        assertEquals(group(4, 4), files().readOne(g2))
        assertEquals(setOf(g1, g2), files().summaries().keys)
    }

    @Test
    fun `the conversion run again does nothing`() {
        writeLegacy(MessageLogPayload(groups = mapOf(g1 to group(1, 1))))
        assertEquals(LegacyConversion.CONVERTED, files().convertLegacy())
        val bytes = conversationFile(g1).readBytes()
        sealer.sealed.clear()
        assertEquals(LegacyConversion.NOTHING, files().convertLegacy())
        assertTrue(sealer.sealed.isEmpty())
        assertArrayEquals(bytes, conversationFile(g1).readBytes())
    }

    @Test
    fun `an interrupted conversion keeps the old file and finishes on the next run`() {
        val old = MessageLogPayload(groups = mapOf(g1 to group(1, 1), g2 to group(2, 2), g3 to group(3, 3)))
        writeLegacy(old)
        // The process dies after the first conversation file was written.
        sealer.failSealsAfter = 1
        assertEquals(LegacyConversion.KEPT, files().convertLegacy())
        assertTrue(files().legacyFile.exists())
        // In the window every conversation still reads, from either layout.
        assertEquals(old.groups, files().readAll()!!.groups)
        assertEquals(group(3, 3), files().readOne(g3))

        sealer.failSealsAfter = Int.MAX_VALUE
        assertEquals(LegacyConversion.CONVERTED, files().convertLegacy())
        assertFalse(files().legacyFile.exists())
        assertEquals(old.groups, files().readAll()!!.groups)
    }

    @Test
    fun `a conversation file written after the old one wins over it`() {
        writeLegacy(MessageLogPayload(groups = mapOf(g1 to group(1, 1), g2 to group(2, 2))))
        // The new code wrote g1 before the conversion ran (it never does
        // before the store converts, but a crash between may leave it so).
        files().putAll(mapOf(g1 to group(5, 1, 5)))
        assertEquals(LegacyConversion.CONVERTED, files().convertLegacy())
        val back = files().readAll()!!.groups
        assertEquals(group(5, 1, 5), back[g1])
        assertEquals(group(2, 2), back[g2])
    }

    @Test
    fun `an old file that can never be opened is dropped, one unavailable now is kept`() {
        files().legacyFile.writeBytes("not sealed by this key".toByteArray())
        assertEquals(LegacyConversion.DROPPED_UNREADABLE, files().convertLegacy())
        assertFalse(files().legacyFile.exists())

        writeLegacy(MessageLogPayload(groups = mapOf(g1 to group(1, 1))))
        sealer.unavailable = true
        assertEquals(LegacyConversion.KEPT, files().convertLegacy())
        assertTrue(files().legacyFile.exists())
        sealer.unavailable = false
        assertEquals(LegacyConversion.CONVERTED, files().convertLegacy())
    }

    @Test
    fun `an old file that opens but is not a log is dropped`() {
        files().legacyFile.writeBytes(FakeSealer.MAGIC + "{not json".toByteArray())
        assertEquals(LegacyConversion.DROPPED_UNREADABLE, files().convertLegacy())
    }

    // ---- the background read -----------------------------------------

    @Test
    fun `the background read opens one conversation file and writes nothing`() {
        files().putAll(mapOf(g1 to group(1, 1), g2 to group(2, 2)))
        // The other conversation's file is damaged: the read never opens it.
        conversationFile(g2).writeBytes("garbage".toByteArray())
        val stamps = root.walkTopDown().filter { it.isFile }.associate { it.path to it.lastModified() }
        sealer.sealed.clear()
        assertEquals(group(1, 1), files().readOne(g1))
        assertEquals(group(1, 1), files().readOne(g1.uppercase()))
        assertTrue(sealer.sealed.isEmpty())
        assertEquals(stamps, root.walkTopDown().filter { it.isFile }.associate { it.path to it.lastModified() })
    }

    @Test
    fun `the background read finds a conversation in the old file before the conversion`() {
        writeLegacy(MessageLogPayload(groups = mapOf(g1 to group(1, 1))))
        sealer.sealed.clear()
        assertEquals(group(1, 1), files().readOne(g1))
        assertTrue(files().legacyFile.exists())
        assertFalse(files().accountDir.exists())
        assertTrue(sealer.sealed.isEmpty())
    }

    @Test
    fun `file names are the group id in lower case`() {
        assertEquals("$g1.bin", ConversationLogFiles.fileNameOf(g1.uppercase()))
        val odd = ConversationLogFiles.fileNameOf("not/hex")
        assertTrue(odd.startsWith("x") && !odd.contains("/"))
        assertNotNull(odd)
    }
}
