// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Per-attachment encryption + the application-message JSON wire
//! envelope that carries attachment references (Phase 1.19a).
//!
//! # Threat model
//!
//! `lakko-svc-storage` (Phase 1.2) is a content-addressed blob proxy
//! keyed by `SHA-256(ciphertext)`. The server is **blind** — it sees
//! only opaque ciphertext + the SHA-256 used as the lookup key. The
//! key-encryption-key (KEK) that decrypts a given blob never crosses
//! the storage wire; it travels inside the MLS Application message
//! that references the blob, so only group members can decrypt.
//!
//! For every attachment the sender:
//!
//! 1. Generates a fresh random 32-byte CEK + 12-byte nonce.
//! 2. AEAD-encrypts the plaintext under the CEK (ChaCha20-Poly1305,
//!    AAD = empty — the SHA-256 below binds the ciphertext to the
//!    blob_id authenticator, so AAD adds nothing).
//! 3. Computes `blob_id = SHA-256(ciphertext)`.
//! 4. PUTs the ciphertext to `/blob/<hex(blob_id)>` on the storage
//!    service.
//! 5. Emits an MLS Application message whose plaintext is the JSON
//!    envelope (see [`compose`]) carrying the user-visible text +
//!    one [`AttachmentRef`] per attached file.
//!
//! Receivers parse the envelope, GET each blob, AEAD-decrypt with
//! the CEK from the ref, and surface the plaintext bytes to the UI
//! layer (image renderer, file save, etc.).
//!
//! # Why per-attachment fresh keys (not derived from MLS exporter)
//!
//! An MLS-exporter-derived key would tie the attachment to the
//! group's current epoch — but blobs are content-addressed and we
//! want one upload to be readable by every future member of the
//! group (including members added after the message was sent, via
//! re-share of the same message reference). A standalone CEK per
//! attachment matches the message-key paradigm of the existing
//! 1.18a InviteCapability + 1×1 contact-request envelope (ADR-0005
//! §13).
//!
//! # Wire envelope versioning
//!
//! The application-message plaintext is a JSON object. v1 is
//! [`Envelope`] with a `v` tag = `1` and two fields (`text` +
//! `attachments`). Receivers MUST tolerate unknown fields (forward-
//! compat with v1.x additions like `reply_to`, `edit_of`, …) and
//! MUST fall back to treating the raw bytes as bare UTF-8 text on
//! JSON parse failure (legacy / test-harness compat — pre-1.19
//! chat messages are bare UTF-8 with no envelope).
//!
//! # Media metadata (ADR-0047)
//!
//! Voice messages, video notes and GIFs are ordinary attachments with
//! optional, bounded metadata on the [`AttachmentRef`]: `kind`,
//! `duration_ms`, `waveform`, `width`, `height`, `thumb`. Every one of
//! them is sender-chosen and therefore attacker-controlled, so:
//!
//! - **A field that fails its bound is dropped; the attachment and the
//!   envelope survive.** That includes a field of the wrong JSON type
//!   (`"duration_ms": "abc"`): an envelope that fails to parse falls
//!   back to rendering its raw bytes as text, which would show a voice
//!   message to the user as JSON. The same sanitizer runs in
//!   [`compose`], so what goes on the wire is what every receiver keeps.
//! - `kind` is an open string, never a closed enum on the wire — an
//!   unknown future kind still decodes (see [`MediaKind::Other`]).
//! - **Inline playback is decided by MIME type alone**
//!   ([`inline_media_type`]), never by `kind`. `kind: voice` with
//!   `mime: text/html` is a file.
//! - [`WIRE_VERSION`] stays 1.
//! - **The micro thumbnail** (`inline_thumb`, ADR-0047 section 6): a JPEG
//!   of at most [`MAX_INLINE_THUMB_BYTES`] carried inside the envelope, so
//!   a notification or a list row needs no blob fetch. Only the first
//!   attachment whose MIME is an inline image or video
//!   ([`inline_thumb_carrier`]) keeps it; it is dropped from every other
//!   ref on parse and on compose. [`first_inline_thumb`] reads it.
//!
//! # Reaction op (ADR-0023, UX `reactions-and-emoji.md` section 17)
//!
//! A reaction is `react_to` + `emoji` + `react_op` (`"add"` or
//! `"remove"`), with an optional `react_author` (standard base64 of the
//! target author's 32-byte account key). The op is explicit and required:
//! the earlier toggle form is not kept (no deployment), so an envelope with
//! `react_to` and no recognised op degrades to a plain chat like any other
//! malformed op. `react_author` is dropped alone when it does not decode to
//! 32 bytes. What a sequence of ops means (per person, at most 3, journal
//! order) is the fold in `lakko_ui_rules::reaction`, not this parser's.
//!
//! # Channel invitation (ADR-0087 section 14)
//!
//! `channel_invite` carries an invitation card a channel's owner or
//! publisher sends a contact inside their one-to-one: standard base64 of the
//! card bytes (`lakko_contacts::group_invite::ChannelInviteCard`), opaque
//! here, kept only when it decodes to 1 to [`MAX_CHANNEL_INVITE_BYTES`]
//! bytes. Like a reply it rides beside `text` and is surfaced on the `Chat`
//! classification only; `WIRE_VERSION` stays 1.
//!
//! # Reply (ADR-0052)
//!
//! `reply_to` / `reply_author` / `reply_excerpt` are v1.x additions in the
//! same shape as the media metadata: optional, `#[serde(default)]`, dropped
//! individually when out of bounds, `WIRE_VERSION` still 1. A reply is NOT
//! one of the mutually exclusive operations (`edit_of` / `delete_of` /
//! `react_to`): it is an ordinary message that also points at one, so it
//! rides beside `text` and `attachments` and is surfaced on the `Chat`
//! classification only. The quote is a snapshot of the target's OWN text,
//! taken when the reply was composed - one level deep by construction, since
//! there is one excerpt field and the composer never reads a target's quote.

#![forbid(unsafe_code)]
#![warn(missing_docs)]

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::de::DeserializeOwned;
use serde::{Deserialize, Deserializer, Serialize};
use sha2::{Digest, Sha256};
use zeroize::Zeroize;

use lakko_crypto::aead::{open, seal, AeadKey, Algorithm, KEY_LEN, NONCE_LEN};

pub mod attested;
pub use attested::{parse_attested_body, AttestError, Attestation};
pub mod article;
pub mod checklist;
pub mod contact_card;
pub mod content;
pub mod content_state;
pub mod location;
pub mod message_links;
pub mod poll;

pub use article::Article;
pub use checklist::{ChecklistItemRef, SignedChecklist};
pub use contact_card::ContactCard;
pub use content::{ContentError, TextError};
pub use location::Location;
pub use poll::SignedPoll;

/// Length of a content-addressed blob id (= SHA-256 output).
pub const BLOB_ID_LEN: usize = 32;

/// Length of a per-attachment AEAD key.
pub use lakko_crypto::aead::KEY_LEN as ATTACHMENT_KEY_LEN;

/// Length of an AEAD nonce.
pub use lakko_crypto::aead::NONCE_LEN as ATTACHMENT_NONCE_LEN;

/// Hard ceiling on per-attachment plaintext size — mirrors the
/// 50 MB ceiling `services/storage` enforces on each blob PUT
/// (ciphertext is plaintext + 16-byte AEAD tag — within rounding,
/// the limit applies to either side). Clients should surface a
/// clear "file too large" error rather than letting the server
/// reject the upload.
pub const MAX_ATTACHMENT_BYTES: usize = 50 * 1024 * 1024;

/// Wire envelope version. Bump in lockstep with breaking changes
/// to [`Envelope`]; current shape carries `v = 1`. Edit / delete /
/// reaction (ADR-0023) ride as `#[serde(default)]` v1.x fields — a
/// v1.0 parser tolerates them as unknown, so no version bump.
pub const WIRE_VERSION: u8 = 1;

/// Hard ceiling on a reaction emoji string (ADR-0023). Generous
/// enough for a ZWJ grapheme cluster (family / flag / skin-tone
/// sequences run ~25-30 bytes) while bounding the attacker-touchable
/// parser — anything longer degrades to a plain chat message.
pub const MAX_EMOJI_BYTES: usize = 64;

/// The one rule a reaction emoji passes, in a chat (ADR-0023, ADR-0047) and
/// under a channel post (ADR-0087 section 13a): not empty and at most
/// [`MAX_EMOJI_BYTES`] bytes. Whether the text is one emoji grapheme is the
/// client's to check when it offers the picker; this bound is what every
/// parser enforces.
#[must_use]
pub const fn is_reaction_emoji(emoji: &str) -> bool {
    !emoji.is_empty() && emoji.len() <= MAX_EMOJI_BYTES
}

/// Length of the optional target-author key a reaction carries: the 32-byte
/// account key of the person who wrote the message reacted to (UX
/// `reactions-and-emoji.md` section 17 item 7).
pub const REACTION_TARGET_AUTHOR_LEN: usize = 32;

/// What a reaction op does (UX `reactions-and-emoji.md` section 17 item 3,
/// maintainer 2026-11-02): add the emoji to the sender's reactions on the
/// target, or take it off. Explicit rather than a toggle: with a toggle two
/// of a person's devices pressing at once cancel each other, and a fourth add
/// a receiver ignored would turn into a removal the next time the same emoji
/// is sent. With explicit ops an add of an emoji the person already holds,
/// and a remove of one it does not, are no-ops (the fold in
/// `lakko_ui_rules::reaction`).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ReactionAction {
    /// Add the emoji to the sender's reactions on the target.
    Add,
    /// Take the emoji off the sender's reactions on the target.
    Remove,
}

/// ADR-0052 — the longest quoted author name a reply may carry, in bytes.
/// The profile display-name rule already caps a name at 255 bytes
/// (`lakko-contacts::profile`), so a snapshot of one needs no more; a
/// longer value is dropped ALONE on parse and truncated on compose.
pub const MAX_REPLY_AUTHOR_BYTES: usize = 255;

/// ADR-0052 — the longest excerpt of the quoted message a reply may carry,
/// in bytes. An excerpt, not the message: a few lines is what a quote block
/// shows, and without a bound a reply is a way to make an arbitrarily large
/// message out of somebody else's. Over it, the excerpt is dropped ALONE on
/// parse and truncated on a character boundary on compose.
pub const MAX_REPLY_EXCERPT_BYTES: usize = 512;

/// ADR-0052 — the longest original-author name a forward may carry, in
/// bytes; the same cap as a reply's quoted author, for the same reason.
/// Dropped alone on parse and truncated on compose.
pub const MAX_FORWARDED_FROM_BYTES: usize = 255;

/// ADR-0052 — the longest origin conversation id a forward may carry, in
/// bytes of its base64 form. A group id is a few dozen bytes; this bounds
/// the attacker-touchable parser well above it. Over it, the origin is
/// dropped as a whole (an id that is not one points nowhere).
pub const MAX_FORWARD_ORIGIN_GROUP_BYTES: usize = 128;

/// ADR-0073 — the longest original conversation id a re-send marker may
/// carry, in bytes of its base64 form: the same bound as a forward's origin
/// group, since both name a group id. Over it, the marker is dropped as a
/// whole on parse and not carried on compose.
pub const MAX_RESEND_ORIGIN_GROUP_BYTES: usize = MAX_FORWARD_ORIGIN_GROUP_BYTES;

/// ADR-0087 section 14: the longest channel invitation card, in decoded
/// bytes, a chat envelope keeps. At least
/// `lakko_contacts::group_invite::CHANNEL_INVITE_CARD_MAX_LEN` (2014, pinned
/// by a test there); a larger value is dropped alone.
pub const MAX_CHANNEL_INVITE_BYTES: usize = 2048;

/// ADR-0032 amendment of 2026-12-01 — the length of the call link id a
/// `call_ended` message names: the 8-character base64url (no padding) form
/// of the link's 6-byte ledger id, exactly the `<id>` of a
/// `/c/<id>#<secret>` link. Never the secret.
pub const CALL_LINK_ID_LEN: usize = 8;

/// Whether `id` is a call link id as a `call_ended` message carries it:
/// exactly [`CALL_LINK_ID_LEN`] characters of the base64url alphabet
/// (`A-Z a-z 0-9 - _`). Eight such characters are always exactly 6 bytes, so
/// no decode is needed to accept one.
#[must_use]
pub fn is_call_link_id(id: &str) -> bool {
    id.len() == CALL_LINK_ID_LEN
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// ADR-0047 — the wire value of [`AttachmentRef::kind`] for a voice
/// message.
pub const MEDIA_KIND_VOICE: &str = "voice";

/// ADR-0047 — the wire value of [`AttachmentRef::kind`] for a round
/// video note.
pub const MEDIA_KIND_VIDEO_NOTE: &str = "video_note";

/// ADR-0047 — the wire value of [`AttachmentRef::kind`] for a GIF
/// picked from the GIF proxy and re-uploaded as an attachment.
pub const MEDIA_KIND_GIF: &str = "gif";

/// ADR-0092 section 2 — the wire value of [`AttachmentRef::kind`] for a
/// music or other audio file (not a voice message).
pub const MEDIA_KIND_AUDIO: &str = "audio";

/// ADR-0092 section 2 — the longest `duration_ms` an `audio` attachment may
/// carry (24 hours; chosen). A longer value is dropped at parse and compose.
pub const MAX_AUDIO_DURATION_MS: u32 = 86_400_000;

/// ADR-0092 section 2 — the longest `title` or `artist` an `audio`
/// attachment may carry, in bytes.
pub const MAX_AUDIO_TAG_BYTES: usize = 255;

/// ADR-0047 — the longest `duration_ms` a `voice` attachment may carry
/// (15 minutes). A longer value is dropped at parse and at compose.
pub const MAX_VOICE_DURATION_MS: u32 = 15 * 60 * 1000;

/// ADR-0047 — the longest `duration_ms` a `video_note` attachment may
/// carry (60 seconds). A longer value is dropped at parse and at compose.
pub const MAX_VIDEO_NOTE_DURATION_MS: u32 = 60 * 1000;

/// ADR-0047 — the largest decoded `waveform` (one amplitude byte per bar).
pub const MAX_WAVEFORM_BYTES: usize = 128;

/// Base64 (standard alphabet, padded) length of [`MAX_WAVEFORM_BYTES`].
/// Checked before decoding so an oversize string is refused without
/// allocating its decode.
const MAX_WAVEFORM_B64_LEN: usize = MAX_WAVEFORM_BYTES.div_ceil(3) * 4;

/// ADR-0047 — the largest `width` / `height` an attachment or its thumb
/// may carry, in pixels.
pub const MAX_MEDIA_DIMENSION: u32 = 4096;

/// ADR-0047 — the largest plaintext `size` of a [`ThumbRef`] (256 KiB).
pub const MAX_THUMB_BYTES: u64 = 256 * 1024;

/// ADR-0047 section 6 — the largest decoded `inline_thumb`, the micro
/// thumbnail carried inside the envelope (chosen, not measured).
pub const MAX_INLINE_THUMB_BYTES: usize = 4096;

/// Base64 (standard alphabet, padded) length of
/// [`MAX_INLINE_THUMB_BYTES`]. Checked before decoding so an oversize
/// string is refused without allocating its decode.
const MAX_INLINE_THUMB_B64_LEN: usize = MAX_INLINE_THUMB_BYTES.div_ceil(3) * 4;

/// ADR-0047 section 6 — the first three bytes every JPEG starts with (SOI
/// marker followed by the first marker byte). An `inline_thumb` that does
/// not start with them is dropped.
pub const JPEG_MAGIC: [u8; 3] = [0xFF, 0xD8, 0xFF];

// ============================================================================
// Encrypted attachment
// ============================================================================

/// Result of [`encrypt_attachment`]: opaque ciphertext + the
/// secrets needed to decrypt it. The caller PUTs `ciphertext` to
/// `/blob/<hex(blob_id)>` and rides the `key` + `nonce` inside an
/// [`AttachmentRef`] in the MLS Application message.
///
/// `Debug` is intentionally redacted on `key` (the inner
/// `AeadKey`'s own `Debug` is already opaque) so accidental log
/// lines don't leak the CEK. The other fields are public ciphertext
/// + nonce + blob_id, fine to print at debug-level.
#[derive(Debug)]
pub struct EncryptedAttachment {
    /// Ciphertext bytes (= ChaCha20-Poly1305 over plaintext, AAD
    /// empty). Upload verbatim; the storage server hashes them on
    /// PUT to verify the `blob_id` in the URL.
    pub ciphertext: Vec<u8>,
    /// Fresh random 32-byte CEK. Travels in the application
    /// message; never sent to the storage server.
    pub key: AeadKey,
    /// Fresh random 12-byte nonce. Travels next to `key`.
    pub nonce: [u8; NONCE_LEN],
    /// `SHA-256(ciphertext)` — the storage service's content
    /// address. The sender's PUT URL is `/blob/<hex(blob_id)>`;
    /// the receiver's GET URL is the same.
    pub blob_id: [u8; BLOB_ID_LEN],
}

/// Encrypt `plaintext` under a fresh random CEK + nonce. Returns
/// the ciphertext, the secrets needed to recover the plaintext,
/// and the content-addressed `blob_id` the sender PUTs to.
///
/// # Errors
///
/// - [`AttachmentError::TooLarge`] if `plaintext.len()` exceeds
///   [`MAX_ATTACHMENT_BYTES`].
/// - [`AttachmentError::Crypto`] on an AEAD failure (effectively
///   impossible for valid inputs — surfaced for API completeness).
pub fn encrypt_attachment(plaintext: &[u8]) -> Result<EncryptedAttachment, AttachmentError> {
    if plaintext.len() > MAX_ATTACHMENT_BYTES {
        return Err(AttachmentError::TooLarge {
            got: plaintext.len(),
            max: MAX_ATTACHMENT_BYTES,
        });
    }
    let mut key_bytes = [0u8; KEY_LEN];
    OsRng.fill_bytes(&mut key_bytes);
    let key = AeadKey::new(key_bytes);
    // Hint to the optimiser that the local copy is dead — the
    // canonical bytes live inside `AeadKey` from here on. The
    // `key_bytes` array is moved-by-value into `AeadKey::new`
    // anyway; the call below is paranoia (free in release after
    // dead-store elimination, costs ~32 byte writes in debug).
    // Zeroize the local copy — the canonical bytes live inside
    // `AeadKey` (which zeroizes on drop) from here on.
    key_bytes.zeroize();

    let mut nonce = [0u8; NONCE_LEN];
    OsRng.fill_bytes(&mut nonce);

    let ciphertext = seal(Algorithm::ChaCha20Poly1305, &key, &nonce, &[], plaintext)
        .map_err(|_| AttachmentError::Crypto)?;
    let blob_id = sha256(&ciphertext);
    Ok(EncryptedAttachment {
        ciphertext,
        key,
        nonce,
        blob_id,
    })
}

/// Decrypt `ciphertext` under `key` + `nonce`. Returns the plaintext.
///
/// # Errors
///
/// - [`AttachmentError::Crypto`] on AEAD tag mismatch (wrong key /
///   nonce / tampered ciphertext).
pub fn decrypt_attachment(
    ciphertext: &[u8],
    key: &AeadKey,
    nonce: &[u8; NONCE_LEN],
) -> Result<Vec<u8>, AttachmentError> {
    open(Algorithm::ChaCha20Poly1305, key, nonce, &[], ciphertext)
        .map_err(|_| AttachmentError::Crypto)
}

/// Compute `SHA-256(bytes)` and return the raw 32-byte digest. Public
/// because clients sometimes need to verify a server-returned
/// blob_id matches what they expected (defence in depth: the
/// content-addressed storage layer already guarantees the byte-
/// equality, but a paranoid client can recompute for free).
#[must_use]
pub fn sha256(bytes: &[u8]) -> [u8; BLOB_ID_LEN] {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    let mut out = [0u8; BLOB_ID_LEN];
    out.copy_from_slice(&hasher.finalize());
    out
}

// ============================================================================
// Wire envelope
// ============================================================================

/// One attachment reference inside a chat-message envelope.
///
/// All byte fields ride the wire base64-encoded with the standard
/// alphabet (with padding) — same encoding the auth + discovery
/// services use. Sender writes; receiver reads + GETs the blob;
/// nothing here ever crosses the storage-service wire (the
/// storage server only sees the `ciphertext` bytes and the URL
/// path's hex blob_id).
///
/// The ADR-0047 media fields (`kind` … `thumb`, `inline_thumb`) are
/// optional and bounded. Deserialization goes through a lenient wire
/// shape: a field of the wrong type or out of its bound is dropped, never
/// failing the ref or the envelope (see the crate docs).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(from = "AttachmentRefWire")]
pub struct AttachmentRef {
    /// Base64 of [`EncryptedAttachment::blob_id`] (32 bytes raw,
    /// 44 chars base64 with padding). The hex form rides in the
    /// `/blob/<hex>` URL path; the wire envelope uses base64 for
    /// uniformity with the other byte fields.
    pub blob_id: String,
    /// Base64 of the 32-byte ChaCha20-Poly1305 CEK.
    pub key: String,
    /// Base64 of the 12-byte AEAD nonce.
    pub nonce: String,
    /// MIME type (e.g. `image/jpeg`, `application/pdf`). Optional —
    /// receivers that don't recognise the value render generic
    /// "attachment" affordances.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mime: Option<String>,
    /// **Plaintext** size in bytes. Used by the receiver to size a
    /// progress indicator before the GET completes + to detect a
    /// silently truncated blob.
    pub size: u64,
    /// Human-visible filename. Optional — receivers fall back to
    /// the first 8 hex chars of the blob_id when missing.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    /// ADR-0047 — what the attachment is: [`MEDIA_KIND_VOICE`],
    /// [`MEDIA_KIND_VIDEO_NOTE`], [`MEDIA_KIND_GIF`], or absent for a
    /// plain file. An unknown value is kept verbatim and classifies as
    /// [`MediaKind::Other`], which renders as a file. Chooses the bubble
    /// only — whether anything plays inline is decided by `mime`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    /// ADR-0047 — playback length in milliseconds. Kept only for a
    /// `voice` (1..=[`MAX_VOICE_DURATION_MS`]) or `video_note`
    /// (1..=[`MAX_VIDEO_NOTE_DURATION_MS`]) attachment; any other kind,
    /// zero, or an out-of-range value is dropped.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub duration_ms: Option<u32>,
    /// ADR-0047 — base64 (standard alphabet, padded) of 1..=
    /// [`MAX_WAVEFORM_BYTES`] amplitude bytes, one per bar of the voice
    /// bubble. Undecodable, empty or oversize is dropped. Read the bytes
    /// via [`Self::decode_waveform`].
    #[serde(skip_serializing_if = "Option::is_none")]
    pub waveform: Option<String>,
    /// ADR-0047 — pixel width, 1..=[`MAX_MEDIA_DIMENSION`]; otherwise
    /// dropped. Independent of `height`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    /// ADR-0047 — pixel height, 1..=[`MAX_MEDIA_DIMENSION`]; otherwise
    /// dropped. Independent of `width`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
    /// ADR-0047 — a second encrypted blob holding a poster frame (the
    /// video note's still). Dropped whole if its own ref is malformed or
    /// its size is outside 1..=[`MAX_THUMB_BYTES`].
    #[serde(skip_serializing_if = "Option::is_none")]
    pub thumb: Option<ThumbRef>,
    /// ADR-0092 section 2 — the title tag of an `audio` attachment, read on
    /// the sender's device. Kept only for kind `audio`, 1..=
    /// [`MAX_AUDIO_TAG_BYTES`] bytes with no control or format character;
    /// otherwise dropped alone.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    /// ADR-0092 section 2 — the artist tag of an `audio` attachment, under
    /// the same rule as [`Self::title`].
    #[serde(skip_serializing_if = "Option::is_none")]
    pub artist: Option<String>,
    /// ADR-0047 section 6 — the micro thumbnail: standard base64 (padded)
    /// of a JPEG (starting [`JPEG_MAGIC`]) of 1..=[`MAX_INLINE_THUMB_BYTES`]
    /// bytes, carried inside the envelope so a notification or a list row
    /// can draw the picture without fetching a blob. Kept only on the
    /// first attachment of a message whose MIME is an inline image or
    /// video ([`inline_thumb_carrier`]); anywhere else, or out of bounds,
    /// it is dropped alone. Read the bytes via
    /// [`Self::decode_inline_thumb`].
    #[serde(skip_serializing_if = "Option::is_none")]
    pub inline_thumb: Option<String>,
}

/// The receiver-side classification of [`AttachmentRef::kind`]
/// (ADR-0047). Never fails: an unrecognised kind is [`Self::Other`].
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum MediaKind {
    /// [`MEDIA_KIND_VOICE`] — a recorded voice message.
    Voice,
    /// [`MEDIA_KIND_VIDEO_NOTE`] — a round video note.
    VideoNote,
    /// [`MEDIA_KIND_GIF`] — a GIF re-uploaded from the GIF proxy.
    Gif,
    /// [`MEDIA_KIND_AUDIO`] — a music or other audio file (ADR-0092).
    Audio,
    /// Any other value — a kind this build does not know. Renders as a
    /// plain file.
    Other,
}

impl MediaKind {
    /// Classify a wire `kind` string. Exact, case-sensitive match.
    #[must_use]
    pub fn from_wire(kind: &str) -> Self {
        match kind {
            MEDIA_KIND_VOICE => Self::Voice,
            MEDIA_KIND_VIDEO_NOTE => Self::VideoNote,
            MEDIA_KIND_GIF => Self::Gif,
            MEDIA_KIND_AUDIO => Self::Audio,
            _ => Self::Other,
        }
    }

    /// The wire string for a known kind, `None` for [`Self::Other`].
    #[must_use]
    pub const fn as_wire(self) -> Option<&'static str> {
        match self {
            Self::Voice => Some(MEDIA_KIND_VOICE),
            Self::VideoNote => Some(MEDIA_KIND_VIDEO_NOTE),
            Self::Gif => Some(MEDIA_KIND_GIF),
            Self::Audio => Some(MEDIA_KIND_AUDIO),
            Self::Other => None,
        }
    }
}

