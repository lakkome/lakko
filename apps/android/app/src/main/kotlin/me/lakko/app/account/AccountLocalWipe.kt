// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.account

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Forget device and Delete account leave nothing of the account behind
 * (maintainer rule, 2026-09-30).
 *
 * [wipeAccountLocalData] is the ONE list of this client's per-account
 * persistent stores. Every store keyed by the account (or holding rows tagged
 * with it) is removed for that account, and every retired device-wide row a
 * store no longer reads is removed with it, since it may still hold this
 * account's data. Other accounts' rows stay, and so do genuine device
 * settings: the theme (`lakko-appearance`), the media preferences
 * (`lakko-media-prefs`: record mode, autoplay, the GIF note; the recent emoji
 * and tone rows in the same file are per account and go), the KT-log root floor (`lakko-transparency-root`), the
 * notification-permission prompt marker, the anti-censorship and release
 * checker preferences, the device's push token (`lakko-push`, forgotten by the
 * push unsubscribe) and the Keystore wrap keys shared by every account.
 *
 * Log out does NOT come here: it keeps the account's data for its next
 * sign-in.
 *
 * Order: the push wake binding and this app's delivered notifications go
 * first, then every other store. Each store is its own best-effort step: one
 * that fails (a Keystore the OS invalidated, say) is logged and never stops
 * the others. The caller has already stopped the in-memory runtimes that
 * could write a store back (chat, contacts, channels, device sync), so a
 * deleted row stays deleted.
 *
 * Called from [me.lakko.app.auth.AuthRepository.forgetDevice], which Forget
 * device and Delete account both reach through the same orchestration in
 * `MainActivity`, and from the signed-out screens' wipe
 * ([me.lakko.app.auth.AuthRepository.wipeAfterKeyReset]). A device whose
 * account keys were reset elsewhere runs [wipeKeepingRecallRecord] first.
 */
public object AccountLocalWipe {

    private const val TAG: String = "lakko-wipe"

    /** One named best-effort deletion. */
    public class Step internal constructor(public val name: String, internal val run: (Context, String) -> Unit)

    /**
     * Remove every piece of [accountIdB64]'s local data on this device.
     * Never throws. Returns the names of the steps that failed (empty when
     * every store was removed); each failure is also logged.
     */
    public fun wipeAccountLocalData(context: Context, accountIdB64: String): List<String> =
        runSteps(context, accountIdB64, steps)

    /**
     * ADR-0074 section 1.1 - the STAGED wipe of a device whose account keys
     * were reset elsewhere: everything [wipeAccountLocalData] removes EXCEPT
     * the recall record ([RECALL_RECORD_STEP]), which is what lets the person
     * take the account back. The full wipe runs later, when the record goes.
     */
    public fun wipeKeepingRecallRecord(context: Context, accountIdB64: String): List<String> =
        runSteps(context, accountIdB64, stagedSteps)

    /** [wipeAccountLocalData] over an explicit step list (tests prove the
     *  inventory walk notices a store left out). */
    internal fun runSteps(context: Context, accountIdB64: String, steps: List<Step>): List<String> {
        if (accountIdB64.isEmpty()) return emptyList()
        // From here on the rows a signed-out account may still be written
        // (guess budget, owed logout, recall record) are refused too, until
        // the account lands again ([AccountStoreGate.writeUnlessWiped]).
        AccountStoreGate.markWiped(accountIdB64)
        val app = context.applicationContext
        val failed = ArrayList<String>()
        for (step in steps) {
            try {
                step.run(app, accountIdB64)
            } catch (cause: Throwable) {
                failed += step.name
                Log.w(TAG, "wipe step ${step.name} failed: ${cause.javaClass.simpleName}")
            }
        }
        if (failed.isEmpty()) {
            Log.i(TAG, "account data wiped (${steps.size} stores)")
        } else {
            Log.w(TAG, "account data wiped with ${failed.size} of ${steps.size} stores failing")
        }
        return failed
    }

