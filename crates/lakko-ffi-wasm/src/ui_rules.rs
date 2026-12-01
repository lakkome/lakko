// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Presentation rules the three clients must agree on — wasm-bindgen surface.
//!
//! Mirror of `lakko-ffi-uniffi/src/ui_rules.rs` over the same
//! [`lakko_ui_rules`] core. `docs/ux/navigation.md` requires that the rules
//! deciding what a person sees — the order of the one conversation list,
//! whether a typed string is worth a network lookup — exist ONCE rather than
//! as three translations of a paragraph.
//!
//! Nothing here touches a screen, a store or the network. A client maps what
//! it already holds into these types, asks, and renders the answer.

use lakko_ui_rules::av_align::{
    av_align_capability as rust_av_align_capability, AvAlign as RustAvAlign,
    AvAudioReading as RustAvAudioReading, AvAudioReason as RustAvAudioReason,
    AvCapability as RustAvCapability, AvPlan as RustAvPlan, AvReadings as RustAvReadings,
    AvVideoPlan as RustAvVideoPlan, AvVideoReading as RustAvVideoReading,
    AvVideoReason as RustAvVideoReason, AV_DEAD_BAND_MS, AV_READING_MS, AV_SOUND_WAIT_MAX_MS,
};
use lakko_ui_rules::call_bar::{
    call_bar_status as rust_call_bar_status, call_bar_visibility as rust_call_bar_visibility,
    CallBar as RustCallBar, CallBarPhase as RustCallBarPhase, CallBarStatus as RustCallBarStatus,
};
use lakko_ui_rules::call_group::{
    call_grid as rust_call_grid, call_stage as rust_call_stage,
    middle_sender_wanted as rust_middle_sender_wanted, ringback_plays as rust_ringback_plays,
    tile_video_quality as rust_tile_video_quality, CallGrid as RustCallGrid,
    StageCandidate as RustStageCandidate, TileVideoQuality as RustTileVideoQuality,
    LIGHT_MAX_WIDTH_PX, MAIN_MIN_WIDTH_PX, MIDDLE_SENDER_MIN_PEOPLE,
};
use lakko_ui_rules::capture::call_holds_capture as rust_call_holds_capture;
use lakko_ui_rules::conversation::{
    order_conversations as rust_order_conversations, ConversationKind as RustConversationKind,
    ConversationRow as RustConversationRow,
};
use lakko_ui_rules::folder::{
    folder_matches as rust_folder_matches,
    order_conversations_in_folder as rust_order_conversations_in_folder,
    FolderRule as RustFolderRule,
};
use lakko_ui_rules::info::{
    channel_info_sections as rust_channel_info_sections,
    deleted_person_info_sections as rust_deleted_person_info_sections,
    group_info_sections as rust_group_info_sections, info_target as rust_info_target,
    person_info_sections as rust_person_info_sections,
    ChannelInfoCapabilities as RustChannelInfoCapabilities, ChannelRole as RustChannelRole,
    GroupInfoCapabilities as RustGroupInfoCapabilities, InfoTarget as RustInfoTarget,
    PersonInfoCapabilities as RustPersonInfoCapabilities,
};
use lakko_ui_rules::layer_display::{
    LayerDisplay as RustLayerDisplay, LayerDisplayCounters as RustLayerDisplayCounters,
    ShownLayer as RustShownLayer, FIRST_FRAME_GRACE_MS, FULL_STALL_MS, FULL_STEADY_MS,
    LAYER_TICK_MS, LIGHT_FRESH_MS,
};
use lakko_ui_rules::lookup::{
    bare_name as rust_bare_name, looks_like_a_name as rust_looks_like_a_name,
};
use lakko_ui_rules::media_mosaic::{
    media_mosaic as rust_media_mosaic, MediaMosaic as RustMediaMosaic, MediaSize as RustMediaSize,
    MOSAIC_GAP, MOSAIC_MAX_ITEMS,
};
use lakko_ui_rules::pin_order::{
    pin_can_move as rust_pin_can_move, pin_order_after_move as rust_pin_order_after_move,
    pin_order_after_pin as rust_pin_order_after_pin,
    pin_order_after_unpin as rust_pin_order_after_unpin,
};
use lakko_ui_rules::ring::{
    remaining_ring_ms as rust_remaining_ring_ms, ring_decision as rust_ring_decision,
    RingDecision as RustRingDecision, CALL_RING_WINDOW_MS,
};
use lakko_ui_rules::speaking::{
    SpeakingTracker as RustSpeakingTracker, FLOOR_ONSET_MS, RING_OFF_MS, RING_ON_MS,
    SPEAKING_LEVEL, SPEAKING_LEVEL_MAX, SPEAKING_LEVEL_MIN,
};
use lakko_ui_rules::visibility::{
    choose_mode as rust_choose_mode, exclude_contact_under_all as rust_exclude_contact_under_all,
    exclude_scope_under_all as rust_exclude_scope_under_all,
    set_contact_chosen as rust_set_contact_chosen, set_contacts_form as rust_set_contacts_form,
    set_contacts_of_contacts as rust_set_contacts_of_contacts, set_groups as rust_set_groups,
    set_groups_form as rust_set_groups_form, set_scope_chosen as rust_set_scope_chosen,
};
use wasm_bindgen::prelude::*;

use crate::scoped_discovery::{
    flat_contact_ids, ContactsForm, GroupsForm, Refusal, ScopeId, VisibilityMode, VisibilitySetting,
};
use lakko_contacts::visibility::{contact_account_id, ScopeId as RustScopeId};

/// Which screen a conversation row opens.
///
/// Carried so a client can route a tap, and for nothing else. The list itself
/// says nothing about which kind a row is — no badge, no label, no differing
/// avatar — because a person who subscribed to a channel knows they subscribed
/// to a channel.
#[wasm_bindgen(js_name = ConversationKind)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ConversationKind {
    /// A one-to-one conversation.
    Chat = 0,
    /// A group conversation.
    Group = 1,
    /// A channel this person subscribes to.
    Channel = 2,
}

impl From<ConversationKind> for RustConversationKind {
    fn from(k: ConversationKind) -> Self {
        match k {
            ConversationKind::Chat => Self::Chat,
            ConversationKind::Group => Self::Group,
            ConversationKind::Channel => Self::Channel,
        }
    }
}

/// One row of the merged list, reduced to what the order reads.
///
/// Deliberately far smaller than the row the web client actually draws: the
/// order reads six fields and nothing else, so an avatar, a preview, an unread
/// count and a handle to open all stay on the JS side where they already are.
///
/// A constructible class rather than six parallel arrays, following
/// [`crate::contacts::BeaconObservation`] — the house shape for a small record
/// crossing this boundary. Parallel arrays would let the lengths diverge
/// silently and would need a sentinel for the absent timestamp that
/// `undefined` already expresses.
#[wasm_bindgen]
#[derive(Clone, Debug, PartialEq, Eq)]
#[allow(clippy::struct_excessive_bools)]
pub struct ConversationRow {
    id: String,
    kind: ConversationKind,
    title: String,
    last_activity_ms: Option<i64>,
    pinned: bool,
    archived: bool,
    muted: bool,
    has_unread: bool,
}

#[wasm_bindgen]
impl ConversationRow {
    /// Build one row from what the client already holds.
    ///
    /// `lastActivityMs` is when the last thing a person can SEE happened, in
    /// unix milliseconds (BigInt on the JS side), or `undefined` for a
    /// conversation nothing has happened in yet. A row that draws nothing does
    /// not move a conversation to the top: a signal nobody sees is not
    /// activity.
    ///
    /// `muted` and `hasUnread` (ADR-0058) are read only by the folder rule;
    /// both are optional and default to `false`, so a six-argument call
    /// stays valid. `hasUnread` means what the unread badge means: something
    /// unread, or a manual "mark as unread".
    #[wasm_bindgen(constructor)]
    #[must_use]
    #[allow(clippy::too_many_arguments, clippy::fn_params_excessive_bools)]
    pub fn new(
        id: String,
        kind: ConversationKind,
        title: String,
        last_activity_ms: Option<i64>,
        pinned: bool,
        archived: bool,
        muted: Option<bool>,
        has_unread: Option<bool>,
    ) -> Self {
        Self {
            id,
            kind,
            title,
            last_activity_ms,
            pinned,
            archived,
            muted: muted.unwrap_or(false),
            has_unread: has_unread.unwrap_or(false),
        }
    }

    /// Muted by this person.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn muted(&self) -> bool {
        self.muted
    }

    /// Something unread in it, or marked unread by hand.
    #[wasm_bindgen(getter, js_name = hasUnread)]
    #[must_use]
    pub fn has_unread(&self) -> bool {
        self.has_unread
    }

    /// Stable within a kind; `(kind, id)` is unique in the list.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn id(&self) -> String {
        self.id.clone()
    }

    /// Which screen the row opens.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn kind(&self) -> ConversationKind {
        self.kind
    }

    /// What the row is called. Read only to break a tie.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn title(&self) -> String {
        self.title.clone()
    }

    /// When the last thing a person can see happened, or `undefined`.
    #[wasm_bindgen(getter, js_name = lastActivityMs)]
    #[must_use]
    pub fn last_activity_ms(&self) -> Option<i64> {
        self.last_activity_ms
    }

    /// Pinned by this person.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn pinned(&self) -> bool {
        self.pinned
    }

    /// Archived by this person.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn archived(&self) -> bool {
        self.archived
    }
}

impl From<ConversationRow> for RustConversationRow {
    fn from(r: ConversationRow) -> Self {
        Self {
            id: r.id,
            kind: r.kind.into(),
            title: r.title,
            last_activity_ms: r.last_activity_ms,
            pinned: r.pinned,
            archived: r.archived,
            muted: r.muted,
            has_unread: r.has_unread,
        }
    }
}

/// Order the one conversation list: pinned first, archived last, newest
/// between.
///
/// `pinOrder` is the synced conversation order mapped to row ids, top first;
/// it orders the pinned rows only, and a pinned row it does not name sits
/// above the named ones (`docs/ux/navigation.md` section 2.2.1).
///
/// Returns the input INDICES in display order rather than the rows themselves,
/// so the caller reorders the array it already holds instead of marshalling
/// every avatar and preview across this boundary twice to learn an order.
///
/// The order is total: two conversations nothing has happened in yet still
/// order the same way on every call, so an unrelated refresh never reshuffles
/// the list.
///
/// Each [`ConversationRow`] in the array is consumed by this call and must not
/// be used afterwards — build them at the call site from the rows you are
/// sorting, which is what the fresh-`lastActivityMs` reading requires anyway.
#[wasm_bindgen(js_name = orderConversations)]
#[must_use]
pub fn order_conversations(rows: Vec<ConversationRow>, pin_order: Option<Vec<String>>) -> Vec<u32> {
    let rust: Vec<RustConversationRow> = rows.into_iter().map(Into::into).collect();
    rust_order_conversations(&rust, &pin_order.unwrap_or_default())
}

/// The pins after pinning `id`: it goes to the top
/// (`docs/ux/navigation.md` section 2.2.1). `stored` is the synced list (the
/// `ConversationOrder` register in All chats, the folder's pin list inside a
/// folder) mapped to row ids; entries this device does not show keep their
/// places. `shown` is the pins as the list draws them. The result is the
/// whole list to write.
#[wasm_bindgen(js_name = pinOrderAfterPin)]
#[must_use]
pub fn pin_order_after_pin(stored: Vec<String>, shown: Vec<String>, id: &str) -> Vec<String> {
    rust_pin_order_after_pin(&stored, &shown, id)
}

/// The pins after unpinning `id`; the others keep their order.
#[wasm_bindgen(js_name = pinOrderAfterUnpin)]
#[must_use]
pub fn pin_order_after_unpin(stored: Vec<String>, shown: Vec<String>, id: &str) -> Vec<String> {
    rust_pin_order_after_unpin(&stored, &shown, id)
}

/// The pins after moving the pin `id` to `to_index` among the SHOWN pins
/// (its index after the move; past the end lands last). Move up is
/// `index - 1`, Move down `index + 1`. An id that is not shown as a pin
/// leaves the list as it was.
#[wasm_bindgen(js_name = pinOrderAfterMove)]
#[must_use]
pub fn pin_order_after_move(
    stored: Vec<String>,
    shown: Vec<String>,
    id: &str,
    to_index: u32,
) -> Vec<String> {
    rust_pin_order_after_move(&stored, &shown, id, to_index)
}

/// Whether the shown pin `id` offers Move up (`up`) or Move down.
#[wasm_bindgen(js_name = pinCanMove)]
#[must_use]
pub fn pin_can_move(shown: Vec<String>, id: &str, up: bool) -> bool {
    rust_pin_can_move(&shown, id, up)
}

/// A chat folder's rule in row terms (ADR-0058 section 6).
///
/// `includeKinds` / `excludeFlags` are the folder's bits as the synced
/// state returns them (include: bit0 one-to-one, bit1 groups, bit2
/// channels; exclude: bit0 muted, bit1 read, bit2 archived). `included` /
/// `excluded` are the row ids the client maps the folder's hand-added and
/// hand-excluded references to.
#[wasm_bindgen]
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FolderRule {
    inner: RustFolderRule,
}

#[wasm_bindgen]
impl FolderRule {
    /// Build the rule.
    #[wasm_bindgen(constructor)]
    #[must_use]
    pub fn new(
        include_kinds: u32,
        exclude_flags: u32,
        included: Vec<String>,
        excluded: Vec<String>,
    ) -> Self {
        Self {
            inner: RustFolderRule {
                include_kinds,
                exclude_flags,
                included,
                excluded,
            },
        }
    }
}

/// Whether `row` is in the folder: excluded by hand beats everything; then
/// included by kind toggle or by hand; then not muted / read / archived
/// while the matching exclude toggle is on (`docs/ux/chat-folders.md` 3.2).
/// Borrows both arguments; neither is consumed.
#[wasm_bindgen(js_name = folderMatches)]
#[must_use]
pub fn folder_matches(folder: &FolderRule, row: &ConversationRow) -> bool {
    rust_folder_matches(&folder.inner, &row.clone().into())
}

/// Order a folder's rows: the folder's own pins first in their stored
/// order (`folderPins` are row ids; unknown ids skipped), then the
/// `orderConversations` rule with the global pin ignored. Returns input
/// indices, every row exactly once. Consumes the rows, like
/// `orderConversations`.
#[wasm_bindgen(js_name = orderConversationsInFolder)]
#[must_use]
pub fn order_conversations_in_folder(
    rows: Vec<ConversationRow>,
    folder_pins: Vec<String>,
) -> Vec<u32> {
    let rust: Vec<RustConversationRow> = rows.into_iter().map(Into::into).collect();
    rust_order_conversations_in_folder(&rust, &folder_pins)
}

/// Strip the leading `@` people type and no namespace stores.
#[wasm_bindgen(js_name = bareName)]
#[must_use]
pub fn bare_name(typed: &str) -> String {
    rust_bare_name(typed)
}

/// Whether a typed string is worth spending a network lookup on.
///
/// The predicate is the canonical username rule the discovery blinder itself
/// enforces, not a copy of it: asking here is the difference between a quiet
/// "type the whole name" and making a person pay a proof of work to be told
/// no.
///
/// It is NOT a check that the name exists — it cannot be. The server evaluates
/// a blinded name without learning it, so it answers only "does this exact
/// name exist" and nothing about prefixes. A client must offer this as "look
/// up the whole name", never as a list of partial matches.
#[wasm_bindgen(js_name = looksLikeAName)]
#[must_use]
pub fn looks_like_a_name(typed: &str) -> bool {
    rust_looks_like_a_name(typed)
}

/// The name prefilled for a guest joining a call from a link:
/// "<adjective> <animal>". `random` is any random 32-bit value from the
/// caller (`crypto.getRandomValues`), enough to reach every pair.
#[wasm_bindgen(js_name = guestName)]
#[must_use]
pub fn guest_name(random: u32) -> String {
    lakko_ui_rules::guest_name::guest_name(u64::from(random))
}