/// How a client may render an attachment inline (ADR-0047). Returned by
/// [`inline_media_type`]; `None` there means "file chip with Save".
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum InlineMediaType {
    /// Render as an image (`image/jpeg`, `image/png`, `image/gif`,
    /// `image/webp`).
    Image,
    /// Play as audio (`audio/mp4`).
    Audio,
    /// Play as video (`video/mp4`).
    Video,
}

/// The inline-playback allowlist (ADR-0047), MIME essence → class.
/// `image/svg+xml` is deliberately absent — it can carry script.
const INLINE_MEDIA_ALLOWLIST: [(&str, InlineMediaType); 7] = [
    ("image/jpeg", InlineMediaType::Image),
    ("image/png", InlineMediaType::Image),
    ("image/gif", InlineMediaType::Image),
    ("image/webp", InlineMediaType::Image),
    ("audio/mp4", InlineMediaType::Audio),
    ("audio/mpeg", InlineMediaType::Audio),
    ("video/mp4", InlineMediaType::Video),
];

/// The inline-playback allowlist (ADR-0047): the only MIME types a
/// client may render or play inline. Decided by MIME alone — never by
/// [`AttachmentRef::kind`], which is sender-chosen like the file name.
///
/// Matching is on the MIME essence: parameters after `;` are ignored,
/// surrounding whitespace is trimmed and the comparison is
/// ASCII-case-insensitive (so `audio/mp4;codecs=mp4a.40.2`, which a
/// browser `MediaRecorder` reports, still plays). `image/svg+xml` is
/// deliberately absent — it can carry script.
#[must_use]
pub fn inline_media_type(mime: &str) -> Option<InlineMediaType> {
    let essence = mime.split_once(';').map_or(mime, |(e, _)| e).trim();
    INLINE_MEDIA_ALLOWLIST
        .iter()
        .find(|(allowed, _)| essence.eq_ignore_ascii_case(allowed))
        .map(|(_, class)| *class)
}

/// ADR-0047 — a poster-frame blob carried on an [`AttachmentRef`]. Same
/// encryption and the same base64 encodings as the ref itself: the thumb
/// is its own blob on `services/storage` under its own CEK.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "ThumbRefWire")]
pub struct ThumbRef {
    /// Base64 of the thumb blob's 32-byte SHA-256 id.
    pub blob_id: String,
    /// Base64 of the thumb's 32-byte CEK.
    pub key: String,
    /// Base64 of the thumb's 12-byte AEAD nonce.
    pub nonce: String,
    /// MIME type of the thumb (normally an image type; check it with
    /// [`inline_media_type`] before rendering).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mime: Option<String>,
    /// Plaintext size in bytes, 1..=[`MAX_THUMB_BYTES`].
    pub size: u64,
    /// Pixel width, 1..=[`MAX_MEDIA_DIMENSION`]; otherwise dropped.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    /// Pixel height, 1..=[`MAX_MEDIA_DIMENSION`]; otherwise dropped.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
}

impl ThumbRef {
    /// Build a thumb ref from an [`EncryptedAttachment`] of the poster
    /// image. `plaintext_size` is the unencrypted image size.
    ///
    /// Bounds are not checked here; an out-of-bound thumb is dropped by
    /// [`compose`] and by every receiver.
    #[must_use]
    pub fn from_encrypted(
        enc: &EncryptedAttachment,
        plaintext_size: u64,
        mime: Option<String>,
        width: Option<u32>,
        height: Option<u32>,
    ) -> Self {
        Self {
            blob_id: B64.encode(enc.blob_id),
            key: B64.encode(enc.key.as_bytes()),
            nonce: B64.encode(enc.nonce),
            mime,
            size: plaintext_size,
            width,
            height,
        }
    }

    /// Decode the thumb's `blob_id`.
    ///
    /// # Errors
    ///
    /// [`AttachmentError::WireFormat`] on bad base64 / wrong length.
    pub fn decode_blob_id(&self) -> Result<[u8; BLOB_ID_LEN], AttachmentError> {
        decode_blob_id_b64(&self.blob_id)
    }

    /// Decode the thumb's CEK.
    ///
    /// # Errors
    ///
    /// [`AttachmentError::WireFormat`] on bad base64 / wrong length.
    pub fn decode_key(&self) -> Result<AeadKey, AttachmentError> {
        decode_key_b64(&self.key)
    }

    /// Decode the thumb's nonce.
    ///
    /// # Errors
    ///
    /// [`AttachmentError::WireFormat`] on bad base64 / wrong length.
    pub fn decode_nonce(&self) -> Result<[u8; NONCE_LEN], AttachmentError> {
        decode_nonce_b64(&self.nonce)
    }

    /// Apply the ADR-0047 bounds: `None` when the thumb itself is
    /// unusable (a byte field that does not decode to its length, or a
    /// size outside 1..=[`MAX_THUMB_BYTES`]); otherwise the thumb with
    /// any out-of-range dimension dropped.
    fn sanitized(mut self) -> Option<Self> {
        if !thumb_size_in_bounds(self.size) {
            return None;
        }
        if self.decode_blob_id().is_err()
            || self.decode_key().is_err()
            || self.decode_nonce().is_err()
        {
            return None;
        }
        self.width = self.width.filter(|&w| dimension_in_bounds(w));
        self.height = self.height.filter(|&h| dimension_in_bounds(h));
        Some(self)
    }
}

impl AttachmentRef {
    /// Build a wire ref from an [`EncryptedAttachment`] + the
    /// caller-supplied metadata (mime / name / size).
    ///
    /// `size` should be the **plaintext** size — that's what the
    /// UI surfaces to the user; ciphertext is plaintext + 16-byte
    /// tag (negligible delta but conceptually the wire-friendly
    /// choice is plaintext).
    ///
    /// The ADR-0047 media fields start unset; add them with the
    /// `with_*` builders.
    #[must_use]
    pub fn from_encrypted(
        enc: &EncryptedAttachment,
        plaintext_size: u64,
        mime: Option<String>,
        name: Option<String>,
    ) -> Self {
        Self {
            blob_id: B64.encode(enc.blob_id),
            key: B64.encode(enc.key.as_bytes()),
            nonce: B64.encode(enc.nonce),
            mime,
            size: plaintext_size,
            name,
            kind: None,
            duration_ms: None,
            waveform: None,
            width: None,
            height: None,
            thumb: None,
            title: None,
            artist: None,
            inline_thumb: None,
        }
    }

    /// ADR-0092 — set the audio `title` and `artist` tags. Kept on the wire
    /// only for kind [`MEDIA_KIND_AUDIO`] within their bound.
    #[must_use]
    pub fn with_audio_tags(mut self, title: Option<String>, artist: Option<String>) -> Self {
        self.title = title;
        self.artist = artist;
        self
    }

    /// ADR-0047 — set the media `kind` (e.g. [`MEDIA_KIND_VOICE`]).
    #[must_use]
    pub fn with_kind(mut self, kind: impl Into<String>) -> Self {
        self.kind = Some(kind.into());
        self
    }

    /// ADR-0047 — set `duration_ms`. Kept on the wire only for a
    /// `voice` / `video_note` kind within its bound.
    #[must_use]
    pub const fn with_duration_ms(mut self, duration_ms: u32) -> Self {
        self.duration_ms = Some(duration_ms);
        self
    }

    /// ADR-0047 — set the waveform from raw amplitude bytes (base64-
    /// encoded here). More than [`MAX_WAVEFORM_BYTES`], or none, is
    /// dropped at compose.
    #[must_use]
    pub fn with_waveform(mut self, amplitudes: &[u8]) -> Self {
        self.waveform = Some(B64.encode(amplitudes));
        self
    }

    /// ADR-0047 — set the pixel dimensions. Each is bounded separately.
    #[must_use]
    pub const fn with_dimensions(mut self, width: u32, height: u32) -> Self {
        self.width = Some(width);
        self.height = Some(height);
        self
    }

    /// ADR-0047 — attach a poster-frame thumb.
    #[must_use]
    pub fn with_thumb(mut self, thumb: ThumbRef) -> Self {
        self.thumb = Some(thumb);
        self
    }

    /// ADR-0047 section 6 — attach the micro thumbnail from raw JPEG bytes
    /// (base64-encoded here). Not a JPEG, empty, more than
    /// [`MAX_INLINE_THUMB_BYTES`], or on any ref but the first inline image
    /// or video of the message, it is dropped at compose.
    #[must_use]
    pub fn with_inline_thumb(mut self, jpeg: &[u8]) -> Self {
        self.inline_thumb = Some(B64.encode(jpeg));
        self
    }

    /// ADR-0047 section 6 — the decoded micro thumbnail (JPEG bytes),
    /// `None` when absent or out of bounds.
    #[must_use]
    pub fn decode_inline_thumb(&self) -> Option<Vec<u8>> {
        self.inline_thumb
            .as_deref()
            .and_then(decode_inline_thumb_b64)
    }

    /// ADR-0047 — the typed media kind, `None` when `kind` is absent (a
    /// plain file).
    #[must_use]
    pub fn media_kind(&self) -> Option<MediaKind> {
        self.kind.as_deref().map(MediaKind::from_wire)
    }

    /// ADR-0047 — the decoded waveform amplitudes, `None` when absent or
    /// out of bounds.
    #[must_use]
    pub fn decode_waveform(&self) -> Option<Vec<u8>> {
        self.waveform.as_deref().and_then(decode_waveform_b64)
    }

    /// ADR-0047 — how this attachment may be rendered inline, decided by
    /// its MIME type through [`inline_media_type`]; `None` means a file
    /// chip. Never consults `kind`.
    #[must_use]
    pub fn inline_media_type(&self) -> Option<InlineMediaType> {
        self.mime.as_deref().and_then(inline_media_type)
    }

    /// ADR-0047 — `true` when [`Self::inline_media_type`] allows inline
    /// rendering or playback.
    #[must_use]
    pub fn is_inline_playable(&self) -> bool {
        self.inline_media_type().is_some()
    }

    /// Apply the ADR-0047 bounds to the media fields, dropping each one
    /// that fails. The ref's own fields are untouched. Runs on every
    /// deserialized ref and in [`compose`].
    fn sanitized(mut self) -> Self {
        self.duration_ms = bound_duration(self.kind.as_deref(), self.duration_ms);
        self.waveform = self.waveform.filter(|w| decode_waveform_b64(w).is_some());
        self.width = self.width.filter(|&w| dimension_in_bounds(w));
        self.height = self.height.filter(|&h| dimension_in_bounds(h));
        self.thumb = self.thumb.and_then(ThumbRef::sanitized);
        let audio = self.media_kind() == Some(MediaKind::Audio);
        self.title = self.title.filter(|t| audio && audio_tag_in_bounds(t));
        self.artist = self.artist.filter(|a| audio && audio_tag_in_bounds(a));
        self.inline_thumb = self
            .inline_thumb
            .filter(|t| decode_inline_thumb_b64(t).is_some());
        self
    }

    /// Decode the base64-encoded `blob_id` into 32 raw bytes.
    ///
    /// # Errors
    ///
    /// [`AttachmentError::WireFormat`] if the base64 doesn't decode
    /// or the decoded length is not [`BLOB_ID_LEN`].
    pub fn decode_blob_id(&self) -> Result<[u8; BLOB_ID_LEN], AttachmentError> {
        decode_blob_id_b64(&self.blob_id)
    }

    /// Decode the base64-encoded CEK into a zeroize-on-drop wrapper.
    ///
    /// # Errors
    ///
    /// [`AttachmentError::WireFormat`] on bad base64 / wrong length.
    pub fn decode_key(&self) -> Result<AeadKey, AttachmentError> {
        decode_key_b64(&self.key)
    }

    /// Decode the base64-encoded nonce.
    ///
    /// # Errors
    ///
    /// [`AttachmentError::WireFormat`] on bad base64 / wrong length.
    pub fn decode_nonce(&self) -> Result<[u8; NONCE_LEN], AttachmentError> {
        decode_nonce_b64(&self.nonce)
    }
}

// ---- ADR-0047 lenient wire shapes ----

/// Deserialize an optional field without ever failing the enclosing
/// object: the value is read as untyped JSON, then converted; a value of
/// the wrong type (or `null`) becomes `None`. Only a structurally broken
/// JSON document can fail here, and that already fails the envelope.
fn lenient<'de, D, T>(deserializer: D) -> Result<Option<T>, D::Error>
where
    D: Deserializer<'de>,
    T: DeserializeOwned,
{
    let value = serde_json::Value::deserialize(deserializer)?;
    Ok(serde_json::from_value(value).ok())
}

/// The wire shape [`AttachmentRef`] deserializes through. The pre-
/// ADR-0047 fields keep their strict types; the media fields are
/// lenient, and [`AttachmentRef::sanitized`] applies their bounds.
#[derive(Deserialize)]
struct AttachmentRefWire {
    blob_id: String,
    key: String,
    nonce: String,
    #[serde(default)]
    mime: Option<String>,
    size: u64,
    #[serde(default)]
    name: Option<String>,
    #[serde(default, deserialize_with = "lenient")]
    kind: Option<String>,
    #[serde(default, deserialize_with = "lenient")]
    duration_ms: Option<u32>,
    #[serde(default, deserialize_with = "lenient")]
    waveform: Option<String>,
    #[serde(default, deserialize_with = "lenient")]
    width: Option<u32>,
    #[serde(default, deserialize_with = "lenient")]
    height: Option<u32>,
    #[serde(default, deserialize_with = "lenient")]
    thumb: Option<ThumbRef>,
    #[serde(default, deserialize_with = "lenient")]
    title: Option<String>,
    #[serde(default, deserialize_with = "lenient")]
    artist: Option<String>,
    #[serde(default, deserialize_with = "lenient")]
    inline_thumb: Option<String>,
}

impl From<AttachmentRefWire> for AttachmentRef {
    fn from(w: AttachmentRefWire) -> Self {
        Self {
            blob_id: w.blob_id,
            key: w.key,
            nonce: w.nonce,
            mime: w.mime,
            size: w.size,
            name: w.name,
            kind: w.kind,
            duration_ms: w.duration_ms,
            waveform: w.waveform,
            width: w.width,
            height: w.height,
            thumb: w.thumb,
            title: w.title,
            artist: w.artist,
            inline_thumb: w.inline_thumb,
        }
        .sanitized()
    }
}

/// The wire shape [`ThumbRef`] deserializes through. Dimensions are
/// lenient (dropped alone); a malformed ref or an out-of-bound size
/// rejects the whole thumb, which the enclosing lenient `thumb` field
/// then turns into `None`.
#[derive(Deserialize)]
struct ThumbRefWire {
    blob_id: String,
    key: String,
    nonce: String,
    #[serde(default, deserialize_with = "lenient")]
    mime: Option<String>,
    size: u64,
    #[serde(default, deserialize_with = "lenient")]
    width: Option<u32>,
    #[serde(default, deserialize_with = "lenient")]
    height: Option<u32>,
}

impl TryFrom<ThumbRefWire> for ThumbRef {
    type Error = AttachmentError;

    fn try_from(w: ThumbRefWire) -> Result<Self, Self::Error> {
        Self {
            blob_id: w.blob_id,
            key: w.key,
            nonce: w.nonce,
            mime: w.mime,
            size: w.size,
            width: w.width,
            height: w.height,
        }
        .sanitized()
        .ok_or_else(|| AttachmentError::WireFormat("thumb out of bounds".to_string()))
    }
}

const fn dimension_in_bounds(px: u32) -> bool {
    px > 0 && px <= MAX_MEDIA_DIMENSION
}

/// A duration is kept only for a voice or video-note kind, non-zero and
/// within that kind's limit.
fn bound_duration(kind: Option<&str>, duration_ms: Option<u32>) -> Option<u32> {
    let max = match kind.map(MediaKind::from_wire) {
        Some(MediaKind::Voice) => MAX_VOICE_DURATION_MS,
        Some(MediaKind::VideoNote) => MAX_VIDEO_NOTE_DURATION_MS,
        Some(MediaKind::Audio) => MAX_AUDIO_DURATION_MS,
        Some(MediaKind::Gif | MediaKind::Other) | None => return None,
    };
    duration_ms.filter(|&d| d > 0 && d <= max)
}

/// An audio title or artist tag: 1..=[`MAX_AUDIO_TAG_BYTES`] bytes under
/// the display-text rule.
fn audio_tag_in_bounds(tag: &str) -> bool {
    content::check_display_text(tag, 1, MAX_AUDIO_TAG_BYTES, "audioTag").is_ok()
}

const fn thumb_size_in_bounds(size: u64) -> bool {
    size > 0 && size <= MAX_THUMB_BYTES
}

/// ADR-0047 section 6 — whether `bytes` may be carried as an
/// `inline_thumb`: 1..=[`MAX_INLINE_THUMB_BYTES`] bytes starting with
/// [`JPEG_MAGIC`]. Shared by the envelope route and [`RawMediaMetadata`].
#[must_use]
pub fn inline_thumb_in_bounds(bytes: &[u8]) -> bool {
    bytes.len() <= MAX_INLINE_THUMB_BYTES && bytes.starts_with(&JPEG_MAGIC)
}

/// ADR-0047 section 6 — the index of the one attachment of a message that
/// may carry an `inline_thumb`: the first whose MIME is an inline image or
/// video ([`inline_media_type`]). `None` when no attachment qualifies.
/// Takes the MIME types in message order, so a caller holding another
/// attachment shape (a history bundle, a vault record) applies the same
/// rule.
#[must_use]
pub fn inline_thumb_carrier<'a, I>(mimes: I) -> Option<usize>
where
    I: IntoIterator<Item = Option<&'a str>>,
{
    mimes.into_iter().position(|mime| {
        matches!(
            mime.and_then(inline_media_type),
            Some(InlineMediaType::Image | InlineMediaType::Video)
        )
    })
}

/// ADR-0047 section 6 — the decoded micro thumbnail of a message: the
/// `inline_thumb` of its carrier ([`inline_thumb_carrier`]), `None` when
/// the carrier has none or no attachment is an image or video. What a
/// notification or a list row draws.
#[must_use]
pub fn first_inline_thumb(attachments: &[AttachmentRef]) -> Option<Vec<u8>> {
    let carrier = inline_thumb_carrier(attachments.iter().map(|a| a.mime.as_deref()))?;
    attachments.get(carrier)?.decode_inline_thumb()
}

/// Apply every per-ref bound, then keep `inline_thumb` only on the carrier
/// ([`inline_thumb_carrier`]). Runs on every deserialized envelope and in
/// every compose path, so the sender's view matches every receiver's.
fn sanitized_attachments(attachments: Vec<AttachmentRef>) -> Vec<AttachmentRef> {
    let mut attachments: Vec<AttachmentRef> = attachments
        .into_iter()
        .map(AttachmentRef::sanitized)
        .collect();
    let carrier = inline_thumb_carrier(attachments.iter().map(|a| a.mime.as_deref()));
    for (i, a) in attachments.iter_mut().enumerate() {
        if Some(i) != carrier {
            a.inline_thumb = None;
        }
    }
    attachments
}

/// Deserialize an envelope's attachment list and apply
/// [`sanitized_attachments`]. Each ref already went through its own lenient
/// shape; this adds the one rule a single ref cannot see, which ref carries
/// the micro thumbnail.
fn deserialize_attachments<'de, D>(deserializer: D) -> Result<Vec<AttachmentRef>, D::Error>
where
    D: Deserializer<'de>,
{
    Vec::<AttachmentRef>::deserialize(deserializer).map(sanitized_attachments)
}

/// ADR-0047 media metadata in decoded form, as a history bundle carries it
/// (raw waveform bytes; the blob references stay with the caller, whose
/// fixed-size arrays are valid by construction).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct RawMediaMetadata {
    /// Media kind string.
    pub kind: Option<String>,
    /// Playback length in milliseconds.
    pub duration_ms: Option<u32>,
    /// Waveform amplitude bytes.
    pub waveform: Option<Vec<u8>>,
    /// Pixel width.
    pub width: Option<u32>,
    /// Pixel height.
    pub height: Option<u32>,
    /// Poster-frame metadata.
    pub thumb: Option<RawThumbMetadata>,
    /// ADR-0092 audio title tag.
    pub title: Option<String>,
    /// ADR-0092 audio artist tag.
    pub artist: Option<String>,
    /// ADR-0047 section 6 micro thumbnail (raw JPEG bytes). [`Self::bounded`]
    /// checks the bytes; which attachment of a message may carry it is the
    /// caller's rule ([`inline_thumb_carrier`]), since one attachment's
    /// metadata cannot see the others.
    pub inline_thumb: Option<Vec<u8>>,
}

/// The poster-frame part of [`RawMediaMetadata`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RawThumbMetadata {
    /// Plaintext size in bytes.
    pub size: u64,
    /// MIME type.
    pub mime: Option<String>,
    /// Pixel width.
    pub width: Option<u32>,
    /// Pixel height.
    pub height: Option<u32>,
}

impl RawMediaMetadata {
    /// Apply exactly the bounds a received envelope gets: each field that
    /// fails is dropped, a thumb outside its size limit is dropped whole.
    /// Used where metadata reaches a client by another route than the chat
    /// envelope — the multi-device history bundle — so both routes restore
    /// the same thing.
    #[must_use]
    pub fn bounded(self) -> Self {
        let audio = self.kind.as_deref().map(MediaKind::from_wire) == Some(MediaKind::Audio);
        Self {
            title: self.title.filter(|t| audio && audio_tag_in_bounds(t)),
            artist: self.artist.filter(|a| audio && audio_tag_in_bounds(a)),
            duration_ms: bound_duration(self.kind.as_deref(), self.duration_ms),
            waveform: self
                .waveform
                .filter(|w| !w.is_empty() && w.len() <= MAX_WAVEFORM_BYTES),
            width: self.width.filter(|&w| dimension_in_bounds(w)),
            height: self.height.filter(|&h| dimension_in_bounds(h)),
            thumb: self.thumb.and_then(|t| {
                thumb_size_in_bounds(t.size).then(|| RawThumbMetadata {
                    width: t.width.filter(|&w| dimension_in_bounds(w)),
                    height: t.height.filter(|&h| dimension_in_bounds(h)),
                    ..t
                })
            }),
            inline_thumb: self.inline_thumb.filter(|t| inline_thumb_in_bounds(t)),
            kind: self.kind,
        }
    }
}

fn decode_waveform_b64(encoded: &str) -> Option<Vec<u8>> {
    if encoded.is_empty() || encoded.len() > MAX_WAVEFORM_B64_LEN {
        return None;
    }
    B64.decode(encoded)
        .ok()
        .filter(|bytes| !bytes.is_empty() && bytes.len() <= MAX_WAVEFORM_BYTES)
}

fn decode_inline_thumb_b64(encoded: &str) -> Option<Vec<u8>> {
    if encoded.is_empty() || encoded.len() > MAX_INLINE_THUMB_B64_LEN {
        return None;
    }
    B64.decode(encoded)
        .ok()
        .filter(|bytes| inline_thumb_in_bounds(bytes))
}

fn decode_blob_id_b64(encoded: &str) -> Result<[u8; BLOB_ID_LEN], AttachmentError> {
    let bytes = B64
        .decode(encoded)
        .map_err(|e| AttachmentError::WireFormat(format!("blob_id base64: {e}")))?;
    bytes.try_into().map_err(|v: Vec<u8>| {
        AttachmentError::WireFormat(format!("blob_id length {} != {BLOB_ID_LEN}", v.len()))
    })
}