    /** The stores, in the order they are removed. */
    public val steps: List<Step> = listOf(
        // ---- push first (ADR-0042, amended 2026-09-30) ----------------------
        Step("push-sign-out") { ctx, _ -> me.lakko.app.push.PushSignOut.clearFirst(ctx) },
        Step("push-routing-secrets") { ctx, acct ->
            me.lakko.app.push.PushRoutingSecretStore.clearForAccount(ctx, acct)
        },
        Step("push-route-index") { ctx, acct ->
            // ADR-0078 — the subscription ids name this account's push-gw
            // rows; hand them to the unsubscribe that runs after the wipe
            // before the route rows (where they live) go.
            val routes = me.lakko.app.push.PushRouteStore(ctx)
            me.lakko.app.push.PendingPushUnsubscribes(ctx).stash(routes.subscriptionIds(acct))
            routes.clearForAccount(acct)
        },

        // ---- session + identity material ------------------------------------
        Step("session-token") { ctx, acct -> me.lakko.app.auth.SessionTokenStore.deleteSessionToken(ctx, acct) },
        // ADR-0099 section 4: the restricted session of a suspended account.
        Step("suspension") { ctx, acct -> me.lakko.app.auth.SuspensionStore.delete(ctx, acct) },
        Step("session-record") { ctx, acct ->
            val store = me.lakko.app.auth.SessionStore(ctx)
            if (store.load()?.accountIdB64 == acct) store.clear()
        },
        Step("device-key") { ctx, acct -> me.lakko.app.auth.DeviceKeyStore.deleteDeviceKey(ctx, acct) },
        Step("account-identity-seed") { ctx, acct ->
            me.lakko.app.auth.AccountIdentitySeedStore.deleteAccountIdentitySeed(ctx, acct)
        },
        Step("device-identity-seed") { ctx, acct ->
            me.lakko.app.auth.DeviceIdentityStore.deleteDeviceIdentitySeed(ctx, acct)
        },
        Step("export-key") { ctx, acct -> me.lakko.app.auth.ExportKeyStore.deleteExportKey(ctx, acct) },
        // The guest marker (`auth/GuestAccount.kt`): a plain row. (The phrase
        // a device still owes its person is `auth/RecoveryOwed.kt`, below.)
        Step("guest-account") { ctx, acct ->
            me.lakko.app.auth.SharedPrefsMarkerStorage(ctx, me.lakko.app.auth.GUEST_ACCOUNT_PREFS)
                .remove(me.lakko.app.auth.guestMarkerKey(acct))
        },
        // One pool per account (ADR-0054, account data since 2026-10-01): this
        // account's tokens, in memory and on disk, go; other accounts' stay.
        // `under` also removes the retired device-wide `pool.json`.
        Step("anon-token-pool") { ctx, acct ->
            me.lakko.app.anon.AnonTokens.forgetAccount(acct)
            me.lakko.app.anon.FileAnonTokenStore.under(ctx.noBackupFilesDir).delete(acct)
        },

        // ---- recovery --------------------------------------------------------
        // The local three-word guess budget and the owed-phrase / owed-publish
        // markers.
        Step("three-words-budget") { ctx, acct ->
            me.lakko.app.auth.ThreeWordsBudgetStore.onDevice(ctx).clearAccount(acct)
        },
        Step("recovery-owed") { ctx, acct -> me.lakko.app.auth.RecoveryOwedStore.onDevice(ctx).clearAccount(acct) },
        // ADR-0075: how the account is protected as last learned (flags and
        // times, never the address), and the notice cursor with the
        // own-action markers.
        Step("account-protection") { ctx, acct ->
            me.lakko.app.auth.AccountProtectionStore.onDevice(ctx).clearAccount(acct)
        },
        Step("account-notices") { ctx, acct -> me.lakko.app.auth.AccountNoticeStore.onDevice(ctx).clearAccount(acct) },
        // ADR-0076: a rename still owed and the stamp of the last one.
        Step("username-rename") { ctx, acct -> me.lakko.app.auth.UsernameRenameStore.onDevice(ctx).clearAccount(acct) },
        // ADR-0073: the attestation and the step markers of a reset whose
        // publish is still owed.
        Step("key-reset-owed") { ctx, acct -> me.lakko.app.auth.KeyResetOwedStore.onDevice(ctx).clear(acct) },
        // ADR-0074: the "auth recorded this identity key" mark, a logout the
        // server was not told about, and a device removal still owed.
        Step("genesis-recorded") { ctx, acct -> me.lakko.app.auth.GenesisRecordedStore.onDevice(ctx).clear(acct) },
        Step("logout-owed") { ctx, acct -> me.lakko.app.auth.LogoutOwedStore.onDevice(ctx).clear(acct) },
        Step("device-removal-owed") { ctx, acct ->
            me.lakko.app.devices.DeviceRemovalOwedStore.onDevice(ctx).clearAccount(acct)
        },
        // ADR-0074 section 1.1: the recall record (the old account signing
        // seed an old device keeps after a reset elsewhere). The one step
        // the staged wipe leaves out ([stagedSteps]).
        Step(RECALL_RECORD_STEP) { ctx, acct -> me.lakko.app.auth.RecallRecordStore.deleteFile(ctx, acct) },

        // ---- backup ---------------------------------------------------------
        Step("new-device-notice") { ctx, acct ->
            me.lakko.app.devices.NewDeviceNoticeStore.onDevice(ctx).deleteAccount(acct)
            me.lakko.app.devices.NewDeviceNotices.withdrawNotification(ctx, acct)
        },
        // ADR-0080: the cards of the account's devices, this device's own
        // card, its city answer and its "Show my city" switch.
        Step("device-cards") { ctx, acct -> me.lakko.app.devices.DeviceCardCenter.deleteAccountRows(ctx, acct) },
        // ADR-0092: the channel-poll credentials, who admitted this device into
        // each group, and the article drafts. Pending anonymous ballots live
        // in the message log, wiped with it.
        Step("attachment-kinds") { ctx, acct ->
            me.lakko.app.channels.ChannelPollCredentials.deleteAccountRows(ctx, acct)
            me.lakko.app.chat.AdmittingAccounts.deleteAccountRows(ctx, acct)
            me.lakko.app.ui.chat.ArticleDrafts.deleteAccountRows(ctx, acct)
        },
        Step("recovery-phrase") { ctx, acct -> me.lakko.app.backup.PhraseStore.deletePhrase(ctx, acct) },
        // A guest account's phrase is kept under a key of its own
        // (`auth/GuestAccount.kt`), so it has a step of its own.
        Step("guest-phrase") { ctx, acct ->
            me.lakko.app.backup.PhraseStore.deletePhrase(ctx, me.lakko.app.auth.guestPhraseKey(acct))
        },
        Step("backup-floor") { ctx, acct -> me.lakko.app.backup.FloorStore.deleteFloor(ctx, acct) },
        Step("auto-backup") { ctx, acct -> me.lakko.app.backup.AutoBackupStore.clear(ctx, acct) },
        // The conversation ids a restored backup named, and the restore's
        // pending flag.
        Step("backup-restore") { ctx, acct -> me.lakko.app.backup.BackupRestoreStore.clear(ctx, acct) },

        // ---- DeviceGroup + multi-device --------------------------------------
        Step("device-group-snapshot") { ctx, acct ->
            me.lakko.app.devices.DeviceGroupSnapshotStore.deleteSnapshot(ctx, acct)
        },
        Step("device-sync-state") { ctx, acct ->
            me.lakko.app.devices.sync.DeviceGroupSyncRepository.deleteAccountRows(ctx, acct)
        },
        Step("device-group-founding") { ctx, acct ->
            me.lakko.app.devices.DeviceGroupJournalAccess.clearFoundingUnconfirmed(ctx, acct)
        },
        Step("pairing-state-bundle") { ctx, acct -> me.lakko.app.devices.StateBundle.forgetAccount(ctx, acct) },
        Step("device-link-answers") { ctx, acct -> me.lakko.app.devices.forgetDeviceLinkAnswers(ctx, acct) },
        Step("device-readmission") { ctx, acct -> me.lakko.app.chat.DeviceReadmission.clearForAccount(ctx, acct) },

        // ---- chat -----------------------------------------------------------
        Step("mls-snapshot") { ctx, acct -> me.lakko.app.chat.IdentitySnapshotStore.deleteSnapshot(ctx, acct) },
        Step("message-log") { ctx, acct -> me.lakko.app.chat.MessageLogStore.deleteLog(ctx, acct) },
        // ADR-0082 section 5 — translations, transcripts and the
        // per-conversation translation choices.
        Step("translations") { ctx, acct -> me.lakko.app.translation.SealedTranslationStore.deleteAccount(ctx, acct) },
        Step("known-groups") { ctx, acct -> me.lakko.app.chat.KnownGroupsStore(ctx).clear(acct) },
        Step("commit-outbox") { ctx, acct -> me.lakko.app.chat.CommitOutboxStore.deleteForAccount(ctx, acct) },
        Step("committer-beacons") { ctx, acct ->
            me.lakko.app.chat.SharedPrefsBeaconObservationStore(ctx).clearForAccount(acct)
        },
        Step("pending-requests") { ctx, acct ->
            me.lakko.app.chat.SharedPrefsPendingRequestStore(ctx).clearForAccount(acct)
        },
        Step("sent-committer-envelopes") { ctx, acct ->
            me.lakko.app.chat.SharedPrefsSentCommitterEnvelopeStore(ctx).clearForAccount(acct)
        },
        Step("unapplied-requests") { ctx, acct ->
            me.lakko.app.chat.SharedPrefsUnappliedRequestStore(ctx).clearForAccount(acct)
        },
        Step("last-observed-owner") { ctx, acct ->
            me.lakko.app.chat.SharedPrefsLastObservedOwnerStore(ctx).clearForAccount(acct)
        },
        Step("leave-records") { ctx, acct -> me.lakko.app.chat.SharedPrefsLeaveRecordStore(ctx).clearForAccount(acct) },
        // ADR-0087 section 9 - an end still owed or its notice, and a Welcome
        // kept for a group this device still held.
        Step("membership-ends") { ctx, acct -> me.lakko.app.chat.SharedPrefsMembershipEndStore(ctx).clearForAccount(acct) },
        Step("held-welcomes") { ctx, acct -> me.lakko.app.chat.SharedPrefsHeldWelcomeStore(ctx).clearForAccount(acct) },
        // ADR-0091 phase 2 - the behind state, the re-entry requests sent,
        // the knock keys held and the gap lines of every conversation.
        Step("conversation-behind") { ctx, acct ->
            me.lakko.app.chat.SharedPrefsConversationBehindStore(ctx).clearForAccount(acct)
        },
        Step("reentry-records") { ctx, acct -> me.lakko.app.chat.SharedPrefsReentryRecordStore(ctx).clearForAccount(acct) },
        Step("knock-keys") { ctx, acct -> me.lakko.app.chat.SharedPrefsKnockKeyStore(ctx).clearForAccount(acct) },
        Step("reentry-gaps") { ctx, acct -> me.lakko.app.chat.SharedPrefsReentryGapStore(ctx).clearForAccount(acct) },
        // The returning device's looks for its gap bundle (sealed secret) and
        // the bundles this device owes as a re-admitter.
        Step("reentry-gap-looks") { ctx, acct -> me.lakko.app.chat.EncryptedGapLookStore(ctx).clearForAccount(acct) },
        Step("reentry-owed-bundles") { ctx, acct ->
            me.lakko.app.chat.SharedPrefsOwedGapBundleStore(ctx).clearForAccount(acct)
        },
        // The secrets of the gap keys of requests still out, and when this
        // device first saw each leaf (the re-admitter's floor).
        Step("reentry-gap-keys") { ctx, acct -> me.lakko.app.chat.EncryptedGapKeyStore(ctx).clearForAccount(acct) },
        Step("reentry-leaf-first-seen") { ctx, acct ->
            me.lakko.app.chat.SharedPrefsLeafFirstSeenStore(ctx).clearForAccount(acct)
        },
        // Base scenario 9 — when this device first held each conversation.
        Step("conversation-held-since") { ctx, acct -> me.lakko.app.chat.ConversationHeldSince.clear(ctx, acct) },
        Step("journal-ownership") { ctx, acct ->
            me.lakko.app.ds.EncryptedJournalOwnershipStore(ctx).clearForAccount(acct)
        },
        Step("group-names") { ctx, acct -> me.lakko.app.chat.GroupNameStore.deleteAccount(ctx, acct) },
        Step("group-settings") { ctx, acct -> me.lakko.app.chat.GroupSettingsStore.deleteAccount(ctx, acct) },
        Step("requests-sent") { ctx, acct -> me.lakko.app.chat.RequestsSentStore.deleteAccount(ctx, acct) },
        // UX 10.2 - the passkeys this device learned cannot carry keys.
        Step("passkeys-no-prf") { ctx, acct -> me.lakko.app.webauthn.PasskeyNoPrfStore.deleteAccount(ctx, acct) },
        Step("unseen-reactions") { ctx, acct -> me.lakko.app.chat.UnseenReactions.deleteAccount(ctx, acct) },
        Step("conversation-joined") { ctx, acct -> me.lakko.app.chat.ConversationJoinedStore.deleteAccount(ctx, acct) },
        // ADR-0073 "Phase 2 revised" — what an accepted reset of a contact
        // left on this device: the reset ledger, the verified bindings, the
        // successor claims, the continuity facts and the lineage mirror.
        Step("reset-ledger") { ctx, acct -> me.lakko.app.contacts.SharedPrefsResetLedgerStore(ctx).clearForOwner(acct) },
        Step("verified-bindings") { ctx, acct -> me.lakko.app.contacts.SharedPrefsVerifiedBindingStore(ctx).clearForOwner(acct) },
        Step("successor-claims") { ctx, acct -> me.lakko.app.chat.SealedSuccessorClaimBackend.deleteAccount(ctx, acct) },
        Step("reset-continuity") { ctx, acct -> me.lakko.app.chat.SharedPrefsContinuityBackend.deleteAccount(ctx, acct) },
        // ADR-0101 — the reset's continuity window and previous key, the
        // continuity mailboxes kept for reset contacts and the continuity
        // mailbox cursor, the channel returns held and sent, the recovery-key
        // registrations, the returned invitations, the history paging, the
        // recovered channels and the profiles carried into successors.
        Step("reset-return") { ctx, acct -> me.lakko.app.auth.ResetReturnStorage.wipeOnDevice(ctx, acct) },
        // ADR-0101 sections 7 and 10 - the account's seal announcement as
        // this device last read it, and the owned-channels pass state held
        // in memory (the stored halves go with "reset-return" above).
        Step("reset-seals") { ctx, acct ->
            me.lakko.app.auth.SealStateStore.onDevice(ctx).clearAccount(acct)
            me.lakko.app.channels.OwnedChannelsRuntime.forget(acct)
        },
        Step("lineage-mirror") { ctx, acct -> me.lakko.app.chat.LineageMirror.deleteAccount(ctx, acct) },
        Step("held-sends") { ctx, acct -> me.lakko.app.chat.SealedHeldSendBackend.deleteAccount(ctx, acct) },
        // docs/ux/connection-state.md section 7.3 — the messages that never
        // reached the server, and their prepared files.
        Step("outbox") { ctx, acct -> me.lakko.app.chat.FileOutboxStore.onDevice(ctx).deleteAccount(acct) },
        Step("held-copies") { ctx, acct -> me.lakko.app.chat.SealedHeldCopyBackend.deleteAccount(ctx, acct) },
        // ADR-0074 part 3 - a key rotation's sealed files (the prepared
        // entropy and proof, pending envelopes, this account's previous
        // identities), its owed record and the kept device's notice flag.
        Step("key-rotation-files") { ctx, acct -> me.lakko.app.auth.KeyRotationFiles.deleteAll(ctx, acct) },
        Step("key-rotation-owed") { ctx, acct ->
            me.lakko.app.devices.KeyRotationOwedStore.onDevice(ctx).clear(acct)
        },
        Step("inbox-mailbox") { ctx, acct -> me.lakko.app.contacts.InboxMailboxStore.deleteAccount(ctx, acct) },
        Step("key-rotation-notice") { ctx, acct ->
            ctx.getSharedPreferences("lakko-key-rotation-notice", Context.MODE_PRIVATE)
                .edit().remove("notice-v1:$acct").commit()
        },
        // ADR-0074 section 3.5 - the proven steps of contacts' key histories.
        Step("proven-predecessors") { ctx, acct ->
            me.lakko.app.contacts.SharedPrefsProvenLinkStore(ctx).clearForOwner(acct)
        },
        Step("orphaned-channels") { ctx, acct -> me.lakko.app.channels.OrphanedChannelsStore.onDevice(ctx).deleteAccount(acct) },
        Step("channel-owed-marks") { ctx, acct -> me.lakko.app.channels.PrefsOwedMarks.deleteAccount(ctx, acct) },
        Step("pins") { ctx, acct -> me.lakko.app.chat.PinStore.deleteAccount(ctx, acct) },
        Step("read-watermarks") { ctx, acct ->
            me.lakko.app.chat.SharedPreferencesReadWatermarkStore(ctx).deleteAccount(acct)
        },
        // ADR-0062 — the conversation kind is read from the group and the
        // per-device "created as a group" flag is gone, so nothing reads these
        // two files any more; whatever an earlier build left in them goes whole.
        Step("retired-conversation-kind") { ctx, _ ->
            for (name in listOf("lakko-conversation-kind", "lakko-group-presentation")) {
                ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            }
        },
        Step("folder-tab") { ctx, acct -> me.lakko.app.ui.chat.FolderTabPrefs.deleteAccount(ctx, acct) },
        // ADR-0099 section 2 — "Your reports" lives on this device only.
        Step("sent-reports") { ctx, acct -> me.lakko.app.moderation.SharedPrefsSentReportStore(ctx).clearForAccount(acct) },
        Step("played-media-marks") { ctx, acct -> me.lakko.app.media.MediaPrefs.forgetAccountOnDevice(ctx, acct) },
        Step("recent-emoji") { ctx, acct -> me.lakko.app.media.MediaPrefs.forgetEmojiOnDevice(ctx, acct) },

        // ---- calls ----------------------------------------------------------
        Step("group-calls") { ctx, acct ->
            me.lakko.app.calls.SharedPreferencesGroupCallStore(ctx).deleteAccount(acct)
        },
        Step("call-history") { ctx, acct -> me.lakko.app.calls.CallHistoryStore.clear(ctx, acct) },
        // ADR-0089 — the person's own background photos; a stored choice that
        // names one of them goes back to no background.
        Step("call-background-photos") { ctx, acct -> me.lakko.app.calls.wipeBackgroundPhotos(ctx, acct) },

        // ---- profiles + reach -----------------------------------------------
        Step("peer-profiles") { ctx, acct ->
            me.lakko.app.profile.ProfileDirectory.forgetAccountOnDevice(ctx, acct)
        },
        Step("own-profile") { ctx, acct ->
            me.lakko.app.profile.OwnProfileStore.delete(ctx, me.lakko.app.auth.base64Decode(canonical(acct)))
        },
        Step("profile-requests") { ctx, acct ->
            me.lakko.app.profile.ProfileRequestPrefsStore(ctx).deleteAccount(acct)
        },
        Step("reach") { ctx, acct -> me.lakko.app.reach.EncryptedReachDocStore(ctx).delete(acct) },
        Step("channel-handle-claims") { ctx, acct -> me.lakko.app.channels.ChannelHandleClaims.forgetAccount(ctx, acct) },
        Step("group-handle-claims") { ctx, acct -> me.lakko.app.chat.GroupHandleClaims.forgetAccount(ctx, acct) },
        Step("channel-read-keys") { ctx, acct -> me.lakko.app.channels.ChannelReadKeys.forgetAccount(ctx, acct) },
        Step("channel-own-feedback") { ctx, acct -> me.lakko.app.channels.OwnChannelFeedbackStore.forgetAccount(ctx, acct) },
        Step("channel-feedback-outbox") { ctx, acct -> me.lakko.app.channels.ChannelFeedbackOutbox.forgetAccount(ctx, acct) },
        Step("channel-copublishers") { ctx, acct -> me.lakko.app.channels.ChannelAdmissionSeedShare.forgetAccount(ctx, acct) },
        Step("channel-pending-publisher-requests") { ctx, acct ->
            me.lakko.app.channels.PendingPublisherRequests.forgetAccount(ctx, acct)
        },
        Step("channel-copublisher-bindings") { ctx, acct -> me.lakko.app.channels.CoPublisherBindingStore.forgetAccount(ctx, acct) },
        Step("channel-refounding") { ctx, acct -> me.lakko.app.channels.ChannelRefounding.forgetAccount(ctx, acct) },
        Step("channel-epoch-offsets") { ctx, acct -> me.lakko.app.channels.ChannelEpochOffsets.forgetAccount(ctx, acct) },
        Step("channel-suspensions") { ctx, acct -> me.lakko.app.channels.ChannelSuspensions.forgetAccount(ctx, acct) },
        Step("channel-held-welcomes") { ctx, acct -> me.lakko.app.channels.HeldPublisherWelcomes.forgetAccount(ctx, acct) },
        Step("channel-joined-welcomes") { ctx, acct -> me.lakko.app.channels.JoinedPublisherWelcomes.forgetAccount(ctx, acct) },
        Step("channel-deleted-group-epochs") { ctx, acct -> me.lakko.app.channels.DeletedPublisherGroupEpochs.forgetAccount(ctx, acct) },
        Step("channel-create-pending") { ctx, acct -> me.lakko.app.channels.ChannelCreatePending.forgetAccount(ctx, acct) },

        // ---- contacts -------------------------------------------------------
        Step("accepted-contacts") { ctx, acct -> me.lakko.app.contacts.AcceptedContactsStore.delete(ctx, acct) },
        Step("contacts-inbox") { ctx, acct ->
            me.lakko.app.contacts.SharedPreferencesContactsInboxStore(ctx).delete(acct)
        },
        // ADR-0074 3.5a rule 5 - the sealed list of unanswered outgoing
        // requests (recipients and intro texts).
        Step("sent-contact-requests") { ctx, acct ->
            me.lakko.app.contacts.SentRequestsFiles.deleteAccount(ctx, acct)
        },
        // ADR-0079 - the people added through their invite link and what was
        // written to them (sealed, named by the account id in hex).
        Step("pending-contacts") { ctx, acct ->
            me.lakko.app.contacts.PendingContactsFiles.deleteAccount(ctx, acct)
        },
        // ADR-0079 (reworked 2026-10-17) - the link requests not decided yet
        // (sealed, they carry link secrets) and the claims of link requests.
        Step("link-requests") { ctx, acct ->
            me.lakko.app.contacts.LinkRequestInboxFiles.deleteAccount(ctx, acct)
        },
        Step("link-claims") { ctx, acct -> me.lakko.app.contacts.LinkClaimRecord.clear(ctx, acct) },
        Step("identity-pins") { ctx, acct -> me.lakko.app.contacts.PeerPinStore.deleteForOwner(ctx, acct) },
        Step("invite-link-secrets") { ctx, acct ->
            me.lakko.app.contacts.EncryptedInviteLinkSecretStore(ctx).clearForAccount(acct)
            // ADR-0078 section 10: this device's records of the links it
            // minted, with their revocation seeds.
            me.lakko.app.contacts.EncryptedOwnLinkStore(ctx).clearForAccount(acct)
            // ADR-0079 section 4: the ledger-row deletions this device owes.
            me.lakko.app.contacts.SharedPrefsOwedLinkRowDeletionStore.clear(ctx, acct)
        },

        // ---- feed + Discover (ADR-0063, ADR-0059) ---------------------------
        // The sealed feed rules, the channel-post log and the feed reading
        // state (with its in-memory copy), then the Discover row: picked
        // topics and cached buckets.
        Step("feed") { ctx, acct -> me.lakko.app.feed.FeedSealedStore.deleteAccount(ctx, acct) },
        // docs/ux/channel-notifications.md section 5 — the last post notified
        // per channel on this device.
        Step("channel-notified") { ctx, acct -> me.lakko.app.feed.ChannelNotifiedStore.forgetAccount(ctx, acct) },
        // The feed tab selection and the import banner: device-wide rows of
        // the session that is ending.
        Step("feed-prefs") { ctx, _ -> me.lakko.app.feed.FeedPrefs.clear(ctx) },
        Step("discover") { ctx, acct -> me.lakko.app.discover.DiscoverStore.deleteAccount(ctx, acct) },
        // `docs/ux/settings.md` section 7.2 - the chat background and its photo.
        Step("chat-background") { ctx, acct -> me.lakko.app.ui.theme.ChatBackgroundStore.deleteAccount(ctx, acct) },
        // The in-memory owner / co-publisher role cache (ADR-0059 section 9):
        // its keys are derived from this account's seed.
        Step("channel-publisher-roles") { _, _ -> me.lakko.app.channels.ChannelPublisherRoles.shared.clear() },

        // ---- channels -------------------------------------------------------
        Step("channel-co-published") { ctx, acct ->
            me.lakko.app.channels.CoPublishedJournals.onDevice(ctx) { null }.deleteAccount(acct)
        },
        Step("channel-publisher-snapshot") { ctx, acct ->
            me.lakko.app.channels.ChannelPublisherIdentity.deleteOnDeviceSnapshot(ctx, acct)
        },
        // G-50 — the recorded PublisherGroup commits of the account.
        Step("channel-publisher-commits") { ctx, acct ->
            me.lakko.app.channels.PublisherCommitStore.deleteAll(ctx, acct)
        },
        Step("channel-log-and-keys") { ctx, acct ->
            val subscriberPrefs = me.lakko.app.channels.ChannelKeyStore.encryptedPrefs(ctx)
            me.lakko.app.channels.ChannelsUiState.deleteAccountRows(
                prefs = subscriberPrefs,
                publisherPrefs = null,
                logStore = me.lakko.app.channels.SharedPreferencesChannelLogStore(subscriberPrefs),
                accountIdB64 = acct,
            )
        },
        // The publisher signing seeds AND the publish counters: a counter goes
        // only together with the signing key it guards (see
        // ChannelsUiState.deleteAccountRows).
        channelPublisherKeysStep { ctx -> me.lakko.app.channels.ChannelPublisherKeyStore.encryptedPrefs(ctx) },

        // ---- plaintext caches -----------------------------------------------
        // Device-wide directories, not keyed by account, that hold decrypted
        // media of the session that is ending: an open chat's media, finished
        // recordings waiting for upload, and attachments handed to another app.
        Step("media-caches") { ctx, _ ->
            for (dir in listOf(
                me.lakko.app.media.ChatMediaCache.ROOT_DIR,
                me.lakko.app.ui.chat.ChatViewModel.MEDIA_OUTBOX_DIR,
                me.lakko.app.ui.chat.SHARED_ATTACHMENTS_DIR,
            )) {
                File(ctx.cacheDir, dir).deleteRecursively()
            }
        },
        // ADR-0084 — the decrypted profile photos (sealed, device-wide, keyed
        // by blob id) and the profile-video files written for playback.
        Step("avatar-cache") { ctx, _ -> me.lakko.app.avatar.AvatarImages.clear(ctx) },
        // ADR-0065 — the blob deletes still owed and the keep stamps.
        Step("blob-lifetime") { ctx, acct -> me.lakko.app.storage.BlobLifetime.forgetAccount(ctx, acct) },

        // ---- the backstop ---------------------------------------------------
        // Walk the whole no-backup directory and delete any file named by the
        // account: a temp file a crash left beside an envelope, a leaf-key
        // sidecar, or a store added later whose deletion was not listed above.
        Step("no-backup-files-sweep") { ctx, acct -> sweepFilesNamedBy(ctx.noBackupFilesDir, acct) },
    )