/// The letters drawn in an avatar without a photo: the first letter of each
/// of the first two words, or the first two letters of a one-word name, in
/// upper case; at most two grapheme clusters; empty when nothing in the name
/// is a letter, digit or emoji (the client then draws its placeholder).
#[wasm_bindgen(js_name = avatarInitials)]
#[must_use]
pub fn avatar_initials(name: &str) -> String {
    lakko_ui_rules::initials::avatar_initials(name)
}

/// The list column's width in the wide layout of `windowWidth` (whole points
/// or dp), at most `max`: `clamp(240, window - 72 - 380, max)`, never below
/// 240 even when the window is too narrow for both columns or `max` is below
/// 240 (`docs/ux/navigation.md` 9.2). See
/// [`lakko_ui_rules::split_layout::split_list_width`].
#[wasm_bindgen(js_name = splitListWidth)]
#[must_use]
pub fn split_list_width(window_width: u32, max: u32) -> u32 {
    lakko_ui_rules::split_layout::split_list_width(window_width, max)
}

/// Width of the navigation rail in the wide layout
/// (`docs/ux/navigation.md` 9.2). Chosen.
#[wasm_bindgen(js_name = splitRailWidth)]
#[must_use]
pub fn split_rail_width() -> u32 {
    lakko_ui_rules::split_layout::SPLIT_RAIL_WIDTH
}

/// The width the content column keeps while the list column can still give
/// way (`docs/ux/navigation.md` 9.2). Chosen.
#[wasm_bindgen(js_name = splitContentMinWidth)]
#[must_use]
pub fn split_content_min_width() -> u32 {
    lakko_ui_rules::split_layout::SPLIT_CONTENT_MIN_WIDTH
}

/// The narrowest the list column ever is (`docs/ux/navigation.md` 9.2).
/// Chosen.
#[wasm_bindgen(js_name = splitListMinWidth)]
#[must_use]
pub fn split_list_min_width() -> u32 {
    lakko_ui_rules::split_layout::SPLIT_LIST_MIN_WIDTH
}

/// The list column's width when there is room, for Chats and Contacts
/// (`docs/ux/navigation.md` 9.2). Chosen.
#[wasm_bindgen(js_name = splitListMaxWidth)]
#[must_use]
pub fn split_list_max_width() -> u32 {
    lakko_ui_rules::split_layout::SPLIT_LIST_MAX_WIDTH
}

/// The list column's width when there is room, for the Settings section list
/// (`docs/ux/navigation.md` 9.2). Chosen.
#[wasm_bindgen(js_name = splitSettingsMaxWidth)]
#[must_use]
pub fn split_settings_max_width() -> u32 {
    lakko_ui_rules::split_layout::SPLIT_SETTINGS_MAX_WIDTH
}

/// What the conversation panel draws around its archived conversations
/// (`docs/ux/navigation.md` 2.2 step 3), as counts over the ordered rows:
/// rows `0..topCount` are not archived, rows `topCount..` are archived.
/// See [`lakko_ui_rules::archived_section`].
#[wasm_bindgen]
#[derive(Debug, Clone, Copy)]
pub struct ArchivedSection {
    inner: lakko_ui_rules::archived_section::ArchivedSection,
}

#[wasm_bindgen]
impl ArchivedSection {
    /// The list shown: `"chats"` or `"archive"`.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn view(&self) -> String {
        match self.inner.view {
            lakko_ui_rules::archived_section::ArchivedView::Chats => "chats".to_owned(),
            lakko_ui_rules::archived_section::ArchivedView::Archive => "archive".to_owned(),
        }
    }

    /// Rows that are not archived (with the pins).
    #[wasm_bindgen(getter, js_name = topCount)]
    #[must_use]
    pub fn top_count(&self) -> u32 {
        self.inner.top_count
    }

    /// Archived rows, after `topCount`.
    #[wasm_bindgen(getter, js_name = archivedCount)]
    #[must_use]
    pub fn archived_count(&self) -> u32 {
        self.inner.archived_count
    }

    /// Chats view, no search: the "Archived" bar at the bottom of the panel.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn bar(&self) -> bool {
        self.inner.bar
    }

    /// Chats view, searching: archived matches under a divider.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn divider(&self) -> bool {
        self.inner.divider
    }
}

/// Split the ordered conversation list around its archived conversations.
/// `archived` and `pinned` are one byte per ordered row, non-zero for true;
/// `pinned` is the pin of the view shown (the folder's own pin inside a
/// folder) and a missing entry reads as not pinned. `archiveOpen`: the person
/// opened the archive from the bar.
#[wasm_bindgen(js_name = archivedSection)]
#[must_use]
pub fn archived_section(
    archived: &[u8],
    pinned: &[u8],
    searching: bool,
    archive_open: bool,
) -> ArchivedSection {
    let rows: Vec<lakko_ui_rules::archived_section::ArchivedSectionRow> = archived
        .iter()
        .enumerate()
        .map(
            |(i, a)| lakko_ui_rules::archived_section::ArchivedSectionRow {
                archived: *a != 0,
                pinned: pinned.get(i).is_some_and(|p| *p != 0),
            },
        )
        .collect();
    ArchivedSection {
        inner: lakko_ui_rules::archived_section::archived_section(&rows, searching, archive_open),
    }
}

/// What follows the first comments under a collapsed channel post
/// (`docs/ux/group-and-channel-privacy.md` 13.2): never a count of comments
/// this reader hides. `kind` is `nothing`, `count`, `unknown` or `comment`;
/// `count` is set on `count` only.
#[wasm_bindgen]
#[derive(Debug, Clone, Copy)]
pub struct CollapsedComments {
    inner: lakko_ui_rules::comments::CollapsedComments,
}

#[wasm_bindgen]
impl CollapsedComments {
    /// `nothing`, `count`, `unknown` or `comment`.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn kind(&self) -> String {
        use lakko_ui_rules::comments::CollapsedComments as Rust;
        match self.inner {
            Rust::Nothing => "nothing",
            Rust::Count(_) => "count",
            Rust::Unknown => "unknown",
            Rust::Comment => "comment",
        }
        .to_owned()
    }

    /// How many more, on `count`; `undefined` otherwise.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn count(&self) -> Option<u32> {
        match self.inner {
            lakko_ui_rules::comments::CollapsedComments::Count(n) => Some(n),
            _ => None,
        }
    }
}

/// The collapsed comment line. `visible`: the comments read that this reader
/// shows; `rowsRead`: every row the service returned; `firstPageRead`;
/// `moreRows`: the last page was full; `serverCount`: the service's count,
/// `undefined` before it answered.
#[wasm_bindgen(js_name = collapsedComments)]
#[must_use]
pub fn collapsed_comments(
    visible: u32,
    rows_read: u32,
    first_page_read: bool,
    more_rows: bool,
    server_count: Option<f64>,
) -> CollapsedComments {
    // A JS number; a negative or non-finite count reads as none answered.
    #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
    let server = server_count
        .filter(|c| c.is_finite() && *c >= 0.0)
        .map(|c| c as u64);
    CollapsedComments {
        inner: lakko_ui_rules::comments::collapsed_comments(
            visible,
            rows_read,
            first_page_read,
            more_rows,
            server,
        ),
    }
}

/// What kind of channel read produced the records
/// (`docs/ux/channel-notifications.md` section 2). See
/// [`lakko_ui_rules::channel_notify`].
#[wasm_bindgen(js_name = ChannelReadKind)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ChannelReadKind {
    /// An ordinary read of posts that arrived since the last one.
    Ongoing = 0,
    /// The first read after subscribing: its newest post may notify while it
    /// is less than an hour old, nothing else.
    FirstAfterSubscribe = 1,
    /// Any other history refetch (joined as a publisher, a dropped or
    /// restored post log): nothing notifies.
    History = 2,
}

impl From<ChannelReadKind> for lakko_ui_rules::channel_notify::ChannelReadKind {
    fn from(k: ChannelReadKind) -> Self {
        match k {
            ChannelReadKind::Ongoing => Self::Ongoing,
            ChannelReadKind::FirstAfterSubscribe => Self::FirstAfterSubscribe,
            ChannelReadKind::History => Self::History,
        }
    }
}

/// A JS number as a cursor or a time: a negative or non-finite one reads as
/// `0`.
#[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
fn js_count(n: f64) -> u64 {
    if n.is_finite() && n >= 0.0 {
        n as u64
    } else {
        0
    }
}

/// The channel as this device holds it when the records were read.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ChannelNotifyContext {
    inner: lakko_ui_rules::channel_notify::ChannelNotifyContext,
}

#[wasm_bindgen]
impl ChannelNotifyContext {
    /// In order: the channel is muted; it is open and visible on this
    /// device; the newest post cursor read (`0` when none); the cursor this
    /// device stored after its last read (`0` when none); the kind of read;
    /// now, unix milliseconds.
    #[wasm_bindgen(constructor)]
    #[must_use]
    pub fn new(
        muted: bool,
        open_and_visible: bool,
        read_marker: f64,
        last_notified: f64,
        read_kind: ChannelReadKind,
        now_ms: f64,
    ) -> Self {
        Self {
            inner: lakko_ui_rules::channel_notify::ChannelNotifyContext {
                muted,
                open_and_visible,
                read_marker: js_count(read_marker),
                last_notified: js_count(last_notified),
                read_kind: read_kind.into(),
                now_ms: js_count(now_ms),
            },
        }
    }
}

/// Whether one channel record notifies. `newestOfRead`: it is the newest
/// post of the read it came in (matters on the first read after subscribing
/// only).
#[wasm_bindgen(js_name = channelPostNotifies)]
#[must_use]
pub fn channel_post_notifies(
    context: &ChannelNotifyContext,
    cursor: f64,
    is_post: bool,
    own: bool,
    server_ts_ms: f64,
    newest_of_read: bool,
) -> bool {
    lakko_ui_rules::channel_notify::channel_post_notifies(
        &context.inner,
        &lakko_ui_rules::channel_notify::ChannelPostCandidate {
            cursor: js_count(cursor),
            is_post,
            own,
            server_ts_ms: js_count(server_ts_ms),
        },
        newest_of_read,
    )
}

/// Which records of a read notify, and the cursor to store.
#[wasm_bindgen]
#[derive(Clone, Debug)]
pub struct ChannelNotifyBatch {
    inner: lakko_ui_rules::channel_notify::ChannelNotifyBatch,
}

#[wasm_bindgen]
impl ChannelNotifyBatch {
    /// Indices into the records passed, ascending by cursor, each cursor at
    /// most once; show the last one (one notification per channel).
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn notify(&self) -> Vec<u32> {
        self.inner.notify.clone()
    }

    /// The last-notified cursor to store, per device, never synced.
    #[wasm_bindgen(getter, js_name = lastNotified)]
    #[must_use]
    #[allow(clippy::cast_precision_loss)]
    pub fn last_notified(&self) -> f64 {
        self.inner.last_notified as f64
    }
}

/// The channel notification rule over the records of one read. The records
/// are four parallel arrays: `cursors`, `isPost` and `own` (`1` true, else
/// false) and `serverTsMs`. A record an array is short of never notifies.
#[wasm_bindgen(js_name = channelPostsToNotify)]
#[must_use]
pub fn channel_posts_to_notify(
    context: &ChannelNotifyContext,
    cursors: Vec<f64>,
    is_post: &[u8],
    own: &[u8],
    server_ts_ms: Vec<f64>,
) -> ChannelNotifyBatch {
    let posts: Vec<lakko_ui_rules::channel_notify::ChannelPostCandidate> = cursors
        .iter()
        .enumerate()
        .map(
            |(i, &c)| lakko_ui_rules::channel_notify::ChannelPostCandidate {
                cursor: js_count(c),
                is_post: is_post.get(i) == Some(&1),
                own: own.get(i) != Some(&0),
                server_ts_ms: js_count(server_ts_ms.get(i).copied().unwrap_or(0.0)),
            },
        )
        .collect();
    ChannelNotifyBatch {
        inner: lakko_ui_rules::channel_notify::channel_posts_to_notify(&context.inner, &posts),
    }
}

/// A channel's subscriber list as a person sees it
/// (`docs/ux/group-and-channel-privacy.md` 15.1, 7.3). See
/// [`lakko_ui_rules::subscribers`].
#[wasm_bindgen]
#[derive(Debug, Clone)]
pub struct ChannelSubscriberList {
    inner: lakko_ui_rules::subscribers::SubscriberList,
}

#[wasm_bindgen]
impl ChannelSubscriberList {
    /// How many people are shown by name.
    #[wasm_bindgen(getter, js_name = peopleCount)]
    #[must_use]
    pub fn people_count(&self) -> u32 {
        u32::try_from(self.inner.people.len()).unwrap_or(u32::MAX)
    }

    /// The card indices of person `i` (the first draws the row); empty past
    /// the end.
    #[wasm_bindgen(js_name = personCards)]
    #[must_use]
    pub fn person_cards(&self, i: u32) -> Vec<u32> {
        self.inner
            .people
            .get(i as usize)
            .map(|p| p.cards.clone())
            .unwrap_or_default()
    }

    /// Whether `Remove` is offered on person `i`.
    #[wasm_bindgen(js_name = personRemovable)]
    #[must_use]
    pub fn person_removable(&self, i: u32) -> bool {
        self.inner
            .people
            .get(i as usize)
            .is_some_and(|p| p.removable)
    }

    /// Indices into the listed keys: the others listed one row each.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn others(&self) -> Vec<u32> {
        self.inner.others.clone()
    }

    /// The number in "{n} others."; `0` says nothing.
    #[wasm_bindgen(getter, js_name = othersCount)]
    #[must_use]
    #[allow(clippy::cast_precision_loss)]
    pub fn others_count(&self) -> f64 {
        self.inner.others_count as f64
    }
}

/// The subscriber list. The cards are three parallel arrays:
/// `cardSubscriberKeys` (hex), `cardPersonKeys` (the account each card is
/// bound to; empty stands alone) and `cardFlags` (bit 0: the card carries a
/// display name or a username the viewer may show; bit 1: the viewer's own
/// account). `listedKeys`: every registered key read (private channel, owner
/// and publishers), else empty; `count`: the subscriber count, `undefined`
/// before it is known; `canRemove`: the viewer is the owner or a publisher of
/// a private channel. A missing entry of a shorter array reads as empty / 0.
#[wasm_bindgen(js_name = channelSubscriberList)]
#[must_use]
pub fn channel_subscriber_list(
    card_subscriber_keys: Vec<String>,
    card_person_keys: Vec<String>,
    card_flags: &[u8],
    listed_keys: Vec<String>,
    count: Option<f64>,
    can_remove: bool,
) -> ChannelSubscriberList {
    use lakko_ui_rules::subscribers::{subscriber_list, SubscriberCard};
    let cards: Vec<SubscriberCard> = card_subscriber_keys
        .into_iter()
        .enumerate()
        .map(|(i, subscriber_key)| {
            let flags = card_flags.get(i).copied().unwrap_or(0);
            SubscriberCard {
                subscriber_key,
                person_key: card_person_keys.get(i).cloned().unwrap_or_default(),
                named: flags & 1 != 0,
                is_self: flags & 2 != 0,
            }
        })
        .collect();
    // A JS number; a negative or non-finite count reads as unknown.
    #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
    let count = count
        .filter(|c| c.is_finite() && *c >= 0.0)
        .map(|c| c as u64);
    ChannelSubscriberList {
        inner: subscriber_list(&cards, &listed_keys, count, can_remove),
    }
}

/// One run of a message's text: `docs/ux/message-links.md`.
#[wasm_bindgen]
#[derive(Debug, Clone)]
pub struct MessageTextPiece {
    text: String,
    is_link: bool,
}