fn decode_key_b64(encoded: &str) -> Result<AeadKey, AttachmentError> {
    let bytes = B64
        .decode(encoded)
        .map_err(|e| AttachmentError::WireFormat(format!("key base64: {e}")))?;
    if bytes.len() != KEY_LEN {
        return Err(AttachmentError::WireFormat(format!(
            "key length {} != {KEY_LEN}",
            bytes.len()
        )));
    }
    let mut arr = [0u8; KEY_LEN];
    arr.copy_from_slice(&bytes);
    let key = AeadKey::new(arr);
    arr.zeroize();
    Ok(key)
}

fn decode_nonce_b64(encoded: &str) -> Result<[u8; NONCE_LEN], AttachmentError> {
    let bytes = B64
        .decode(encoded)
        .map_err(|e| AttachmentError::WireFormat(format!("nonce base64: {e}")))?;
    bytes.try_into().map_err(|v: Vec<u8>| {
        AttachmentError::WireFormat(format!("nonce length {} != {NONCE_LEN}", v.len()))
    })
}

/// The JSON envelope an MLS Application message carries. v1 fields
/// listed below; future versions add fields with `#[serde(default)]`
/// so unknown-field forward-compat works without a wire-format
/// version bump.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Envelope {
    /// Wire-format version. Must be [`WIRE_VERSION`] for the parser
    /// to accept the message; otherwise the receiver falls back to
    /// "[unsupported v$N message]" placeholder text.
    pub v: u8,
    /// User-visible text. Empty string is valid (attachment-only
    /// message). The serde `default` lets parsers tolerate
    /// upcoming v1.x variants that introduce text-less messages
    /// (e.g. system-generated event markers).
    #[serde(default)]
    pub text: String,
    /// Zero or more attachment references. Omitted from the
    /// serialised form when empty to keep text-only messages
    /// byte-identical to the simplest possible JSON envelope.
    #[serde(
        default,
        skip_serializing_if = "Vec::is_empty",
        deserialize_with = "deserialize_attachments"
    )]
    pub attachments: Vec<AttachmentRef>,
    /// ADR-0023 — if set, this message EDITS the message whose DS
    /// `messageId` equals this value; `text` is the new body. At
    /// most one of `edit_of` / `delete_of` / `react_to` is set on a
    /// well-formed message; more than one degrades to a plain chat.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub edit_of: Option<i64>,
    /// ADR-0023 — if set, this message DELETES (tombstones) the
    /// message whose DS `messageId` equals this value.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub delete_of: Option<i64>,
    /// ADR-0023 — if set, this message REACTS to the message whose
    /// DS `messageId` equals this value with [`Self::emoji`].
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub react_to: Option<i64>,
    /// ADR-0023 — the reaction emoji, paired with `react_to`. Capped
    /// at [`MAX_EMOJI_BYTES`]; an absent/empty/over-long value with a
    /// set `react_to` degrades the message to a plain chat.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub emoji: Option<String>,
    /// The reaction op (`"add"` / `"remove"`), paired with `react_to`.
    /// Required: a `react_to` without a recognised op degrades the message
    /// to a plain chat (no toggle form is kept; there is no deployment).
    /// Lenient, so an unknown value never fails the whole envelope into the
    /// raw-JSON fallback.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub react_op: Option<ReactionAction>,
    /// The account key of the target message's author, standard base64 of
    /// [`REACTION_TARGET_AUTHOR_LEN`] bytes, so a background process can tell
    /// a reaction is to the person's own message without the message log.
    /// **The sender's claim**: a client that holds the message checks its
    /// own record. Dropped alone when it does not decode to exactly
    /// [`REACTION_TARGET_AUTHOR_LEN`] bytes.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub react_author: Option<String>,
    /// ADR-0024 — if set, this is an ephemeral TYPING signal
    /// (`true` = started, `false` = stopped). Never persisted by the
    /// receiver; auto-expires after a few seconds.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub typing: Option<bool>,
    /// ADR-0024 — if set, this is a READ RECEIPT: the sender has read
    /// up to (and including) the message whose DS `messageId` equals
    /// this value. Monotone per sender.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub read_up_to: Option<i64>,
    /// ADR-0052 — if set, this message REPLIES to the message whose DS
    /// `messageId` equals this value. Unlike the op fields above it is
    /// exclusive with nothing: a reply is an ordinary message that also
    /// points somewhere, so it rides beside `text` and `attachments` and is
    /// surfaced only on the [`MessageBody::Chat`] classification. Putting it
    /// in the op set would make replying and writing text exclusive.
    ///
    /// Decoded through the same `lenient` path as the media metadata, so a
    /// peer that sends the wrong JSON type here loses this field ALONE. On
    /// the strict path a `"reply_to":"abc"` would fail the whole envelope and
    /// drop it into the bare-UTF-8 fallback, which renders raw JSON as the
    /// message - the failure ADR-0047's lenient shape exists to prevent.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub reply_to: Option<i64>,
    /// ADR-0052 — the quoted author's display name, a SNAPSHOT taken when
    /// the reply was composed: a courtesy label the replier wrote, never a
    /// verified identity, and unchanged by a later rename. Dropped alone if
    /// empty or over [`MAX_REPLY_AUTHOR_BYTES`].
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub reply_author: Option<String>,
    /// ADR-0052 — a bounded excerpt of the quoted message's OWN text, one
    /// level deep by construction. Unchanged if the original is later edited
    /// or deleted: the maintainer's rule is that a quote does not depend on
    /// the message it quotes. Dropped alone if empty or over
    /// [`MAX_REPLY_EXCERPT_BYTES`].
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub reply_excerpt: Option<String>,
    /// ADR-0052 — the ORIGINAL author's display name on a forwarded message,
    /// a snapshot taken when it was forwarded: a courtesy label, never a
    /// verified identity and never a route to the person (no username, no
    /// account id, no key). A forward of a forward keeps this name rather
    /// than the forwarder's. Dropped alone if empty or over
    /// [`MAX_FORWARDED_FROM_BYTES`].
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub forwarded_from: Option<String>,
    /// ADR-0052 — the conversation the forwarded message came from, as the
    /// base64 of its group id, so a recipient who is ALSO in that conversation
    /// can be taken to the original. Rides only inside the sealed payload;
    /// no server ever sees it. Meaningful only with
    /// [`Self::forward_origin_message`]; dropped as a pair otherwise.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub forward_origin_group: Option<String>,
    /// ADR-0052 — the DS `messageId` of the original inside
    /// [`Self::forward_origin_group`].
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub forward_origin_message: Option<i64>,
    /// ADR-0073 — on a message RE-SENT into a successor one-to-one, the
    /// conversation the original was sent in, as the base64 of its group id.
    /// A device of the re-sender that already holds the original in the old
    /// segment's history uses it to show the message once. It is not a
    /// forward: nothing is drawn for it, and a device that knows no lineage
    /// between the two conversations ignores it. Rides only inside the
    /// sealed payload. Meaningful only with [`Self::resend_origin_message`];
    /// dropped as a pair otherwise, and dropped as a pair when empty or over
    /// [`MAX_RESEND_ORIGIN_GROUP_BYTES`].
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub resend_origin_group: Option<String>,
    /// ADR-0073 — the DS `messageId` of the original inside
    /// [`Self::resend_origin_group`].
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub resend_origin_message: Option<i64>,
    /// ADR-0087 section 14 — a channel invitation card, standard base64,
    /// opaque here. Dropped alone when it does not decode or decodes to more
    /// than [`MAX_CHANNEL_INVITE_BYTES`].
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient"
    )]
    pub channel_invite: Option<String>,
    /// ADR-0092 section 3 — a poll: `{"body": base64, "author_sig": base64?}`. A content field; at most one per envelope. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) poll: Option<serde_json::Value>,
    /// ADR-0092 section 5 — a checklist, in the poll shape. A content field; also the replacement payload of a checklist edit. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) checklist: Option<serde_json::Value>,
    /// ADR-0092 section 6 — a location object. A content field. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) location: Option<serde_json::Value>,
    /// ADR-0092 section 7 — a contact card object. A content field. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) contact_card: Option<serde_json::Value>,
    /// ADR-0092 section 8 — standard base64 of an article. A content field; also the replacement payload of an article edit. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) article: Option<serde_json::Value>,
    /// ADR-0092 section 3.2 — a non-anonymous vote op on the poll with this DS `messageId`. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) poll_vote_of: Option<serde_json::Value>,
    /// ADR-0092 — the option indices of a vote, strictly ascending; empty retracts. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) choices: Option<serde_json::Value>,
    /// ADR-0092 section 3.5 — a close op on the poll or checklist with this DS `messageId`. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) poll_close_of: Option<serde_json::Value>,
    /// ADR-0092 section 4.3 — on a channel poll's close, standard base64 of
    /// the frozen tally (`lakko_channels::ChannelPollTally`, opaque here, at
    /// most [`poll::MAX_POLL_CLOSE_TALLY_BYTES`]). Lenient: a value that is
    /// not such base64 is dropped and the close stands.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) tally: Option<serde_json::Value>,
    /// ADR-0092 section 5 — a tick op on the checklist with this DS `messageId`. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) check_of: Option<serde_json::Value>,
    /// ADR-0092 — the item a tick names: an author item id, or with `item_added` the DS `messageId` of an add row. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) item: Option<serde_json::Value>,
    /// ADR-0092 — `true` when `item` names an added item. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) item_added: Option<serde_json::Value>,
    /// ADR-0092 — the tick state. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) done: Option<serde_json::Value>,
    /// ADR-0092 section 5 — an add-item op on the checklist with this DS `messageId`. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) check_add_of: Option<serde_json::Value>,
    /// ADR-0092 — the added item's text. Read as untyped JSON so presence is known; validated
    /// when the envelope is classified.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) item_text: Option<serde_json::Value>,
    /// ADR-0032 amendment of 2026-12-01 — the call link with this id (the
    /// 8-character ledger id of a `/c/<id>#<secret>` link) has ended. An op:
    /// it carries no text, and a receiver draws every invitation card of
    /// that link in this conversation as ended at this row's DS time. Read
    /// as untyped JSON so presence is known; validated when the envelope is
    /// classified ([`is_call_link_id`]).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) call_ended: Option<serde_json::Value>,
}

impl Envelope {
    /// A blank v1 envelope — all op fields `None`, used as the base
    /// for the `compose_*` builders via struct-update syntax so a new
    /// optional field does not have to be spelled out at every site.
    #[must_use]
    const fn base() -> Self {
        Self {
            v: WIRE_VERSION,
            text: String::new(),
            attachments: Vec::new(),
            edit_of: None,
            delete_of: None,
            react_to: None,
            emoji: None,
            react_op: None,
            react_author: None,
            typing: None,
            read_up_to: None,
            reply_to: None,
            reply_author: None,
            reply_excerpt: None,
            forwarded_from: None,
            forward_origin_group: None,
            forward_origin_message: None,
            resend_origin_group: None,
            resend_origin_message: None,
            channel_invite: None,
            poll: None,
            checklist: None,
            location: None,
            contact_card: None,
            article: None,
            poll_vote_of: None,
            choices: None,
            poll_close_of: None,
            tally: None,
            check_of: None,
            item: None,
            item_added: None,
            done: None,
            check_add_of: None,
            item_text: None,
            call_ended: None,
        }
    }

    /// The channel invitation card this envelope carries, decoded: present
    /// only when it is valid base64 of 1 to [`MAX_CHANNEL_INVITE_BYTES`]
    /// bytes.
    #[must_use]
    fn channel_invite(&self) -> Option<Vec<u8>> {
        decode_channel_invite(self.channel_invite.as_deref()?)
    }

    /// The reply this envelope carries, with each snapshot string dropped
    /// alone when it is empty or over its bound. `None` when `reply_to` is
    /// absent - a stray author or excerpt with nothing to point at is noise.
    #[must_use]
    fn reply(&self) -> Option<Reply> {
        let target = self.reply_to?;
        Some(Reply {
            target,
            author: bounded_snapshot(self.reply_author.as_deref(), MAX_REPLY_AUTHOR_BYTES),
            excerpt: bounded_snapshot(self.reply_excerpt.as_deref(), MAX_REPLY_EXCERPT_BYTES),
        })
    }

    /// The forward attribution this envelope carries: the original author's
    /// name (dropped alone when empty or over its bound) and the origin
    /// reference (kept only when BOTH halves are present and the group id is
    /// within its bound). `None` when neither survives - a message with no
    /// attribution is simply a message.
    #[must_use]
    fn forward(&self) -> Option<Forward> {
        let author = bounded_snapshot(self.forwarded_from.as_deref(), MAX_FORWARDED_FROM_BYTES);
        let origin = match (
            bounded_snapshot(
                self.forward_origin_group.as_deref(),
                MAX_FORWARD_ORIGIN_GROUP_BYTES,
            ),
            self.forward_origin_message,
        ) {
            (Some(group_id_b64), Some(message_id)) => Some(ForwardOrigin {
                group_id_b64,
                message_id,
            }),
            _ => None,
        };
        if author.is_none() && origin.is_none() {
            return None;
        }
        Some(Forward { author, origin })
    }

    /// The re-send marker this envelope carries: kept only when BOTH halves
    /// are present and the group id is non-empty and within its bound.
    /// `None` otherwise - half a marker names no message.
    #[must_use]
    fn resend(&self) -> Option<ResendOrigin> {
        let group_id_b64 = bounded_snapshot(
            self.resend_origin_group.as_deref(),
            MAX_RESEND_ORIGIN_GROUP_BYTES,
        )?;
        let message_id = self.resend_origin_message?;
        Some(ResendOrigin {
            group_id_b64,
            message_id,
        })
    }
}

/// The bytes of a `channel_invite` field, when it is within bounds. The
/// encoded length is checked before decoding so an oversized field costs no
/// allocation.
fn decode_channel_invite(encoded: &str) -> Option<Vec<u8>> {
    if encoded.is_empty() || encoded.len() > MAX_CHANNEL_INVITE_BYTES.div_ceil(3) * 4 {
        return None;
    }
    let bytes = B64.decode(encoded).ok()?;
    (!bytes.is_empty() && bytes.len() <= MAX_CHANNEL_INVITE_BYTES).then_some(bytes)
}

/// The target-author key of a reaction, when it is valid base64 of exactly
/// [`REACTION_TARGET_AUTHOR_LEN`] bytes. The encoded length is checked first.
fn decode_react_author(encoded: &str) -> Option<[u8; REACTION_TARGET_AUTHOR_LEN]> {
    if encoded.len() != REACTION_TARGET_AUTHOR_LEN.div_ceil(3) * 4 {
        return None;
    }
    B64.decode(encoded).ok()?.try_into().ok()
}

/// A snapshot string as the parser keeps it: present only if non-empty and
/// within `max` bytes. Not truncated here - a peer that sent an over-long
/// value did not follow the composer's rule, and guessing where it meant to
/// stop is a decision the receiver should not make.
fn bounded_snapshot(value: Option<&str>, max: usize) -> Option<String> {
    let v = value?;
    if v.is_empty() || v.len() > max {
        return None;
    }
    Some(v.to_string())
}

/// The longest prefix of `value` (trimmed) that ends on a character boundary
/// and fits in `max` bytes; `None` when nothing is left. The COMPOSER's side
/// of the bound: a reply to a long message must still be possible, so the
/// excerpt is cut rather than refused.
fn truncated_snapshot(value: Option<&str>, max: usize) -> Option<String> {
    let v = value?.trim();
    if v.is_empty() {
        return None;
    }
    if v.len() <= max {
        return Some(v.to_string());
    }
    let mut end = max;
    while end > 0 && !v.is_char_boundary(end) {
        end -= 1;
    }
    let cut = v[..end].trim_end();
    if cut.is_empty() {
        None
    } else {
        Some(cut.to_string())
    }
}

/// ADR-0052 — what a reply carries about the message it quotes. `target` is
/// the DS `messageId`; `author` and `excerpt` are snapshots the replier wrote
/// (see [`Envelope::reply_author`] / [`Envelope::reply_excerpt`]), either of
/// which may be absent.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Reply {
    /// DS `messageId` of the quoted message.
    pub target: i64,
    /// The quoted author's display name at compose time, if carried.
    pub author: Option<String>,
    /// An excerpt of the quoted message's own text at compose time, if carried.
    pub excerpt: Option<String>,
}

/// ADR-0052 — where a forwarded message came from, for one purpose: a
/// recipient who is also in that conversation can be taken to the original.
/// A recipient who is not learns an opaque id they cannot open, and nothing
/// else - the reference points at a message, never at a person.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ForwardOrigin {
    /// Base64 of the origin conversation's group id.
    pub group_id_b64: String,
    /// DS `messageId` of the original in that conversation.
    pub message_id: i64,
}

/// ADR-0052 — what a forwarded message carries about its origin: the
/// original author's display name as a snapshot (a label, not an identity)
/// and, when the forwarder held it, the origin reference. At least one of
/// the two is present.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Forward {
    /// The original author's display name at forward time, if carried.
    pub author: Option<String>,
    /// The original message's location, if carried.
    pub origin: Option<ForwardOrigin>,
}

/// ADR-0073 — the marker on a message re-sent into a successor one-to-one:
/// which message of which earlier conversation this is a second copy of.
/// It exists so the re-sender's own other devices, which already hold the
/// original, show it once. Unlike [`ForwardOrigin`] it is never rendered and
/// never attributes the message to anyone; a receiver that does not hold the
/// named conversation, or knows no lineage from it to this one, ignores it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ResendOrigin {
    /// Base64 of the ORIGINAL conversation's group id.
    pub group_id_b64: String,
    /// DS `messageId` of the original in that conversation.
    pub message_id: i64,
}

/// The receiver-side classification of a decoded [`Envelope`]
/// (ADR-0023). A plain message is [`Self::Chat`]; the three op
/// variants carry the DS `messageId` of the message they act on.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MessageBody {
    /// A normal text + attachments message.
    Chat {
        /// User-visible text.
        text: String,
        /// Attachment references.
        attachments: Vec<AttachmentRef>,
        /// ADR-0052 — the message this one replies to, if any. On the
        /// `Chat` classification only: an op that also carried reply fields
        /// is that op, and the reply is ignored.
        reply: Option<Reply>,
        /// ADR-0052 — the attribution of a forwarded message, if any. Like
        /// `reply`, on the `Chat` classification only.
        forward: Option<Forward>,
        /// ADR-0073 — the re-send marker, if any: this message is a second
        /// copy of one sent earlier in another conversation. Like `reply`,
        /// on the `Chat` classification only.
        resend: Option<ResendOrigin>,
        /// ADR-0087 section 14 — the channel invitation card bytes, if any,
        /// for `lakko_contacts::group_invite::ChannelInviteCard::decode`.
        /// Like `reply`, on the `Chat` classification only.
        channel_invite: Option<Vec<u8>>,
    },
    /// Replace the target message's body with `text`.
    Edit {
        /// DS `messageId` of the edited message.
        target: i64,
        /// The new body.
        text: String,
    },
    /// Tombstone the target message.
    Delete {
        /// DS `messageId` of the deleted message.
        target: i64,
    },
    /// Add or take off a reaction `emoji` on the target message.
    Reaction {
        /// DS `messageId` of the reacted-to message.
        target: i64,
        /// The reaction emoji (validated, length-capped).
        emoji: String,
        /// Add or remove; never a toggle.
        action: ReactionAction,
        /// The target message's author account key, as the sender states
        /// it, when it decoded to exactly [`REACTION_TARGET_AUTHOR_LEN`]
        /// bytes.
        target_author: Option<[u8; REACTION_TARGET_AUTHOR_LEN]>,
    },
    /// ADR-0024 — an ephemeral typing signal.
    Typing {
        /// `true` = started typing, `false` = stopped.
        is_typing: bool,
    },
    /// ADR-0024 — a read receipt: the sender has read up to this
    /// DS `messageId` (inclusive), monotone per sender.
    ReadReceipt {
        /// The highest `messageId` the sender has read.
        up_to: i64,
    },
    /// ADR-0092 section 3 — a poll. The author signature is NOT checked
    /// here: the receiver calls [`SignedPoll::verify`] with the group id and
    /// the account key the MLS sender resolves to (C-68) and drops the poll
    /// when it fails.
    Poll {
        /// The poll and its author signature.
        poll: SignedPoll,
        /// The message this one replies to, if any.
        reply: Option<Reply>,
        /// Forward attribution, if any.
        forward: Option<Forward>,
    },
    /// ADR-0092 section 5 — a checklist; its signature is checked like a
    /// poll's ([`SignedChecklist::verify`]).
    Checklist {
        /// The checklist and its author signature.
        checklist: SignedChecklist,
        /// The message this one replies to, if any.
        reply: Option<Reply>,
        /// Forward attribution, if any.
        forward: Option<Forward>,
    },
    /// ADR-0092 section 6 — a location.
    Location {
        /// The location.
        location: Location,
        /// The message this one replies to, if any.
        reply: Option<Reply>,
        /// Forward attribution, if any.
        forward: Option<Forward>,
    },
    /// ADR-0092 section 7 — a contact card.
    ContactCard {
        /// The card.
        card: ContactCard,
        /// The message this one replies to, if any.
        reply: Option<Reply>,
        /// Forward attribution, if any.
        forward: Option<Forward>,
    },
    /// ADR-0092 section 8 — an article; every image block points at an
    /// image attachment of `attachments`.
    Article {
        /// The article.
        article: Article,
        /// The envelope's attachments the image blocks point at.
        attachments: Vec<AttachmentRef>,
        /// The message this one replies to, if any.
        reply: Option<Reply>,
        /// Forward attribution, if any.
        forward: Option<Forward>,
    },
    /// ADR-0092 section 3.2 — a non-anonymous vote on the poll `target`.
    /// The structural rule ([`poll::choices_shape_valid`]) is checked here;
    /// whether the choices fit the poll is [`poll::fold`]'s.
    PollVote {
        /// DS `messageId` of the poll.
        target: i64,
        /// Option indices, strictly ascending; empty retracts.
        choices: Vec<u8>,
    },
    /// ADR-0092 section 3.5 — close the poll or checklist `target`.
    PollClose {
        /// DS `messageId` of the poll or checklist.
        target: i64,
        /// ADR-0092 section 4.3 — a channel poll's frozen tally, the encoded
        /// `lakko_channels::ChannelPollTally` (opaque here; decode it at the
        /// FFI, drop it when it does not decode). `None` in a group, and
        /// when the envelope carried none or an out-of-bound one.
        tally: Option<Vec<u8>>,
    },
    /// ADR-0092 section 5 — mark an item of the checklist `target`.
    ChecklistTick {
        /// DS `messageId` of the checklist.
        target: i64,
        /// Which item.
        item: ChecklistItemRef,
        /// Done or not.
        done: bool,
    },
    /// ADR-0092 section 5 — add an item to the checklist `target`; the item's
    /// id is this row's DS `messageId`.
    ChecklistAdd {
        /// DS `messageId` of the checklist.
        target: i64,
        /// The item text.
        text: String,
    },
    /// ADR-0092 section 1 — an edit of the checklist `target` by its author,
    /// replacing it with `checklist` (signature checked by the receiver).
    EditChecklist {
        /// DS `messageId` of the checklist.
        target: i64,
        /// The replacement.
        checklist: SignedChecklist,
    },
    /// ADR-0092 section 1 — an edit of the article `target`, replacing the
    /// whole article.
    EditArticle {
        /// DS `messageId` of the article.
        target: i64,
        /// The replacement.
        article: Article,
        /// The replacement's attachments.
        attachments: Vec<AttachmentRef>,
    },
    /// ADR-0032 amendment of 2026-12-01 — the call behind the call link
    /// `link_id` has ended. Posted by the device that left the call last, or
    /// by the starter's device ending it for everyone, into each chat on that
    /// device where a message carries the link. Never a bubble of its own
    /// unless no invitation card of that link is held: the receiver draws
    /// the matching cards as ended at this row's DS time (the earliest such
    /// row wins), and otherwise one small "Call ended" row. Any member may
    /// post one; the core does not authenticate it beyond the MLS sender.
    CallEnded {
        /// The link's 8-character ledger id ([`is_call_link_id`]).
        link_id: String,
    },
    /// A Lakko service envelope (a plaintext opening with
    /// [`SERVICE_ENVELOPE_PREFIX`]) that the caller did not recognise before
    /// asking this parser: most often a newer version of a profile, group
    /// name, pin or beacon envelope from a client ahead of this one.
    /// **Never rendered.** Before this variant such bytes fell through the
    /// bare-UTF-8 fallback and showed as a bubble of domain text and binary
    /// (seen live 2026-09-29 when a profile v3 reached v2 clients). A chat
    /// message is a JSON envelope and opens with `{`, so no chat message is
    /// ever classified here.
    ServiceEnvelope,
    /// A JSON chat envelope whose `v` is not [`WIRE_VERSION`]: a message
    /// from a client on a newer wire version. Also, with `version ==`
    /// [`WIRE_VERSION`] (ADR-0092): a v1 envelope whose content this build
    /// refuses (two content fields, an ADR-0092 payload that broke a bound
    /// with nothing else to show, an op carrying content, a refused edit
    /// payload). It carries no text for this
    /// build to show; the client renders its own catalog sentence in the
    /// interface language (ADR-0061 section 6). **Never shown as chat
    /// text** — before this variant the core put the English placeholder
    /// `[unsupported vN message]` into a `Chat` body and it reached the
    /// bubble on every client.
    Unsupported {
        /// The envelope's wire version, as sent.
        version: u8,
    },
}

