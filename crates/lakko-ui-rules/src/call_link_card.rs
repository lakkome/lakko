// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! What a "Call invitation" card in a chat shows: `docs/ux/call-links.md`
//! section 3.1 (ADR-0032 amendment of 2026-12-01).
//!
//! A message whose whole text is one `/c/<id>#<secret>` link is drawn as a
//! card. The card is decided from two times this device already holds and
//! no network:
//!
//! - the DS time of the card's own message;
//! - the DS time of the EARLIEST `call_ended` message for the same link id
//!   in this chat, if any (`lakko_attachments::MessageBody::CallEnded`).
//!
//! An end message wins whatever the card's age: it is a statement that the
//! call is over, and a link is one call. Without one, a card whose message
//! is at least the link lifetime old is expired: the link was minted before
//! it was sent, so its expiry is at most the message time plus
//! [`CALL_INVITE_LIFETIME_MS`] and nothing can join through it any more.
//! Anything else is live.

use lakko_contacts::call_invite::CALL_INVITE_LIFETIME_MS;

/// What a call invitation card shows.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CallLinkCard {
    /// The call may still be on: `Call invitation` with `Join`.
    Live,
    /// A `call_ended` message for this link is held: `Call ended at <time>`
    /// with the end message's DS time, no `Join`.
    Ended,
    /// No end message, and the link has certainly expired: `Call link
    /// expired`, no time, no `Join`.
    Expired,
}

/// How long a call link lives, in milliseconds: the one value the
/// `Expired` rule uses ([`CALL_INVITE_LIFETIME_MS`]).
#[must_use]
pub const fn call_link_lifetime_ms() -> u64 {
    CALL_INVITE_LIFETIME_MS
}

/// What the card of a message sent at `card_sent_at_ms` shows at `now_ms`,
/// given the DS time of the earliest `call_ended` message for its link in
/// the same chat (`None` when none is held). All times are milliseconds
/// since the epoch; the two message times are the DS rows' server times.
///
/// Saturating: a `now_ms` before the card's time (a device clock behind the
/// server) reads as a live card, never as an expired one.
#[must_use]
pub const fn call_link_card(
    card_sent_at_ms: u64,
    earliest_end_at_ms: Option<u64>,
    now_ms: u64,
) -> CallLinkCard {
    if earliest_end_at_ms.is_some() {
        return CallLinkCard::Ended;
    }
    if now_ms.saturating_sub(card_sent_at_ms) >= CALL_INVITE_LIFETIME_MS {
        CallLinkCard::Expired
    } else {
        CallLinkCard::Live
    }
}

/// Fold one more `call_ended` time into the earliest held for a link: the
/// earliest message decides the time, the rest change nothing.
#[must_use]
pub const fn earliest_call_end(held: Option<u64>, arrived_at_ms: u64) -> u64 {
    match held {
        Some(t) if t <= arrived_at_ms => t,
        _ => arrived_at_ms,
    }
}

#[cfg(test)]
mod tests {
    use super::{call_link_card, earliest_call_end, CallLinkCard, CALL_INVITE_LIFETIME_MS};
    use proptest::prelude::*;

    const T: u64 = 1_800_000_000_000;

    #[test]
    fn a_fresh_card_is_live() {
        assert_eq!(call_link_card(T, None, T + 1000), CallLinkCard::Live);
    }

    #[test]
    fn an_end_message_wins_at_any_age() {
        assert_eq!(call_link_card(T, Some(T + 5), T + 6), CallLinkCard::Ended);
        assert_eq!(
            call_link_card(T, Some(T + 5), T + 10 * CALL_INVITE_LIFETIME_MS),
            CallLinkCard::Ended
        );
    }

    #[test]
    fn a_card_without_an_end_expires_at_the_lifetime() {
        assert_eq!(
            call_link_card(T, None, T + CALL_INVITE_LIFETIME_MS - 1),
            CallLinkCard::Live
        );
        assert_eq!(
            call_link_card(T, None, T + CALL_INVITE_LIFETIME_MS),
            CallLinkCard::Expired
        );
    }

    #[test]
    fn a_clock_behind_the_server_never_expires_a_card() {
        assert_eq!(call_link_card(T, None, 0), CallLinkCard::Live);
    }

    #[test]
    fn the_earliest_end_wins() {
        assert_eq!(earliest_call_end(None, 9), 9);
        assert_eq!(earliest_call_end(Some(5), 9), 5);
        assert_eq!(earliest_call_end(Some(9), 5), 5);
    }

    proptest! {
        #[test]
        fn earliest_is_order_independent(mut times in proptest::collection::vec(any::<u64>(), 1..20)) {
            let forward = times.iter().fold(None, |h, &t| Some(earliest_call_end(h, t)));
            times.reverse();
            let backward = times.iter().fold(None, |h, &t| Some(earliest_call_end(h, t)));
            prop_assert_eq!(forward, backward);
            prop_assert_eq!(forward, times.iter().copied().min());
        }
    }
}