#[wasm_bindgen]
impl MessageTextPiece {
    /// The text as sent.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn text(&self) -> String {
        self.text.clone()
    }

    /// Whether this run is a link to open. The address is the text.
    #[wasm_bindgen(getter, js_name = isLink)]
    #[must_use]
    pub fn is_link(&self) -> bool {
        self.is_link
    }
}

/// A message's text as pieces, in order. Joining every piece's text gives the
/// input back. Draw a link piece as a link; decide nothing else about it here.
#[wasm_bindgen(js_name = splitMessageLinks)]
#[must_use]
pub fn split_message_links(text: &str) -> Vec<MessageTextPiece> {
    lakko_ui_rules::message_links::split_message_links(text)
        .into_iter()
        .map(|p| MessageTextPiece {
            text: p.text,
            is_link: p.is_link,
        })
        .collect()
}

/// Which info a conversation's name opens — `docs/ux/conversation-info.md`
/// section 1.
#[wasm_bindgen(js_name = InfoTarget)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum InfoTarget {
    /// A conversation between two people opens the other person.
    Person = 0,
    /// A group opens the group.
    Group = 1,
    /// A channel opens the channel.
    Channel = 2,
}

impl From<RustInfoTarget> for InfoTarget {
    fn from(t: RustInfoTarget) -> Self {
        match t {
            RustInfoTarget::Person => Self::Person,
            RustInfoTarget::Group => Self::Group,
            RustInfoTarget::Channel => Self::Channel,
        }
    }
}

/// What the viewer is to a one-to-one conversation.
///
/// A constructible class rather than two positional booleans on the call, so
/// the reading of each flag is written down at the call site rather than
/// inferred from its position.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[allow(clippy::struct_excessive_bools)]
pub struct PersonInfoCapabilities {
    membership_ended: bool,
    is_contact: bool,
    contacts_of_contacts_on: bool,
    is_blocked: bool,
}

#[wasm_bindgen]
impl PersonInfoCapabilities {
    /// `membershipEnded`: this device's membership in the conversation is
    /// over (ADR-0045 UX 6.2). `isContact`: the person is on this device's
    /// contact list - `false` only for a person the viewer removed, whose
    /// one-to-one remains, and whose card then offers `add-contact`.
    /// `contactsOfContactsOn`: Contacts of my contacts is on in "Who can find
    /// me", under either form; left out it reads `false`, and the card has
    /// no `their-contacts-can-find-me` row. `isBlocked`: the viewer blocked
    /// this person (ADR-0099 section 6); left out it reads `false`.
    #[wasm_bindgen(constructor)]
    #[must_use]
    pub fn new(
        membership_ended: bool,
        is_contact: bool,
        contacts_of_contacts_on: Option<bool>,
        is_blocked: Option<bool>,
    ) -> Self {
        Self {
            membership_ended,
            is_contact,
            contacts_of_contacts_on: contacts_of_contacts_on.unwrap_or(false),
            is_blocked: is_blocked.unwrap_or(false),
        }
    }

    /// The viewer blocked this person.
    #[wasm_bindgen(getter, js_name = isBlocked)]
    #[must_use]
    pub fn is_blocked(&self) -> bool {
        self.is_blocked
    }

    /// The person is on this device's contact list.
    #[wasm_bindgen(getter, js_name = isContact)]
    #[must_use]
    pub fn is_contact(&self) -> bool {
        self.is_contact
    }

    /// Contacts of my contacts is on in "Who can find me".
    #[wasm_bindgen(getter, js_name = contactsOfContactsOn)]
    #[must_use]
    pub fn contacts_of_contacts_on(&self) -> bool {
        self.contacts_of_contacts_on
    }

    /// This device's membership in the conversation is over.
    #[wasm_bindgen(getter, js_name = membershipEnded)]
    #[must_use]
    pub fn membership_ended(&self) -> bool {
        self.membership_ended
    }
}

/// What the viewer may do in a group. Every field is a decision the client
/// already made from the live role table; none is re-derived here.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[allow(clippy::struct_excessive_bools)]
pub struct GroupInfoCapabilities {
    can_manage_members: bool,
    can_rename: bool,
    can_mint_invite: bool,
    is_owner: bool,
    can_leave: bool,
    membership_ended: bool,
    has_handle: bool,
}

#[wasm_bindgen]
impl GroupInfoCapabilities {
    /// In order: owner-or-admin and still a member (ADR-0022), the same for
    /// renaming (ADR-0051) and for minting an invite (ADR-0028), the owner
    /// (ADR-0045), whether this device can actually leave (ADR-0045's member
    /// exit is a `Leave` proposal, so a group with no role table has no
    /// proposal path and nothing for the control to do), and whether this
    /// device's membership is over.
    #[wasm_bindgen(constructor)]
    #[must_use]
    #[allow(clippy::fn_params_excessive_bools)]
    pub fn new(
        can_manage_members: bool,
        can_rename: bool,
        can_mint_invite: bool,
        is_owner: bool,
        can_leave: bool,
        membership_ended: bool,
        has_handle: Option<bool>,
    ) -> Self {
        Self {
            can_manage_members,
            can_rename,
            can_mint_invite,
            is_owner,
            can_leave,
            membership_ended,
            has_handle: has_handle.unwrap_or(false),
        }
    }

    /// The group holds an `@name` (ADR-0087); a group is reported only by
    /// its name (ADR-0099). The constructor's last argument; left out it
    /// reads `false`.
    #[wasm_bindgen(getter, js_name = hasHandle)]
    #[must_use]
    pub fn has_handle(&self) -> bool {
        self.has_handle
    }

    /// Owner or admin, and still a member.
    #[wasm_bindgen(getter, js_name = canManageMembers)]
    #[must_use]
    pub fn can_manage_members(&self) -> bool {
        self.can_manage_members
    }

    /// May change the shared name.
    #[wasm_bindgen(getter, js_name = canRename)]
    #[must_use]
    pub fn can_rename(&self) -> bool {
        self.can_rename
    }

    /// May mint an invite link.
    #[wasm_bindgen(getter, js_name = canMintInvite)]
    #[must_use]
    pub fn can_mint_invite(&self) -> bool {
        self.can_mint_invite
    }

    /// The owner.
    #[wasm_bindgen(getter, js_name = isOwner)]
    #[must_use]
    pub fn is_owner(&self) -> bool {
        self.is_owner
    }

    /// Whether this device can actually leave.
    #[wasm_bindgen(getter, js_name = canLeave)]
    #[must_use]
    pub fn can_leave(&self) -> bool {
        self.can_leave
    }

    /// This device's membership is over: read-only.
    #[wasm_bindgen(getter, js_name = membershipEnded)]
    #[must_use]
    pub fn membership_ended(&self) -> bool {
        self.membership_ended
    }
}

/// What the viewer is to a channel (ADR-0087 section 15): one role, never
/// two. A publisher reads from its publisher keys, so it is not also a
/// subscriber here.
#[wasm_bindgen(js_name = ChannelRole)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ChannelRole {
    /// The channel's owner.
    Owner = 0,
    /// A publisher (a co-publisher in the protocol).
    Publisher = 1,
    /// Reads the channel.
    Subscriber = 2,
}

impl From<ChannelRole> for RustChannelRole {
    fn from(r: ChannelRole) -> Self {
        match r {
            ChannelRole::Owner => Self::Owner,
            ChannelRole::Publisher => Self::Publisher,
            ChannelRole::Subscriber => Self::Subscriber,
        }
    }
}

/// What the viewer is to a channel and what its info depends on (UX
/// `group-and-channel-privacy.md` 12.1). Every field is the client's
/// reading. Public or private changes no block of this screen, so it is not
/// an input.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ChannelInfoCapabilities {
    role: ChannelRole,
    has_handle: bool,
    has_other_publishers: bool,
    members_of_groups_and_channels_on: bool,
}

#[wasm_bindgen]
impl ChannelInfoCapabilities {
    /// In order: the viewer's role; the channel holds an `@name` (a lapsed
    /// one shows no row); a publisher besides the owner remains (the owner
    /// deletes the channel only when none does); Members of my groups and
    /// channels is on in "Who can find me", under either form.
    #[wasm_bindgen(constructor)]
    #[must_use]
    pub fn new(
        role: ChannelRole,
        has_handle: bool,
        has_other_publishers: bool,
        members_of_groups_and_channels_on: bool,
    ) -> Self {
        Self {
            role,
            has_handle,
            has_other_publishers,
            members_of_groups_and_channels_on,
        }
    }

    /// The viewer's role.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn role(&self) -> ChannelRole {
        self.role
    }

    /// The channel holds an `@name`.
    #[wasm_bindgen(getter, js_name = hasHandle)]
    #[must_use]
    pub fn has_handle(&self) -> bool {
        self.has_handle
    }

    /// A publisher besides the owner remains.
    #[wasm_bindgen(getter, js_name = hasOtherPublishers)]
    #[must_use]
    pub fn has_other_publishers(&self) -> bool {
        self.has_other_publishers
    }

    /// Members of my groups and channels is on in "Who can find me".
    #[wasm_bindgen(getter, js_name = membersOfGroupsAndChannelsOn)]
    #[must_use]
    pub fn members_of_groups_and_channels_on(&self) -> bool {
        self.members_of_groups_and_channels_on
    }
}

/// Which info the header opens for a conversation of this kind.
#[wasm_bindgen(js_name = infoTarget)]
#[must_use]
pub fn info_target(kind: ConversationKind) -> InfoTarget {
    rust_info_target(kind.into()).into()
}

/// What a block does on a path (ADR-0099 section 6): `path` is one of
/// `"one-to-one-message"`, `"group-message"`, `"contact-request"`,
/// `"incoming-call"`, `"call-tile"`, `"notification"`, `"outgoing-signal"`,
/// `"incoming-signal"`; the answer is `"show"`, `"drop"`, `"collapse"`,
/// `"decline-silently"`, `"label"` or `"withhold"`. Throws on an unknown
/// path.
#[wasm_bindgen(js_name = blockVerdict)]
pub fn block_verdict(path: &str, blocked: bool) -> Result<String, JsError> {
    let p = lakko_ui_rules::block::BlockPath::from_name(path)
        .ok_or_else(|| JsError::new("unknown block path"))?;
    Ok(lakko_ui_rules::block::block_verdict(p, blocked)
        .name()
        .to_owned())
}

/// What a person's info holds — section 2.1.
///
/// The blocks come back as their kebab-case names, which is the vocabulary
/// the web client's own section type has always been written in — so the
/// names are handed over rather than translated, and a client re-spelling
/// one is no longer possible.
///
/// Nothing in the result is ever group-shaped, whatever the capabilities.
#[wasm_bindgen(js_name = personInfoSections)]
#[must_use]
pub fn person_info_sections(caps: PersonInfoCapabilities) -> Vec<String> {
    rust_person_info_sections(RustPersonInfoCapabilities {
        membership_ended: caps.membership_ended,
        is_contact: caps.is_contact,
        contacts_of_contacts_on: caps.contacts_of_contacts_on,
        is_blocked: caps.is_blocked,
    })
    .into_iter()
    .map(|s| s.name().to_string())
    .collect()
}

/// What the info of a person whose account was deleted holds (ADR-0098,
/// `docs/ux/deleted-account.md`), as kebab-case section names: `message` and
/// `delete-chat` when a one-to-one exists, `remove-contact` when the person
/// is on the contact list, nothing else.
#[wasm_bindgen(js_name = deletedPersonInfoSections)]
#[must_use]
pub fn deleted_person_info_sections(has_one_to_one: bool, is_contact: bool) -> Vec<String> {
    rust_deleted_person_info_sections(has_one_to_one, is_contact)
        .into_iter()
        .map(|s| s.name().to_string())
        .collect()
}

/// What a group's or channel's info holds under ADR-0087 (UX
/// `group-and-channel-privacy.md` sections 4, 10, 11, 12.1 and 15), as
/// kebab-case section names. `kind` is `"group"` or `"channel"`, `role`
/// `"owner"`, `"admin"` or `"member"`. Replaces `groupInfoSections` once the
/// clients move to it; a channel is answered by `channelInfoSections`,
/// without the "Who can find me" switch this call does not carry.
///
/// # Errors
///
/// Throws `info.badKind` / `info.badRole` for another value.
#[wasm_bindgen(js_name = conversationInfoSections)]
#[allow(clippy::fn_params_excessive_bools)]
pub fn conversation_info_sections(
    kind: &str,
    role: &str,
    alone: bool,
    can_transfer: bool,
    can_leave: bool,
    has_handle: bool,
) -> Result<Vec<String>, String> {
    use lakko_ui_rules::info::{
        conversation_info_sections as rust_sections, ConversationInfoCapabilities,
        ConversationInfoKind, ConversationRole,
    };
    let kind = match kind {
        "group" => ConversationInfoKind::Group,
        "channel" => ConversationInfoKind::Channel,
        _ => return Err("info.badKind: kind must be \"group\" or \"channel\"".to_string()),
    };
    let role = match role {
        "owner" => ConversationRole::Owner,
        "admin" => ConversationRole::Admin,
        "member" => ConversationRole::Member,
        _ => return Err("info.badRole: role must be owner, admin or member".to_string()),
    };
    Ok(rust_sections(ConversationInfoCapabilities {
        kind,
        role,
        alone,
        can_transfer,
        can_leave,
        has_handle,
    })
    .into_iter()
    .map(|s| s.name().to_string())
    .collect())
}

/// The `@name` to prefill for a new group (`kind` `"group"`) or channel
/// (`"channel"`) named `name`; `random` is the caller's randomness (a
/// `bigint`).
///
/// # Errors
///
/// Throws `handle.badKind` for another kind.
#[wasm_bindgen(js_name = suggestHandle)]
pub fn suggest_handle(
    name: &str,
    kind: &str,
    private: bool,
    random: u64,
) -> Result<String, String> {
    use lakko_ui_rules::handle::{suggest_handle as rust_suggest, HandleKind};
    let kind = match kind {
        "group" => HandleKind::Group,
        "channel" => HandleKind::Channel,
        _ => return Err("handle.badKind: kind must be \"group\" or \"channel\"".to_string()),
    };
    Ok(rust_suggest(name, kind, private, random))
}

/// What a group's info holds — section 2.2.
#[wasm_bindgen(js_name = groupInfoSections)]
#[must_use]
pub fn group_info_sections(caps: GroupInfoCapabilities) -> Vec<String> {
    rust_group_info_sections(RustGroupInfoCapabilities {
        can_manage_members: caps.can_manage_members,
        can_rename: caps.can_rename,
        can_mint_invite: caps.can_mint_invite,
        is_owner: caps.is_owner,
        can_leave: caps.can_leave,
        membership_ended: caps.membership_ended,
        has_handle: caps.has_handle,
    })
    .into_iter()
    .map(|s| s.name().to_string())
    .collect()
}

/// What a channel's info holds — UX `group-and-channel-privacy.md` 12.1:
/// header, actions and detail, exit block, in a group's order, as
/// kebab-case section names.
#[wasm_bindgen(js_name = channelInfoSections)]
#[must_use]
pub fn channel_info_sections(caps: ChannelInfoCapabilities) -> Vec<String> {
    rust_channel_info_sections(RustChannelInfoCapabilities {
        role: caps.role.into(),
        has_handle: caps.has_handle,
        has_other_publishers: caps.has_other_publishers,
        members_of_groups_and_channels_on: caps.members_of_groups_and_channels_on,
    })
    .into_iter()
    .map(|s| s.name().to_string())
    .collect()
}

/// Where a call is, as the collapsed bar of `docs/ux/calls.md` section 4.5
/// needs to see it.
#[wasm_bindgen(js_name = CallBarPhase)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CallBarPhase {
    /// No call at all.
    Idle = 0,
    /// An incoming call being offered, which nobody has answered.
    Ringing = 1,
    /// Built, not yet on the wire.
    Preparing = 2,
    /// Ringing out.
    Calling = 3,
    /// Answered; the transport is coming up.
    Connecting = 4,
    /// Media is flowing.
    Connected = 5,
    /// The transport dropped and is being rebuilt.
    Reconnecting = 6,
    /// Over.
    Ended = 7,
}