/// The prefix every Lakko service envelope's domain separator opens with
/// (`lakko/profile/v1\0`, `lakko/group-name/v1\0`, `lakko/pin/v1\0`, ...).
pub const SERVICE_ENVELOPE_PREFIX: &[u8] = b"lakko/";

/// Whether `bytes` is a Lakko service envelope rather than a chat message:
/// not a JSON chat envelope and opening with [`SERVICE_ENVELOPE_PREFIX`].
#[must_use]
pub fn is_service_envelope(bytes: &[u8]) -> bool {
    bytes.starts_with(SERVICE_ENVELOPE_PREFIX)
}

impl Envelope {
    /// Classify a parsed v1 envelope into a [`MessageBody`]. Exactly
    /// one op field may be set on a well-formed message; an ambiguous
    /// (more than one set) or malformed (reaction without a valid
    /// emoji) envelope falls back to [`MessageBody::Chat`] — never
    /// trust a half-formed op to mutate another message (fail-safe,
    /// the same posture the rest of the parser takes).
    ///
    /// ADR-0092: at most one content field (`poll`, `checklist`,
    /// `location`, `contact_card`, `article`) with an empty text; a second
    /// one, or one beside an op other than `edit_of`, is
    /// [`MessageBody::Unsupported`]. A content payload or a new op that
    /// breaks a bound is dropped whole: the message shows its text and
    /// attachments when it has any, and is `Unsupported` otherwise.
    #[must_use]
    #[allow(clippy::too_many_lines)]
    fn into_body(self) -> MessageBody {
        // Read before `text` / `attachments` are moved out below; the reply is
        // exclusive with nothing and is simply carried on the Chat exits.
        let reply = self.reply();
        let forward = self.forward();
        let resend = self.resend();
        let channel_invite = self.channel_invite();
        let op_count = u8::from(self.edit_of.is_some())
            + u8::from(self.delete_of.is_some())
            + u8::from(self.react_to.is_some())
            + u8::from(self.typing.is_some())
            + u8::from(self.read_up_to.is_some())
            + u8::from(self.poll_vote_of.is_some())
            + u8::from(self.poll_close_of.is_some())
            + u8::from(self.check_of.is_some())
            + u8::from(self.check_add_of.is_some())
            + u8::from(self.call_ended.is_some());
        let content_count = u8::from(self.poll.is_some())
            + u8::from(self.checklist.is_some())
            + u8::from(self.location.is_some())
            + u8::from(self.contact_card.is_some())
            + u8::from(self.article.is_some());
        let unsupported = MessageBody::Unsupported {
            version: WIRE_VERSION,
        };
        if op_count == 1 && content_count > 0 && self.edit_of.is_none() {
            return unsupported;
        }
        if op_count == 0 && content_count > 1 {
            return unsupported;
        }
        if op_count == 1 {
            if let Some(target) = self.edit_of {
                return match content_count {
                    0 => MessageBody::Edit {
                        target,
                        text: self.text,
                    },
                    1 if self.text.is_empty() => {
                        if let Some(v) = self.checklist {
                            if !self.attachments.is_empty() {
                                return unsupported;
                            }
                            signed_checklist_from_json(v).map_or(unsupported, |checklist| {
                                MessageBody::EditChecklist { target, checklist }
                            })
                        } else if let Some(v) = self.article {
                            article_from_json(v, &self.attachments).map_or(unsupported, |article| {
                                MessageBody::EditArticle {
                                    target,
                                    article,
                                    attachments: self.attachments,
                                }
                            })
                        } else {
                            // An edit of a poll, location or contact card is
                            // refused (UX section 7.3).
                            unsupported
                        }
                    },
                    _ => unsupported,
                };
            }
            if let Some(target) = self.delete_of {
                return MessageBody::Delete { target };
            }
            if let Some(is_typing) = self.typing {
                return MessageBody::Typing { is_typing };
            }
            if let Some(up_to) = self.read_up_to {
                return MessageBody::ReadReceipt { up_to };
            }
            let fallback_empty = self.text.is_empty() && self.attachments.is_empty();
            let new_op = if let Some(v) = self.poll_vote_of {
                Some(poll_vote_from_json(&v, self.choices.as_ref()))
            } else if let Some(v) = self.poll_close_of {
                let tally = self
                    .tally
                    .as_ref()
                    .and_then(serde_json::Value::as_str)
                    .and_then(|t| decode_bounded_b64(t, poll::MAX_POLL_CLOSE_TALLY_BYTES));
                Some(
                    v.as_i64()
                        .map(|target| MessageBody::PollClose { target, tally }),
                )
            } else if let Some(v) = self.check_of {
                Some(checklist_tick_from_json(
                    &v,
                    self.item.as_ref(),
                    self.item_added.as_ref(),
                    self.done.as_ref(),
                ))
            } else if let Some(v) = self.check_add_of {
                Some(checklist_add_from_json(&v, self.item_text.as_ref()))
            } else {
                self.call_ended.as_ref().map(call_ended_from_json)
            };
            match new_op {
                Some(Some(body)) => return body,
                Some(None) if fallback_empty => return unsupported,
                Some(None) => {
                    return MessageBody::Chat {
                        text: self.text,
                        attachments: self.attachments,
                        reply,
                        forward,
                        resend,
                        channel_invite,
                    }
                },
                None => {},
            }
            if let Some(target) = self.react_to {
                if let (Some(emoji), Some(action)) = (self.emoji, self.react_op) {
                    if is_reaction_emoji(&emoji) {
                        let target_author =
                            self.react_author.as_deref().and_then(decode_react_author);
                        return MessageBody::Reaction {
                            target,
                            emoji,
                            action,
                            target_author,
                        };
                    }
                }
                // react_to set without a valid emoji or op → degrade.
                return MessageBody::Chat {
                    text: self.text,
                    attachments: self.attachments,
                    reply,
                    forward,
                    resend,
                    channel_invite,
                };
            }
        }
        if op_count == 0 && content_count == 1 {
            let classified = if !self.text.is_empty() {
                None
            } else if let Some(v) = self.article {
                article_from_json(v, &self.attachments)
                    .ok()
                    .map(|article| MessageBody::Article {
                        article,
                        attachments: self.attachments.clone(),
                        reply: reply.clone(),
                        forward: forward.clone(),
                    })
            } else if !self.attachments.is_empty() {
                None
            } else if let Some(v) = self.poll {
                signed_poll_from_json(v).ok().map(|poll| MessageBody::Poll {
                    poll,
                    reply: reply.clone(),
                    forward: forward.clone(),
                })
            } else if let Some(v) = self.checklist {
                signed_checklist_from_json(v)
                    .ok()
                    .map(|checklist| MessageBody::Checklist {
                        checklist,
                        reply: reply.clone(),
                        forward: forward.clone(),
                    })
            } else if let Some(v) = self.location {
                Location::from_json(v)
                    .ok()
                    .map(|location| MessageBody::Location {
                        location,
                        reply: reply.clone(),
                        forward: forward.clone(),
                    })
            } else if let Some(v) = self.contact_card {
                ContactCard::from_json(v)
                    .ok()
                    .map(|card| MessageBody::ContactCard {
                        card,
                        reply: reply.clone(),
                        forward: forward.clone(),
                    })
            } else {
                None
            };
            if let Some(body) = classified {
                return body;
            }
            if self.text.is_empty() && self.attachments.is_empty() {
                return unsupported;
            }
        }
        MessageBody::Chat {
            text: self.text,
            attachments: self.attachments,
            reply,
            forward,
            resend,
            channel_invite,
        }
    }
}

// ---- ADR-0092 content and op decoding from the envelope's JSON ----

/// The JSON shape of a signed binary body (poll, checklist).
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct SignedBodyWire {
    body: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    author_sig: Option<String>,
}

/// Standard base64 of at most `max` bytes, with the encoded length checked
/// before decoding.
fn decode_bounded_b64(encoded: &str, max: usize) -> Option<Vec<u8>> {
    if encoded.is_empty() || encoded.len() > max.div_ceil(3) * 4 {
        return None;
    }
    B64.decode(encoded).ok().filter(|b| b.len() <= max)
}

fn signed_body_from_json(
    value: serde_json::Value,
    max: usize,
) -> Result<(Vec<u8>, Option<[u8; content::AUTHOR_SIG_LEN]>), ContentError> {
    let malformed = ContentError::Malformed { what: "signedBody" };
    let wire: SignedBodyWire = serde_json::from_value(value).map_err(|_| malformed)?;
    let body = decode_bounded_b64(&wire.body, max).ok_or(malformed)?;
    let sig = match wire.author_sig {
        None => None,
        Some(s) => Some(
            decode_bounded_b64(&s, content::AUTHOR_SIG_LEN)
                .and_then(|b| b.try_into().ok())
                .ok_or(malformed)?,
        ),
    };
    Ok((body, sig))
}

fn signed_body_to_json(
    body: &[u8],
    sig: Option<&[u8; content::AUTHOR_SIG_LEN]>,
) -> Result<serde_json::Value, ContentError> {
    serde_json::to_value(SignedBodyWire {
        body: B64.encode(body),
        author_sig: sig.map(|s| B64.encode(s)),
    })
    .map_err(|_| ContentError::Malformed { what: "signedBody" })
}

fn signed_poll_from_json(value: serde_json::Value) -> Result<SignedPoll, ContentError> {
    let (bytes, author_sig) = signed_body_from_json(value, poll::MAX_POLL_BODY_LEN)?;
    Ok(SignedPoll {
        body: poll::PollBody::decode(&bytes)?,
        author_sig,
    })
}

fn signed_checklist_from_json(value: serde_json::Value) -> Result<SignedChecklist, ContentError> {
    let (bytes, author_sig) = signed_body_from_json(value, checklist::MAX_CHECKLIST_BODY_LEN)?;
    Ok(SignedChecklist {
        body: checklist::ChecklistBody::decode(&bytes)?,
        author_sig,
    })
}

fn article_from_json(
    value: serde_json::Value,
    attachments: &[AttachmentRef],
) -> Result<Article, ContentError> {
    let malformed = ContentError::Malformed { what: "article" };
    let encoded = value.as_str().ok_or(malformed)?;
    let bytes = decode_bounded_b64(encoded, article::MAX_ARTICLE_BYTES).ok_or(malformed)?;
    let article = Article::decode(&bytes)?;
    article.check_images(attachments)?;
    Ok(article)
}

fn poll_vote_from_json(
    target: &serde_json::Value,
    choices: Option<&serde_json::Value>,
) -> Option<MessageBody> {
    let target = target.as_i64()?;
    let raw = choices?.as_array()?;
    if raw.len() > poll::MAX_POLL_OPTIONS {
        return None;
    }
    let choices = raw
        .iter()
        .map(|c| c.as_u64().and_then(|c| u8::try_from(c).ok()))
        .collect::<Option<Vec<u8>>>()?;
    poll::choices_shape_valid(&choices).then_some(MessageBody::PollVote { target, choices })
}

fn checklist_tick_from_json(
    target: &serde_json::Value,
    item: Option<&serde_json::Value>,
    item_added: Option<&serde_json::Value>,
    done: Option<&serde_json::Value>,
) -> Option<MessageBody> {
    let target = target.as_i64()?;
    let raw = item?.as_i64()?;
    let added = match item_added {
        None => false,
        Some(v) => v.as_bool()?,
    };
    let item = if added {
        ChecklistItemRef::Added(raw)
    } else {
        ChecklistItemRef::Author(u32::try_from(raw).ok()?)
    };
    let done = done?.as_bool()?;
    Some(MessageBody::ChecklistTick { target, item, done })
}

fn checklist_add_from_json(
    target: &serde_json::Value,
    text: Option<&serde_json::Value>,
) -> Option<MessageBody> {
    let target = target.as_i64()?;
    let text = text?.as_str()?;
    content::check_display_text(text, 1, checklist::MAX_CHECKLIST_ITEM_BYTES, "item").ok()?;
    Some(MessageBody::ChecklistAdd {
        target,
        text: text.to_owned(),
    })
}

/// The `call_ended` op: a JSON string that is a call link id, else refused
/// (the envelope then shows its text and attachments if it has any, and is
/// [`MessageBody::Unsupported`] otherwise).
fn call_ended_from_json(v: &serde_json::Value) -> Option<MessageBody> {
    let id = v.as_str()?;
    is_call_link_id(id).then(|| MessageBody::CallEnded {
        link_id: id.to_owned(),
    })
}

/// One ADR-0092 content payload, for [`compose_content`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Content {
    /// A poll.
    Poll(SignedPoll),
    /// A checklist.
    Checklist(SignedChecklist),
    /// A location.
    Location(Location),
    /// A contact card.
    ContactCard(ContactCard),
    /// An article; its image blocks point at the attachments passed beside it.
    Article(Article),
}

/// Encode an ADR-0092 content message: one content payload with empty text,
/// optionally a reply and a forward attribution (under the rules of
/// [`compose_chat`]). Only an article carries attachments, and every image
/// block must point at an image attachment. Refuses exactly what a receiver
/// refuses.
///
/// # Errors
///
/// [`AttachmentError::Content`] for a payload that breaks a bound, or
/// attachments beside a payload that takes none; [`AttachmentError::WireFormat`]
/// if serialisation fails.
pub fn compose_content(
    content: &Content,
    attachments: Vec<AttachmentRef>,
    reply: Option<&Reply>,
    forward: Option<&Forward>,
) -> Result<Vec<u8>, AttachmentError> {
    let attachments = sanitized_attachments(attachments);
    if !matches!(content, Content::Article(_)) && !attachments.is_empty() {
        return Err(AttachmentError::Content(ContentError::Malformed {
            what: "attachments",
        }));
    }
    let mut envelope = Envelope::base();
    if let Content::Article(a) = content {
        a.check_images(&attachments)?;
    }
    let value = Some(content_field_value(content)?);
    match content {
        Content::Poll(_) => envelope.poll = value,
        Content::Checklist(_) => envelope.checklist = value,
        Content::Location(_) => envelope.location = value,
        Content::ContactCard(_) => envelope.contact_card = value,
        Content::Article(_) => envelope.article = value,
    }
    let origin = forward.and_then(|f| f.origin.as_ref()).filter(|o| {
        !o.group_id_b64.is_empty() && o.group_id_b64.len() <= MAX_FORWARD_ORIGIN_GROUP_BYTES
    });
    envelope.attachments = attachments;
    envelope.reply_to = reply.map(|r| r.target);
    envelope.reply_author =
        reply.and_then(|r| truncated_snapshot(r.author.as_deref(), MAX_REPLY_AUTHOR_BYTES));
    envelope.reply_excerpt =
        reply.and_then(|r| truncated_snapshot(r.excerpt.as_deref(), MAX_REPLY_EXCERPT_BYTES));
    envelope.forwarded_from =
        forward.and_then(|f| truncated_snapshot(f.author.as_deref(), MAX_FORWARDED_FROM_BYTES));
    envelope.forward_origin_group = origin.map(|o| o.group_id_b64.clone());
    envelope.forward_origin_message = origin.map(|o| o.message_id);
    serde_json::to_vec(&envelope)
        .map_err(|e| AttachmentError::WireFormat(format!("compose_content: {e}")))
}

/// The JSON value of the envelope field that carries `content` (not the
/// article's image check, which needs the attachments).
pub(crate) fn content_field_value(content: &Content) -> Result<serde_json::Value, ContentError> {
    match content {
        Content::Poll(p) => signed_body_to_json(&p.body.encode()?, p.author_sig.as_ref()),
        Content::Checklist(c) => signed_body_to_json(&c.body.encode()?, c.author_sig.as_ref()),
        Content::Location(l) => {
            l.validate()?;
            serde_json::to_value(l).map_err(|_| ContentError::Malformed { what: "location" })
        },
        Content::ContactCard(c) => c.to_json(),
        Content::Article(a) => Ok(serde_json::Value::String(B64.encode(a.encode()?))),
    }
}

/// Decode the JSON value of a content field of kind `kind`
/// (`content_state::CONTENT_KIND_*`) with the envelope's own decoders.
pub(crate) fn content_from_field_value(
    kind: u8,
    value: serde_json::Value,
    attachments: &[AttachmentRef],
) -> Result<Content, ContentError> {
    match kind {
        content_state::CONTENT_KIND_POLL => signed_poll_from_json(value).map(Content::Poll),
        content_state::CONTENT_KIND_CHECKLIST => {
            signed_checklist_from_json(value).map(Content::Checklist)
        },
        content_state::CONTENT_KIND_LOCATION => Location::from_json(value).map(Content::Location),
        content_state::CONTENT_KIND_CONTACT_CARD => {
            ContactCard::from_json(value).map(Content::ContactCard)
        },
        content_state::CONTENT_KIND_ARTICLE => {
            article_from_json(value, attachments).map(Content::Article)
        },
        _ => Err(ContentError::Malformed {
            what: "contentKind",
        }),
    }
}

impl MessageBody {
    /// The ADR-0092 content this body carries, for a content message (not
    /// an edit or an op).
    #[must_use]
    pub fn content(&self) -> Option<Content> {
        match self {
            Self::Poll { poll, .. } => Some(Content::Poll(poll.clone())),
            Self::Checklist { checklist, .. } => Some(Content::Checklist(checklist.clone())),
            Self::Location { location, .. } => Some(Content::Location(location.clone())),
            Self::ContactCard { card, .. } => Some(Content::ContactCard(card.clone())),
            Self::Article { article, .. } => Some(Content::Article(article.clone())),
            _ => None,
        }
    }
}

fn compose_op(envelope: &Envelope, what: &str) -> Result<Vec<u8>, AttachmentError> {
    serde_json::to_vec(envelope).map_err(|e| AttachmentError::WireFormat(format!("{what}: {e}")))
}

/// Encode a non-anonymous VOTE (ADR-0092 section 3.2) on the poll `target`:
/// option indices strictly ascending, empty to retract.
///
/// # Errors
///
/// [`AttachmentError::Content`] when `choices` breaks
/// [`poll::choices_shape_valid`].
pub fn compose_poll_vote(target: i64, choices: &[u8]) -> Result<Vec<u8>, AttachmentError> {
    if !poll::choices_shape_valid(choices) {
        return Err(AttachmentError::Content(ContentError::OutOfRange {
            field: "choices",
        }));
    }
    let envelope = Envelope {
        poll_vote_of: Some(target.into()),
        choices: Some(
            choices
                .iter()
                .map(|&c| serde_json::Value::from(c))
                .collect(),
        ),
        ..Envelope::base()
    };
    compose_op(&envelope, "compose_poll_vote")
}

/// Encode a CLOSE (ADR-0092 section 3.5) of the poll or checklist `target`;
/// a channel poll's close carries its frozen tally (section 4.3), the encoded
/// `lakko_channels::ChannelPollTally`, opaque here.
///
/// # Errors
///
/// [`AttachmentError::Content`] `tally.outOfRange` for an empty tally or one
/// longer than [`poll::MAX_POLL_CLOSE_TALLY_BYTES`];
/// [`AttachmentError::WireFormat`] if serialisation fails.
pub fn compose_poll_close(target: i64, tally: Option<&[u8]>) -> Result<Vec<u8>, AttachmentError> {
    if let Some(t) = tally {
        if t.is_empty() || t.len() > poll::MAX_POLL_CLOSE_TALLY_BYTES {
            return Err(AttachmentError::Content(ContentError::OutOfRange {
                field: "tally",
            }));
        }
    }
    let envelope = Envelope {
        poll_close_of: Some(target.into()),
        tally: tally.map(|t| serde_json::Value::String(B64.encode(t))),
        ..Envelope::base()
    };
    compose_op(&envelope, "compose_poll_close")
}

/// Encode a TICK (ADR-0092 section 5) of `item` in the checklist `target`.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if serialisation fails.
pub fn compose_checklist_tick(
    target: i64,
    item: ChecklistItemRef,
    done: bool,
) -> Result<Vec<u8>, AttachmentError> {
    let (raw, added) = match item {
        ChecklistItemRef::Author(id) => (i64::from(id), None),
        ChecklistItemRef::Added(m) => (m, Some(serde_json::Value::Bool(true))),
    };
    let envelope = Envelope {
        check_of: Some(target.into()),
        item: Some(raw.into()),
        item_added: added,
        done: Some(done.into()),
        ..Envelope::base()
    };
    compose_op(&envelope, "compose_checklist_tick")
}

/// Encode an ADD-ITEM (ADR-0092 section 5) to the checklist `target`.
///
/// # Errors
///
/// [`AttachmentError::Content`] when `text` breaks the item rule.
pub fn compose_checklist_add(target: i64, text: &str) -> Result<Vec<u8>, AttachmentError> {
    content::check_display_text(text, 1, checklist::MAX_CHECKLIST_ITEM_BYTES, "item")?;
    let envelope = Envelope {
        check_add_of: Some(target.into()),
        item_text: Some(text.into()),
        ..Envelope::base()
    };
    compose_op(&envelope, "compose_checklist_add")
}

/// Encode an EDIT of the checklist `target` replacing it with `checklist`.
///
/// # Errors
///
/// What [`checklist::ChecklistBody::encode`] refuses.
pub fn compose_checklist_edit(
    target: i64,
    checklist: &SignedChecklist,
) -> Result<Vec<u8>, AttachmentError> {
    let envelope = Envelope {
        edit_of: Some(target),
        checklist: Some(signed_body_to_json(
            &checklist.body.encode()?,
            checklist.author_sig.as_ref(),
        )?),
        ..Envelope::base()
    };
    compose_op(&envelope, "compose_checklist_edit")
}

/// Encode an EDIT of the article `target` replacing the whole article.
///
/// # Errors
///
/// What [`Article::encode`] or [`Article::check_images`] refuses.
pub fn compose_article_edit(
    target: i64,
    article: &Article,
    attachments: Vec<AttachmentRef>,
) -> Result<Vec<u8>, AttachmentError> {
    let attachments = sanitized_attachments(attachments);
    article.check_images(&attachments)?;
    let envelope = Envelope {
        edit_of: Some(target),
        article: Some(serde_json::Value::String(B64.encode(article.encode()?))),
        attachments,
        ..Envelope::base()
    };
    compose_op(&envelope, "compose_article_edit")
}

/// Encode `(text, attachments)` as the canonical JSON envelope. The
/// returned bytes are what the caller hands to
/// `Group.createApplicationMessage(identity, bytes)`.
///
/// The envelope is JSON for cross-platform parity (every client
/// already has a JSON codec on hand). Binary framing would save a
/// few bytes per message but at the cost of duplicate
/// serialisation logic in three platform-side languages — the
/// readability win matters more in Phase 1 alpha.
///
/// ADR-0047 media metadata on each ref passes through the same bounds a
/// receiver applies: a field that fails its bound is dropped here, so the
/// wire never carries a value every receiver would discard and the
/// sender's `compose → parse` view matches everyone else's.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if `serde_json::to_vec` fails
/// (essentially impossible for valid inputs).
pub fn compose(text: &str, attachments: Vec<AttachmentRef>) -> Result<Vec<u8>, AttachmentError> {
    compose_chat(text, attachments, None, None, None)
}

/// Encode a REPLY (ADR-0052): an ordinary `(text, attachments)` message that
/// also points at `reply.target`, carrying the quoted author's name and an
/// excerpt of the quoted message's OWN text as snapshots. Both snapshots are
/// trimmed and truncated on a character boundary to their bounds rather than
/// refused - a reply to a long message must still be possible - and an empty
/// one is simply not carried. The caller passes the target's text, never its
/// quote: that is what keeps a quote one level deep.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if serialisation fails.
pub fn compose_reply(
    text: &str,
    attachments: Vec<AttachmentRef>,
    reply: &Reply,
) -> Result<Vec<u8>, AttachmentError> {
    compose_chat(text, attachments, Some(reply), None, None)
}

