// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.chat

import android.content.Context
import me.lakko.app.account.AccountStoreGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/**
 * `docs/ux/storage.md` section 8 — [MessageLogStore] over the per-conversation
 * files: the ADR-0077 store gate refuses writes AND the conversion of an
 * ended session's log, and Forget device removes both layouts.
 *
 * Robolectric for the `Context`; the Android Keystore does not exist here, so
 * a marking sealer stands in for it.
 */
@RunWith(RobolectricTestRunner::class)
class MessageLogStoreGateTest {

    private object MarkingSealer : LogSealer {
        private val magic = "SEAL".toByteArray()
        override fun seal(plaintext: ByteArray): ByteArray = magic + plaintext
        override fun open(blob: ByteArray): ByteArray {
            if (!blob.copyOfRange(0, minOf(blob.size, magic.size)).contentEquals(magic)) {
                throw LogOpenException(permanent = true)
            }
            return blob.copyOfRange(magic.size, blob.size)
        }
    }

    private lateinit var context: Context
    private val account = "QUJDREVGR0hJSktMTU5PUA=="
    private val g1 = "aa".repeat(32)
    private val g2 = "bb".repeat(32)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        MessageLogStore.sealer = MarkingSealer
        MessageLogStore.resetForTest()
        AccountStoreGate.resetForTest()
    }

    @After
    fun tearDown() {
        File(context.noBackupFilesDir, "lakko-message-logs").deleteRecursively()
        MessageLogStore.sealer = KeystoreLogSealer
        MessageLogStore.resetForTest()
        AccountStoreGate.resetForTest()
    }

    private fun group(cursor: Long, vararg ids: Long) = PersistedGroup(
        cursor = cursor,
        messages = ids.map {
            PersistedMessage(
                messageId = it,
                direction = "outgoing",
                text = "m$it",
                attachments = emptyList(),
                createdAt = "2026-12-03T10:00:00Z",
            )
        },
    )

    private val root get() = File(context.noBackupFilesDir, "lakko-message-logs")
    private val legacy get() = File(root, "${account.replace('/', '_')}.bin")
    private val accountDir get() = File(root, account.replace('/', '_'))

    private fun writeLegacy(groups: Map<String, PersistedGroup>) {
        root.mkdirs()
        val json = messageLogJson.encodeToString(MessageLogPayload.serializer(), MessageLogPayload(groups = groups))
        legacy.writeBytes(MarkingSealer.seal(json.toByteArray()))
    }

    @Test
    fun `a sealed account's log takes no write`() {
        assertTrue(MessageLogStore.putLog(context, account, MessageLogPayload(groups = mapOf(g1 to group(1, 1)))))
        AccountStoreGate.seal(account)
        assertFalse(MessageLogStore.putLog(context, account, MessageLogPayload(groups = mapOf(g1 to group(2, 1, 2)))))
        assertFalse(MessageLogStore.deleteGroupFromLog(context, account, g1))
        assertEquals(group(1, 1), MessageLogStore.getGroup(context, account, g1))
    }

    @Test
    fun `a sealed account's old file is not converted, and still reads`() {
        writeLegacy(mapOf(g1 to group(1, 1), g2 to group(2, 2)))
        AccountStoreGate.seal(account)
        assertEquals(setOf(g1, g2), MessageLogStore.getLog(context, account)!!.groups.keys)
        assertTrue(legacy.exists())
        assertFalse(accountDir.exists())

        AccountStoreGate.open(account)
        assertEquals(setOf(g1, g2), MessageLogStore.getLog(context, account)!!.groups.keys)
        assertFalse(legacy.exists())
        assertTrue(File(accountDir, "c/$g1.bin").exists())
    }

    @Test
    fun `the first open converts, and a later write touches the new layout only`() {
        writeLegacy(mapOf(g1 to group(1, 1), g2 to group(2, 2)))
        val log = MessageLogStore.getLog(context, account)!!
        assertEquals(group(2, 2), log.groups[g2])
        assertTrue(MessageLogStore.putLog(context, account, MessageLogPayload(groups = log.groups + (g1 to group(3, 1, 3)))))
        assertEquals(group(3, 1, 3), MessageLogStore.getGroup(context, account, g1))
        assertEquals(group(2, 2), MessageLogStore.getGroup(context, account, g2))
        assertEquals(setOf(g1, g2), MessageLogStore.summaries(context, account).keys)
    }

    @Test
    fun `forget device removes both layouts`() {
        MessageLogStore.putLog(context, account, MessageLogPayload(groups = mapOf(g1 to group(1, 1))))
        writeLegacy(mapOf(g2 to group(2, 2)))
        MessageLogStore.deleteLog(context, account)
        assertFalse(legacy.exists())
        assertFalse(accountDir.exists())
        assertNull(MessageLogStore.getLog(context, account))
    }
}