impl From<CallBarPhase> for RustCallBarPhase {
    fn from(p: CallBarPhase) -> Self {
        match p {
            CallBarPhase::Idle => Self::Idle,
            CallBarPhase::Ringing => Self::Ringing,
            CallBarPhase::Preparing => Self::Preparing,
            CallBarPhase::Calling => Self::Calling,
            CallBarPhase::Connecting => Self::Connecting,
            CallBarPhase::Connected => Self::Connected,
            CallBarPhase::Reconnecting => Self::Reconnecting,
            CallBarPhase::Ended => Self::Ended,
        }
    }
}

/// Whether the collapsed call bar is on screen.
///
/// `callScreenUp` is the client's own read of its call presentation. One
/// state, one place: the bar exists because the call screen is away.
#[wasm_bindgen(js_name = callBarVisible)]
#[must_use]
pub fn call_bar_visible(phase: CallBarPhase, call_screen_up: bool) -> bool {
    matches!(
        rust_call_bar_visibility(phase.into(), call_screen_up),
        RustCallBar::Shown
    )
}

/// What the collapsed bar's one status line says: `calling`, `connecting`,
/// `reconnecting`, or `elapsed` - and never two at once, which is why this
/// answers a single name rather than three booleans.
///
/// On `elapsed` the client formats {@link callBarElapsedMs}; how long a call
/// has been running is not a presentation decision, so the rule carries the
/// number through untouched.
#[wasm_bindgen(js_name = callBarStatusKind)]
#[must_use]
pub fn call_bar_status_kind(phase: CallBarPhase) -> String {
    match rust_call_bar_status(phase.into(), 0) {
        RustCallBarStatus::Calling => "calling",
        RustCallBarStatus::Connecting => "connecting",
        RustCallBarStatus::Reconnecting => "reconnecting",
        RustCallBarStatus::Elapsed(_) => "elapsed",
    }
    .to_owned()
}

/// The running time the bar shows, or `undefined` when its line carries a
/// word instead. Reading this without {@link callBarStatusKind} is the
/// mistake the pair exists to prevent: a line never says two things.
#[wasm_bindgen(js_name = callBarElapsedMs)]
#[must_use]
pub fn call_bar_elapsed_ms(phase: CallBarPhase, connected_for_ms: u64) -> Option<u64> {
    match rust_call_bar_status(phase.into(), connected_for_ms) {
        RustCallBarStatus::Elapsed(ms) => Some(ms),
        RustCallBarStatus::Calling
        | RustCallBarStatus::Connecting
        | RustCallBarStatus::Reconnecting => None,
    }
}

/// What an arriving call offer does to this device —
/// `docs/ux/calls.md` section 2.1.
#[wasm_bindgen(js_name = RingDecision)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RingDecision {
    /// Ring: ringtone, vibration, and the call screen that takes over.
    Ring = 0,
    /// Record the call, interrupt nobody. The conversation is muted.
    Silent = 1,
    /// The caller has already given up. Record a missed call, show nothing.
    TooLate = 2,
}

impl From<RustRingDecision> for RingDecision {
    fn from(d: RustRingDecision) -> Self {
        match d {
            RustRingDecision::Ring => Self::Ring,
            RustRingDecision::Silent => Self::Silent,
            RustRingDecision::TooLate => Self::TooLate,
        }
    }
}

/// Whether an arriving offer rings, given the conversation's mute flag and
/// how old the offer is.
///
/// `offerAgeMs` is measured from the delivery service's timestamp on the row,
/// never from a local clock: the two devices in a call share no clock, and
/// the window only works if both read it the same way.
#[wasm_bindgen(js_name = ringDecision)]
#[must_use]
pub fn ring_decision(muted: bool, offer_age_ms: u64) -> RingDecision {
    rust_ring_decision(muted, offer_age_ms).into()
}

/// How much of the ring window is left, in milliseconds, for an affordance
/// that needs a deadline rather than a verdict. Saturates at zero.
#[wasm_bindgen(js_name = remainingRingMs)]
#[must_use]
pub fn remaining_ring_ms(offer_age_ms: u64) -> u64 {
    rust_remaining_ring_ms(offer_age_ms)
}

/// How long a call rings before both sides give up, in milliseconds.
///
/// One copy, because it is a number two DIFFERENT devices must agree on.
#[wasm_bindgen(js_name = callRingWindowMs)]
#[must_use]
pub fn call_ring_window_ms() -> u64 {
    CALL_RING_WINDOW_MS
}

/// Whether the composer's voice and video-note recorder must stand aside
/// because a call is holding the microphone and camera.
///
/// `callIsLive` is the client's read of its one app-wide call slot: a call
/// collapsed into the bar of `docs/ux/calls.md` section 4.5 is live in every
/// chat, not only in the one it was placed from.
/// `unansweredIncomingRing` narrows it to the one state that owns no
/// capture: an incoming call still being offered. An outgoing call holds
/// capture from the moment it is placed, so it is deliberately not carved
/// out.
#[wasm_bindgen(js_name = callHoldsCapture)]
#[must_use]
pub fn call_holds_capture(call_is_live: bool, unanswered_incoming_ring: bool) -> bool {
    rust_call_holds_capture(call_is_live, unanswered_incoming_ring)
}

// ============================================================================
// "Who can find me" — the Settings transitions (UX section 11, ADR-0060 §7)
// ============================================================================
//
// Each takes the current setting and returns the next; none stamps
// `updatedAtMs` (call `withUpdatedAtMs`, then compose the envelope). Every
// result satisfies the setting's rule.

/// Choose one of the three positions. Leaving Some people remembers its
/// parts; coming back restores them (or the default parts).
#[wasm_bindgen(js_name = chooseVisibilityMode)]
#[must_use]
pub fn choose_visibility_mode(
    setting: &VisibilitySetting,
    mode: VisibilityMode,
) -> VisibilitySetting {
    VisibilitySetting::from_rust(rust_choose_mode(setting.rust(), mode.into()))
}

/// Switch part 2.1 (contacts of my contacts). Turning the last part off
/// moves to Nobody; turning a part on from Nobody or Everyone moves to Some
/// people.
#[wasm_bindgen(js_name = setContactsOfContacts)]
#[must_use]
pub fn set_contacts_of_contacts(setting: &VisibilitySetting, on: bool) -> VisibilitySetting {
    VisibilitySetting::from_rust(rust_set_contacts_of_contacts(setting.rust(), on))
}

/// Switch part 2.2 (groups and channels), keeping its form.
#[wasm_bindgen(js_name = setGroupsVisible)]
#[must_use]
pub fn set_groups_visible(setting: &VisibilitySetting, on: bool) -> VisibilitySetting {
    VisibilitySetting::from_rust(rust_set_groups(setting.rust(), on))
}

/// All groups and channels, or only the chosen ones. No effect unless part
/// 2.2 is on.
#[wasm_bindgen(js_name = setGroupsForm)]
#[must_use]
pub fn set_groups_form(setting: &VisibilitySetting, form: GroupsForm) -> VisibilitySetting {
    VisibilitySetting::from_rust(rust_set_groups_form(setting.rust(), form.into()))
}

/// All my contacts, or only the chosen ones. No effect unless part 2.1 is
/// on.
#[wasm_bindgen(js_name = setContactsForm)]
#[must_use]
pub fn set_contacts_form(setting: &VisibilitySetting, form: ContactsForm) -> VisibilitySetting {
    VisibilitySetting::from_rust(rust_set_contacts_form(setting.rust(), form.into()))
}

fn exclude_contact_under_all_inner(
    setting: &VisibilitySetting,
    all_contact_ids: &[u8],
    excluded: &[u8],
) -> Result<VisibilitySetting, Refusal> {
    let all = flat_contact_ids(all_contact_ids)?;
    let excluded = contact_account_id(excluded)?;
    Ok(VisibilitySetting::from_rust(
        rust_exclude_contact_under_all(setting.rust(), &all, &excluded)?,
    ))
}

/// Exclude one contact while "all" is on: the form becomes "only the ones I
/// choose" with every other contact in `allContactIds` (concatenated 16-byte
/// account ids) chosen.
///
/// # Errors
///
/// Throws an `Error` with `visibilityError` `contactIdLength` /
/// `tooManyChosenContacts`.
#[wasm_bindgen(js_name = excludeContactUnderAll)]
pub fn exclude_contact_under_all(
    setting: &VisibilitySetting,
    all_contact_ids: &[u8],
    excluded: &[u8],
) -> Result<VisibilitySetting, JsValue> {
    exclude_contact_under_all_inner(setting, all_contact_ids, excluded).map_err(Refusal::into_js)
}

fn set_contact_chosen_inner(
    setting: &VisibilitySetting,
    account_id: &[u8],
    on: bool,
) -> Result<VisibilitySetting, Refusal> {
    let id = contact_account_id(account_id)?;
    Ok(VisibilitySetting::from_rust(rust_set_contact_chosen(
        setting.rust(),
        &id,
        on,
    )?))
}

/// Choose or unchoose one contact in the chosen list.
///
/// # Errors
///
/// Throws an `Error` with `visibilityError` `contactIdLength` /
/// `tooManyChosenContacts`.
#[wasm_bindgen(js_name = setContactChosen)]
pub fn set_contact_chosen(
    setting: &VisibilitySetting,
    account_id: &[u8],
    on: bool,
) -> Result<VisibilitySetting, JsValue> {
    set_contact_chosen_inner(setting, account_id, on).map_err(Refusal::into_js)
}

fn exclude_scope_under_all_inner(
    setting: &VisibilitySetting,
    all_scopes: &[ScopeId],
    excluded: &ScopeId,
) -> Result<VisibilitySetting, Refusal> {
    let all: Vec<RustScopeId> = all_scopes.iter().map(Into::into).collect();
    Ok(VisibilitySetting::from_rust(rust_exclude_scope_under_all(
        setting.rust(),
        &all,
        &excluded.into(),
    )?))
}

/// Exclude one group or channel while "all" is on: the form becomes "only
/// the ones I choose" with every other scope in `allScopes` chosen.
///
/// # Errors
///
/// Throws an `Error` with `visibilityError` `scopeIdLength` /
/// `tooManyChosen`.
#[wasm_bindgen(js_name = excludeScopeUnderAll)]
pub fn exclude_scope_under_all(
    setting: &VisibilitySetting,
    all_scopes: Vec<ScopeId>,
    excluded: &ScopeId,
) -> Result<VisibilitySetting, JsValue> {
    exclude_scope_under_all_inner(setting, &all_scopes, excluded).map_err(Refusal::into_js)
}

fn set_scope_chosen_inner(
    setting: &VisibilitySetting,
    scope: &ScopeId,
    on: bool,
) -> Result<VisibilitySetting, Refusal> {
    Ok(VisibilitySetting::from_rust(rust_set_scope_chosen(
        setting.rust(),
        &scope.into(),
        on,
    )?))
}

/// Choose or unchoose one group or channel in the chosen list.
///
/// # Errors
///
/// Throws an `Error` with `visibilityError` `scopeIdLength` /
/// `tooManyChosen`.
#[wasm_bindgen(js_name = setScopeChosen)]
pub fn set_scope_chosen(
    setting: &VisibilitySetting,
    scope: &ScopeId,
    on: bool,
) -> Result<VisibilitySetting, JsValue> {
    set_scope_chosen_inner(setting, scope, on).map_err(Refusal::into_js)
}

/// Whether the outgoing tone loops (`docs/ux/calls.md` section 3.4).
///
/// Only while a one-to-one call this device placed waits for an answer. A
/// group call, or a call joined from a link, rings nobody.
#[wasm_bindgen(js_name = ringbackPlays)]
#[must_use]
pub fn ringback_plays(group_call: bool, phase: CallBarPhase) -> bool {
    rust_ringback_plays(group_call, phase.into())
}

/// How a group call's grid is drawn (`docs/ux/group-call-grid.md` section 4):
/// equal tiles filling the call area, with no scrolling.
#[wasm_bindgen(js_name = CallGrid)]
#[derive(Clone, Copy, Debug)]
pub struct CallGrid {
    inner: RustCallGrid,
}

#[wasm_bindgen(js_class = CallGrid)]
impl CallGrid {
    /// Columns on a page.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn cols(&self) -> u32 {
        self.inner.cols
    }

    /// Rows on a full page.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn rows(&self) -> u32 {
        self.inner.rows
    }

    /// Width of every tile.
    #[wasm_bindgen(getter, js_name = tileWidth)]
    #[must_use]
    pub fn tile_width(&self) -> u32 {
        self.inner.tile_width
    }

    /// Height of every tile.
    #[wasm_bindgen(getter, js_name = tileHeight)]
    #[must_use]
    pub fn tile_height(&self) -> u32 {
        self.inner.tile_height
    }

    /// The space between tiles.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn gap(&self) -> u32 {
        self.inner.gap
    }

    /// Tiles on a full page.
    #[wasm_bindgen(getter, js_name = perPage)]
    #[must_use]
    pub fn per_page(&self) -> u32 {
        self.inner.per_page
    }

    /// Pages; 1 when everyone fits.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn pages(&self) -> u32 {
        self.inner.pages
    }
}

/// Lay `count` equal tiles into a call area `width` by `height` (the space
/// between the status line and the control bar, inside the side margins).
#[wasm_bindgen(js_name = callGrid)]
#[must_use]
pub fn call_grid(count: u32, width: u32, height: u32) -> CallGrid {
    CallGrid {
        inner: rust_call_grid(count, width, height),
    }
}

/// The laid-out media mosaic of one message (`docs/ux/media-messages.md`
/// section 11). `x` is measured from the START edge: a right-to-left layout
/// places a tile at `width - x - tileWidth`.
#[wasm_bindgen(js_name = MediaMosaic)]
#[derive(Clone, Debug)]
pub struct MediaMosaic {
    inner: RustMediaMosaic,
}

#[wasm_bindgen(js_class = MediaMosaic)]
impl MediaMosaic {
    /// Width of the mosaic: the bubble width, or less for one narrow item.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn width(&self) -> u32 {
        self.inner.width
    }

    /// Total height, gaps included.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn height(&self) -> u32 {
        self.inner.height
    }

    /// Number of tiles: one per item, in input order, for the first ten;
    /// 0 when there is nothing to lay out or the width cannot hold them.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn count(&self) -> u32 {
        u32::try_from(self.inner.tiles.len()).unwrap_or(u32::MAX)
    }

    /// The tiles flattened, four numbers each: `x, y, width, height`.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn tiles(&self) -> Vec<u32> {
        self.inner
            .tiles
            .iter()
            .flat_map(|t| [t.x, t.y, t.width, t.height])
            .collect()
    }
}

/// Lay out the photos and videos of one message in a bubble `bubbleWidth`
/// wide with `gap` between tiles. `widths` and `heights` are parallel, one
/// entry per item (`0` = unknown, laid out as 4:3); a missing entry reads
/// as unknown, entries past `widths.length` are ignored. Every tile is drawn
/// cropped to fill.
#[wasm_bindgen(js_name = mediaMosaic)]
#[must_use]
pub fn media_mosaic(bubble_width: u32, gap: u32, widths: &[u32], heights: &[u32]) -> MediaMosaic {
    let items: Vec<RustMediaSize> = widths
        .iter()
        .enumerate()
        .map(|(i, &width)| RustMediaSize {
            width,
            height: heights.get(i).copied().unwrap_or(0),
        })
        .collect();
    MediaMosaic {
        inner: rust_media_mosaic(bubble_width, gap, &items),
    }
}

/// The gap the spec draws between mosaic tiles. Chosen.
#[wasm_bindgen(js_name = mediaMosaicGap)]
#[must_use]
pub fn media_mosaic_gap() -> u32 {
    MOSAIC_GAP
}