/// Encode a FORWARDED message (ADR-0052): the copied text and the
/// re-encrypted attachments, with the original author's name as a snapshot
/// and, when the forwarder holds the original, its location. The name is
/// trimmed and truncated on a character boundary to its bound; an empty one
/// is not carried. The origin is carried only when its group id is within
/// bound - a forward that cannot name its origin is still a forward.
///
/// A forward of a forward passes the ORIGINAL author's name and origin, so a
/// chain does not rewrite its own history; that is the caller's rule and the
/// crate cannot check it.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if serialisation fails.
pub fn compose_forward(
    text: &str,
    attachments: Vec<AttachmentRef>,
    forward: &Forward,
) -> Result<Vec<u8>, AttachmentError> {
    compose_chat(text, attachments, None, Some(forward), None)
}

/// Encode a chat message with every optional part it may carry beside its
/// text and attachments: a reply (ADR-0052), a forward attribution
/// (ADR-0052) and a re-send marker (ADR-0073). [`compose`],
/// [`compose_reply`] and [`compose_forward`] are this function with one part
/// set; a message RE-SENT into a successor conversation uses it directly so
/// it keeps the original's attachments, quote and forward attribution while
/// also carrying the marker.
///
/// Each part follows its own rule: reply snapshots and the forwarded-from
/// name are trimmed and truncated on a character boundary, a forward origin
/// or a re-send marker whose group id is empty or over its bound is not
/// carried. ADR-0047 media metadata on each ref passes through the bounds a
/// receiver applies.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if serialisation fails (essentially
/// impossible for valid inputs).
pub fn compose_chat(
    text: &str,
    attachments: Vec<AttachmentRef>,
    reply: Option<&Reply>,
    forward: Option<&Forward>,
    resend: Option<&ResendOrigin>,
) -> Result<Vec<u8>, AttachmentError> {
    let origin = forward.and_then(|f| f.origin.as_ref()).filter(|o| {
        !o.group_id_b64.is_empty() && o.group_id_b64.len() <= MAX_FORWARD_ORIGIN_GROUP_BYTES
    });
    let resend = resend.filter(|r| {
        !r.group_id_b64.is_empty() && r.group_id_b64.len() <= MAX_RESEND_ORIGIN_GROUP_BYTES
    });
    let envelope = Envelope {
        text: text.to_string(),
        attachments: sanitized_attachments(attachments),
        reply_to: reply.map(|r| r.target),
        reply_author: reply
            .and_then(|r| truncated_snapshot(r.author.as_deref(), MAX_REPLY_AUTHOR_BYTES)),
        reply_excerpt: reply
            .and_then(|r| truncated_snapshot(r.excerpt.as_deref(), MAX_REPLY_EXCERPT_BYTES)),
        forwarded_from: forward
            .and_then(|f| truncated_snapshot(f.author.as_deref(), MAX_FORWARDED_FROM_BYTES)),
        forward_origin_group: origin.map(|o| o.group_id_b64.clone()),
        forward_origin_message: origin.map(|o| o.message_id),
        resend_origin_group: resend.map(|r| r.group_id_b64.clone()),
        resend_origin_message: resend.map(|r| r.message_id),
        ..Envelope::base()
    };
    serde_json::to_vec(&envelope).map_err(|e| AttachmentError::WireFormat(format!("compose: {e}")))
}

/// Encode a CHANNEL INVITATION (ADR-0087 section 14): an ordinary message
/// whose `card` is a `ChannelInviteCard` the receiver renders with
/// `Subscribe`. `text` may be empty.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] when `card` is empty or longer than
/// [`MAX_CHANNEL_INVITE_BYTES`], or if serialisation fails.
pub fn compose_channel_invite(text: &str, card: &[u8]) -> Result<Vec<u8>, AttachmentError> {
    if card.is_empty() || card.len() > MAX_CHANNEL_INVITE_BYTES {
        return Err(AttachmentError::WireFormat(format!(
            "compose_channel_invite: card length {} not in 1..={MAX_CHANNEL_INVITE_BYTES}",
            card.len()
        )));
    }
    let envelope = Envelope {
        text: text.to_string(),
        channel_invite: Some(B64.encode(card)),
        ..Envelope::base()
    };
    serde_json::to_vec(&envelope)
        .map_err(|e| AttachmentError::WireFormat(format!("compose_channel_invite: {e}")))
}

/// Encode an EDIT of the message whose DS `messageId` is `target`,
/// replacing its body with `new_text` (ADR-0023). The receiver
/// applies it only if the editor is the target's original sender
/// (the author-only gate lives in the client; this just frames the
/// wire bytes).
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if serialisation fails.
pub fn compose_edit(target: i64, new_text: &str) -> Result<Vec<u8>, AttachmentError> {
    let envelope = Envelope {
        text: new_text.to_string(),
        edit_of: Some(target),
        ..Envelope::base()
    };
    serde_json::to_vec(&envelope)
        .map_err(|e| AttachmentError::WireFormat(format!("compose_edit: {e}")))
}

/// Encode a DELETE (tombstone) of the message whose DS `messageId`
/// is `target` (ADR-0023).
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if serialisation fails.
pub fn compose_delete(target: i64) -> Result<Vec<u8>, AttachmentError> {
    let envelope = Envelope {
        delete_of: Some(target),
        ..Envelope::base()
    };
    serde_json::to_vec(&envelope)
        .map_err(|e| AttachmentError::WireFormat(format!("compose_delete: {e}")))
}

/// Encode a REACTION op: add `emoji` to, or take it off, the sender's
/// reactions on the message whose DS `messageId` is `target` (ADR-0023, UX
/// `reactions-and-emoji.md` section 17 items 3 and 7). `target_author` is the
/// account key of the target's author when the sender knows it; a receiver's
/// background process uses it to tell a reaction to its own message. The
/// emoji is length-capped at [`MAX_EMOJI_BYTES`]; an over-long value is
/// refused here rather than silently degrading on the receiver.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if `emoji` is empty or exceeds
/// [`MAX_EMOJI_BYTES`], or if serialisation fails.
pub fn compose_reaction(
    target: i64,
    emoji: &str,
    action: ReactionAction,
    target_author: Option<&[u8; REACTION_TARGET_AUTHOR_LEN]>,
) -> Result<Vec<u8>, AttachmentError> {
    if !is_reaction_emoji(emoji) {
        return Err(AttachmentError::WireFormat(format!(
            "compose_reaction: emoji length {} not in 1..={MAX_EMOJI_BYTES}",
            emoji.len()
        )));
    }
    let envelope = Envelope {
        react_to: Some(target),
        emoji: Some(emoji.to_string()),
        react_op: Some(action),
        react_author: target_author.map(|k| B64.encode(k)),
        ..Envelope::base()
    };
    serde_json::to_vec(&envelope)
        .map_err(|e| AttachmentError::WireFormat(format!("compose_reaction: {e}")))
}

/// Encode an ephemeral TYPING signal (ADR-0024): `true` = started,
/// `false` = stopped. The receiver shows it transiently and never
/// persists it; the sender throttles + auto-stops it client-side.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if serialisation fails.
pub fn compose_typing(is_typing: bool) -> Result<Vec<u8>, AttachmentError> {
    let envelope = Envelope {
        typing: Some(is_typing),
        ..Envelope::base()
    };
    serde_json::to_vec(&envelope)
        .map_err(|e| AttachmentError::WireFormat(format!("compose_typing: {e}")))
}

/// Encode a READ RECEIPT (ADR-0024): the sender has read up to (and
/// including) the message whose DS `messageId` is `up_to`. The
/// receiver tracks it as a monotone per-sender watermark.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if serialisation fails.
pub fn compose_read_receipt(up_to: i64) -> Result<Vec<u8>, AttachmentError> {
    let envelope = Envelope {
        read_up_to: Some(up_to),
        ..Envelope::base()
    };
    serde_json::to_vec(&envelope)
        .map_err(|e| AttachmentError::WireFormat(format!("compose_read_receipt: {e}")))
}

/// Encode a CALL ENDED op (ADR-0032 amendment of 2026-12-01): the call
/// behind the call link whose 8-character ledger id is `link_id` has ended.
/// The wire is `{"v":1,"call_ended":"<id>"}`: no text, no attachments, and
/// never the link's secret.
///
/// # Errors
///
/// [`AttachmentError::WireFormat`] if `link_id` is not a call link id
/// ([`is_call_link_id`]), or if serialisation fails.
pub fn compose_call_ended(link_id: &str) -> Result<Vec<u8>, AttachmentError> {
    if !is_call_link_id(link_id) {
        return Err(AttachmentError::WireFormat(format!(
            "compose_call_ended: link id is not {CALL_LINK_ID_LEN} base64url characters"
        )));
    }
    let envelope = Envelope {
        call_ended: Some(serde_json::Value::String(link_id.to_owned())),
        ..Envelope::base()
    };
    serde_json::to_vec(&envelope)
        .map_err(|e| AttachmentError::WireFormat(format!("compose_call_ended: {e}")))
}

/// Decode an MLS Application message body. Returns a tuple of the
/// extracted `(text, attachments)`.
///
/// **Legacy fallback**: if `bytes` is not valid JSON, treat it as
/// bare UTF-8 text with no attachments. This keeps the receiver
/// compatible with pre-1.19 chat messages (which are raw UTF-8) +
/// with simple test harnesses that don't bother to wrap.
///
/// If the JSON parses but the `v` field is not [`WIRE_VERSION`],
/// returns the placeholder `("[unsupported v$N message]", [])`. This
/// legacy entry point keeps that English placeholder because the
/// `parse_envelope` FFI functions still call it; a renderer should use
/// [`parse_body`], which classifies the case as
/// [`MessageBody::Unsupported`] and carries no core prose (ADR-0061).
/// Future versions land via new `WIRE_VERSION` values; v1 clients
/// surface the placeholder rather than mis-rendering.
#[must_use]
pub fn parse(bytes: &[u8]) -> (String, Vec<AttachmentRef>) {
    match serde_json::from_slice::<Envelope>(bytes) {
        Ok(env) if env.v == WIRE_VERSION => (env.text, env.attachments),
        Ok(env) => (format!("[unsupported v{} message]", env.v), Vec::new()),
        Err(_) => (
            // Bare-UTF-8 fallback. Lossy on malformed bytes —
            // surfaces as `\u{FFFD}` replacement chars — but
            // matches the "graceful fallback" policy the rest of
            // the chat receive path already takes (cf.
            // `ChatClient.pollMessages` UTF-8 lossy decode).
            String::from_utf8_lossy(bytes).into_owned(),
            Vec::new(),
        ),
    }
}

/// Decode an MLS Application message body into a classified
/// [`MessageBody`] (ADR-0023). This is the richer sibling of
/// [`parse`]: it surfaces whether the message is a plain chat or an
/// edit / delete / reaction op so the receiver can route it.
///
/// Fail-safe like [`parse`]: a non-JSON body becomes a bare-UTF-8
/// [`MessageBody::Chat`], except a Lakko service envelope, which becomes
/// [`MessageBody::ServiceEnvelope`] and is never rendered; a wrong-`v`
/// envelope becomes [`MessageBody::Unsupported`] (no core text — the client
/// renders its own); an ambiguous or malformed op (more than one op field, or a
/// reaction without a valid emoji) degrades to chat. The caller's
/// author-only gate (ADR-0023) decides whether to apply an op — this
/// function only frames it.
#[must_use]
pub fn parse_body(bytes: &[u8]) -> MessageBody {
    match serde_json::from_slice::<Envelope>(bytes) {
        Ok(env) if env.v == WIRE_VERSION => env.into_body(),
        // A newer wire version: the client renders its own sentence.
        Ok(env) => MessageBody::Unsupported { version: env.v },
        // A service envelope nobody recognised is dropped, never shown.
        Err(_) if is_service_envelope(bytes) => MessageBody::ServiceEnvelope,
        Err(_) => MessageBody::Chat {
            text: String::from_utf8_lossy(bytes).into_owned(),
            attachments: Vec::new(),
            reply: None,
            forward: None,
            resend: None,
            channel_invite: None,
        },
    }
}

// ============================================================================
// Errors
// ============================================================================

/// Error vocabulary for attachment operations. Boundary-friendly —
/// every variant carries enough context for the caller to surface a
/// useful message to the UI.
#[derive(Debug, thiserror::Error)]
pub enum AttachmentError {
    /// Plaintext exceeds [`MAX_ATTACHMENT_BYTES`].
    #[error("attachment too large: got {got} bytes, max {max}")]
    TooLarge {
        /// Length the caller passed.
        got: usize,
        /// Hard ceiling (`MAX_ATTACHMENT_BYTES`).
        max: usize,
    },
    /// Generic AEAD failure — seal/open returned an error. Almost
    /// always means a wrong key / nonce / tampered ciphertext for
    /// the open path; for seal it's a library bug.
    #[error("attachment AEAD failure")]
    Crypto,
    /// Wire-format issue — bad base64, wrong-length byte field, JSON
    /// parse failure on a buffer we expected to be JSON. The inner
    /// message is for logs only.
    #[error("attachment wire format: {0}")]
    WireFormat(String),
    /// ADR-0092 — a content payload or op refused by its codec.
    #[error("attachment content: {0}")]
    Content(#[from] ContentError),
}

/// Fuzz-only entry point. Marked `#[doc(hidden)]` — the sole harness
/// surface for `crates/lakko-attachments/fuzz/`, **not** part of the
/// supported public API.
#[doc(hidden)]
pub mod fuzz_api {
    /// The attested-message receive path on arbitrary bytes: never panics,
    /// and nothing the fuzzer did not sign under the fixed key verifies.
    pub fn attested_open(bytes: &[u8]) {
        let key = lakko_crypto::signing::SigningKey::from_seed(&[0x33; 32])
            .verifying_key()
            .to_bytes();
        let (_, att) = crate::attested::parse_attested_body(bytes, b"fuzz-group", &key);
        assert_ne!(att, crate::attested::Attestation::Verified);
        let _ = crate::attested::split(bytes);
    }

    use super::{
        compose, compose_article_edit, compose_call_ended, compose_channel_invite, compose_chat,
        compose_checklist_add, compose_checklist_edit, compose_checklist_tick, compose_content,
        compose_forward, compose_poll_close, compose_poll_vote, compose_reaction, compose_reply,
        is_call_link_id, is_reaction_emoji, parse, parse_body, Article, AttachmentRef, Content,
        MediaKind, MessageBody, MAX_CHANNEL_INVITE_BYTES, MAX_FORWARDED_FROM_BYTES,
        MAX_FORWARD_ORIGIN_GROUP_BYTES, MAX_MEDIA_DIMENSION, MAX_REPLY_AUTHOR_BYTES,
        MAX_REPLY_EXCERPT_BYTES, MAX_RESEND_ORIGIN_GROUP_BYTES, MAX_THUMB_BYTES,
        MAX_VIDEO_NOTE_DURATION_MS, MAX_VOICE_DURATION_MS, MAX_WAVEFORM_BYTES,
    };

    /// ADR-0052 property oracle over attacker-controlled bytes.
    ///
    /// Any reply that survives [`parse_body`] carries snapshots that are
    /// non-empty and within their bounds, and the bound is idempotent:
    /// re-composing the parsed chat as a reply and parsing again yields the
    /// same reply. An envelope that is not a reply, or not a chat, passes
    /// trivially - the oracle is about what the parser lets through.
    #[must_use]
    pub fn reply_within_bounds(bytes: &[u8]) -> bool {
        let MessageBody::Chat {
            text,
            attachments,
            reply: Some(reply),
            ..
        } = parse_body(bytes)
        else {
            return true;
        };
        let ok = |v: &Option<String>, max: usize| {
            v.as_ref().map_or(true, |s| !s.is_empty() && s.len() <= max)
        };
        if !ok(&reply.author, MAX_REPLY_AUTHOR_BYTES)
            || !ok(&reply.excerpt, MAX_REPLY_EXCERPT_BYTES)
        {
            return false;
        }
        let Ok(recomposed) = compose_reply(&text, attachments, &reply) else {
            return false;
        };
        matches!(parse_body(&recomposed), MessageBody::Chat { reply: Some(again), .. } if again == reply)
    }

    /// ADR-0052 property oracle for a forward over attacker-controlled bytes:
    /// the author name that survives [`parse_body`] is non-empty and within
    /// its bound, an origin is either whole (group id within bound AND a
    /// message id) or absent, and the bound is idempotent: re-composing the
    /// parsed chat as a forward and parsing again yields the same forward.
    #[must_use]
    pub fn forward_within_bounds(bytes: &[u8]) -> bool {
        let MessageBody::Chat {
            text,
            attachments,
            forward: Some(forward),
            ..
        } = parse_body(bytes)
        else {
            return true;
        };
        if let Some(a) = &forward.author {
            if a.is_empty() || a.len() > MAX_FORWARDED_FROM_BYTES {
                return false;
            }
        }
        if let Some(o) = &forward.origin {
            if o.group_id_b64.is_empty() || o.group_id_b64.len() > MAX_FORWARD_ORIGIN_GROUP_BYTES {
                return false;
            }
        }
        if forward.author.is_none() && forward.origin.is_none() {
            return false;
        }
        let Ok(recomposed) = compose_forward(&text, attachments, &forward) else {
            return false;
        };
        matches!(parse_body(&recomposed), MessageBody::Chat { forward: Some(again), .. } if again == forward)
    }

    /// ADR-0073 property oracle for a re-send marker over attacker-controlled
    /// bytes: a marker that survives [`parse_body`] is whole and its group id
    /// is non-empty and within its bound, and the bound is idempotent:
    /// re-composing the parsed chat with the marker (beside whatever reply
    /// and forward it also carried) and parsing again yields the same marker.
    /// An envelope without a marker, or one that is not a chat, passes
    /// trivially.
    #[must_use]
    pub fn resend_within_bounds(bytes: &[u8]) -> bool {
        let MessageBody::Chat {
            text,
            attachments,
            reply,
            forward,
            resend: Some(resend),
            ..
        } = parse_body(bytes)
        else {
            return true;
        };
        if resend.group_id_b64.is_empty()
            || resend.group_id_b64.len() > MAX_RESEND_ORIGIN_GROUP_BYTES
        {
            return false;
        }
        let Ok(recomposed) = compose_chat(
            &text,
            attachments,
            reply.as_ref(),
            forward.as_ref(),
            Some(&resend),
        ) else {
            return false;
        };
        matches!(parse_body(&recomposed), MessageBody::Chat { resend: Some(again), .. } if again == resend)
    }

    /// ADR-0087 section 14 property oracle over attacker-controlled bytes: a
    /// channel invitation card that survives [`parse_body`] is 1 to
    /// [`MAX_CHANNEL_INVITE_BYTES`] bytes, and composing it again yields the
    /// same card.
    #[must_use]
    pub fn channel_invite_within_bounds(bytes: &[u8]) -> bool {
        let MessageBody::Chat {
            text,
            channel_invite: Some(card),
            ..
        } = parse_body(bytes)
        else {
            return true;
        };
        if card.is_empty() || card.len() > MAX_CHANNEL_INVITE_BYTES {
            return false;
        }
        let Ok(recomposed) = compose_channel_invite(&text, &card) else {
            return false;
        };
        matches!(parse_body(&recomposed), MessageBody::Chat { channel_invite: Some(again), .. } if again == card)
    }

    /// Reaction-op property oracle over attacker-controlled bytes (UX
    /// `reactions-and-emoji.md` section 17 items 3 and 7): a reaction that
    /// survives [`parse_body`] carries an emoji within the wire bound and an
    /// explicit op, and re-composing it then parsing again yields the
    /// identical reaction (the target author survives whole or not at all).
    #[must_use]
    pub fn reaction_within_bounds(bytes: &[u8]) -> bool {
        let MessageBody::Reaction {
            target,
            emoji,
            action,
            target_author,
        } = parse_body(bytes)
        else {
            return true;
        };
        if !is_reaction_emoji(&emoji) {
            return false;
        }
        let Ok(recomposed) = compose_reaction(target, &emoji, action, target_author.as_ref())
        else {
            return false;
        };
        parse_body(&recomposed)
            == MessageBody::Reaction {
                target,
                emoji,
                action,
                target_author,
            }
    }

    /// ADR-0032 (amendment of 2026-12-01) property oracle over
    /// attacker-controlled bytes: a `call_ended` op that survives
    /// [`parse_body`] names a call link id ([`is_call_link_id`]), and
    /// composing it again then parsing yields the same id. Anything else
    /// passes trivially.
    #[must_use]
    pub fn call_ended_within_bounds(bytes: &[u8]) -> bool {
        let MessageBody::CallEnded { link_id } = parse_body(bytes) else {
            return true;
        };
        if !is_call_link_id(&link_id) {
            return false;
        }
        let Ok(recomposed) = compose_call_ended(&link_id) else {
            return false;
        };
        matches!(parse_body(&recomposed), MessageBody::CallEnded { link_id: again } if again == link_id)
    }

    /// ADR-0092 property oracle over attacker-controlled bytes: every new
    /// content kind and op that survives [`parse_body`] is within its bounds
    /// (it re-encodes), and composing it again then parsing yields the same
    /// body. Anything else passes trivially.
    #[must_use]
    pub fn content_within_bounds(bytes: &[u8]) -> bool {
        let body = parse_body(bytes);
        let recomposed = match &body {
            MessageBody::Poll {
                poll,
                reply,
                forward,
            } => compose_content(
                &Content::Poll(poll.clone()),
                Vec::new(),
                reply.as_ref(),
                forward.as_ref(),
            ),
            MessageBody::Checklist {
                checklist,
                reply,
                forward,
            } => compose_content(
                &Content::Checklist(checklist.clone()),
                Vec::new(),
                reply.as_ref(),
                forward.as_ref(),
            ),
            MessageBody::Location {
                location,
                reply,
                forward,
            } => compose_content(
                &Content::Location(location.clone()),
                Vec::new(),
                reply.as_ref(),
                forward.as_ref(),
            ),
            MessageBody::ContactCard {
                card,
                reply,
                forward,
            } => compose_content(
                &Content::ContactCard(card.clone()),
                Vec::new(),
                reply.as_ref(),
                forward.as_ref(),
            ),
            MessageBody::Article {
                article,
                attachments,
                reply,
                forward,
            } => compose_content(
                &Content::Article(article.clone()),
                attachments.clone(),
                reply.as_ref(),
                forward.as_ref(),
            ),
            MessageBody::PollVote { target, choices } => compose_poll_vote(*target, choices),
            MessageBody::PollClose { target, tally } => {
                compose_poll_close(*target, tally.as_deref())
            },
            MessageBody::ChecklistTick { target, item, done } => {
                compose_checklist_tick(*target, *item, *done)
            },
            MessageBody::ChecklistAdd { target, text } => compose_checklist_add(*target, text),
            MessageBody::EditChecklist { target, checklist } => {
                compose_checklist_edit(*target, checklist)
            },
            MessageBody::EditArticle {
                target,
                article,
                attachments,
            } => compose_article_edit(*target, article, attachments.clone()),
            _ => return true,
        };
        let Ok(recomposed) = recomposed else {
            return false;
        };
        parse_body(&recomposed) == body
    }

    /// ADR-0092 bundle oracle over attacker-controlled bytes: the first
    /// byte is a content kind, the rest a payload. A payload that decodes
    /// re-encodes to a payload that decodes to the same content; a state
    /// snapshot (the same bytes read as one) that decodes re-encodes to the
    /// identical bytes. Nothing panics.
    #[must_use]
    pub fn content_bundle_round_trip(bytes: &[u8]) -> bool {
        use super::content_state::ContentState;
        if let Ok(state) = ContentState::decode(bytes) {
            if state.encode().ok().as_deref() != Some(bytes) {
                return false;
            }
        }
        let Some((&kind, payload)) = bytes.split_first() else {
            return true;
        };
        let Ok(content) = Content::from_payload(kind, payload, &[]) else {
            return true;
        };
        content
            .to_payload()
            .ok()
            .and_then(|again| Content::from_payload(kind, &again, &[]).ok())
            .is_some_and(|back| back == content)
    }

    /// ADR-0092 article oracle over attacker-controlled bytes: decoding never
    /// panics, and an article that decodes re-encodes to the identical bytes
    /// and has an excerpt within its bound.
    #[must_use]
    pub fn article_decode_round_trip(bytes: &[u8]) -> bool {
        let Ok(article) = Article::decode(bytes) else {
            return true;
        };
        article.encode().is_ok_and(|again| again == bytes)
            && article.excerpt().chars().count() <= super::article::ARTICLE_EXCERPT_CHARS
            && bytes.len() <= super::article::MAX_ARTICLE_BYTES
    }

