// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.contacts

/*
 * UX identity-recovery 16.11 (extended 2026-11-28): the row of an account
 * that started over (an unsealed reset; its key is one of
 * [ContactsRepository.startedOverKeys]) is not offered in ANY people picker
 * (invite people to a channel, add members to a group, new group and new
 * chat, share a contact, invite to a call) and its closed one-to-one is no
 * forward or invite target: the old devices are gone, so nothing sent there
 * ever arrives. The person's NEW account, once accepted, is a contact like any
 * other. The Contacts list itself keeps the row with its second line.
 */

/** Whether the contact under [keyB64] (standard base64) is offered in a
 *  people picker. */
public fun offeredInPickers(keyB64: String, startedOverKeysB64: Set<String>): Boolean =
    keyB64 !in startedOverKeysB64

/** [accepted] without the rows of accounts that started over, in order. */
public fun pickableContacts(
    accepted: List<AcceptedContact>,
    startedOverKeysB64: Set<String>,
): List<AcceptedContact> {
    if (startedOverKeysB64.isEmpty()) return accepted
    val enc = java.util.Base64.getEncoder()
    return accepted.filter { offeredInPickers(enc.encodeToString(it.request.fromPubkey), startedOverKeysB64) }
}

/** Whether a conversation is offered as a forward or invite target: never the
 *  closed one-to-one with an account that started over. */
public fun conversationOfferedAsTarget(peerStartedOver: Boolean): Boolean = !peerStartedOver