/// The most photos and videos one message carries and its mosaic shows.
/// Chosen, not measured.
#[wasm_bindgen(js_name = mediaMosaicMaxItems)]
#[must_use]
pub fn media_mosaic_max_items() -> u32 {
    u32::try_from(MOSAIC_MAX_ITEMS).unwrap_or(u32::MAX)
}

/// Flag bit of {@link callStage}: this device's own tile.
pub const STAGE_FLAG_LOCAL: u8 = 1;
/// Flag bit of {@link callStage}: the person is sending a picture.
pub const STAGE_FLAG_CAMERA: u8 = 2;
/// Flag bit of {@link callStage}: the person is the active speaker now.
pub const STAGE_FLAG_SPEAKING: u8 = 4;
/// Flag bit of {@link callStage}: the tile is a shared screen (ADR-0083).
pub const STAGE_FLAG_SCREEN: u8 = 8;

/// Who is on the stage in the layout with one large tile: an index into the
/// roster, or `undefined` when the call is empty.
///
/// `flags` carries one byte per tile (bit 1: this device's own tile, bit 2:
/// camera on, bit 4: speaking now, bit 8: a shared screen) and `lastSpokeAtMs` one number per person
/// (0 for never), both in roster order. A `lastSpokeAtMs` shorter than
/// `flags` reads as "never" for the people it does not cover.
#[wasm_bindgen(js_name = callStage)]
#[must_use]
pub fn call_stage(flags: &[u8], last_spoke_at_ms: &[f64], pinned: Option<u32>) -> Option<u32> {
    let people: Vec<RustStageCandidate> = flags
        .iter()
        .enumerate()
        .map(|(index, bits)| RustStageCandidate {
            is_local: bits & STAGE_FLAG_LOCAL != 0,
            camera_on: bits & STAGE_FLAG_CAMERA != 0,
            speaking: bits & STAGE_FLAG_SPEAKING != 0,
            is_screen: bits & STAGE_FLAG_SCREEN != 0,
            last_spoke_at_ms: last_spoke_at_ms
                .get(index)
                .copied()
                .filter(|ms| ms.is_finite() && *ms > 0.0)
                // A millisecond clock fits a u64 with room to spare; the cast
                // saturates on anything larger.
                .map_or(0, |ms| {
                    #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
                    let whole = ms as u64;
                    whole
                }),
        })
        .collect();
    let pinned = pinned.and_then(|p| usize::try_from(p).ok());
    rust_call_stage(&people, pinned).and_then(|index| u32::try_from(index).ok())
}

/// Which of a person's video tracks a call tile asks the call server for
/// (`docs/ux/group-call-grid.md` section 7.6, ADR-0070 step 5). The light
/// track always arrives beside it.
#[wasm_bindgen(js_name = TileVideoQuality)]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum TileVideoQuality {
    /// The main track: the full picture.
    Main = 0,
    /// The middle track: the camera at half size.
    Middle = 1,
    /// The light track alone.
    Light = 2,
}

impl From<RustTileVideoQuality> for TileVideoQuality {
    fn from(quality: RustTileVideoQuality) -> Self {
        match quality {
            RustTileVideoQuality::Main => Self::Main,
            RustTileVideoQuality::Middle => Self::Middle,
            RustTileVideoQuality::Light => Self::Light,
        }
    }
}

/// Which track a tile asks for. `people` is everyone in the call, this
/// device's own person included; `tile_width_px` is the width the tile is
/// drawn at in **physical** pixels (CSS pixels times `devicePixelRatio`);
/// `pinned_or_stage` says the tile is the pinned person or the stage.
///
/// A call of two: `Main`. A pinned or stage tile at least
/// {@link tileMainMinWidthPx} wide: `Main`. Otherwise a tile narrower than
/// {@link tileLightMaxWidthPx}: `Light`. Otherwise: `Middle`.
#[wasm_bindgen(js_name = tileVideoQuality)]
#[must_use]
pub fn tile_video_quality(
    people: u32,
    tile_width_px: u32,
    pinned_or_stage: bool,
) -> TileVideoQuality {
    rust_tile_video_quality(people, tile_width_px, pinned_or_stage).into()
}

/// The name a `TileVideoQuality` has in the SFU's `video-wants` frame:
/// `main`, `middle` or `light` (what `composeSfuVideoWants` takes).
#[wasm_bindgen(js_name = tileVideoQualityName)]
#[must_use]
pub fn tile_video_quality_name(quality: TileVideoQuality) -> String {
    match quality {
        TileVideoQuality::Main => "main",
        TileVideoQuality::Middle => "middle",
        TileVideoQuality::Light => "light",
    }
    .to_owned()
}

/// Whether this device sends the middle copy of its camera: only from
/// {@link middleSenderMinPeople} people in the call on (its own person
/// included).
#[wasm_bindgen(js_name = middleSenderWanted)]
#[must_use]
pub fn middle_sender_wanted(people: u32) -> bool {
    rust_middle_sender_wanted(people)
}

/// A pinned or stage tile at least this wide, in physical pixels, asks for
/// the main track. Chosen, not measured.
#[wasm_bindgen(js_name = tileMainMinWidthPx)]
#[must_use]
pub fn tile_main_min_width_px() -> u32 {
    MAIN_MIN_WIDTH_PX
}

/// A tile narrower than this, in physical pixels, asks for the light track
/// alone. Chosen, not measured.
#[wasm_bindgen(js_name = tileLightMaxWidthPx)]
#[must_use]
pub fn tile_light_max_width_px() -> u32 {
    LIGHT_MAX_WIDTH_PX
}

/// A person sends the middle copy of their camera from this many people in
/// the call on. Chosen.
#[wasm_bindgen(js_name = middleSenderMinPeople)]
#[must_use]
pub fn middle_sender_min_people() -> u32 {
    MIDDLE_SENDER_MIN_PEOPLE
}

/// Which of a remote person's two video tracks a call tile shows
/// (`docs/ux/group-call-grid.md` section 7.5).
#[wasm_bindgen(js_name = ShownLayer)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ShownLayer {
    /// The person's main picture.
    Full = 0,
    /// The light companion.
    Light = 1,
}

impl From<RustShownLayer> for ShownLayer {
    fn from(layer: RustShownLayer) -> Self {
        match layer {
            RustShownLayer::Full => Self::Full,
            RustShownLayer::Light => Self::Light,
        }
    }
}

/// A browser timestamp (`performance.now()`, a frame callback's `now`) as
/// whole milliseconds. Fractions are dropped; a negative or non-finite value
/// reads as 0 and the cast saturates on anything too large.
fn whole_ms(ms: f64) -> u64 {
    if !ms.is_finite() || ms <= 0.0 {
        return 0;
    }
    #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
    let whole = ms as u64;
    whole
}

/// Counters as the four numbers JavaScript reads, in the order
/// `[lightSwitches, lightMs, stallMaxMs, stallTotalMs]`. One typed array
/// rather than an object with getters: the tile drains on every tick, and
/// this is one copy with nothing to free.
fn counters_array(c: RustLayerDisplayCounters) -> Vec<f64> {
    // A count of milliseconds in a call is far below 2^53.
    #[allow(clippy::cast_precision_loss)]
    let out = vec![
        c.light_switches as f64,
        c.light_ms as f64,
        c.stall_max_ms as f64,
        c.stall_total_ms as f64,
    ];
    out
}

/// One remote tile's choice between the person's main video track and its
/// light companion: the tile never stands still while a lighter copy of the
/// picture is arriving.
///
/// One per remote tile. The tile reports every presented frame of each track
/// and calls `tick` every {@link layerTickMs}, all on one millisecond clock
/// (a timestamp earlier than the latest one seen is read as the latest), and
/// shows what comes back. Timestamps are plain numbers, since this is called
/// once per video frame.
#[wasm_bindgen(js_name = LayerDisplay)]
#[derive(Debug)]
pub struct LayerDisplay {
    inner: RustLayerDisplay,
}

#[wasm_bindgen(js_class = LayerDisplay)]
impl LayerDisplay {
    /// A tile that started showing this person at `nowMs`; `lightAvailable`
    /// is whether the person has a light track yet.
    #[wasm_bindgen(constructor)]
    #[must_use]
    pub fn new(now_ms: f64, light_available: bool) -> Self {
        Self {
            inner: RustLayerDisplay::new(whole_ms(now_ms), light_available),
        }
    }

    /// The full track presented a frame at `nowMs`.
    #[wasm_bindgen(js_name = fullFrame)]
    pub fn full_frame(&mut self, now_ms: f64) -> ShownLayer {
        self.inner.full_frame(whole_ms(now_ms)).into()
    }

    /// The light track presented a frame at `nowMs`.
    #[wasm_bindgen(js_name = lightFrame)]
    pub fn light_frame(&mut self, now_ms: f64) -> ShownLayer {
        self.inner.light_frame(whole_ms(now_ms)).into()
    }

    /// Time has passed with no frame: notices a stall without a frame
    /// arriving.
    pub fn tick(&mut self, now_ms: f64) -> ShownLayer {
        self.inner.tick(whole_ms(now_ms)).into()
    }

    /// The person's light track appeared or went away. Without one the tile
    /// shows the full track, whatever it is doing.
    #[wasm_bindgen(js_name = setLightAvailable)]
    pub fn set_light_available(&mut self, available: bool, now_ms: f64) -> ShownLayer {
        self.inner
            .set_light_available(available, whole_ms(now_ms))
            .into()
    }

    /// The tile could not observe frames until `nowMs` (a hidden page
    /// presents none). Nothing is counted for that time and the tile starts
    /// again on the full track, as a new tile would.
    pub fn resync(&mut self, now_ms: f64) -> ShownLayer {
        self.inner.resync(whole_ms(now_ms)).into()
    }

    /// What the tile shows.
    #[must_use]
    pub fn shown(&self) -> ShownLayer {
        self.inner.shown().into()
    }

    /// Everything counted since the tile started, as
    /// `[lightSwitches, lightMs, stallMaxMs, stallTotalMs]`.
    #[must_use]
    pub fn counters(&self) -> Vec<f64> {
        counters_array(self.inner.counters())
    }

    /// Everything counted since the last drain, in the order of `counters`,
    /// and start a new interval.
    pub fn drain(&mut self) -> Vec<f64> {
        counters_array(self.inner.drain())
    }
}

/// How often a tile calls `LayerDisplay.tick`, milliseconds. Chosen, not
/// measured: a third of {@link layerFullStallMs}.
#[wasm_bindgen(js_name = layerTickMs)]
#[must_use]
pub fn layer_tick_ms() -> u32 {
    small_ms(LAYER_TICK_MS)
}

/// The full track is standing still once it has presented no frame for this
/// long, milliseconds. Chosen, not measured.
#[wasm_bindgen(js_name = layerFullStallMs)]
#[must_use]
pub fn layer_full_stall_ms() -> u32 {
    small_ms(FULL_STALL_MS)
}

/// The light track is playing if it presented a frame within this,
/// milliseconds. Chosen, not measured.
#[wasm_bindgen(js_name = layerLightFreshMs)]
#[must_use]
pub fn layer_light_fresh_ms() -> u32 {
    small_ms(LIGHT_FRESH_MS)
}

/// How long the full track must present frames without a gap before the tile
/// returns to it, milliseconds. Chosen, not measured.
#[wasm_bindgen(js_name = layerFullSteadyMs)]
#[must_use]
pub fn layer_full_steady_ms() -> u32 {
    small_ms(FULL_STEADY_MS)
}

/// How long a full track that has never presented a frame is waited for
/// before a playing light track is shown instead, milliseconds. Chosen, not
/// measured.
#[wasm_bindgen(js_name = layerFirstFrameGraceMs)]
#[must_use]
pub fn layer_first_frame_grace_ms() -> u32 {
    small_ms(FIRST_FRAME_GRACE_MS)
}

/// A threshold as a plain JavaScript number rather than a `BigInt`.
fn small_ms(ms: u64) -> u32 {
    u32::try_from(ms).unwrap_or(u32::MAX)
}

// ----- sound and picture together (ADR-0070, note of 2026-10-12) -----------

/// One of a remote person's three video tracks.
#[wasm_bindgen(js_name = AvTrack)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AvTrack {
    /// The main track (stream id `<peer>`).
    Main = 0,
    /// The middle track (`<peer>~mid`).
    Middle = 1,
    /// The light track (`<peer>~light`).
    Light = 2,
}

/// Why the audio receiver's target is what it is.
#[wasm_bindgen(js_name = AvAudioReason)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AvAudioReason {
    /// No audio packets arrived; nothing is changed.
    NotFlowing = 0,
    /// The audio flows but reported no delay; nothing is changed.
    NoReading = 1,
    /// This browser cannot set an audio receiver's delay.
    NoSetter = 2,
    /// Nothing is asked of the audio.
    Free = 3,
    /// The sound waits for a picture that needs more delay than it has.
    WaitingForPicture = 4,
    /// The sound waits as long as it may; the picture is left late.
    WaitBounded = 5,
    /// No picture needs the sound to wait any more; the target is coming
    /// down.
    Releasing = 6,
    /// The engine does not follow the audio target.
    HintIgnored = 7,
}

impl From<RustAvAudioReason> for AvAudioReason {
    fn from(r: RustAvAudioReason) -> Self {
        match r {
            RustAvAudioReason::NotFlowing => Self::NotFlowing,
            RustAvAudioReason::NoReading => Self::NoReading,
            RustAvAudioReason::NoSetter => Self::NoSetter,
            RustAvAudioReason::Free => Self::Free,
            RustAvAudioReason::WaitingForPicture => Self::WaitingForPicture,
            RustAvAudioReason::WaitBounded => Self::WaitBounded,
            RustAvAudioReason::Releasing => Self::Releasing,
            RustAvAudioReason::HintIgnored => Self::HintIgnored,
        }
    }
}

impl From<AvAudioReason> for RustAvAudioReason {
    fn from(r: AvAudioReason) -> Self {
        match r {
            AvAudioReason::NotFlowing => Self::NotFlowing,
            AvAudioReason::NoReading => Self::NoReading,
            AvAudioReason::NoSetter => Self::NoSetter,
            AvAudioReason::Free => Self::Free,
            AvAudioReason::WaitingForPicture => Self::WaitingForPicture,
            AvAudioReason::WaitBounded => Self::WaitBounded,
            AvAudioReason::Releasing => Self::Releasing,
            AvAudioReason::HintIgnored => Self::HintIgnored,
        }
    }
}

/// Why a video receiver's target is what it is.
#[wasm_bindgen(js_name = AvVideoReason)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AvVideoReason {
    /// No packets arrived; the track is left alone.
    NotFlowing = 0,
    /// The track flows but reported no delay; nothing is changed.
    NoReading = 1,
    /// There is no measured audio delay to follow.
    NoSound = 2,
    /// This browser cannot set a video receiver's delay.
    NoSetter = 3,
    /// The engine synchronises this track itself; it is only observed.
    EngineSynced = 4,
    /// The track began to flow: it starts at the audio's delay.
    Started = 5,
    /// The skew is inside the dead band.
    Aligned = 6,
    /// The target is being raised: the picture waits for the sound.
    Raising = 7,
    /// The target is being lowered towards the sound.
    Lowering = 8,
    /// The target stands and the receiver has not answered it yet.
    Settling = 9,
    /// The engine does not follow the target; the picture stays early.
    HintIgnored = 10,
    /// The track needs more delay than the sound has; the sound waits.
    SoundWaits = 11,
    /// The track is later than the sound and stays so.
    PictureLate = 12,
}

impl From<RustAvVideoReason> for AvVideoReason {
    fn from(r: RustAvVideoReason) -> Self {
        match r {
            RustAvVideoReason::NotFlowing => Self::NotFlowing,
            RustAvVideoReason::NoReading => Self::NoReading,
            RustAvVideoReason::NoSound => Self::NoSound,
            RustAvVideoReason::NoSetter => Self::NoSetter,
            RustAvVideoReason::EngineSynced => Self::EngineSynced,
            RustAvVideoReason::Started => Self::Started,
            RustAvVideoReason::Aligned => Self::Aligned,
            RustAvVideoReason::Raising => Self::Raising,
            RustAvVideoReason::Lowering => Self::Lowering,
            RustAvVideoReason::Settling => Self::Settling,
            RustAvVideoReason::HintIgnored => Self::HintIgnored,
            RustAvVideoReason::SoundWaits => Self::SoundWaits,
            RustAvVideoReason::PictureLate => Self::PictureLate,
        }
    }
}