    /// ADR-0047 property oracle over attacker-controlled bytes.
    ///
    /// Every media field that survives [`parse`] is within its bound,
    /// and sanitization is idempotent (re-composing the parsed refs and
    /// parsing again yields the same refs). The harness asserts the
    /// return, so a bound that stops being enforced — or a sanitizer
    /// that changes its answer on its own output — becomes a crash.
    #[must_use]
    pub fn media_metadata_within_bounds(bytes: &[u8]) -> bool {
        let (text, refs) = parse(bytes);
        if !refs.iter().all(ref_within_bounds) {
            return false;
        }
        // ADR-0047 section 6: at most the carrier keeps a micro thumbnail.
        let carrier = super::inline_thumb_carrier(refs.iter().map(|r| r.mime.as_deref()));
        if refs
            .iter()
            .enumerate()
            .any(|(i, r)| r.inline_thumb.is_some() && Some(i) != carrier)
        {
            return false;
        }
        let Ok(recomposed) = compose(&text, refs.clone()) else {
            return false;
        };
        parse(&recomposed).1 == refs
    }

    fn ref_within_bounds(r: &AttachmentRef) -> bool {
        const fn dim_ok(px: Option<u32>) -> bool {
            match px {
                None => true,
                Some(p) => p > 0 && p <= MAX_MEDIA_DIMENSION,
            }
        }
        let duration_ok = match (r.duration_ms, r.media_kind()) {
            (None, _) => true,
            (Some(d), Some(MediaKind::Voice)) => d > 0 && d <= MAX_VOICE_DURATION_MS,
            (Some(d), Some(MediaKind::VideoNote)) => d > 0 && d <= MAX_VIDEO_NOTE_DURATION_MS,
            (Some(d), Some(MediaKind::Audio)) => d > 0 && d <= super::MAX_AUDIO_DURATION_MS,
            (Some(_), _) => false,
        };
        let audio = r.media_kind() == Some(MediaKind::Audio);
        let tag_ok = |t: &Option<String>| {
            t.as_ref().map_or(true, |t| {
                audio && !t.is_empty() && t.len() <= super::MAX_AUDIO_TAG_BYTES
            })
        };
        if !tag_ok(&r.title) || !tag_ok(&r.artist) {
            return false;
        }
        let waveform_ok = r.waveform.is_none()
            || r.decode_waveform()
                .is_some_and(|w| !w.is_empty() && w.len() <= MAX_WAVEFORM_BYTES);
        let thumb_ok = r.thumb.as_ref().map_or(true, |t| {
            t.size > 0
                && t.size <= MAX_THUMB_BYTES
                && t.decode_blob_id().is_ok()
                && t.decode_key().is_ok()
                && t.decode_nonce().is_ok()
                && dim_ok(t.width)
                && dim_ok(t.height)
        });
        let inline_thumb_ok = r.inline_thumb.is_none()
            || r.decode_inline_thumb().is_some_and(|t| {
                t.len() <= super::MAX_INLINE_THUMB_BYTES && t.starts_with(&super::JPEG_MAGIC)
            });
        duration_ok
            && waveform_ok
            && dim_ok(r.width)
            && dim_ok(r.height)
            && thumb_ok
            && inline_thumb_ok
    }

    /// Drive the receiver-side message-body decode chain on
    /// attacker-controlled bytes.
    ///
    /// The input is an MLS Application message body, which a malicious
    /// or compromised group member can craft arbitrarily. The harness
    /// runs the full receive path a peer's message reaches: [`parse`]
    /// (the `serde_json::from_slice::<Envelope>` decode → the
    /// schema-version gate → the bare-UTF-8 `from_utf8_lossy` fallback),
    /// then the per-ref base64 decoders ([`super::AttachmentRef::decode_blob_id`]
    /// / `decode_key` / `decode_nonce`, each a base64 decode + a fixed
    /// length check) on every decoded reference. Any panic / overflow /
    /// slice-out-of-bounds here is a vulnerability.
    #[must_use]
    pub fn parse_message_body(bytes: &[u8]) -> bool {
        let (_text, refs) = parse(bytes);
        let _ = super::first_inline_thumb(&refs);
        for r in &refs {
            let _ = r.decode_blob_id();
            let _ = r.decode_key();
            let _ = r.decode_nonce();
            // ADR-0047: the media-metadata readers a client calls on
            // every ref, including the nested thumb's own decoders.
            let _ = (r.media_kind(), r.decode_waveform(), r.inline_media_type());
            let _ = r.decode_inline_thumb();
            if let Some(t) = &r.thumb {
                let _ = (t.decode_blob_id(), t.decode_key(), t.decode_nonce());
                let _ = t.mime.as_deref().map(super::inline_media_type);
            }
        }
        // ADR-0023: also drive the richer classifier on the same
        // attacker-controlled bytes — the edit/delete/reaction op
        // fields + the emoji length cap + the >1-op-field degrade
        // path all sit on this surface. Touch every variant's fields
        // so the fuzzer explores them.
        match parse_body(bytes) {
            MessageBody::Chat {
                text, attachments, ..
            } => {
                let _ = (text.len(), attachments.len());
            },
            MessageBody::Edit { target, text } | MessageBody::ChecklistAdd { target, text } => {
                let _ = (target, text.len());
            },
            MessageBody::Delete { target } => {
                let _ = target;
            },
            MessageBody::PollClose { target, tally } => {
                assert!(tally.as_ref().map_or(true, |t| !t.is_empty()
                    && t.len() <= crate::poll::MAX_POLL_CLOSE_TALLY_BYTES));
                let _ = target;
            },
            MessageBody::Reaction {
                target,
                emoji,
                action,
                target_author,
            } => {
                let _ = (target, emoji.len(), action, target_author);
            },
            MessageBody::Typing { is_typing } => {
                let _ = is_typing;
            },
            MessageBody::ReadReceipt { up_to } => {
                let _ = up_to;
            },
            // Never rendered; a service envelope must never be chat.
            MessageBody::ServiceEnvelope => assert!(super::is_service_envelope(bytes)),
            // A JSON envelope of another wire version, or (ADR-0092) a v1
            // envelope whose content was refused: JSON either way.
            MessageBody::Unsupported { version } => {
                assert!(
                    version != super::WIRE_VERSION
                        || serde_json::from_slice::<super::Envelope>(bytes).is_ok()
                );
            },
            // ADR-0092: touch the content each new kind carries.
            MessageBody::Poll { poll, .. } => {
                let _ = (poll.body.options.len(), poll.author_sig.is_some());
            },
            MessageBody::Checklist { checklist, .. }
            | MessageBody::EditChecklist { checklist, .. } => {
                let _ = checklist.body.items.len();
            },
            MessageBody::Location { location, .. } => {
                let _ = location.name.as_ref().map(String::len);
            },
            MessageBody::ContactCard { card, .. } => {
                let _ = card.username.len();
            },
            MessageBody::Article { article, .. } | MessageBody::EditArticle { article, .. } => {
                let _ = article.excerpt().len();
            },
            MessageBody::PollVote { target, choices } => {
                let _ = (target, choices.len());
            },
            MessageBody::ChecklistTick { target, item, done } => {
                let _ = (target, item, done);
            },
            // ADR-0032 (2026-12-01): only a call link id survives.
            MessageBody::CallEnded { link_id } => assert!(super::is_call_link_id(&link_id)),
        }
        !refs.is_empty()
    }
}

// ============================================================================
// Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;

    /// Live walk 2026-09-29: a profile v3 reached v2 clients and rendered as
    /// a bubble of domain text and binary. An unrecognised Lakko service
    /// envelope is classified as such and never becomes chat.
    #[test]
    fn an_unrecognised_service_envelope_is_never_chat() {
        let mut v3_profile = b"lakko/profile/v1\0".to_vec();
        v3_profile.extend_from_slice(&[0x03, 0xff, 0x00, 0x52, 0x53]);
        assert_eq!(parse_body(&v3_profile), MessageBody::ServiceEnvelope);
        assert_eq!(
            parse_body(b"lakko/something-new/v9\0\x01"),
            MessageBody::ServiceEnvelope
        );
        assert!(is_service_envelope(&v3_profile));
    }

    /// A legacy bare-text message and a JSON chat envelope are unchanged.
    #[test]
    fn plain_text_and_chat_envelopes_stay_chat() {
        match parse_body(b"see lakko/ docs") {
            MessageBody::Chat { text, .. } => assert_eq!(text, "see lakko/ docs"),
            other => panic!("expected chat, got {other:?}"),
        }
        let wire = compose("lakko/ is a prefix", Vec::new()).expect("compose");
        match parse_body(&wire) {
            MessageBody::Chat { text, .. } => assert_eq!(text, "lakko/ is a prefix"),
            other => panic!("expected chat, got {other:?}"),
        }
        assert!(!is_service_envelope(&wire));
    }

