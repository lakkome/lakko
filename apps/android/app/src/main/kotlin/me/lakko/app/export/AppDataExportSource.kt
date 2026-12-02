// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.export

import android.content.Context
import java.util.Base64
import kotlinx.coroutines.CancellationException
import me.lakko.app.auth.AuthRepository
import me.lakko.app.chat.AttachmentBridge
import me.lakko.app.chat.AttachmentBridgeException
import me.lakko.app.chat.ChatRepository
import me.lakko.app.chat.MessageLogStore
import me.lakko.app.chat.PersistedMessage
import me.lakko.app.chat.membershipRowText
import me.lakko.app.chat.toAttachmentRef
import me.lakko.app.chat.toChatMessage
import me.lakko.app.contacts.ContactsRepository
import me.lakko.app.devices.sync.DeviceGroupSyncRepository
import me.lakko.app.feed.FeedSealedStore
import me.lakko.app.profile.OwnProfileStore
import me.lakko.app.profile.ProfileDirectory
import me.lakko.app.chat.ConversationKind
import me.lakko.app.ui.chat.conversationKind
import me.lakko.app.ui.chat.conversationTitle
import me.lakko.app.webauthn.WebauthnClient
import uniffi.lakko_ffi_uniffi.AttachmentRef

/**
 * `docs/ux/settings.md` section 9 — [DataExportSource] over the stores this
 * device keeps: the message log, the stored channel posts, the contacts, the
 * DeviceGroup-synced state (folders, pins, mutes, archive), the block
 * register and the who-can-find-me setting. The server is asked for
 * `account.json` and for the attachment files only.
 */