impl From<AvVideoReason> for RustAvVideoReason {
    fn from(r: AvVideoReason) -> Self {
        match r {
            AvVideoReason::NotFlowing => Self::NotFlowing,
            AvVideoReason::NoReading => Self::NoReading,
            AvVideoReason::NoSound => Self::NoSound,
            AvVideoReason::NoSetter => Self::NoSetter,
            AvVideoReason::EngineSynced => Self::EngineSynced,
            AvVideoReason::Started => Self::Started,
            AvVideoReason::Aligned => Self::Aligned,
            AvVideoReason::Raising => Self::Raising,
            AvVideoReason::Lowering => Self::Lowering,
            AvVideoReason::Settling => Self::Settling,
            AvVideoReason::HintIgnored => Self::HintIgnored,
            AvVideoReason::SoundWaits => Self::SoundWaits,
            AvVideoReason::PictureLate => Self::PictureLate,
        }
    }
}

/// What the rule can achieve in a browser, from which receivers' delays it
/// can set.
#[wasm_bindgen(js_name = AvCapability)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AvCapability {
    /// Both can be set.
    Full = 0,
    /// Only video can be set: the audio cannot be delayed here, so a picture
    /// that needs more delay than the sound has stays late.
    PictureWaitsOnly = 1,
    /// Only audio can be set: a picture that runs ahead of the sound cannot
    /// be held back here.
    SoundWaitsOnly = 2,
    /// Neither can be set: the skew is measured and nothing is done.
    ObserveOnly = 3,
}

impl From<RustAvCapability> for AvCapability {
    fn from(c: RustAvCapability) -> Self {
        match c {
            RustAvCapability::Full => Self::Full,
            RustAvCapability::PictureWaitsOnly => Self::PictureWaitsOnly,
            RustAvCapability::SoundWaitsOnly => Self::SoundWaitsOnly,
            RustAvCapability::ObserveOnly => Self::ObserveOnly,
        }
    }
}

impl From<AvCapability> for RustAvCapability {
    fn from(c: AvCapability) -> Self {
        match c {
            AvCapability::Full => Self::Full,
            AvCapability::PictureWaitsOnly => Self::PictureWaitsOnly,
            AvCapability::SoundWaitsOnly => Self::SoundWaitsOnly,
            AvCapability::ObserveOnly => Self::ObserveOnly,
        }
    }
}

/// A measured delay as whole milliseconds: rounded; `undefined`, `null`
/// and a non-finite number are "not measured"; a negative one reads as 0
/// and the cast saturates on anything too large.
fn measured_ms(ms: Option<f64>) -> Option<u32> {
    let ms = ms.filter(|ms| ms.is_finite())?;
    if ms <= 0.0 {
        return Some(0);
    }
    #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
    let whole = ms.round() as u32;
    Some(whole)
}

/// Keeps one remote person's sound and picture together in a group call:
/// from what this browser's receivers report each interval, the target
/// playout delay (`RTCRtpReceiver.jitterBufferTarget`) to set on each.
///
/// One per remote person. Every {@link avAlignReadingMs} (any interval up to
/// two seconds works): call `setAudio` and `setVideo` for each track that
/// exists with what its `inbound-rtp` statistics say for the interval, then
/// `read(nowMs)`, then read back what to set with `audioSetMs()` and
/// `videoSetMs(track)`. A track not reported since the last `read` counts
/// as not flowing. Nothing is allocated per call and only the `AvAlign`
/// itself needs `free()`.
#[wasm_bindgen(js_name = AvAlign)]
#[derive(Debug)]
pub struct AvAlign {
    inner: RustAvAlign,
    staged: RustAvReadings,
    plan: Option<RustAvPlan>,
}

impl AvAlign {
    const fn video(&self, track: AvTrack) -> Option<RustAvVideoPlan> {
        match (&self.plan, track) {
            (Some(plan), AvTrack::Main) => Some(plan.main),
            (Some(plan), AvTrack::Middle) => Some(plan.middle),
            (Some(plan), AvTrack::Light) => Some(plan.light),
            (None, _) => None,
        }
    }
}

#[wasm_bindgen(js_class = AvAlign)]
impl AvAlign {
    /// A remote person's alignment in a browser that can (or cannot) set
    /// `jitterBufferTarget` on an audio receiver and on a video receiver.
    #[wasm_bindgen(constructor)]
    #[must_use]
    pub fn new(audio_settable: bool, video_settable: bool) -> Self {
        Self {
            inner: RustAvAlign::new(audio_settable, video_settable),
            staged: RustAvReadings::default(),
            plan: None,
        }
    }

    /// The audio receiver's interval: whether packets arrived, the average
    /// jitter-buffer delay in milliseconds (`jb_ms`; `undefined` when
    /// nothing left the buffer) and the network-only need (`jb_net_ms`;
    /// `undefined` where the browser reports none).
    #[wasm_bindgen(js_name = setAudio)]
    pub fn set_audio(&mut self, flowing: bool, delay_ms: Option<f64>, network_ms: Option<f64>) {
        self.staged.audio = RustAvAudioReading {
            flowing,
            delay_ms: measured_ms(delay_ms),
            network_ms: measured_ms(network_ms),
        };
    }

    /// One video receiver's interval. `shown` is whether a tile draws this
    /// track now; `engineSynced` is whether the browser synchronises it with
    /// the audio itself (the main track, which shares the audio's stream
    /// id).
    #[wasm_bindgen(js_name = setVideo)]
    #[allow(clippy::fn_params_excessive_bools)]
    pub fn set_video(
        &mut self,
        track: AvTrack,
        flowing: bool,
        shown: bool,
        engine_synced: bool,
        delay_ms: Option<f64>,
        network_ms: Option<f64>,
    ) {
        let reading = RustAvVideoReading {
            flowing,
            shown,
            engine_synced,
            delay_ms: measured_ms(delay_ms),
            network_ms: measured_ms(network_ms),
        };
        match track {
            AvTrack::Main => self.staged.main = reading,
            AvTrack::Middle => self.staged.middle = reading,
            AvTrack::Light => self.staged.light = reading,
        }
    }

    /// Take the interval reported since the last `read`, at `nowMs` (one
    /// millisecond clock, e.g. `performance.now()`), and decide. The answer
    /// is read with the getters below until the next `read`.
    pub fn read(&mut self, now_ms: f64) {
        let readings = std::mem::take(&mut self.staged);
        self.plan = Some(self.inner.read(whole_ms(now_ms), &readings));
    }

    /// The receivers were replaced: nothing has been told to the new ones.
    /// The next `read` starts every track again and tells every receiver
    /// its target.
    #[wasm_bindgen(js_name = receiversReplaced)]
    pub fn receivers_replaced(&mut self) {
        self.inner.receivers_replaced();
        self.plan = None;
    }

    /// What the rule can achieve in this browser.
    #[must_use]
    pub fn capability(&self) -> AvCapability {
        self.inner.capability().into()
    }

    /// The target to set on the audio receiver now, milliseconds;
    /// `undefined` leaves it alone; `0` gives the target back
    /// (`jitterBufferTarget = null`).
    #[wasm_bindgen(js_name = audioSetMs)]
    #[must_use]
    pub fn audio_set_ms(&self) -> Option<u32> {
        self.plan.and_then(|plan| plan.audio.set_ms)
    }

    /// What the audio receiver was last told, milliseconds; `0` when
    /// nothing.
    #[wasm_bindgen(js_name = audioAskedMs)]
    #[must_use]
    pub fn audio_asked_ms(&self) -> u32 {
        self.plan.map_or(0, |plan| plan.audio.asked_ms)
    }

    /// Why the audio target is what it is.
    #[wasm_bindgen(js_name = audioReason)]
    #[must_use]
    pub fn audio_reason(&self) -> AvAudioReason {
        self.plan
            .map_or(AvAudioReason::NotFlowing, |plan| plan.audio.reason.into())
    }

    /// The target to set on a video receiver now, milliseconds; `undefined`
    /// leaves it alone; `0` gives the target back.
    #[wasm_bindgen(js_name = videoSetMs)]
    #[must_use]
    pub fn video_set_ms(&self, track: AvTrack) -> Option<u32> {
        self.video(track).and_then(|plan| plan.set_ms)
    }

    /// What a video receiver was last told, milliseconds; `0` when nothing.
    #[wasm_bindgen(js_name = videoAskedMs)]
    #[must_use]
    pub fn video_asked_ms(&self, track: AvTrack) -> u32 {
        self.video(track).map_or(0, |plan| plan.asked_ms)
    }

    /// A video track's measured delay minus the audio's, milliseconds:
    /// positive when the picture is later than the sound; `undefined` when
    /// either was not measured in the interval.
    #[wasm_bindgen(js_name = videoSkewMs)]
    #[must_use]
    pub fn video_skew_ms(&self, track: AvTrack) -> Option<i32> {
        self.video(track).and_then(|plan| plan.skew_ms)
    }

    /// Why a video target is what it is.
    #[wasm_bindgen(js_name = videoReason)]
    #[must_use]
    pub fn video_reason(&self, track: AvTrack) -> AvVideoReason {
        self.video(track)
            .map_or(AvVideoReason::NotFlowing, |plan| plan.reason.into())
    }
}

/// What the rule can and cannot achieve with the setters a browser has.
#[wasm_bindgen(js_name = avAlignCapability)]
#[must_use]
pub fn av_align_capability(audio_settable: bool, video_settable: bool) -> AvCapability {
    rust_av_align_capability(audio_settable, video_settable).into()
}

/// The word a diagnostic line uses for a capability, the same on every
/// client.
#[wasm_bindgen(js_name = avCapabilityName)]
#[must_use]
pub fn av_capability_name(capability: AvCapability) -> String {
    RustAvCapability::from(capability).name().to_string()
}

/// The word a diagnostic line uses for an audio reason, the same on every
/// client.
#[wasm_bindgen(js_name = avAudioReasonName)]
#[must_use]
pub fn av_audio_reason_name(reason: AvAudioReason) -> String {
    RustAvAudioReason::from(reason).name().to_string()
}

/// The word a diagnostic line uses for a video reason, the same on every
/// client.
#[wasm_bindgen(js_name = avVideoReasonName)]
#[must_use]
pub fn av_video_reason_name(reason: AvVideoReason) -> String {
    RustAvVideoReason::from(reason).name().to_string()
}

/// How often a client reads its receivers and calls `AvAlign.read`,
/// milliseconds. Chosen, not measured.
#[wasm_bindgen(js_name = avAlignReadingMs)]
#[must_use]
pub fn av_align_reading_ms() -> u32 {
    small_ms(AV_READING_MS)
}

/// The skew inside which a track is left as it is, milliseconds. Chosen,
/// not measured.
#[wasm_bindgen(js_name = avAlignDeadBandMs)]
#[must_use]
pub fn av_align_dead_band_ms() -> u32 {
    AV_DEAD_BAND_MS
}

/// The most the sound is asked to wait for a picture above what the audio
/// needs for itself, milliseconds. Chosen, not measured.
#[wasm_bindgen(js_name = avAlignSoundWaitMaxMs)]
#[must_use]
pub fn av_align_sound_wait_max_ms() -> u32 {
    AV_SOUND_WAIT_MAX_MS
}

/// Who is speaking in a group call: the ring on each tile and the one person
/// holding the floor, decided by one rule for the three clients
/// (`docs/ux/group-call-grid.md` sections 5.2 and 7.3).
///
/// One per call. For every person of the roster, at every reading, call
/// `sample` with the level that was read (`undefined` or `null` when it could
/// not be read), or `silence` while they are muted; then `decideFloor` with
/// the roster order, and read `speaking`, `floor` and the floor history back.
/// Levels are the root mean square of decoded samples, `0..1`. Times are
/// plain numbers on one millisecond clock; fractions are dropped and a
/// negative or non-finite time reads as 0.
#[wasm_bindgen(js_name = SpeakingTracker)]
#[derive(Debug, Default)]
pub struct SpeakingTracker {
    inner: RustSpeakingTracker,
}

#[wasm_bindgen(js_class = SpeakingTracker)]
impl SpeakingTracker {
    /// A tracker of a call nobody has been heard in.
    #[wasm_bindgen(constructor)]
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Name this device's own person (`undefined` for none). They are
    /// sampled and have a ring like anyone, and never hold the floor,
    /// wherever they stand in the order given to `decideFloor`.
    #[wasm_bindgen(js_name = setLocal)]
    pub fn set_local(&mut self, person: Option<String>) {
        self.inner.set_local(person.as_deref());
    }

    /// One level reading for one person at `nowMs`. No level is "could not
    /// be read": silence for the ring, and nothing for the person's noise
    /// floor. A level that is not a number is silence too.
    pub fn sample(&mut self, person: &str, level: Option<f64>, now_ms: f64) {
        self.inner.sample(person, level, whole_ms(now_ms));
    }

    /// The person is muted: their ring goes off at once and they give up the
    /// floor. What was learned about their room is kept.
    pub fn silence(&mut self, person: &str) {
        self.inner.silence(person);
    }

    /// The person left the call: everything about them is dropped.
    pub fn forget(&mut self, person: &str) {
        self.inner.forget(person);
    }

    /// Forget everyone who is not one of `people`, the roster as it is now.
    #[wasm_bindgen(js_name = keepOnly)]
    pub fn keep_only(&mut self, people: Vec<String>) {
        self.inner.keep_only(&people);
    }

    /// Settle who holds the floor after the samples so far, and return them
    /// (`undefined` for nobody). `order` is the roster in order, which
    /// breaks a tie; this device's own person may be in it and is skipped.
    #[wasm_bindgen(js_name = decideFloor)]
    pub fn decide_floor(&mut self, order: Vec<String>, now_ms: f64) -> Option<String> {
        self.inner
            .decide_floor(&order, whole_ms(now_ms))
            .map(str::to_owned)
    }

    /// Who holds the floor, as last decided. Never this device's own person.
    #[must_use]
    pub fn floor(&self) -> Option<String> {
        self.inner.floor().map(str::to_owned)
    }

    /// Everyone whose ring is on, this device's own person included, sorted
    /// by id.
    #[must_use]
    pub fn speaking(&self) -> Vec<String> {
        self.inner
            .speaking()
            .into_iter()
            .map(str::to_owned)
            .collect()
    }

    /// Whether the person's ring is on.
    #[wasm_bindgen(js_name = isSpeaking)]
    #[must_use]
    pub fn is_speaking(&self, person: &str) -> bool {
        self.inner.is_speaking(person)
    }

    /// Everyone who has held the floor, sorted by id. `floorHeldAtMs` is the
    /// same list's times, in the same order.
    #[wasm_bindgen(js_name = floorHolders)]
    #[must_use]
    pub fn floor_holders(&self) -> Vec<String> {
        self.inner
            .floor_history()
            .into_iter()
            .map(|(id, _)| id.to_owned())
            .collect()
    }

    /// When each person of `floorHolders` last held the floor, on the
    /// caller's clock, in that order.
    #[wasm_bindgen(js_name = floorHeldAtMs)]
    #[must_use]
    pub fn floor_held_at_ms(&self) -> Vec<f64> {
        self.inner
            .floor_history()
            .into_iter()
            // A time handed in as a number is far below 2^53 unless it was
            // nonsense to begin with.
            .map(|(_, at)| {
                #[allow(clippy::cast_precision_loss)]
                let at = at as f64;
                at
            })
            .collect()
    }