    /** The name of the step that deletes the ADR-0074 recall record. */
    public const val RECALL_RECORD_STEP: String = "recall-record"

    /** The staged wipe: the full list minus the recall record, in order. */
    public val stagedSteps: List<Step> = steps.filterNot { it.name == RECALL_RECORD_STEP }

    /** The `channel-publisher-keys` step over the preferences [publisherPrefs]
     *  opens. Production passes the Keystore-backed store; the JVM tests,
     *  which have no Android Keystore, pass plain preferences to observe
     *  which rows the step removes. */
    internal fun channelPublisherKeysStep(publisherPrefs: (Context) -> android.content.SharedPreferences): Step =
        Step("channel-publisher-keys") { ctx, acct ->
            me.lakko.app.channels.ChannelsUiState.deleteAccountRows(
                prefs = null,
                publisherPrefs = publisherPrefs(ctx),
                logStore = null,
                accountIdB64 = acct,
            )
        }

    /** The spellings of [accountIdB64] a file name can carry. */
    internal fun fileNameStems(accountIdB64: String): Set<String> {
        val std = canonical(accountIdB64)
        return setOf(
            // The Keystore envelope stores: standard base64 with '/' -> '_'.
            std.replace('/', '_'),
            accountIdB64.replace('/', '_'),
            // The played-marks store: URL-safe base64 without padding.
            std.replace('+', '-').replace('/', '_').trimEnd('='),
        )
    }

    /** Delete every file under [root] whose name is one of the account's
     *  stems, or a stem followed by `.`, and every directory named by a stem
     *  with everything in it (the message log's per-conversation files live
     *  under `<stem>/`, `docs/ux/storage.md` section 8). */
    internal fun sweepFilesNamedBy(root: File, accountIdB64: String) {
        val stems = fileNameStems(accountIdB64)
        root.walkBottomUp()
            .filter { it.isDirectory && it != root && it.name in stems }
            .toList()
            .forEach { it.deleteRecursively() }
        root.walkBottomUp()
            .filter { it.isFile }
            .filter { f -> stems.any { stem -> f.name == stem || f.name.startsWith("$stem.") } }
            .forEach { it.delete() }
    }

    private fun canonical(accountIdB64: String): String =
        me.lakko.app.contacts.AcceptedContactsStore.canonicalAccountB64(accountIdB64)
}