public class AppDataExportSource(
    private val context: Context,
    private val accountIdB64: String,
    private val accountId: ByteArray,
    private val username: String?,
    private val authRepository: AuthRepository,
    private val chatRepository: ChatRepository,
    private val contactsRepository: ContactsRepository,
    private val deviceGroupSync: DeviceGroupSyncRepository,
    /** A channel's title as this device shows it, `null` when unknown. */
    private val channelTitle: (String) -> String?,
    /** Whether this account publishes the channel (owner or publisher
     *  device): its posts are the person's own. */
    private val channelIsOwn: (String) -> Boolean = { false },
) : DataExportSource {
    private val directory = ProfileDirectory.get(context)
    private val own by lazy { OwnProfileStore.load(context, accountId) }

    override suspend fun accountJson(): String {
        val bearer = authRepository.accountForDeletion()?.bearer
        return WebauthnClient().use { client ->
            client.setSessionToken(bearer)
            client.exportAccountJson()
        }
    }

    override fun ownName(): String =
        own?.displayName?.takeIf { it.isNotBlank() } ?: username?.let { "@$it" } ?: ""

    override fun username(): String? = username

    override suspend fun photo(): ByteArray? {
        val still = own?.avatar?.still ?: return null
        return try {
            me.lakko.app.avatar.AvatarImages.stillBytes(context, still)
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Throwable) {
            null
        }
    }

    override fun contacts(): List<ExportModel.Contact> =
        contactsRepository.state.value.accepted.map { c ->
            val key = Base64.getEncoder().encodeToString(c.request.fromPubkey)
            val resolved = directory.resolve(key)
            ExportModel.Contact(name = resolved.primary, username = resolved.verifiedUsername, accountKey = key)
        }

    override fun settings(): ExportModel.Settings {
        val flags = deviceGroupSync.flags.value
        val folders = deviceGroupSync.folders.value.map { f ->
            ExportModel.Folder(
                name = f.meta.name,
                conversations = f.included.map { hex(it.id) },
                pinned = f.pinned.map { hex(it.id) },
            )
        }
        val blocked = me.lakko.app.moderation.BlockRegister.state.value
            ?.takeIf { it.accountIdB64 == accountIdB64 }
            ?.blocked
            .orEmpty()
            .map { ExportModel.Blocked(it.accountKeyB64, ExportModel.isoUtc(it.blockedAtMs)) }
        // The setting in force; an account that never chose has the default.
        val visibility = runCatching {
            me.lakko.app.reach.ReachManager.get(context).currentVisibility()
        }.getOrNull() ?: uniffi.lakko_ffi_uniffi.defaultVisibilitySetting()
        return ExportModel.Settings(
            folders = folders,
            pinned = flags.filterValues { it.pinned }.keys.sorted(),
            muted = flags.filterValues { it.muted }.keys.sorted(),
            archived = flags.filterValues { it.archived }.keys.sorted(),
            blocked = blocked,
            whoCanFindMe = ExportModel.WhoCanFindMe(
                mode = visibility.mode.name.lowercase(),
                contactsOfContacts = visibility.contactsOfContacts,
            ),
        )
    }

    override fun conversations(): List<DataExportSource.Conversation> {
        val out = mutableListOf<DataExportSource.Conversation>()
        val log = MessageLogStore.getLog(context, accountIdB64)
        val groups = log?.groups.orEmpty()
        // `docs/ux/settings.md` section 9.3 — one entry per conversation, as
        // the chat list draws one row (ADR-0073 R.5): the segments of a
        // conversation are merged under its current group's id.
        val lineage = chatRepository.lineageNow()
        val held = chatRepository.state.value.threads.map { me.lakko.app.chat.HeldGroup(it.groupIdHex, !it.membershipEnded) }
        val covered = HashSet<String>()
        fun segmentOf(hex: String, distance: Int): ExportModel.Segment<List<AttachmentRef>>? {
            val group = groups[hex] ?: return null
            val pairs = group.messages.map { m ->
                val refs = m.attachments.mapNotNull { a -> a.toAttachmentRef()?.let { a to it } }
                ExportModel.source(m.copy(attachments = refs.map { it.first }), serviceLine(m)) to refs.map { it.second }
            }
            return ExportModel.Segment(distance, pairs.map { it.first }, pairs.map { it.second })
        }
        fun add(headHex: String, parts: List<ExportModel.Segment<List<AttachmentRef>>>) {
            if (parts.isEmpty()) return
            val (rows, refs) = ExportModel.mergeSegments(parts)
            if (rows.none(ExportModel::isExported)) return
            val kind = when (conversationKind(chatRepository, headHex)) {
                ConversationKind.Group -> ExportModel.ChatKind.GROUP
                else -> ExportModel.ChatKind.ONE_TO_ONE
            }
            out += DataExportSource.Conversation(
                id = headHex,
                kind = kind,
                title = conversationTitle(context, chatRepository, directory, headHex),
                rows = rows,
                refs = refs,
            )
        }
        for (plan in me.lakko.app.chat.planConversations(held, lineage)) {
            val segments = plan.heldSegments
            covered += segments
            val headIndex = segments.indexOf(plan.headHex)
            if (headIndex < 0) continue
            // A segment past the head (rare) is numbered beyond every older
            // one, so no two ids clash.
            add(
                plan.headHex,
                segments.mapIndexedNotNull { i, hex ->
                    segmentOf(hex, if (i <= headIndex) headIndex - i else segments.size + (i - headIndex))
                },
            )
        }
        // A log no held group stands for any more is still this device's
        // history: its own entry.
        for (hex in groups.keys) if (hex !in covered) add(hex, listOfNotNull(segmentOf(hex, 0)))
        val posts = FeedSealedStore.loadChannelPostLog(context, accountIdB64)
        posts.channels.forEach { (channelHex, slot) ->
            if (slot.posts.isEmpty()) return@forEach
            val title = channelTitle(channelHex) ?: channelHex
            val own = channelIsOwn(channelHex)
            val rows = slot.posts.map { p ->
                ExportModel.channelPostRow(
                    cursor = p.cursor,
                    serverTsMs = p.serverTsMs,
                    text = p.text,
                    attachments = p.media.filter { it.ref?.toAttachmentRef() != null }.map {
                        ExportModel.SourceAttachment(it.mime ?: it.ref?.mime, it.ref?.size?.toLong() ?: 0L, it.ref?.name)
                    },
                    channelTitle = title,
                    own = own,
                )
            }
            val refs = slot.posts.map { p -> p.media.mapNotNull { it.ref?.toAttachmentRef() } }
            out += DataExportSource.Conversation(channelHex, ExportModel.ChatKind.CHANNEL, title, rows, refs)
        }
        return out
    }

    /** The line the conversation draws for a system row; `null` when it draws none. */
    private fun serviceLine(m: PersistedMessage): String? {
        if (m.direction != "system") return null
        m.call?.let { call ->
            return me.lakko.app.chat.callLineOf(call) ?: m.text
        }
        val chat = m.toChatMessage() ?: return null
        membershipRowText(chat, { directory.resolve(it).primary })?.let { return it }
        if (m.text.startsWith("[mls ") && m.text.endsWith("]")) return null
        return m.text.takeIf { it.isNotBlank() }
    }

    override fun authorName(keyB64: String?): String =
        keyB64?.let { directory.resolve(it).primary } ?: me.lakko.app.profile.PLACEHOLDER_MEMBER

    override suspend fun fetchAttachment(ref: AttachmentRef): ByteArray? = try {
        AttachmentBridge.downloadAndDecrypt(ref)
    } catch (_: AttachmentBridgeException.Missing) {
        null
    }

    override fun appVersion(): String =
        "${me.lakko.app.BuildConfig.VERSION_NAME} (${me.lakko.app.BuildConfig.VERSION_CODE})"

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