    /// When the person last held the floor, or `undefined` for someone who
    /// never has.
    #[wasm_bindgen(js_name = lastHeldFloorMs)]
    #[must_use]
    pub fn last_held_floor_ms(&self, person: &str) -> Option<f64> {
        self.inner.last_held_floor_ms(person).map(|at| {
            #[allow(clippy::cast_precision_loss)]
            let at = at as f64;
            at
        })
    }

    /// What counts as sound for the person now, on the scale of the levels
    /// (for the diagnostics line).
    #[must_use]
    pub fn threshold(&self, person: &str) -> f64 {
        self.inner.threshold(person)
    }
}

/// The threshold a person starts with, before anything is known about the
/// noise around their microphone. Chosen, not measured.
#[wasm_bindgen(js_name = speakingLevel)]
#[must_use]
pub fn speaking_level() -> f64 {
    SPEAKING_LEVEL
}

/// The lowest a person's threshold goes. Chosen, not measured.
#[wasm_bindgen(js_name = speakingLevelMin)]
#[must_use]
pub fn speaking_level_min() -> f64 {
    SPEAKING_LEVEL_MIN
}

/// The highest a person's threshold goes. Chosen, not measured.
#[wasm_bindgen(js_name = speakingLevelMax)]
#[must_use]
pub fn speaking_level_max() -> f64 {
    SPEAKING_LEVEL_MAX
}

/// Sound for this long turns the ring on, milliseconds. Chosen, not
/// measured.
#[wasm_bindgen(js_name = speakingRingOnMs)]
#[must_use]
pub fn speaking_ring_on_ms() -> u32 {
    small_ms(RING_ON_MS)
}

/// Silence for this long turns the ring off, milliseconds. Chosen, not
/// measured.
#[wasm_bindgen(js_name = speakingRingOffMs)]
#[must_use]
pub fn speaking_ring_off_ms() -> u32 {
    small_ms(RING_OFF_MS)
}

/// Continuous speech for this long takes the floor, milliseconds. Chosen,
/// not measured.
#[wasm_bindgen(js_name = speakingFloorOnsetMs)]
#[must_use]
pub fn speaking_floor_onset_ms() -> u32 {
    small_ms(FLOOR_ONSET_MS)
}

// ============================================================================
// ADR-0092 — the paperclip menu and the poll editor's anonymity switch
// ============================================================================

/// One paperclip-menu row.
#[wasm_bindgen]
#[derive(Clone)]
pub struct AttachmentMenuRow {
    item: &'static str,
    section: u8,
    disabled: Option<&'static str>,
}

#[wasm_bindgen]
impl AttachmentMenuRow {
    /// `"photo-or-video" | "camera" | "file" | "audio" | "poll" |
    /// "checklist" | "location" | "contact" | "article"`.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn item(&self) -> String {
        self.item.to_string()
    }

    /// The row's group (0 files, 1 things people answer, 2 things people
    /// share, 3 long text); a separator goes between rows whose sections
    /// differ.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn section(&self) -> u8 {
        self.section
    }

    /// `"no-camera" | "camera-in-call" | "no-location"` when shown disabled,
    /// else `undefined`.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn disabled(&self) -> Option<String> {
        self.disabled.map(str::to_string)
    }
}

/// The paperclip menu (`docs/ux/attachments.md` section 2.4). `role` is
/// `"owner" | "admin" | "member"`. Empty means no paperclip.
///
/// # Errors
///
/// `attachmentMenu.badRole` for another role string.
#[wasm_bindgen(js_name = attachmentMenu)]
pub fn attachment_menu(
    kind: ConversationKind,
    role: &str,
    has_camera: bool,
    has_location: bool,
    call_holds_camera: bool,
) -> Result<Vec<AttachmentMenuRow>, String> {
    use lakko_ui_rules::attachment_menu as am;
    use lakko_ui_rules::info::ConversationRole;
    let role = match role {
        "owner" => ConversationRole::Owner,
        "admin" => ConversationRole::Admin,
        "member" => ConversationRole::Member,
        _ => return Err("attachmentMenu.badRole: role must be owner, admin or member".to_string()),
    };
    Ok(am::attachment_menu(
        kind.into(),
        role,
        has_camera,
        has_location,
        call_holds_camera,
    )
    .into_iter()
    .map(|r| AttachmentMenuRow {
        item: r.item.name(),
        section: r.item.section(),
        disabled: r.disabled.map(am::AttachmentMenuDisabled::name),
    })
    .collect())
}

/// What the poll editor shows for anonymity in a conversation of `kind`
/// with `accounts` distinct accounts: `"not-offered" | "switch-default-on" |
/// "always-anonymous"`.
#[wasm_bindgen(js_name = pollAnonymity)]
#[must_use]
pub fn poll_anonymity(kind: ConversationKind, accounts: u32) -> String {
    use lakko_ui_rules::attachment_menu as am;
    match am::poll_anonymity(kind.into(), accounts as usize) {
        am::PollAnonymity::NotOffered => "not-offered",
        am::PollAnonymity::SwitchDefaultOn => "switch-default-on",
        am::PollAnonymity::AlwaysAnonymous => "always-anonymous",
    }
    .to_string()
}

/// A sent photo's longest side at most, pixels.
#[wasm_bindgen(js_name = photoMaxLongestSidePx)]
#[must_use]
pub fn photo_max_longest_side_px() -> u32 {
    lakko_ui_rules::attachment_menu::PHOTO_MAX_LONGEST_SIDE_PX
}

// ============================================================================
// Call invitation card (docs/ux/call-links.md section 3.1, ADR-0032
// amendment of 2026-12-01)
// ============================================================================

/// What a call invitation card in a chat shows.
#[wasm_bindgen(js_name = CallLinkCard)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CallLinkCard {
    /// `Call invitation` with `Join`.
    Live = 0,
    /// `Call ended at <time>`, the time of the earliest `call_ended` message
    /// for this link in the chat; no `Join`.
    Ended = 1,
    /// `Call link expired`, no time, no `Join`.
    Expired = 2,
}

/// What the card of a message sent at `cardSentAtMs` shows at `nowMs`,
/// given the DS time of the EARLIEST `call_ended` message for the same link
/// in this chat (`undefined` when none is held). Times are milliseconds
/// since the epoch as JavaScript numbers; both message times are the DS
/// rows' server times. An end message wins at any age; without one, a card
/// at least the link lifetime old is expired.
#[wasm_bindgen(js_name = callLinkCard)]
#[must_use]
pub fn call_link_card(
    card_sent_at_ms: f64,
    earliest_end_at_ms: Option<f64>,
    now_ms: f64,
) -> CallLinkCard {
    use lakko_ui_rules::call_link_card::CallLinkCard as R;
    match lakko_ui_rules::call_link_card::call_link_card(
        whole_ms(card_sent_at_ms),
        earliest_end_at_ms.map(whole_ms),
        whole_ms(now_ms),
    ) {
        R::Live => CallLinkCard::Live,
        R::Ended => CallLinkCard::Ended,
        R::Expired => CallLinkCard::Expired,
    }
}

/// Fold one more `call_ended` row time into the earliest held for a link:
/// the earliest message decides the time, the rest change nothing.
#[wasm_bindgen(js_name = earliestCallEnd)]
#[must_use]
#[allow(clippy::cast_precision_loss)] // epoch milliseconds fit an f64 exactly
pub fn earliest_call_end(held: Option<f64>, arrived_at_ms: f64) -> f64 {
    lakko_ui_rules::call_link_card::earliest_call_end(held.map(whole_ms), whole_ms(arrived_at_ms))
        as f64
}