    #[test]
    fn round_trip_encrypts_and_decrypts() {
        let plaintext = b"the quick brown fox jumps over the lazy dog";
        let enc = encrypt_attachment(plaintext).unwrap();
        assert_eq!(enc.blob_id, sha256(&enc.ciphertext));
        let decrypted = decrypt_attachment(&enc.ciphertext, &enc.key, &enc.nonce).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn two_encrypts_of_same_plaintext_yield_different_blob_ids() {
        // Fresh random CEK + nonce per call → different ciphertext
        // → different SHA-256. Same plaintext, different blob_id.
        let plaintext = b"identical bytes";
        let a = encrypt_attachment(plaintext).unwrap();
        let b = encrypt_attachment(plaintext).unwrap();
        assert_ne!(a.blob_id, b.blob_id);
        assert_ne!(a.ciphertext, b.ciphertext);
    }

    #[test]
    fn decrypt_rejects_tampered_ciphertext() {
        let enc = encrypt_attachment(b"data").unwrap();
        let mut tampered = enc.ciphertext.clone();
        tampered[0] ^= 0x01;
        let err = decrypt_attachment(&tampered, &enc.key, &enc.nonce).unwrap_err();
        assert!(matches!(err, AttachmentError::Crypto));
    }

    #[test]
    fn encrypt_rejects_oversize_plaintext() {
        // Vec::new() with capacity max+1 — don't actually allocate,
        // just lie about the length via a const-size sample we
        // never pass through AEAD.
        let oversize = vec![0u8; MAX_ATTACHMENT_BYTES + 1];
        let err = encrypt_attachment(&oversize).unwrap_err();
        assert!(matches!(err, AttachmentError::TooLarge { .. }));
    }

    #[test]
    fn ref_round_trips_through_encode_decode() {
        let enc = encrypt_attachment(b"hello world").unwrap();
        let r = AttachmentRef::from_encrypted(
            &enc,
            11,
            Some("text/plain".to_string()),
            Some("hello.txt".to_string()),
        );
        assert_eq!(r.decode_blob_id().unwrap(), enc.blob_id);
        assert_eq!(r.decode_nonce().unwrap(), enc.nonce);
        // Round-trip the key through wire encoding: encrypt under
        // it then decrypt under the round-tripped copy.
        let recovered = r.decode_key().unwrap();
        let pt = decrypt_attachment(&enc.ciphertext, &recovered, &enc.nonce).unwrap();
        assert_eq!(pt, b"hello world");
    }

    #[test]
    fn envelope_compose_parse_round_trip_text_only() {
        let bytes = compose("hi there", Vec::new()).unwrap();
        let (text, refs) = parse(&bytes);
        assert_eq!(text, "hi there");
        assert!(refs.is_empty());
    }

    #[test]
    fn envelope_compose_omits_empty_attachments() {
        let bytes = compose("hi", Vec::new()).unwrap();
        let s = std::str::from_utf8(&bytes).unwrap();
        // `Vec::is_empty` skip-serializing means the wire shape is
        // `{"v":1,"text":"hi"}` rather than `…,"attachments":[]`.
        assert!(!s.contains("attachments"), "got {s}");
    }

    #[test]
    fn envelope_compose_parse_round_trip_with_attachments() {
        let enc = encrypt_attachment(b"image bytes").unwrap();
        let r = AttachmentRef::from_encrypted(
            &enc,
            11,
            Some("image/png".to_string()),
            Some("cat.png".to_string()),
        );
        let bytes = compose("look at this", vec![r.clone()]).unwrap();
        let (text, refs) = parse(&bytes);
        assert_eq!(text, "look at this");
        assert_eq!(refs, vec![r]);
    }

    #[test]
    fn parse_falls_back_to_bare_utf8_on_non_json() {
        let (text, refs) = parse(b"plain old text");
        assert_eq!(text, "plain old text");
        assert!(refs.is_empty());
    }

    #[test]
    fn parse_surfaces_placeholder_on_unknown_version() {
        // Hand-roll a v99 envelope so we don't accidentally bump
        // `WIRE_VERSION` later and break the test.
        let evil = br#"{"v":99,"text":"future","attachments":[]}"#;
        let (text, refs) = parse(evil);
        assert_eq!(text, "[unsupported v99 message]");
        assert!(refs.is_empty());
    }

    #[test]
    fn parse_tolerates_unknown_fields() {
        // The example used to be `reply_to`, until ADR-0052 made that a real
        // field; the property is about names the parser does NOT know.
        // Forward-compat for v1.x additions like `not_yet_a_field`.
        let json = br#"{"v":1,"text":"hi","attachments":[],"not_yet_a_field":"abc"}"#;
        let (text, refs) = parse(json);
        assert_eq!(text, "hi");
        assert!(refs.is_empty());
    }

    // ---- ADR-0023: edit / delete / reaction ----

    #[test]
    fn edit_round_trips_through_compose_parse_body() {
        let bytes = compose_edit(42, "fixed typo").unwrap();
        match parse_body(&bytes) {
            MessageBody::Edit { target, text } => {
                assert_eq!(target, 42);
                assert_eq!(text, "fixed typo");
            },
            other => panic!("expected Edit, got {other:?}"),
        }
    }

    #[test]
    fn delete_round_trips_through_compose_parse_body() {
        let bytes = compose_delete(7).unwrap();
        assert_eq!(parse_body(&bytes), MessageBody::Delete { target: 7 });
    }

    #[test]
    fn reaction_round_trips_through_compose_parse_body() {
        let author = [7_u8; REACTION_TARGET_AUTHOR_LEN];
        for action in [ReactionAction::Add, ReactionAction::Remove] {
            for target_author in [None, Some(author)] {
                let bytes =
                    compose_reaction(99, "\u{1F44D}", action, target_author.as_ref()).unwrap();
                assert_eq!(
                    parse_body(&bytes),
                    MessageBody::Reaction {
                        target: 99,
                        emoji: "\u{1F44D}".to_string(),
                        action,
                        target_author,
                    }
                );
            }
        }
    }

    #[test]
    fn the_reaction_op_wire_is_pinned() {
        let bytes = compose_reaction(5, "x", ReactionAction::Remove, None).unwrap();
        assert_eq!(
            bytes,
            br#"{"v":1,"text":"","react_to":5,"emoji":"x","react_op":"remove"}"#
        );
        let bytes = compose_reaction(5, "x", ReactionAction::Add, Some(&[0; 32])).unwrap();
        let text = String::from_utf8(bytes).unwrap();
        assert!(text.contains(r#""react_op":"add""#), "{text}");
        assert!(
            text.contains(r#""react_author":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=""#),
            "{text}"
        );
    }

    #[test]
    fn a_reaction_without_a_recognised_op_degrades_to_chat() {
        // No toggle form is kept: an op-less reaction is not a reaction.
        for json in [
            r#"{"v":1,"react_to":5,"emoji":"x"}"#,
            r#"{"v":1,"react_to":5,"emoji":"x","react_op":"toggle"}"#,
            r#"{"v":1,"react_to":5,"emoji":"x","react_op":7}"#,
            r#"{"v":1,"react_to":5,"emoji":"x","react_op":"Add"}"#,
        ] {
            assert!(
                matches!(parse_body(json.as_bytes()), MessageBody::Chat { .. }),
                "{json}"
            );
        }
    }

    #[test]
    fn a_bad_target_author_is_dropped_alone() {
        let short = B64.encode([1_u8; 31]);
        let long = B64.encode([1_u8; 33]);
        for author in [
            format!(r#""{short}""#),
            format!(r#""{long}""#),
            r#""not base64!""#.to_string(),
            "17".to_string(),
            "null".to_string(),
        ] {
            let json = format!(
                r#"{{"v":1,"react_to":5,"emoji":"x","react_op":"add","react_author":{author}}}"#
            );
            assert_eq!(
                parse_body(json.as_bytes()),
                MessageBody::Reaction {
                    target: 5,
                    emoji: "x".to_string(),
                    action: ReactionAction::Add,
                    target_author: None,
                },
                "{json}"
            );
        }
    }

    #[test]
    fn plain_chat_parses_as_chat_body() {
        let bytes = compose("hello", Vec::new()).unwrap();
        assert_eq!(
            parse_body(&bytes),
            MessageBody::Chat {
                text: "hello".to_string(),
                attachments: Vec::new(),
                reply: None,
                forward: None,
                resend: None,
                channel_invite: None,
            }
        );
    }

    #[test]
    fn op_envelope_back_compat_parse_reads_text() {
        // The legacy `parse` (text, attachments) still works on an op
        // envelope — it just surfaces the text, ignoring the op. This
        // is the forward-compat degrade for any caller not yet routing
        // via parse_body.
        let bytes = compose_edit(1, "new body").unwrap();
        let (text, refs) = parse(&bytes);
        assert_eq!(text, "new body");
        assert!(refs.is_empty());
    }

    #[test]
    fn ambiguous_two_op_fields_degrade_to_chat() {
        // A hand-rolled envelope with BOTH edit_of and delete_of must
        // NOT be trusted as either op — fail-safe to chat.
        let json = br#"{"v":1,"text":"x","edit_of":1,"delete_of":2}"#;
        match parse_body(json) {
            MessageBody::Chat { text, .. } => assert_eq!(text, "x"),
            other => panic!("expected Chat degrade, got {other:?}"),
        }
    }

    #[test]
    fn reaction_without_emoji_degrades_to_chat() {
        let json = br#"{"v":1,"react_to":5}"#;
        assert!(matches!(parse_body(json), MessageBody::Chat { .. }));
    }

    #[test]
    fn reaction_with_overlong_emoji_degrades_to_chat() {
        // A react_to with an emoji past the cap degrades rather than
        // carrying an unbounded string into the reaction path.
        let big = "x".repeat(MAX_EMOJI_BYTES + 1);
        let json = format!(r#"{{"v":1,"react_to":5,"emoji":"{big}","react_op":"add"}}"#);
        assert!(matches!(
            parse_body(json.as_bytes()),
            MessageBody::Chat { .. }
        ));
    }

    #[test]
    fn compose_reaction_rejects_empty_and_overlong_emoji() {
        assert!(compose_reaction(1, "", ReactionAction::Add, None).is_err());
        let big = "x".repeat(MAX_EMOJI_BYTES + 1);
        assert!(compose_reaction(1, &big, ReactionAction::Add, None).is_err());
    }

    #[test]
    fn unknown_version_body_is_unsupported() {
        let evil = br#"{"v":99,"edit_of":1,"text":"future"}"#;
        assert_eq!(parse_body(evil), MessageBody::Unsupported { version: 99 });
    }

    #[test]
    fn a_wrong_version_envelope_never_yields_chat_text() {
        // ADR-0061 section 6: no core prose reaches a bubble. Every
        // non-v1 version, with or without text / ops, is Unsupported.
        for v in (0u8..=255).filter(|v| *v != WIRE_VERSION) {
            for json in [
                format!(r#"{{"v":{v}}}"#),
                format!(r#"{{"v":{v},"text":"hello"}}"#),
                format!(r#"{{"v":{v},"react_to":1,"emoji":"x"}}"#),
            ] {
                assert_eq!(
                    parse_body(json.as_bytes()),
                    MessageBody::Unsupported { version: v },
                    "{json}"
                );
            }
        }
    }

    // ---- ADR-0024: typing / read receipts ----

    #[test]
    fn typing_true_round_trips_through_parse_body() {
        let bytes = compose_typing(true).unwrap();
        assert_eq!(parse_body(&bytes), MessageBody::Typing { is_typing: true });
    }

    #[test]
    fn typing_false_round_trips_through_parse_body() {
        // `false` must classify as a Typing op, not degrade — clearing
        // a typing state is a real signal.
        let bytes = compose_typing(false).unwrap();
        assert_eq!(parse_body(&bytes), MessageBody::Typing { is_typing: false });
    }

    #[test]
    fn read_receipt_round_trips_through_parse_body() {
        let bytes = compose_read_receipt(1042).unwrap();
        assert_eq!(parse_body(&bytes), MessageBody::ReadReceipt { up_to: 1042 });
    }

    #[test]
    fn typing_envelope_is_not_a_chat_bubble() {
        // The legacy `parse` surfaces empty text for a typing envelope
        // (no user-visible content) — a v1.0 client renders nothing.
        let bytes = compose_typing(true).unwrap();
        let (text, refs) = parse(&bytes);
        assert!(text.is_empty());
        assert!(refs.is_empty());
    }

    #[test]
    fn typing_plus_another_op_degrades_to_chat() {
        // Ambiguity (typing alongside edit) must not be trusted as
        // either op — fail-safe to chat.
        let json = br#"{"v":1,"text":"x","typing":true,"edit_of":1}"#;
        assert!(matches!(parse_body(json), MessageBody::Chat { .. }));
    }

    // ---- ADR-0047: media metadata ----

    fn plain_ref(mime: &str, name: &str) -> AttachmentRef {
        let enc = encrypt_attachment(b"media bytes").unwrap();
        AttachmentRef::from_encrypted(&enc, 11, Some(mime.to_string()), Some(name.to_string()))
    }

    fn valid_thumb() -> ThumbRef {
        let enc = encrypt_attachment(b"poster").unwrap();
        ThumbRef::from_encrypted(
            &enc,
            6,
            Some("image/jpeg".to_string()),
            Some(240),
            Some(240),
        )
    }

    /// Build a one-attachment envelope from `r` as JSON, then overwrite
    /// (or add) the given attachment fields with raw JSON values — the
    /// way a hostile or buggy sender would.
    fn envelope_with_ref_fields(
        r: &AttachmentRef,
        fields: &[(&str, serde_json::Value)],
    ) -> Vec<u8> {
        let mut value = serde_json::to_value(r).unwrap();
        let obj = value.as_object_mut().unwrap();
        for (k, v) in fields {
            obj.insert((*k).to_string(), v.clone());
        }
        serde_json::to_vec(&serde_json::json!({"v": 1, "text": "caption", "attachments": [value]}))
            .unwrap()
    }

    fn parse_one(bytes: &[u8]) -> AttachmentRef {
        let (text, refs) = parse(bytes);
        assert_eq!(text, "caption", "envelope must not fall back to raw text");
        assert_eq!(refs.len(), 1, "the attachment must survive");
        refs.into_iter().next().unwrap()
    }

    #[test]
    fn media_fields_round_trip_through_compose_parse() {
        let voice = plain_ref("audio/mp4", "voice-1.m4a")
            .with_kind(MEDIA_KIND_VOICE)
            .with_duration_ms(12_345)
            .with_waveform(&[0, 10, 200, 255])
            .with_dimensions(320, 240)
            .with_thumb(valid_thumb());
        let bytes = compose("caption", vec![voice.clone()]).unwrap();
        let got = parse_one(&bytes);
        assert_eq!(got, voice);
        assert_eq!(got.media_kind(), Some(MediaKind::Voice));
        assert_eq!(got.decode_waveform(), Some(vec![0, 10, 200, 255]));
        assert_eq!(got.thumb.as_ref().unwrap().size, 6);
        // The same survives the classifier path every client uses.
        match parse_body(&bytes) {
            MessageBody::Chat { attachments, .. } => assert_eq!(attachments, vec![voice]),
            other => panic!("expected Chat, got {other:?}"),
        }
    }

    #[test]
    fn old_style_ref_without_media_fields_parses() {
        let enc = encrypt_attachment(b"x").unwrap();
        let json = format!(
            r#"{{"v":1,"text":"caption","attachments":[{{"blob_id":"{}","key":"{}","nonce":"{}","mime":"image/png","size":1,"name":"a.png"}}]}}"#,
            B64.encode(enc.blob_id),
            B64.encode(enc.key.as_bytes()),
            B64.encode(enc.nonce),
        );
        let got = parse_one(json.as_bytes());
        assert_eq!(got.mime.as_deref(), Some("image/png"));
        assert_eq!(got.media_kind(), None);
        assert!(got.duration_ms.is_none() && got.waveform.is_none());
        assert!(got.width.is_none() && got.height.is_none() && got.thumb.is_none());
        // And a ref with no media fields serialises without any of them.
        let s = String::from_utf8(compose("c", vec![got]).unwrap()).unwrap();
        for field in [
            "kind",
            "duration_ms",
            "waveform",
            "width",
            "height",
            "thumb",
        ] {
            assert!(!s.contains(field), "{field} leaked into {s}");
        }
    }

    #[test]
    fn voice_duration_over_bound_drops_only_duration() {
        let r = plain_ref("audio/mp4", "v.m4a")
            .with_kind(MEDIA_KIND_VOICE)
            .with_waveform(&[1, 2, 3]);
        let at_max = parse_one(&envelope_with_ref_fields(
            &r,
            &[("duration_ms", MAX_VOICE_DURATION_MS.into())],
        ));
        assert_eq!(at_max.duration_ms, Some(MAX_VOICE_DURATION_MS));
        let over = parse_one(&envelope_with_ref_fields(
            &r,
            &[("duration_ms", (MAX_VOICE_DURATION_MS + 1).into())],
        ));
        assert_eq!(over.duration_ms, None);
        assert_eq!(over.kind.as_deref(), Some(MEDIA_KIND_VOICE));
        assert_eq!(over.decode_waveform(), Some(vec![1, 2, 3]));
    }

    #[test]
    fn video_note_duration_over_bound_drops_only_duration() {
        let r = plain_ref("video/mp4", "n.mp4")
            .with_kind(MEDIA_KIND_VIDEO_NOTE)
            .with_dimensions(480, 480);
        let at_max = parse_one(&envelope_with_ref_fields(
            &r,
            &[("duration_ms", MAX_VIDEO_NOTE_DURATION_MS.into())],
        ));
        assert_eq!(at_max.duration_ms, Some(MAX_VIDEO_NOTE_DURATION_MS));
        // A voice-legal duration is still too long for a video note.
        let over = parse_one(&envelope_with_ref_fields(
            &r,
            &[("duration_ms", (MAX_VIDEO_NOTE_DURATION_MS + 1).into())],
        ));
        assert_eq!(over.duration_ms, None);
        assert_eq!((over.width, over.height), (Some(480), Some(480)));
    }

    #[test]
    fn duration_is_dropped_for_other_kinds_and_zero() {
        for kind in [Some(MEDIA_KIND_GIF), Some("sticker"), None] {
            let mut r = plain_ref("image/gif", "g.gif");
            r.kind = kind.map(str::to_string);
            let got = parse_one(&envelope_with_ref_fields(
                &r,
                &[("duration_ms", 1000.into())],
            ));
            assert_eq!(got.duration_ms, None, "kind {kind:?}");
            assert_eq!(got.kind.as_deref(), kind);
        }
        let voice = plain_ref("audio/mp4", "v.m4a").with_kind(MEDIA_KIND_VOICE);
        let zero = parse_one(&envelope_with_ref_fields(
            &voice,
            &[("duration_ms", 0.into())],
        ));
        assert_eq!(zero.duration_ms, None);
    }

    #[test]
    fn waveform_out_of_bound_drops_only_waveform() {
        let r = plain_ref("audio/mp4", "v.m4a")
            .with_kind(MEDIA_KIND_VOICE)
            .with_duration_ms(5000);
        let max = vec![7u8; MAX_WAVEFORM_BYTES];
        let kept = parse_one(&envelope_with_ref_fields(
            &r,
            &[("waveform", B64.encode(&max).into())],
        ));
        assert_eq!(kept.decode_waveform(), Some(max));
        for bad in [
            B64.encode(vec![7u8; MAX_WAVEFORM_BYTES + 1]),
            String::new(),
            "not base64!".to_string(),
        ] {
            let got = parse_one(&envelope_with_ref_fields(
                &r,
                &[("waveform", bad.clone().into())],
            ));
            assert_eq!(got.waveform, None, "waveform {bad:?}");
            assert_eq!(got.duration_ms, Some(5000));
        }
    }

    #[test]
    fn dimensions_out_of_bound_drop_individually() {
        let r = plain_ref("image/gif", "g.gif").with_kind(MEDIA_KIND_GIF);
        let got = parse_one(&envelope_with_ref_fields(
            &r,
            &[
                ("width", (MAX_MEDIA_DIMENSION + 1).into()),
                ("height", MAX_MEDIA_DIMENSION.into()),
            ],
        ));
        assert_eq!((got.width, got.height), (None, Some(MAX_MEDIA_DIMENSION)));
        let zero = parse_one(&envelope_with_ref_fields(
            &r,
            &[("width", 5.into()), ("height", 0.into())],
        ));
        assert_eq!((zero.width, zero.height), (Some(5), None));
        assert_eq!(zero.kind.as_deref(), Some(MEDIA_KIND_GIF));
    }

    #[test]
    fn thumb_out_of_bound_or_malformed_drops_only_thumb() {
        let r = plain_ref("video/mp4", "n.mp4")
            .with_kind(MEDIA_KIND_VIDEO_NOTE)
            .with_duration_ms(3000);
        let mut at_max = valid_thumb();
        at_max.size = MAX_THUMB_BYTES;
        let kept = parse_one(&envelope_with_ref_fields(
            &r,
            &[("thumb", serde_json::to_value(&at_max).unwrap())],
        ));
        assert_eq!(kept.thumb, Some(at_max));

        let mut oversize = valid_thumb();
        oversize.size = MAX_THUMB_BYTES + 1;
        let mut zero = valid_thumb();
        zero.size = 0;
        let mut bad_key = valid_thumb();
        bad_key.key = B64.encode([0u8; 5]);
        let mut bad_blob = valid_thumb();
        bad_blob.blob_id = "%%%".to_string();
        for bad in [oversize, zero, bad_key, bad_blob] {
            let got = parse_one(&envelope_with_ref_fields(
                &r,
                &[("thumb", serde_json::to_value(&bad).unwrap())],
            ));
            assert_eq!(got.thumb, None, "thumb {bad:?}");
            assert_eq!(got.duration_ms, Some(3000));
        }

        // An out-of-range thumb dimension drops that dimension, not the thumb.
        let mut wide = serde_json::to_value(valid_thumb()).unwrap();
        wide["width"] = (MAX_MEDIA_DIMENSION + 1).into();
        let got = parse_one(&envelope_with_ref_fields(&r, &[("thumb", wide)]));
        let thumb = got.thumb.unwrap();
        assert_eq!((thumb.width, thumb.height), (None, Some(240)));
    }

    // ---- ADR-0047 section 6: the micro thumbnail ----

    /// A small JPEG-looking byte string: the magic, then filler.
    fn jpeg(len: usize) -> Vec<u8> {
        let mut out = JPEG_MAGIC.to_vec();
        out.resize(len.max(JPEG_MAGIC.len()), 0x42);
        out
    }

    #[test]
    fn inline_thumb_round_trips_through_compose_parse() {
        let thumb = jpeg(900);
        let photo = plain_ref("image/jpeg", "photo.jpg")
            .with_dimensions(1200, 800)
            .with_inline_thumb(&thumb);
        let bytes = compose("caption", vec![photo.clone()]).unwrap();
        let got = parse_one(&bytes);
        assert_eq!(got, photo);
        assert_eq!(got.decode_inline_thumb(), Some(thumb.clone()));
        match parse_body(&bytes) {
            MessageBody::Chat { attachments, .. } => {
                assert_eq!(first_inline_thumb(&attachments), Some(thumb));
            },
            other => panic!("expected Chat, got {other:?}"),
        }
    }

    #[test]
    fn inline_thumb_at_the_bound_is_kept_and_over_it_dropped() {
        let r = plain_ref("video/mp4", "clip.mp4");
        let at_max = jpeg(MAX_INLINE_THUMB_BYTES);
        let kept = parse_one(&envelope_with_ref_fields(
            &r,
            &[("inline_thumb", B64.encode(&at_max).into())],
        ));
        assert_eq!(kept.decode_inline_thumb(), Some(at_max));

        let over = jpeg(MAX_INLINE_THUMB_BYTES + 1);
        let dropped = parse_one(&envelope_with_ref_fields(
            &r,
            &[("inline_thumb", B64.encode(&over).into())],
        ));
        assert_eq!(dropped.inline_thumb, None);
        assert_eq!(dropped.name.as_deref(), Some("clip.mp4"));

        // Compose drops it too, so the wire never carries it.
        let composed = compose("caption", vec![r.with_inline_thumb(&over)]).unwrap();
        assert!(!String::from_utf8(composed)
            .unwrap()
            .contains("inline_thumb"));
    }

    #[test]
    fn inline_thumb_that_is_not_a_jpeg_is_dropped() {
        let r = plain_ref("image/png", "p.png");
        let png = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
        for bad in [png.to_vec(), vec![0xFF, 0xD8], Vec::new()] {
            let got = parse_one(&envelope_with_ref_fields(
                &r,
                &[("inline_thumb", B64.encode(&bad).into())],
            ));
            assert_eq!(got.inline_thumb, None, "bytes {bad:?}");
        }
    }

    #[test]
    fn a_malformed_inline_thumb_never_fails_the_envelope() {
        let r = plain_ref("image/jpeg", "p.jpg").with_dimensions(10, 20);
        for bad in [
            serde_json::json!(42),
            serde_json::json!("%%% not base64 %%%"),
            serde_json::json!({"nested": true}),
            serde_json::json!(null),
            serde_json::json!("A".repeat(MAX_INLINE_THUMB_B64_LEN + 4)),
        ] {
            let got = parse_one(&envelope_with_ref_fields(&r, &[("inline_thumb", bad)]));
            assert_eq!(got.inline_thumb, None);
            assert_eq!((got.width, got.height), (Some(10), Some(20)));
        }
    }

    #[test]
    fn only_the_first_image_or_video_keeps_the_inline_thumb() {
        let thumb = jpeg(64);
        let file = plain_ref("application/pdf", "a.pdf").with_inline_thumb(&thumb);
        let first = plain_ref("video/mp4", "v.mp4").with_inline_thumb(&thumb);
        let second = plain_ref("image/jpeg", "p.jpg").with_inline_thumb(&thumb);

        // Parse: a hostile sender puts the field on every ref.
        let refs: Vec<serde_json::Value> = [&file, &first, &second]
            .iter()
            .map(|r| serde_json::to_value(r).unwrap())
            .collect();
        let bytes =
            serde_json::to_vec(&serde_json::json!({"v": 1, "text": "", "attachments": refs}))
                .unwrap();
        let (_, got) = parse(&bytes);
        assert_eq!(got.len(), 3);
        assert_eq!(got[0].inline_thumb, None, "a file never carries it");
        assert_eq!(got[1].decode_inline_thumb(), Some(thumb.clone()));
        assert_eq!(got[2].inline_thumb, None, "a second image never carries it");
        assert_eq!(first_inline_thumb(&got), Some(thumb.clone()));

        // Compose applies the same rule.
        let composed = compose("", vec![file, first, second]).unwrap();
        assert_eq!(parse(&composed).1, got);
    }

    #[test]
    fn a_carrier_without_an_inline_thumb_hands_it_to_nobody() {
        let thumb = jpeg(64);
        let first = plain_ref("image/webp", "a.webp");
        let second = plain_ref("image/jpeg", "b.jpg").with_inline_thumb(&thumb);
        let composed = compose("", vec![first, second]).unwrap();
        let (_, got) = parse(&composed);
        assert!(got.iter().all(|r| r.inline_thumb.is_none()));
        assert_eq!(first_inline_thumb(&got), None);
    }

    #[test]
    fn inline_thumb_carrier_takes_images_and_videos_only() {
        assert_eq!(
            inline_thumb_carrier([
                Some("audio/mp4"),
                None,
                Some("image/gif"),
                Some("video/mp4")
            ]),
            Some(2)
        );
        assert_eq!(
            inline_thumb_carrier([Some("audio/mpeg"), Some("image/svg+xml")]),
            None
        );
        assert_eq!(
            inline_thumb_carrier([Some("VIDEO/MP4; codecs=avc1")]),
            Some(0)
        );
    }

    #[test]
    fn raw_metadata_bounds_the_inline_thumb_like_the_envelope() {
        let ok = jpeg(100);
        for (bytes, kept) in [
            (ok.clone(), true),
            (jpeg(MAX_INLINE_THUMB_BYTES), true),
            (jpeg(MAX_INLINE_THUMB_BYTES + 1), false),
            (vec![1, 2, 3, 4], false),
            (Vec::new(), false),
        ] {
            let raw = RawMediaMetadata {
                inline_thumb: Some(bytes.clone()),
                ..RawMediaMetadata::default()
            }
            .bounded();
            assert_eq!(raw.inline_thumb.is_some(), kept, "{} bytes", bytes.len());
            let r = plain_ref("image/jpeg", "x.jpg").with_inline_thumb(&bytes);
            let via_envelope = parse(&compose("", vec![r]).unwrap()).1;
            assert_eq!(via_envelope[0].decode_inline_thumb(), raw.inline_thumb);
        }
    }

    #[test]
    fn wrongly_typed_media_fields_never_fail_the_envelope() {
        let r = plain_ref("audio/mp4", "v.m4a")
            .with_kind(MEDIA_KIND_VOICE)
            .with_duration_ms(4000);
        let cases: Vec<(&str, serde_json::Value)> = vec![
            ("duration_ms", "abc".into()),
            ("duration_ms", (-1).into()),
            ("duration_ms", 1.5.into()),
            ("duration_ms", u64::MAX.into()),
            ("duration_ms", serde_json::Value::Null),
            ("thumb", 5.into()),
            ("thumb", serde_json::json!({"blob_id": 5})),
            ("thumb", serde_json::json!([])),
            ("waveform", 7.into()),
            ("waveform", serde_json::json!({"a": [1, 2]})),
            ("width", "wide".into()),
            ("height", true.into()),
            ("kind", serde_json::json!({"voice": true})),
        ];
        for (field, value) in cases {
            let bytes = envelope_with_ref_fields(&r, &[(field, value.clone())]);
            let got = parse_one(&bytes);
            match field {
                "duration_ms" => assert_eq!(got.duration_ms, None, "{value}"),
                "thumb" => assert_eq!(got.thumb, None, "{value}"),
                "waveform" => assert_eq!(got.waveform, None, "{value}"),
                "width" => assert_eq!(got.width, None, "{value}"),
                "height" => assert_eq!(got.height, None, "{value}"),
                // The kind itself was the broken field; its loss also
                // drops the (voice-only) duration.
                "kind" => assert_eq!((got.kind, got.duration_ms), (None, None), "{value}"),
                _ => unreachable!(),
            }
            assert!(
                matches!(parse_body(&bytes), MessageBody::Chat { ref text, ref attachments, .. }
                    if text == "caption" && attachments.len() == 1),
                "parse_body fell back on {field}={value}"
            );
        }
        // A wrongly typed thumb dimension drops only that dimension.
        let mut thumb = serde_json::to_value(valid_thumb()).unwrap();
        thumb["height"] = "tall".into();
        let got = parse_one(&envelope_with_ref_fields(&r, &[("thumb", thumb)]));
        assert_eq!(
            got.thumb.map(|t| (t.width, t.height)),
            Some((Some(240), None))
        );
    }

    #[test]
    fn unknown_kind_survives_as_other() {
        let r = plain_ref("application/octet-stream", "s.bin").with_kind("sticker");
        let got = parse_one(&compose("caption", vec![r]).unwrap());
        assert_eq!(got.kind.as_deref(), Some("sticker"));
        assert_eq!(got.media_kind(), Some(MediaKind::Other));
        assert_eq!(MediaKind::from_wire("Voice"), MediaKind::Other);
        assert_eq!(MediaKind::Other.as_wire(), None);
        for k in [MediaKind::Voice, MediaKind::VideoNote, MediaKind::Gif] {
            assert_eq!(MediaKind::from_wire(k.as_wire().unwrap()), k);
        }
    }

    #[test]
    fn inline_playback_is_gated_on_the_mime_allowlist_only() {
        use InlineMediaType::{Audio, Image, Video};
        let table: [(&str, Option<InlineMediaType>); 15] = [
            ("audio/mp4", Some(Audio)),
            ("audio/mpeg", Some(Audio)),
            ("audio/mp4;codecs=mp4a.40.2", Some(Audio)),
            ("AUDIO/MP4", Some(Audio)),
            ("video/mp4; codecs=\"avc1.42E01E, mp4a.40.2\"", Some(Video)),
            ("image/gif", Some(Image)),
            ("image/webp", Some(Image)),
            ("image/jpeg", Some(Image)),
            ("image/png", Some(Image)),
            ("image/svg+xml", None),
            ("text/html", None),
            ("audio/webm", None),
            ("video/mp4x", None),
            ("", None),
            ("audio/mp4x;codecs=mp4a", None),
        ];
        for (mime, want) in table {
            assert_eq!(inline_media_type(mime), want, "{mime:?}");
        }
        // kind never grants playback: a `voice` served as HTML is a file.
        let spoofed = plain_ref("text/html", "v.m4a").with_kind(MEDIA_KIND_VOICE);
        assert!(!spoofed.is_inline_playable());
        let mut no_mime = plain_ref("audio/mp4", "v.m4a").with_kind(MEDIA_KIND_VOICE);
        no_mime.mime = None;
        assert!(!no_mime.is_inline_playable());
        // …and a plain file with an allowlisted MIME still plays.
        assert_eq!(
            plain_ref("video/mp4", "clip.mp4").inline_media_type(),
            Some(Video)
        );
    }

    #[test]
    fn compose_drops_out_of_bound_metadata_before_the_wire() {
        let mut thumb = valid_thumb();
        thumb.size = MAX_THUMB_BYTES + 1;
        let r = plain_ref("audio/mp4", "v.m4a")
            .with_kind(MEDIA_KIND_VOICE)
            .with_duration_ms(MAX_VOICE_DURATION_MS + 1)
            .with_waveform(&[1u8; MAX_WAVEFORM_BYTES + 1])
            .with_dimensions(0, MAX_MEDIA_DIMENSION + 1)
            .with_thumb(thumb);
        let s = String::from_utf8(compose("c", vec![r]).unwrap()).unwrap();
        for field in ["duration_ms", "waveform", "width", "height", "thumb"] {
            assert!(!s.contains(field), "{field} went on the wire: {s}");
        }
        assert!(s.contains(r#""kind":"voice""#));
    }

    #[test]
    fn a_decoder_without_the_media_fields_still_reads_the_ref() {
        // The pre-ADR-0047 shapes, verbatim: no media fields, no
        // `deny_unknown_fields`. An old client must keep the attachment.
        #[derive(Deserialize)]
        struct LegacyRef {
            blob_id: String,
            key: String,
            nonce: String,
            #[serde(default)]
            mime: Option<String>,
            size: u64,
            #[serde(default)]
            name: Option<String>,
        }
        #[derive(Deserialize)]
        struct LegacyEnvelope {
            v: u8,
            #[serde(default)]
            text: String,
            #[serde(default)]
            attachments: Vec<LegacyRef>,
        }
        let r = plain_ref("video/mp4", "note-1.mp4")
            .with_kind(MEDIA_KIND_VIDEO_NOTE)
            .with_duration_ms(9000)
            .with_dimensions(480, 480)
            .with_thumb(valid_thumb());
        let bytes = compose("caption", vec![r.clone()]).unwrap();
        let legacy: LegacyEnvelope = serde_json::from_slice(&bytes).unwrap();
        assert_eq!((legacy.v, legacy.text.as_str()), (WIRE_VERSION, "caption"));
        let got = &legacy.attachments[0];
        assert_eq!(
            (
                &got.blob_id,
                &got.key,
                &got.nonce,
                &got.mime,
                got.size,
                &got.name
            ),
            (&r.blob_id, &r.key, &r.nonce, &r.mime, r.size, &r.name)
        );
    }

    #[test]
    fn fuzz_oracle_holds_on_hostile_media_envelopes() {
        let r = plain_ref("audio/mp4", "v.m4a").with_kind(MEDIA_KIND_VOICE);
        let hostile = [
            envelope_with_ref_fields(&r, &[("duration_ms", u32::MAX.into())]),
            envelope_with_ref_fields(&r, &[("thumb", 5.into()), ("width", 99_999.into())]),
            envelope_with_ref_fields(&r, &[("waveform", B64.encode([0u8; 400]).into())]),
            b"not json".to_vec(),
            Vec::new(),
        ];
        for bytes in hostile {
            assert!(fuzz_api::media_metadata_within_bounds(&bytes));
        }
    }

    /// The history-bundle route (`RawMediaMetadata::bounded`) keeps exactly
    /// what the envelope route (`AttachmentRef` deserialization) keeps.
    #[test]
    #[allow(clippy::too_many_lines)]
    fn raw_media_bounds_match_the_envelope_bounds() {
        let blob = B64.encode([1u8; 32]);
        let key = B64.encode([2u8; 32]);
        let nonce = B64.encode([3u8; 12]);
        let cases: Vec<RawMediaMetadata> = vec![
            RawMediaMetadata {
                kind: Some("voice".into()),
                duration_ms: Some(MAX_VOICE_DURATION_MS + 1),
                waveform: Some(vec![9; MAX_WAVEFORM_BYTES + 1]),
                width: Some(0),
                height: Some(MAX_MEDIA_DIMENSION),
                thumb: None,
                title: Some("dropped: not audio".into()),
                artist: None,
                inline_thumb: Some(vec![0xFF, 0xD8, 0xFF, 0xE0]),
            },
            RawMediaMetadata {
                kind: Some("video_note".into()),
                duration_ms: Some(MAX_VIDEO_NOTE_DURATION_MS),
                waveform: Some(vec![]),
                width: Some(480),
                height: Some(MAX_MEDIA_DIMENSION + 1),
                thumb: Some(RawThumbMetadata {
                    size: MAX_THUMB_BYTES + 1,
                    mime: Some("image/jpeg".into()),
                    width: Some(1),
                    height: Some(1),
                }),
                title: None,
                artist: None,
                inline_thumb: Some(vec![0xFF; MAX_INLINE_THUMB_BYTES + 1]),
            },
            RawMediaMetadata {
                kind: Some("gif".into()),
                duration_ms: Some(1000),
                waveform: Some(vec![5; 3]),
                width: Some(320),
                height: Some(240),
                thumb: Some(RawThumbMetadata {
                    size: 10,
                    mime: None,
                    width: Some(MAX_MEDIA_DIMENSION + 1),
                    height: Some(20),
                }),
                title: None,
                artist: None,
                inline_thumb: Some(vec![0x89, b'P', b'N', b'G']),
            },
            RawMediaMetadata {
                kind: Some("audio".into()),
                duration_ms: Some(MAX_AUDIO_DURATION_MS),
                title: Some("Song".into()),
                artist: Some("a\nb".into()),
                ..RawMediaMetadata::default()
            },
            RawMediaMetadata {
                kind: Some("audio".into()),
                duration_ms: Some(MAX_AUDIO_DURATION_MS + 1),
                title: Some("t".repeat(MAX_AUDIO_TAG_BYTES + 1)),
                artist: Some("Band".into()),
                ..RawMediaMetadata::default()
            },
            RawMediaMetadata::default(),
        ];
        for raw in cases {
            let mut json = serde_json::json!({
                "blob_id": blob, "key": key, "nonce": nonce, "size": 1,
            });
            let obj = json.as_object_mut().expect("object");
            if let Some(k) = &raw.kind {
                obj.insert("kind".into(), k.clone().into());
            }
            if let Some(d) = raw.duration_ms {
                obj.insert("duration_ms".into(), d.into());
            }
            if let Some(w) = &raw.waveform {
                obj.insert("waveform".into(), B64.encode(w).into());
            }
            if let Some(w) = raw.width {
                obj.insert("width".into(), w.into());
            }
            if let Some(h) = raw.height {
                obj.insert("height".into(), h.into());
            }
            if let Some(t) = &raw.title {
                obj.insert("title".into(), t.clone().into());
            }
            if let Some(a) = &raw.artist {
                obj.insert("artist".into(), a.clone().into());
            }
            if let Some(t) = &raw.inline_thumb {
                obj.insert("inline_thumb".into(), B64.encode(t).into());
            }
            if let Some(t) = &raw.thumb {
                let mut thumb = serde_json::json!({
                    "blob_id": blob, "key": key, "nonce": nonce, "size": t.size,
                });
                let tobj = thumb.as_object_mut().expect("object");
                if let Some(m) = &t.mime {
                    tobj.insert("mime".into(), m.clone().into());
                }
                if let Some(w) = t.width {
                    tobj.insert("width".into(), w.into());
                }
                if let Some(h) = t.height {
                    tobj.insert("height".into(), h.into());
                }
                obj.insert("thumb".into(), thumb);
            }
            let via_envelope: AttachmentRef = serde_json::from_value(json).expect("ref parses");
            let via_history = raw.clone().bounded();

            assert_eq!(via_history.kind, via_envelope.kind, "{raw:?}");
            assert_eq!(via_history.duration_ms, via_envelope.duration_ms, "{raw:?}");
            assert_eq!(
                via_history.waveform,
                via_envelope.decode_waveform(),
                "{raw:?}"
            );
            assert_eq!(via_history.width, via_envelope.width, "{raw:?}");
            assert_eq!(via_history.height, via_envelope.height, "{raw:?}");
            assert_eq!(via_history.title, via_envelope.title, "{raw:?}");
            assert_eq!(via_history.artist, via_envelope.artist, "{raw:?}");
            assert_eq!(
                via_history.inline_thumb,
                via_envelope.decode_inline_thumb(),
                "{raw:?}"
            );
            assert_eq!(
                via_history
                    .thumb
                    .as_ref()
                    .map(|t| (t.size, t.mime.clone(), t.width, t.height)),
                via_envelope
                    .thumb
                    .as_ref()
                    .map(|t| (t.size, t.mime.clone(), t.width, t.height)),
                "{raw:?}"
            );
        }
    }
}

#[cfg(test)]
mod reply_tests {
    use super::{
        compose, compose_reply, parse_body, MessageBody, Reply, MAX_REPLY_AUTHOR_BYTES,
        MAX_REPLY_EXCERPT_BYTES,
    };

    fn reply() -> Reply {
        Reply {
            target: 41,
            author: Some("Anna".to_string()),
            excerpt: Some("see you at nine".to_string()),
        }
    }

    #[test]
    fn a_reply_round_trips_as_a_chat_that_also_points_somewhere() {
        let bytes = compose_reply("yes, nine works", Vec::new(), &reply()).unwrap();
        match parse_body(&bytes) {
            MessageBody::Chat {
                text,
                reply: Some(r),
                ..
            } => {
                assert_eq!(text, "yes, nine works");
                assert_eq!(r, reply());
            },
            other => panic!("a reply must classify as Chat, got {other:?}"),
        }
    }

    #[test]
    fn a_reply_is_not_an_operation_and_never_makes_text_exclusive() {
        // The whole of decision 1: text and attachments travel with the
        // reply. Had it joined the op set, this would classify as something
        // other than Chat and the words would have nowhere to go.
        let bytes = compose_reply("with words", Vec::new(), &reply()).unwrap();
        assert!(matches!(
            parse_body(&bytes),
            MessageBody::Chat { reply: Some(_), .. }
        ));
        let plain = compose("hello", Vec::new()).unwrap();
        assert!(matches!(
            parse_body(&plain),
            MessageBody::Chat { reply: None, .. }
        ));
    }

    #[test]
    fn a_pre_reply_envelope_parses_with_no_reply() {
        let legacy = br#"{"v":1,"text":"old client"}"#;
        assert!(matches!(
            parse_body(legacy),
            MessageBody::Chat { reply: None, .. }
        ));
    }

    #[test]
    fn reply_to_alone_is_a_reply_with_no_snapshots() {
        let bytes = br#"{"v":1,"text":"ok","reply_to":7}"#;
        match parse_body(bytes) {
            MessageBody::Chat { reply: Some(r), .. } => {
                assert_eq!(r.target, 7);
                assert!(r.author.is_none() && r.excerpt.is_none());
            },
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn snapshots_without_a_target_are_noise_and_dropped() {
        let bytes = br#"{"v":1,"text":"ok","reply_author":"Anna","reply_excerpt":"x"}"#;
        assert!(matches!(
            parse_body(bytes),
            MessageBody::Chat { reply: None, .. }
        ));
    }

    #[test]
    fn an_over_long_excerpt_from_a_peer_is_dropped_alone_on_parse() {
        let long = "x".repeat(MAX_REPLY_EXCERPT_BYTES + 1);
        let json = format!(
            r#"{{"v":1,"text":"ok","reply_to":7,"reply_author":"Anna","reply_excerpt":"{long}"}}"#
        );
        match parse_body(json.as_bytes()) {
            MessageBody::Chat { reply: Some(r), .. } => {
                assert_eq!(r.author.as_deref(), Some("Anna"));
                assert!(
                    r.excerpt.is_none(),
                    "the excerpt must be dropped, not truncated, on parse"
                );
            },
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn an_over_long_author_from_a_peer_is_dropped_alone_on_parse() {
        let long = "a".repeat(MAX_REPLY_AUTHOR_BYTES + 1);
        let json = format!(
            r#"{{"v":1,"text":"ok","reply_to":7,"reply_author":"{long}","reply_excerpt":"fine"}}"#
        );
        match parse_body(json.as_bytes()) {
            MessageBody::Chat { reply: Some(r), .. } => {
                assert!(r.author.is_none());
                assert_eq!(r.excerpt.as_deref(), Some("fine"));
            },
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn the_composer_truncates_on_a_character_boundary_rather_than_refusing() {
        // Two-byte characters right past the bound: the cut must not split one.
        let excerpt = "\u{0431}".repeat(MAX_REPLY_EXCERPT_BYTES);
        let r = Reply {
            target: 1,
            author: None,
            excerpt: Some(excerpt),
        };
        let bytes = compose_reply("t", Vec::new(), &r).unwrap();
        match parse_body(&bytes) {
            MessageBody::Chat { reply: Some(p), .. } => {
                let e = p.excerpt.expect("excerpt kept, truncated");
                assert!(e.len() <= MAX_REPLY_EXCERPT_BYTES);
                assert_eq!(e.len() % 2, 0, "cut inside a two-byte character");
                assert!(e.chars().all(|c| c == '\u{0431}'));
            },
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn empty_snapshots_are_not_carried() {
        let r = Reply {
            target: 1,
            author: Some("   ".to_string()),
            excerpt: Some(String::new()),
        };
        let bytes = compose_reply("t", Vec::new(), &r).unwrap();
        let s = std::str::from_utf8(&bytes).unwrap();
        assert!(
            !s.contains("reply_author") && !s.contains("reply_excerpt"),
            "{s}"
        );
    }

    #[test]
    fn a_wrong_typed_reply_target_is_dropped_alone_and_the_message_survives() {
        // What the strict path would have done instead: fail the envelope and
        // render this JSON as the message text through the legacy fallback.
        let bytes = br#"{"v":1,"text":"hi","reply_to":"abc","reply_excerpt":"q"}"#;
        match parse_body(bytes) {
            MessageBody::Chat { text, reply, .. } => {
                assert_eq!(text, "hi");
                assert!(
                    reply.is_none(),
                    "no target, so no reply - the excerpt alone is noise"
                );
            },
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn a_wrong_typed_excerpt_is_dropped_alone_and_the_reply_survives() {
        let bytes = br#"{"v":1,"text":"hi","reply_to":7,"reply_author":"Anna","reply_excerpt":5}"#;
        match parse_body(bytes) {
            MessageBody::Chat { reply: Some(r), .. } => {
                assert_eq!(r.target, 7);
                assert_eq!(r.author.as_deref(), Some("Anna"));
                assert!(r.excerpt.is_none());
            },
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn an_op_that_also_carries_reply_fields_is_that_op() {
        // A reply rides on Chat only. An edit that also names a reply target
        // is an edit; the reply fields are ignored, not a reason to degrade it.
        let bytes = br#"{"v":1,"text":"new","edit_of":3,"reply_to":7,"reply_excerpt":"q"}"#;
        assert!(matches!(
            parse_body(bytes),
            MessageBody::Edit { target: 3, .. }
        ));
    }
}

#[cfg(test)]
mod forward_tests {
    use super::{
        compose, compose_forward, parse_body, Forward, ForwardOrigin, MessageBody,
        MAX_FORWARDED_FROM_BYTES, MAX_FORWARD_ORIGIN_GROUP_BYTES,
    };

    fn chat_forward(bytes: &[u8]) -> Option<Forward> {
        match parse_body(bytes) {
            MessageBody::Chat { forward, .. } => forward,
            other => panic!("not a chat: {other:?}"),
        }
    }

    fn full() -> Forward {
        Forward {
            author: Some("Alice".into()),
            origin: Some(ForwardOrigin {
                group_id_b64: "Z3JvdXAtaWQ=".into(),
                message_id: 41,
            }),
        }
    }

    #[test]
    fn a_forward_round_trips_with_name_and_origin() {
        let bytes = compose_forward("hello", Vec::new(), &full()).unwrap();
        assert_eq!(chat_forward(&bytes), Some(full()));
    }

    #[test]
    fn a_plain_message_carries_no_forward() {
        let bytes = compose("hello", Vec::new()).unwrap();
        assert_eq!(chat_forward(&bytes), None);
    }

    #[test]
    fn a_forward_is_not_an_operation() {
        let bytes = compose_forward("hello", Vec::new(), &full()).unwrap();
        assert!(matches!(parse_body(&bytes), MessageBody::Chat { .. }));
        // An op that also carries forward fields is that op.
        let json = br#"{"v":1,"text":"","attachments":[],"delete_of":7,"forwarded_from":"Alice"}"#;
        assert!(matches!(
            parse_body(json),
            MessageBody::Delete { target: 7 }
        ));
    }

    #[test]
    fn a_name_alone_is_a_forward_and_an_origin_alone_is_a_forward() {
        let json = br#"{"v":1,"text":"x","attachments":[],"forwarded_from":"Alice"}"#;
        assert_eq!(
            chat_forward(json),
            Some(Forward {
                author: Some("Alice".into()),
                origin: None
            })
        );
        let json = br#"{"v":1,"text":"x","attachments":[],"forward_origin_group":"Z3JvdXA=","forward_origin_message":3}"#;
        assert_eq!(
            chat_forward(json),
            Some(Forward {
                author: None,
                origin: Some(ForwardOrigin {
                    group_id_b64: "Z3JvdXA=".into(),
                    message_id: 3
                })
            })
        );
    }

    #[test]
    fn half_an_origin_is_no_origin() {
        let json = br#"{"v":1,"text":"x","attachments":[],"forwarded_from":"Alice","forward_origin_group":"Z3JvdXA="}"#;
        assert_eq!(chat_forward(json).unwrap().origin, None);
        let json = br#"{"v":1,"text":"x","attachments":[],"forwarded_from":"Alice","forward_origin_message":3}"#;
        assert_eq!(chat_forward(json).unwrap().origin, None);
        // Half an origin with no name is no forward at all.
        let json = br#"{"v":1,"text":"x","attachments":[],"forward_origin_message":3}"#;
        assert_eq!(chat_forward(json), None);
    }

    #[test]
    fn an_over_long_name_is_dropped_alone_on_parse_and_truncated_on_compose() {
        let long = "a".repeat(MAX_FORWARDED_FROM_BYTES + 1);
        let json = format!(
            r#"{{"v":1,"text":"x","attachments":[],"forwarded_from":"{long}","forward_origin_group":"Z3JvdXA=","forward_origin_message":3}}"#
        );
        let f = chat_forward(json.as_bytes()).unwrap();
        assert_eq!(f.author, None);
        assert!(f.origin.is_some());
        let composed = compose_forward(
            "x",
            Vec::new(),
            &Forward {
                author: Some("\u{0431}".repeat(200)),
                origin: None,
            },
        )
        .unwrap();
        let author = chat_forward(&composed).unwrap().author.unwrap();
        assert!(author.len() <= MAX_FORWARDED_FROM_BYTES);
        assert!(author.chars().all(|c| c == '\u{0431}'));
    }

    #[test]
    fn an_over_long_origin_group_drops_the_origin_on_both_sides() {
        let long = "g".repeat(MAX_FORWARD_ORIGIN_GROUP_BYTES + 1);
        let json = format!(
            r#"{{"v":1,"text":"x","attachments":[],"forwarded_from":"Alice","forward_origin_group":"{long}","forward_origin_message":3}}"#
        );
        assert_eq!(chat_forward(json.as_bytes()).unwrap().origin, None);
        let composed = compose_forward(
            "x",
            Vec::new(),
            &Forward {
                author: Some("Alice".into()),
                origin: Some(ForwardOrigin {
                    group_id_b64: long,
                    message_id: 3,
                }),
            },
        )
        .unwrap();
        assert_eq!(chat_forward(&composed).unwrap().origin, None);
    }

    #[test]
    fn a_wrong_typed_field_is_dropped_alone_and_the_message_survives() {
        let json = br#"{"v":1,"text":"still here","attachments":[],"forwarded_from":42,"forward_origin_group":"Z3JvdXA=","forward_origin_message":"nine"}"#;
        match parse_body(json) {
            MessageBody::Chat { text, forward, .. } => {
                assert_eq!(text, "still here");
                assert_eq!(forward, None);
            },
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn a_forward_and_a_reply_can_share_an_envelope_on_parse() {
        let json = br#"{"v":1,"text":"x","attachments":[],"forwarded_from":"Alice","reply_to":5}"#;
        match parse_body(json) {
            MessageBody::Chat { reply, forward, .. } => {
                assert_eq!(reply.unwrap().target, 5);
                assert_eq!(forward.unwrap().author.as_deref(), Some("Alice"));
            },
            other => panic!("{other:?}"),
        }
    }
}

#[cfg(test)]
mod resend_tests {
    use super::{
        compose, compose_channel_invite, compose_chat, compose_forward, compose_reply,
        encrypt_attachment, fuzz_api, parse_body, AttachmentRef, Forward, ForwardOrigin,
        MessageBody, Reply, ResendOrigin, B64, MAX_CHANNEL_INVITE_BYTES,
        MAX_RESEND_ORIGIN_GROUP_BYTES,
    };
    use base64::Engine as _;

    fn chat_resend(bytes: &[u8]) -> Option<ResendOrigin> {
        match parse_body(bytes) {
            MessageBody::Chat { resend, .. } => resend,
            other => panic!("not a chat: {other:?}"),
        }
    }

    fn marker() -> ResendOrigin {
        ResendOrigin {
            group_id_b64: "b2xkLWdyb3Vw".to_string(),
            message_id: 17,
        }
    }

    #[test]
    fn a_marker_round_trips() {
        let bytes = compose_chat("hello", Vec::new(), None, None, Some(&marker())).unwrap();
        assert_eq!(chat_resend(&bytes), Some(marker()));
        assert!(fuzz_api::resend_within_bounds(&bytes));
    }

    #[test]
    fn the_existing_composers_carry_no_marker() {
        assert_eq!(chat_resend(&compose("x", Vec::new()).unwrap()), None);
        let reply = Reply {
            target: 1,
            author: None,
            excerpt: None,
        };
        assert_eq!(
            chat_resend(&compose_reply("x", Vec::new(), &reply).unwrap()),
            None
        );
        let forward = Forward {
            author: Some("Alice".to_string()),
            origin: None,
        };
        assert_eq!(
            chat_resend(&compose_forward("x", Vec::new(), &forward).unwrap()),
            None
        );
        // And an unmarked message serialises no marker key at all.
        let json = String::from_utf8(compose("x", Vec::new()).unwrap()).unwrap();
        assert!(!json.contains("resend_origin"));
    }

    #[test]
    fn half_a_marker_is_dropped_and_the_message_survives() {
        for json in [
            br#"{"v":1,"text":"kept","attachments":[],"resend_origin_group":"b2xk"}"#.as_slice(),
            br#"{"v":1,"text":"kept","attachments":[],"resend_origin_message":3}"#.as_slice(),
            br#"{"v":1,"text":"kept","attachments":[],"resend_origin_group":"","resend_origin_message":3}"#
                .as_slice(),
        ] {
            match parse_body(json) {
                MessageBody::Chat { text, resend, .. } => {
                    assert_eq!(text, "kept");
                    assert_eq!(resend, None);
                }
                other => panic!("{other:?}"),
            }
        }
    }

    #[test]
    fn an_over_long_group_is_dropped_on_parse_and_not_carried_on_compose() {
        let at_bound = "g".repeat(MAX_RESEND_ORIGIN_GROUP_BYTES);
        let json = format!(
            r#"{{"v":1,"text":"x","attachments":[],"resend_origin_group":"{at_bound}","resend_origin_message":3}}"#
        );
        assert_eq!(
            chat_resend(json.as_bytes()).map(|r| r.group_id_b64),
            Some(at_bound)
        );
        let long = "g".repeat(MAX_RESEND_ORIGIN_GROUP_BYTES + 1);
        let json = format!(
            r#"{{"v":1,"text":"x","attachments":[],"resend_origin_group":"{long}","resend_origin_message":3}}"#
        );
        assert_eq!(chat_resend(json.as_bytes()), None);
        for group_id_b64 in [long, String::new()] {
            let over = ResendOrigin {
                group_id_b64,
                message_id: 3,
            };
            let composed = compose_chat("x", Vec::new(), None, None, Some(&over)).unwrap();
            assert_eq!(chat_resend(&composed), None);
            assert!(!String::from_utf8(composed)
                .unwrap()
                .contains("resend_origin"));
        }
    }

    #[test]
    fn a_marker_rides_beside_attachments_a_reply_and_a_forward() {
        let enc = encrypt_attachment(b"media bytes").unwrap();
        let attachment = AttachmentRef::from_encrypted(
            &enc,
            11,
            Some("image/png".to_string()),
            Some("a.png".to_string()),
        );
        let reply = Reply {
            target: 5,
            author: Some("Bob".to_string()),
            excerpt: Some("what he said".to_string()),
        };
        let forward = Forward {
            author: Some("Alice".to_string()),
            origin: Some(ForwardOrigin {
                group_id_b64: "Z3JvdXA=".to_string(),
                message_id: 41,
            }),
        };
        let bytes = compose_chat(
            "caption",
            vec![attachment.clone()],
            Some(&reply),
            Some(&forward),
            Some(&marker()),
        )
        .unwrap();
        assert_eq!(
            parse_body(&bytes),
            MessageBody::Chat {
                text: "caption".to_string(),
                attachments: vec![attachment],
                reply: Some(reply),
                forward: Some(forward),
                resend: Some(marker()),
                channel_invite: None,
            }
        );
        assert!(fuzz_api::resend_within_bounds(&bytes));
        assert!(fuzz_api::reply_within_bounds(&bytes));
        assert!(fuzz_api::forward_within_bounds(&bytes));
    }

    #[test]
    fn a_marker_is_not_a_forward() {
        let bytes = compose_chat("x", Vec::new(), None, None, Some(&marker())).unwrap();
        assert!(matches!(
            parse_body(&bytes),
            MessageBody::Chat { forward: None, .. }
        ));
    }

    #[test]
    fn an_operation_with_a_marker_is_still_that_operation() {
        let json = br#"{"v":1,"text":"","attachments":[],"delete_of":7,"resend_origin_group":"b2xk","resend_origin_message":3}"#;
        assert_eq!(parse_body(json), MessageBody::Delete { target: 7 });
        let json = br#"{"v":1,"text":"new","edit_of":9,"resend_origin_group":"b2xk","resend_origin_message":3}"#;
        assert_eq!(
            parse_body(json),
            MessageBody::Edit {
                target: 9,
                text: "new".to_string()
            }
        );
        let json =
            br#"{"v":1,"read_up_to":4,"resend_origin_group":"b2xk","resend_origin_message":3}"#;
        assert_eq!(parse_body(json), MessageBody::ReadReceipt { up_to: 4 });
    }

    #[test]
    fn a_wrong_type_loses_the_marker_alone() {
        for json in [
            br#"{"v":1,"text":"still here","attachments":[],"resend_origin_group":42,"resend_origin_message":3}"#
                .as_slice(),
            br#"{"v":1,"text":"still here","attachments":[],"resend_origin_group":"b2xk","resend_origin_message":"nine"}"#
                .as_slice(),
            br#"{"v":1,"text":"still here","attachments":[],"resend_origin_group":["b2xk"],"resend_origin_message":{"id":3}}"#
                .as_slice(),
        ] {
            match parse_body(json) {
                MessageBody::Chat { text, resend, .. } => {
                    assert_eq!(text, "still here");
                    assert_eq!(resend, None);
                }
                other => panic!("{other:?}"),
            }
            assert!(fuzz_api::resend_within_bounds(json));
        }
    }

    // --- ADR-0087: channel invitation -------------------------------------

    #[test]
    fn a_channel_invitation_round_trips_beside_its_text() {
        let card = vec![0x5A; 300];
        let bytes = compose_channel_invite("Join us", &card).unwrap();
        match parse_body(&bytes) {
            MessageBody::Chat {
                text,
                channel_invite,
                ..
            } => {
                assert_eq!(text, "Join us");
                assert_eq!(channel_invite, Some(card));
            },
            other => panic!("expected Chat, got {other:?}"),
        }
        assert!(fuzz_api::channel_invite_within_bounds(&bytes));
        let at_bound = vec![1u8; MAX_CHANNEL_INVITE_BYTES];
        assert!(compose_channel_invite("", &at_bound).is_ok());
        assert!(compose_channel_invite("", &[]).is_err());
        assert!(compose_channel_invite("", &vec![1u8; MAX_CHANNEL_INVITE_BYTES + 1]).is_err());
    }

    #[test]
    fn a_bad_channel_invitation_is_dropped_alone() {
        let over = B64.encode(vec![1u8; MAX_CHANNEL_INVITE_BYTES + 1]);
        for field in [
            r#""not base64!""#.to_string(),
            r#""""#.to_string(),
            "42".to_string(),
            format!("\"{over}\""),
        ] {
            let json = format!(r#"{{"v":1,"text":"hi","channel_invite":{field}}}"#);
            match parse_body(json.as_bytes()) {
                MessageBody::Chat {
                    text,
                    channel_invite,
                    ..
                } => {
                    assert_eq!(text, "hi", "{field}");
                    assert_eq!(channel_invite, None, "{field}");
                },
                other => panic!("expected Chat, got {other:?}"),
            }
        }
        // An op that also carries a card is that op.
        let json = br#"{"v":1,"delete_of":4,"channel_invite":"AQ=="}"#;
        assert_eq!(parse_body(json), MessageBody::Delete { target: 4 });
    }
}

#[cfg(test)]
mod call_ended_tests {
    use super::{
        compose_call_ended, fuzz_api, is_call_link_id, parse_body, MessageBody, WIRE_VERSION,
    };
    use proptest::prelude::*;

    #[test]
    fn a_call_ended_op_round_trips_and_carries_nothing_else() {
        let wire = compose_call_ended("Ab3_-x9Z").unwrap();
        assert_eq!(
            wire,
            br#"{"v":1,"text":"","call_ended":"Ab3_-x9Z"}"#.to_vec()
        );
        assert_eq!(
            parse_body(&wire),
            MessageBody::CallEnded {
                link_id: "Ab3_-x9Z".into()
            }
        );
    }

    #[test]
    fn compose_refuses_anything_but_a_link_id() {
        for bad in [
            "",
            "Ab3_-x9",
            "Ab3_-x9Z0",
            "Ab3+-x9Z",
            "Ab3/-x9Z",
            "Ab3=-x9Z",
            "Ab3 -x9Z",
            "Ab3_-x9\u{e9}",
        ] {
            assert!(!is_call_link_id(bad), "{bad}");
            assert!(compose_call_ended(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn a_bad_call_ended_value_is_dropped_whole() {
        let unsupported = MessageBody::Unsupported {
            version: WIRE_VERSION,
        };
        // (`null` reads as an absent field, as for every ADR-0092 op.)
        for field in [r#""short""#, "42", r#""Ab3+-x9Z""#, r#"["Ab3_-x9Z"]"#] {
            let json = format!(r#"{{"v":1,"call_ended":{field}}}"#);
            assert_eq!(parse_body(json.as_bytes()), unsupported, "{field}");
            // With text, the message is that text.
            let json = format!(r#"{{"v":1,"text":"hi","call_ended":{field}}}"#);
            assert!(
                matches!(parse_body(json.as_bytes()), MessageBody::Chat { ref text, .. } if text == "hi"),
                "{field}"
            );
        }
    }

    #[test]
    fn call_ended_beside_another_op_or_content_is_not_call_ended() {
        let two_ops = br#"{"v":1,"call_ended":"Ab3_-x9Z","delete_of":3}"#;
        assert!(!matches!(
            parse_body(two_ops),
            MessageBody::CallEnded { .. }
        ));
        let with_content = br#"{"v":1,"call_ended":"Ab3_-x9Z","location":{"lat":1,"lon":1}}"#;
        assert_eq!(
            parse_body(with_content),
            MessageBody::Unsupported {
                version: WIRE_VERSION
            }
        );
    }

    #[test]
    fn a_link_id_never_carries_the_secret_shape() {
        // A whole `/c/<id>#<secret>` tail is not an id.
        assert!(!is_call_link_id("Ab3_-x9Z#0123456789abcdef"));
    }

    proptest! {
        #[test]
        fn every_link_id_round_trips(id in "[A-Za-z0-9_-]{8}") {
            prop_assert!(is_call_link_id(&id));
            let wire = compose_call_ended(&id).unwrap();
            prop_assert_eq!(parse_body(&wire), MessageBody::CallEnded { link_id: id.clone() });
            prop_assert!(fuzz_api::call_ended_within_bounds(&wire));
        }

        #[test]
        fn the_oracle_holds_on_arbitrary_values(v in ".{0,12}") {
            let json = serde_json::json!({"v": 1, "call_ended": v}).to_string();
            prop_assert!(fuzz_api::call_ended_within_bounds(json.as_bytes()));
        }
    }
}