/// How long a call link lives, in milliseconds (the `Expired` threshold).
#[wasm_bindgen(js_name = callLinkLifetimeMs)]
#[must_use]
#[allow(clippy::cast_precision_loss)] // twelve hours fits an f64 exactly
pub fn call_link_lifetime_ms() -> f64 {
    lakko_ui_rules::call_link_card::call_link_lifetime_ms() as f64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_media_mosaic_crosses_the_boundary_intact() {
        let m = media_mosaic(320, media_mosaic_gap(), &[1000, 1600], &[1000, 900]);
        assert_eq!((m.width(), m.height(), m.count()), (320, 89, 2));
        assert_eq!(m.tiles(), vec![0, 0, 159, 89, 161, 0, 159, 89]);
        // A missing height reads as unknown (4:3 at 320 = 240).
        assert_eq!(
            media_mosaic(320, 2, &[7], &[]).tiles(),
            vec![0, 0, 320, 240]
        );
        assert_eq!(media_mosaic_max_items(), 10);
    }

    #[test]
    fn the_subscriber_list_crosses_the_boundary_intact() {
        let list = channel_subscriber_list(
            vec!["bb02".to_owned(), "aa01".to_owned()],
            vec!["pixel".to_owned(), "iphone".to_owned()],
            &[1, 0],
            vec!["aa01".to_owned(), "bb02".to_owned()],
            Some(2.0),
            true,
        );
        assert_eq!(list.people_count(), 1);
        assert_eq!(list.person_cards(0), vec![0]);
        assert!(list.person_removable(0));
        assert!(list.person_cards(5).is_empty());
        assert_eq!(list.others(), vec![0]);
        assert!((list.others_count() - 1.0).abs() < f64::EPSILON);
    }

    #[test]
    fn archived_section_reaches_the_shared_rule() {
        let none = archived_section(&[0, 0], &[], false, false);
        assert!(!none.bar());
        assert_eq!(none.top_count(), 2);
        let archived = [0, 1, 1];
        let chats = archived_section(&archived, &[], false, false);
        assert_eq!(chats.view(), "chats");
        assert_eq!(chats.top_count(), 1);
        assert_eq!(chats.archived_count(), 2);
        assert!(chats.bar());
        let open = archived_section(&archived, &[], false, true);
        assert_eq!(open.view(), "archive");
        assert!(!open.bar());
        let search = archived_section(&archived, &[], true, false);
        assert!(search.divider());
        // A pinned archived row stays with the pins.
        let pinned = archived_section(&[1, 0, 1], &[1, 0, 0], false, false);
        assert_eq!(pinned.top_count(), 2);
    }

    #[test]
    fn the_collapsed_comment_line_crosses_the_boundary_intact() {
        let c = collapsed_comments(0, 2, true, false, Some(2.0));
        assert_eq!(c.kind(), "comment");
        assert_eq!(c.count(), None);
        let c = collapsed_comments(5, 20, true, true, Some(30.0));
        assert_eq!((c.kind().as_str(), c.count()), ("count", Some(13)));
        assert_eq!(
            collapsed_comments(5, 20, true, true, None).kind(),
            "unknown"
        );
        assert_eq!(
            collapsed_comments(5, 20, true, true, Some(-1.0)).kind(),
            "unknown"
        );
        assert_eq!(
            collapsed_comments(0, 0, false, false, Some(2.0)).kind(),
            "nothing"
        );
    }

    #[test]
    fn the_channel_notification_rule_crosses_the_boundary_intact() {
        let now = 1_800_000_000_000.0;
        let ongoing =
            ChannelNotifyContext::new(false, false, 3.0, 4.0, ChannelReadKind::Ongoing, now);
        let batch = channel_posts_to_notify(
            &ongoing,
            vec![6.0, 4.0, 5.0],
            &[1, 1, 1],
            &[0, 0, 0],
            vec![now, now, now],
        );
        assert_eq!(batch.notify(), vec![2, 0]);
        assert!((batch.last_notified() - 6.0).abs() < f64::EPSILON);
        // A record the arrays are short of never notifies.
        let short = channel_posts_to_notify(&ongoing, vec![7.0, 8.0], &[1], &[0], vec![now]);
        assert_eq!(short.notify(), vec![0]);
        let muted = ChannelNotifyContext::new(true, false, 3.0, 4.0, ChannelReadKind::Ongoing, now);
        assert!(!channel_post_notifies(&muted, 9.0, true, false, now, true));
        let first = ChannelNotifyContext::new(
            false,
            false,
            0.0,
            0.0,
            ChannelReadKind::FirstAfterSubscribe,
            now,
        );
        assert!(channel_post_notifies(&first, 2.0, true, false, now, true));
        assert!(!channel_post_notifies(
            &first,
            2.0,
            true,
            false,
            now - 3_600_000.0,
            true
        ));
        let history =
            ChannelNotifyContext::new(false, false, 0.0, 0.0, ChannelReadKind::History, now);
        assert!(
            channel_posts_to_notify(&history, vec![1.0], &[1], &[0], vec![now])
                .notify()
                .is_empty()
        );
        // A negative cursor reads as 0: never above a marker.
        assert!(!channel_post_notifies(
            &ongoing, -5.0, true, false, now, true
        ));
    }

    #[test]
    fn the_avatar_initials_cross_the_boundary_intact() {
        assert_eq!(avatar_initials("QA Phase A"), "QP");
        assert_eq!(avatar_initials("VG3"), "VG");
        assert_eq!(avatar_initials(""), "");
    }

    #[test]
    fn the_split_list_width_crosses_the_boundary_intact() {
        assert_eq!(split_list_width(1024, split_list_max_width()), 340);
        assert_eq!(split_list_width(744, split_list_max_width()), 292);
        assert_eq!(split_list_width(744, split_settings_max_width()), 280);
        assert_eq!(split_list_width(600, split_list_max_width()), 240);
        assert_eq!(split_list_width(2000, 0), split_list_min_width());
        assert_eq!((split_rail_width(), split_content_min_width()), (72, 380));
    }

    #[test]
    fn the_av_alignment_crosses_the_boundary_intact() {
        assert_eq!(
            (
                av_align_reading_ms(),
                av_align_dead_band_ms(),
                av_align_sound_wait_max_ms()
            ),
            (1000, 30, 300)
        );
        assert_eq!(
            av_align_capability(false, true),
            AvCapability::PictureWaitsOnly
        );
        assert_eq!(
            av_capability_name(AvCapability::PictureWaitsOnly),
            "picture-waits-only"
        );
        assert_eq!(
            av_audio_reason_name(AvAudioReason::WaitBounded),
            "wait-bounded"
        );
        assert_eq!(
            av_video_reason_name(AvVideoReason::SoundWaits),
            "sound-waits"
        );

        let mut a = AvAlign::new(true, true);
        assert_eq!(a.capability(), AvCapability::Full);
        // Before the first read there is nothing to set.
        assert_eq!(a.video_set_ms(AvTrack::Light), None);
        assert_eq!(a.audio_asked_ms(), 0);
        // Light at the 290 ms floor, the sound at 450 (as fractions, the way
        // statistics divide): light starts at the sound's delay; main is
        // observed only; middle was not reported and is not flowing.
        a.set_audio(true, Some(449.6), None);
        a.set_video(AvTrack::Main, true, false, true, Some(490.2), Some(120.0));
        a.set_video(AvTrack::Light, true, true, false, Some(290.4), None);
        a.read(0.0);
        assert_eq!(a.video_set_ms(AvTrack::Light), Some(450));
        assert_eq!(a.video_asked_ms(AvTrack::Light), 450);
        assert_eq!(a.video_skew_ms(AvTrack::Light), Some(-160));
        assert_eq!(a.video_reason(AvTrack::Light), AvVideoReason::Started);
        assert_eq!(a.video_set_ms(AvTrack::Main), None);
        assert_eq!(a.video_skew_ms(AvTrack::Main), Some(40));
        assert_eq!(a.video_reason(AvTrack::Main), AvVideoReason::EngineSynced);
        assert_eq!(a.video_reason(AvTrack::Middle), AvVideoReason::NotFlowing);
        assert_eq!(a.audio_set_ms(), None);
        assert_eq!(a.audio_reason(), AvAudioReason::Free);
        // The sound jumps to 990: 240 ms a second upwards.
        a.set_audio(true, Some(990.0), None);
        a.set_video(AvTrack::Light, true, true, false, Some(450.0), None);
        a.read(1000.7);
        assert_eq!(a.video_set_ms(AvTrack::Light), Some(690));
        assert_eq!(a.video_reason(AvTrack::Light), AvVideoReason::Raising);
        // Nothing reported: nothing flows, nothing is set, nothing forgotten.
        a.read(2000.0);
        assert_eq!(a.video_set_ms(AvTrack::Light), None);
        assert_eq!(a.video_asked_ms(AvTrack::Light), 690);
        assert_eq!(a.audio_reason(), AvAudioReason::NotFlowing);
        // A reading that is not a number is not a measurement.
        a.set_audio(true, Some(f64::NAN), None);
        a.set_video(AvTrack::Light, true, true, false, Some(-3.0), None);
        a.read(3000.0);
        assert_eq!(a.audio_reason(), AvAudioReason::NoReading);
        assert_eq!(a.video_skew_ms(AvTrack::Light), None);
        // New receivers are told again.
        a.receivers_replaced();
        a.set_audio(true, Some(990.0), None);
        a.set_video(AvTrack::Light, true, true, false, Some(690.0), None);
        a.read(4000.0);
        assert_eq!(a.video_set_ms(AvTrack::Light), Some(990));
    }

    #[test]
    fn the_tile_video_rule_crosses_the_boundary_intact() {
        assert_eq!(
            (
                tile_main_min_width_px(),
                tile_light_max_width_px(),
                middle_sender_min_people()
            ),
            (960, 240, 3)
        );
        assert_eq!(tile_video_quality(2, 100, false), TileVideoQuality::Main);
        assert_eq!(tile_video_quality(3, 960, true), TileVideoQuality::Main);
        assert_eq!(tile_video_quality(3, 959, true), TileVideoQuality::Middle);
        assert_eq!(tile_video_quality(3, 2000, false), TileVideoQuality::Middle);
        assert_eq!(tile_video_quality(3, 240, false), TileVideoQuality::Middle);
        assert_eq!(tile_video_quality(3, 239, false), TileVideoQuality::Light);
        assert_eq!(tile_video_quality(3, 239, true), TileVideoQuality::Light);
        assert!(!middle_sender_wanted(2));
        assert!(middle_sender_wanted(3));
        // The names are the SFU frame's own.
        for quality in [
            TileVideoQuality::Main,
            TileVideoQuality::Middle,
            TileVideoQuality::Light,
        ] {
            assert!(
                lakko_sfu_proto::VideoQuality::from_wire(&tile_video_quality_name(quality))
                    .is_some()
            );
        }
        assert_eq!(tile_video_quality_name(TileVideoQuality::Middle), "middle");
    }

    #[test]
    fn the_layer_display_crosses_the_boundary_intact() {
        assert_eq!(
            (
                layer_full_stall_ms(),
                layer_light_fresh_ms(),
                layer_full_steady_ms(),
                layer_first_frame_grace_ms(),
                layer_tick_ms()
            ),
            (150, 250, 1000, 1500, 50)
        );
        let mut d = LayerDisplay::new(0.0, true);
        for t in (0..=1000).step_by(20) {
            assert_eq!(d.full_frame(f64::from(t)), ShownLayer::Full);
            assert_eq!(d.light_frame(f64::from(t)), ShownLayer::Full);
        }
        for t in (1020..=1280).step_by(20) {
            d.light_frame(f64::from(t));
        }
        // Fractions of a millisecond are dropped: 1299.9 is 1299, one short
        // of the 300 ms without a full frame at which the tile hands over.
        assert_eq!(d.tick(1299.9), ShownLayer::Full);
        assert_eq!(d.tick(1330.5), ShownLayer::Light);
        assert_eq!(d.shown(), ShownLayer::Light);
        assert_eq!(d.counters(), vec![1.0, 0.0, 330.0, 330.0]);
        assert_eq!(d.drain(), vec![1.0, 0.0, 330.0, 330.0]);
        assert_eq!(d.drain(), vec![0.0; 4]);
        assert_eq!(d.set_light_available(false, 1350.0), ShownLayer::Full);
        // Nothing a browser can hand over moves the clock backwards or
        // panics.
        for odd in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY, -5.0, 1e300] {
            d.tick(odd);
            d.full_frame(odd);
        }
        assert_eq!(d.resync(5000.0), ShownLayer::Full);
    }

    #[test]
    fn visibility_transitions_cross_the_boundary_intact() {
        use crate::scoped_discovery::{default_visibility_setting, ScopeKind};
        let s = default_visibility_setting();
        let nobody = choose_visibility_mode(&s, VisibilityMode::Nobody);
        assert_eq!(nobody.mode(), VisibilityMode::Nobody);
        assert_eq!(choose_visibility_mode(&nobody, VisibilityMode::Some), s);
        let off = set_contacts_of_contacts(&set_groups_visible(&s, false), false);
        assert_eq!(off.mode(), VisibilityMode::Nobody);

        let scope = |b: u8| ScopeId::new(ScopeKind::Group, vec![b; 8]);
        let excluded = exclude_scope_under_all(&s, vec![scope(1), scope(2)], &scope(2)).unwrap();
        assert_eq!(excluded.groups(), Some(GroupsForm::Chosen));
        assert_eq!(excluded.chosen(), vec![scope(1)]);
        let chosen = set_scope_chosen(&excluded, &scope(3), true).unwrap();
        assert_eq!(chosen.chosen(), vec![scope(1), scope(3)]);
        assert_eq!(
            set_groups_form(&chosen, GroupsForm::All).groups(),
            Some(GroupsForm::All)
        );
        let e = set_scope_chosen_inner(&s, &ScopeId::new(ScopeKind::Channel, vec![]), true)
            .unwrap_err();
        assert_eq!(
            (e.property, e.code.as_str()),
            ("visibilityError", "scopeIdLength")
        );
        assert!(exclude_scope_under_all_inner(
            &s,
            &[ScopeId::new(ScopeKind::Group, vec![])],
            &scope(1)
        )
        .is_err());
    }

    #[test]
    fn contact_transitions_cross_the_boundary_intact() {
        use crate::scoped_discovery::{allows_contact, default_visibility_setting};
        let s = default_visibility_setting();
        let chosen = set_contacts_form(&s, ContactsForm::Chosen);
        assert_eq!(chosen.contacts_form(), ContactsForm::Chosen);
        // The memory of the form crosses too.
        let nobody = choose_visibility_mode(&chosen, VisibilityMode::Nobody);
        let back = choose_visibility_mode(&nobody, VisibilityMode::Some);
        assert_eq!(back.contacts_form(), ContactsForm::Chosen);

        let all = [[1u8; 16], [2u8; 16]].concat();
        let excluded = exclude_contact_under_all(&s, &all, &[2; 16]).unwrap();
        assert_eq!(excluded.contacts_form(), ContactsForm::Chosen);
        assert_eq!(excluded.chosen_contacts(), vec![1u8; 16]);
        assert!(!allows_contact(&excluded, &[2; 16]));
        let more = set_contact_chosen(&excluded, &[3; 16], true).unwrap();
        assert_eq!(more.chosen_contacts(), [[1u8; 16], [3u8; 16]].concat());
        assert_eq!(
            set_contact_chosen(&more, &[1; 16], false)
                .unwrap()
                .chosen_contacts(),
            vec![3u8; 16]
        );
        for refused in [
            set_contact_chosen_inner(&s, &[1; 15], true),
            exclude_contact_under_all_inner(&s, &[1; 17], &[1; 16]),
            exclude_contact_under_all_inner(&s, &all, &[]),
        ] {
            let e = refused.unwrap_err();
            assert_eq!(
                (e.property, e.code.as_str()),
                ("visibilityError", "contactIdLength")
            );
        }
    }

    fn row(id: &str, kind: ConversationKind, at: Option<i64>) -> ConversationRow {
        ConversationRow::new(
            id.to_string(),
            kind,
            "Same".to_string(),
            at,
            false,
            false,
            None,
            None,
        )
    }

    #[test]
    fn the_boundary_carries_the_order_the_core_decided() {
        let rows = vec![
            row("old", ConversationKind::Chat, Some(1)),
            row("new", ConversationKind::Channel, Some(9)),
        ];
        assert_eq!(order_conversations(rows, None), vec![1, 0]);
    }

    #[test]
    fn the_pin_order_crosses_the_boundary() {
        let pinned = |id: &str, at| {
            ConversationRow::new(
                id.to_string(),
                ConversationKind::Chat,
                "Same".to_string(),
                at,
                true,
                false,
                None,
                None,
            )
        };
        let (a, b) = (pinned("a", Some(9)), pinned("b", Some(1)));
        assert_eq!(
            order_conversations(vec![a, b], Some(vec!["b".into(), "a".into()])),
            vec![1, 0]
        );
        let shown: Vec<String> = vec!["a".into(), "b".into()];
        assert_eq!(
            pin_order_after_move(shown.clone(), shown.clone(), "a", 1),
            vec!["b".to_string(), "a".to_string()]
        );
        assert_eq!(
            pin_order_after_pin(shown.clone(), shown.clone(), "c"),
            vec!["c".to_string(), "a".to_string(), "b".to_string()]
        );
        assert_eq!(
            pin_order_after_unpin(shown.clone(), shown.clone(), "a"),
            vec!["b".to_string()]
        );
        assert!(!pin_can_move(shown, "a", true));
    }

    #[test]
    fn the_sections_cross_the_boundary_as_the_names_web_already_uses() {
        let ended = person_info_sections(PersonInfoCapabilities::new(true, true, None, None));
        assert!(ended.contains(&"delete-chat".to_string()));
        assert!(!ended.contains(&"call".to_string()));
        let removed =
            person_info_sections(PersonInfoCapabilities::new(false, false, Some(true), None));
        assert!(!removed.iter().any(|s| s == "their-contacts-can-find-me"));
        assert!(
            person_info_sections(PersonInfoCapabilities::new(false, true, Some(true), None))
                .iter()
                .any(|s| s == "their-contacts-can-find-me")
        );
        assert!(removed.contains(&"add-contact".to_string()));
        assert!(!removed.contains(&"remove-contact".to_string()));
        let blocked =
            person_info_sections(PersonInfoCapabilities::new(false, false, None, Some(true)));
        assert!(blocked.contains(&"unblock".to_string()));
        assert!(blocked.contains(&"report".to_string()));
        assert_eq!(
            block_verdict("group-message", true).ok().as_deref(),
            Some("collapse")
        );
        assert_eq!(
            block_verdict("group-message", false).ok().as_deref(),
            Some("show")
        );
        assert_eq!(
            channel_info_sections(ChannelInfoCapabilities::new(
                ChannelRole::Subscriber,
                true,
                false,
                true
            )),
            [
                "handle",
                "channel-description",
                "subscribers",
                "members-can-find-me",
                "report",
                "unsubscribe"
            ]
        );
        assert_eq!(
            channel_info_sections(ChannelInfoCapabilities::new(
                ChannelRole::Owner,
                true,
                false,
                true
            )),
            [
                "handle",
                "channel-description",
                "rename-group",
                "invite-people",
                "invite-link",
                "subscribers",
                "admins",
                "reactions",
                "group-type",
                "members-can-find-me",
                "delete-group"
            ]
        );
        let publisher = channel_info_sections(ChannelInfoCapabilities::new(
            ChannelRole::Publisher,
            false,
            true,
            false,
        ));
        assert_eq!(
            publisher,
            [
                "channel-description",
                "invite-people",
                "invite-link",
                "subscribers",
                "admins"
            ]
        );
        assert!(!publisher.iter().any(|s| s == "manage-channel"));
        assert_eq!(info_target(ConversationKind::Group), InfoTarget::Group);
    }

    #[test]
    fn the_ring_rule_crosses_the_boundary_intact() {
        assert_eq!(ring_decision(false, 0), RingDecision::Ring);
        assert_eq!(ring_decision(true, 0), RingDecision::Silent);
        assert_eq!(
            ring_decision(false, call_ring_window_ms()),
            RingDecision::TooLate
        );
        assert_eq!(remaining_ring_ms(call_ring_window_ms()), 0);
    }

    #[test]
    fn the_gate_agrees_with_the_core_across_the_boundary() {
        assert!(looks_like_a_name("@anna"));
        assert!(!looks_like_a_name("ab"));
        assert_eq!(bare_name("  @anna "), "anna");
    }

    #[test]
    fn the_speaking_rule_crosses_the_boundary_intact() {
        assert_eq!(
            (
                speaking_ring_on_ms(),
                speaking_ring_off_ms(),
                speaking_floor_onset_ms()
            ),
            (200, 800, 1500)
        );
        assert!(speaking_level().to_bits() == 0.02_f64.to_bits());
        assert!(speaking_level_min().to_bits() == 0.005_f64.to_bits());
        assert!(speaking_level_max().to_bits() == 0.05_f64.to_bits());
        let mut t = SpeakingTracker::new();
        t.set_local(Some("me".into()));
        let order = || vec!["me".to_string(), "a".to_string(), "b".to_string()];
        assert_eq!(t.floor(), None);
        for step in 0..=15_u32 {
            // Fractions of a millisecond are dropped.
            let now = f64::from(step * 100) + 0.9;
            t.sample("me", Some(0.4), now);
            t.sample("b", Some(0.3), now);
            t.sample("a", None, now);
            let floor = t.decide_floor(order(), now);
            assert_eq!(t.is_speaking("b"), step >= 2);
            assert_eq!(floor.as_deref(), (step == 15).then_some("b"));
        }
        assert_eq!(t.speaking(), vec!["b".to_string(), "me".to_string()]);
        assert_eq!(t.floor().as_deref(), Some("b"));
        assert_eq!(t.floor_holders(), vec!["b".to_string()]);
        assert_eq!(t.floor_held_at_ms(), vec![1500.0]);
        assert_eq!(t.last_held_floor_ms("b"), Some(1500.0));
        assert_eq!(t.last_held_floor_ms("me"), None);
        assert!(t.threshold("a").to_bits() == speaking_level().to_bits());
        // A quiet room pulls the threshold down; a mute keeps it.
        for step in 16..=45_u32 {
            t.sample("a", Some(0.002), f64::from(step * 100));
        }
        assert!((t.threshold("a") - 0.006).abs() < 1e-9);
        t.silence("b");
        assert_eq!(t.decide_floor(order(), 4500.0), None);
        assert_eq!(t.speaking(), vec!["me".to_string()]);
        assert_eq!(t.last_held_floor_ms("b"), Some(1500.0));
        t.forget("b");
        assert!(t.floor_holders().is_empty());
        t.keep_only(vec!["a".into()]);
        assert!(t.speaking().is_empty());
        // Nothing a browser can hand over panics.
        for odd in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY, -5.0, 1e300] {
            t.sample("a", Some(odd), odd);
            t.sample("", None, odd);
            t.decide_floor(Vec::new(), odd);
        }
    }

    #[test]
    fn conversation_info_and_handle_suggestion() {
        let sections =
            conversation_info_sections("group", "owner", true, false, false, true).unwrap();
        assert_eq!(sections.first().map(String::as_str), Some("handle"));
        assert!(sections.iter().any(|s| s == "reactions"));
        let channel_admin =
            conversation_info_sections("channel", "admin", false, false, false, true).unwrap();
        assert!(!channel_admin.iter().any(|s| s == "reactions"));
        assert!(conversation_info_sections("dm", "owner", true, false, false, true).is_err());
        assert!(suggest_handle("Book Club", "group", false, 0)
            .unwrap()
            .starts_with("book_club"));
    }

    #[test]
    fn the_call_link_card_rule_crosses_the_boundary() {
        let t = 1_800_000_000_000_f64;
        let life = call_link_lifetime_ms();
        assert_eq!(call_link_card(t, None, t + 1.0), CallLinkCard::Live);
        assert_eq!(
            call_link_card(t, Some(t + 9.0), t + 10.0),
            CallLinkCard::Ended
        );
        assert_eq!(call_link_card(t, None, t + life), CallLinkCard::Expired);
        assert!((earliest_call_end(Some(5.0), 9.0) - 5.0).abs() < f64::EPSILON);
    }
}
