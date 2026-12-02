// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import Foundation
import LakkoCore
import WebRTC

/// Chat-UI adapter for the iOS native `SfuCallSession` — the analog of
/// the web `createSfuCallUi` (`apps/web/src/calls/sfu-call-ui.ts`).
///
/// Binds the session's callbacks onto a `CallUiState` so the existing
/// `CallScreen` renders a live SFU roster with no per-call-type
/// branching in the view:
///   * lifecycle `State` -> `CallPhase` (+ the E2EE pill flips active on
///     `connected`, since the SFrame seed is armed at connect),
///   * `welcome` / `peer-joined` / `peer-left` -> the roster,
///   * a remote video track -> its own per-participant tile, keyed on
///     the MSID stream-id (== the source peer id, so the roster id is
///     `"peer-<streamId>"`); audio plays out automatically.
///
/// The caller owns deriving the inputs (the JWT via `CallJwtClient`, the
/// seed via `Group.exportSecret("lakko/call/v1", callId, 32)`, the leaf
/// via `group.ownLeafIndex`, the SFU base URL from config) and passes
/// them in the `SfuCallSession.Config`; this adapter is pure glue.
///
/// The closures capture the `CallUiState` + the name resolver directly
/// (not `self`), so there is no init-order chicken-and-egg and no retain
/// cycle through the session.
/// Relay so the session's `onVideoPublishState` callback (built at
/// construction, before `self` is fully initialised) can forward into a
/// mutable observer the caller sets later — mirrors the pattern
/// `MultiJoinerCall` uses to capture a value (not `self`) in its callbacks.
private final class VideoPublishStateRelay {
    var handler: ((SfuCallSession.VideoPublishState) -> Void)?
}

/// Sticky last-known remote camera state, keyed by the roster tile id
/// (`"peer-<peerId>"`), so a video-track ARRIVAL for a peer we already
/// know is camera-muted is never wrongly flipped back on. This closes the
/// join-time race: a newcomer subscribing to an already-muted peer A gets
/// A's still-present (disabled) video track — `onRemoteVideoTrack` fires —
/// AND A's `onRemoteMediaState(off)` re-announce, in a non-deterministic
/// order; without the sticky map a late track-add would wrongly show A as
/// camera-on (a frozen/black tile). Media-state is authoritative; a track
/// arrival only defers to it.
///
/// A reference type (not `self`) so the init-time callbacks can capture it
/// before `session` is assigned, mirroring `VideoPublishStateRelay`. All
/// access stays on the `@MainActor` the existing `setParticipantCamera`
/// calls already run on — no new concurrency.
private final class CameraStateTracker {
    var lastKnownCameraOn: [String: Bool] = [:]
    /// The microphone each remote peer last announced, keyed like the camera
    /// map (`"peer-<peerId>"`). A state that arrives before the peer's tile
    /// exists is not lost: the tile is built from it.
    var lastKnownMicOn: [String: Bool] = [:]
}

/// Per-participant remote-video probes, and which participants have actually
/// produced a picture.
///
/// ## Why the SFU path needed this at all
///
/// `CallScreen` chooses its layout with
/// `CallScreenPresentation.layout(remoteCount:remotePicture:)`: more than one
/// remote is a gallery, otherwise it is the full-screen video if there is a
/// picture and the portrait if there is not. `remotePicture` reads
/// `CallUiState.remoteVideoFlowing`, and until now that property had exactly
/// ONE writer in the whole app — the 1x1 `CallSession.driveFrom` path. The SFU
/// path never wrote it and never attached a `RemoteVideoFrameProbe`, so on a
/// group call it was permanently `false`.
///
/// With exactly one other person on a group call — the commonest group call
/// there is, two people — that made the layout permanently `.portrait`, which
/// draws no tiles at all. The other participant could be publishing camera,
/// the track could be arriving, SFrame could be opening every frame, and the
/// screen would still show a generic avatar and a timer. A live test read that
/// screen as "group video does not work"; what it showed was a screen
/// structurally incapable of showing video for a two-person call.
///
/// Three or more remotes go to the gallery and were unaffected, which is why
/// this survived.
///
/// A reference type (not `self`) so the init-time callbacks can capture it,
/// mirroring `CameraStateTracker`. Main-actor confined like the rest of them.
private final class RemotePictureTracker {
    /// Probe per participant id, held so it can be detached when that
    /// participant's track is replaced or the participant leaves.
    var probes: [String: RemoteVideoFrameProbe] = [:]
    /// The track each probe is attached to — a probe must be removed from the
    /// exact track it was added to.
    var probed: [String: RTCVideoTrack] = [:]
    /// Participants whose track has rendered at least one frame.
    var flowing: Set<String> = []
}

/// The name this device typed for the call (`docs/ux/calls.md` section 4.1),
/// held by reference so the init-time callbacks can read the current one.
private final class OwnCallNameBox {
    var name: String
    init(name: String) { self.name = name }
}

/// The call safety number the encryption chip shows, and the seed it was
/// derived from (`docs/ux/calls.md` section 5). Both follow every rekey
/// (ADR-0029): a number of a seed the call has left would vouch for a key no
/// longer in use and disagree with anyone who joined after the rekey. Held by
/// reference so the init-time state callback reads the current number.
@MainActor
final class CallSafetyNumberTracker {
    private(set) var number: String?
    private var seed: Data?
    private let derive: (Data) -> String?

    /// `derive` is `callSafetyNumber(seed:)` in production; a failure is
    /// `nil`, and the chip then shows no number rather than a wrong one.
    init(seed: Data?, derive: @escaping (Data) -> String? = { try? callSafetyNumber(seed: $0) }) {
        self.seed = seed
        self.derive = derive
        self.number = seed.flatMap(derive)
    }

    /// The call moved to `newSeed`. Publishes the new number to `ui` at once
    /// when `connected` (before that, the `connected` transition publishes
    /// the number held then). An unchanged seed changes nothing.
    func rekey(_ newSeed: Data, connected: Bool, ui: CallUiState) {
        if let seed, seed == newSeed { return }
        seed = newSeed
        number = derive(newSeed)
        if connected { publish(to: ui) }
    }

    /// The chip: armed, with the current number.
    func publish(to ui: CallUiState) {
        ui.setE2ee(CallUiState.E2eeState(active: true, shortFingerprint: number))
    }
}

@MainActor
final class SfuCallUi {
    /// The underlying session (for direct control if needed).
    let session: SfuCallSession
    private let ui: CallUiState
    private let videoStateRelay: VideoPublishStateRelay
    /// Who is speaking, read on this device from the call's own audio
    /// (`docs/ux/group-call-grid.md` section 7.3).
    private let speaking: GroupSpeakingMonitor
    /// The remote camera / microphone states last announced, cleared on
    /// hang-up.
    private let mediaTracker: CameraStateTracker
    /// The number the encryption chip shows; follows every rekey.
    private let safetyNumber: CallSafetyNumberTracker

    /// Optional observer for the mid-call camera-on lifecycle (piece B) —
    /// the analog of the web `onVideoPublishState`. Set it to drive a
    /// camera-button spinner. The fail-safe revert itself is driven by
    /// ``publishVideo()``'s throw (``GroupCallHost`` catches it), not by this.
    var onVideoPublishState: ((SfuCallSession.VideoPublishState) -> Void)? {
        get { videoStateRelay.handler }
        set { videoStateRelay.handler = newValue }
    }

    init(
        config: SfuCallSession.Config,
        ui: CallUiState,
        localDisplayName: String = "",
        // Who each remote tile is, from the peers' verified announcements
        // (ADR-0078 section 2). `nil`: every remote tile stays unnamed (the
        // tile's unnamed state, ``CallTileName``).
        peerNames: GroupCallPeerNames? = nil
    ) {
        self.ui = ui
        let relay = VideoPublishStateRelay()
        self.videoStateRelay = relay
        let speaking = GroupSpeakingMonitor(ui: ui)
        self.speaking = speaking
        // Sticky last-known remote camera state (join-race guard, below).
        // Captured by the media-state / track / peer-left closures, not `self`.
        let cameraTracker = CameraStateTracker()
        self.mediaTracker = cameraTracker
        // Per-participant video probes — what makes a two-person group call
        // able to reach the video layout at all (see `RemotePictureTracker`).
        let pictureTracker = RemotePictureTracker()
        let screenTracker = ScreenShareTracks()
        // The name typed for this call earlier in this app run, if any.
        let callIdHex = config.callIdHex
        let ownCallName = OwnCallNameBox(
            name: callIdHex.map { CallNameMemory.remembered(callIdHex: $0) } ?? "")
        let audio = config.audio
        let video = config.video
        // Canonical call safety number derived from the shared seed — the
        // same string every participant derives, shown in the E2EE pill
        // for an out-of-band man-in-the-middle check. Display-only +
        // non-critical: a derivation failure (only on a wrong-length seed,
        // which the MLS exporter never emits) must never break the call,
        // so it degrades to no fingerprint. Re-derived on every rekey.
        let safetyNumber = CallSafetyNumberTracker(seed: config.seed)
        self.safetyNumber = safetyNumber

        let callbacks = SfuCallSession.Callbacks(
            onStateChange: { state in
                switch state {
                case .connecting:
                    ui.setPhase(.connecting)
                case .connected:
                    ui.setPhase(.connected)
                    // SFrame is armed at connect, so media is E2E
                    // encrypted the moment we are connected. The safety
                    // number (derived from the same shared seed) lets
                    // participants verify the E2EE root key out-of-band.
                    safetyNumber.publish(to: ui)
                    speaking.start()
                case .failed, .closed:
                    speaking.stop()
                    // The call's chat ends with the call for this device.
                    ui.chat.callEnded()
                    ui.clearRemoteVideoCopies()
                    screenTracker.detachAll(ui: ui)
                    ui.setScreenShare(nil)
                    ui.setPhase(.ended(endedAt: Date()))
                case .idle:
                    break
                }
            },
            onWelcome: { selfPeerId, roster in
                let local = Self.localParticipant(
                    Self.ownTileName(callName: ownCallName.name, profileName: localDisplayName),
                    audio: audio, video: video)
                let remotePeers = roster.map(\.peerId).filter { $0 != selfPeerId }
                peerNames?.setRoster(remotePeers)
                let remotes = remotePeers.map {
                    Self.remoteParticipant(
                        "", peerId: $0,
                        micOn: cameraTracker.lastKnownMicOn[Self.participantId(forPeer: $0)] ?? true)
                }
                ui.setParticipants([local] + remotes)
                NSLog("SfuCallUi: roster from welcome remotes=%d", remotes.count)
                // The roster decides whether there is a SOLE remote, which is
                // what `remoteVideoFlowing` is about — so a track that arrived
                // before the roster did is only now resolvable.
                Self.refreshSolePicture(ui: ui, tracker: pictureTracker)
            },
            onPeerJoined: { peerId in
                peerNames?.peerJoined(peerId)
                ui.participantJoined(Self.remoteParticipant(
                    "", peerId: peerId,
                    micOn: cameraTracker.lastKnownMicOn[Self.participantId(forPeer: peerId)] ?? true))
                // A second remote turns a sole-remote call into a gallery.
                Self.refreshSolePicture(ui: ui, tracker: pictureTracker)
            },
            onPeerIdentified: { peerId, identity in
                // The peer's sealed announcement verified against the chat
                // group's roster (ADR-0078 section 2): name its tile.
                if let name = peerNames?.identify(peerId, personKeyB64: identity.personKeyB64) {
                    ui.setParticipantName(Self.participantId(forPeer: peerId), name)
                }
                // ADR-0084 — the same verified key shows their photo.
                ui.setPersonKey(
                    Data(base64Encoded: identity.personKeyB64),
                    forParticipant: Self.participantId(forPeer: peerId))
            },
            onPeerLeft: { peerId in
                peerNames?.peerLeft(peerId)
                let id = Self.participantId(forPeer: peerId)
                // Forget the departed peer's sticky camera state so a later
                // rejoin under the same id starts from a clean slate.
                cameraTracker.lastKnownCameraOn.removeValue(forKey: id)
                cameraTracker.lastKnownMicOn.removeValue(forKey: id)
                Self.detachProbe(id: id, tracker: pictureTracker)
                // Drop the departed peer's video track first so its tile
                // stops rendering a stale last frame before the roster
                // removes the tile.
                ui.setRemoteVideoTrack(nil, forParticipant: id)
                // Their screen's picture goes with them; the share itself
                // ends through the fold (``onScreenShareChanged``).
                screenTracker.attach(nil, sharer: id, ui: ui)
                ui.participantLeft(id)
                ui.setPersonKey(nil, forParticipant: id)
                Self.refreshSolePicture(ui: ui, tracker: pictureTracker)
            },
            onRemoteVideoTrack: { track, streamId in
                // N-way SFU remote video — the SFU pins the downstream
                // MSID stream-id to the source peer id, and the roster
                // participant id is `"peer-<peerId>"`, so route the track
                // to that participant's tile.
                //
                // A nil stream-id (a camera-off `didRemove rtpReceiver`
                // fires `onRemoteVideoTrack(nil, nil)` with no MSID) can't
                // target one map entry — a known follow-up that needs a
                // receiver->streamId map in `SfuCallSession`. We drop it
                // here rather than mis-clear a tile; the frozen last frame
                // clears when that peer leaves (peer-left cleanup above).
                guard let streamId else { return }
                let id = "peer-\(streamId)"
                ui.setRemoteVideoTrack(track, forParticipant: id)
                // Flip the tile's `camOn` so its video surface (gated on
                // `participant.camOn` in `CallScreen`) actually paints on
                // track arrival — and stops on a nil track. A remote
                // participant is created `camOn: false`, so without this
                // the per-peer track map populates but the tile never
                // renders. Mirrors the web `setParticipantCamera`.
                //
                // Join-race guard: a track ARRIVAL for a peer we already
                // know is camera-muted (via a prior `onRemoteMediaState`)
                // must NOT flip them back on — the disabled track is still
                // present on the SFU and its add can land after the muted
                // re-announce. Defer to the sticky last-known state; an
                // unknown peer defaults on (they published video); a nil
                // track is always off.
                let on = Self.joinRaceCameraOn(
                    trackPresent: track != nil,
                    lastKnown: cameraTracker.lastKnownCameraOn[id]
                )
                ui.setParticipantCamera(id, on)
                // A track handle is not a picture — it arrives with the SDP,
                // and the gap to the first openable frame is codec negotiation,
                // the first keyframe and SFrame decryption. Probe for the frame
                // itself, exactly as the 1x1 path does, and re-probe on every
                // track change: a peer that stops and restarts its camera
                // produces a NEW track, and a stale `true` would send the
                // screen to the video layout before anything has been drawn.
                Self.detachProbe(id: id, tracker: pictureTracker)
                pictureTracker.flowing.remove(id)
                if let track {
                    NSLog(
                        "SfuCallUi: remote video track attached peer=%@; waiting for the first frame",
                        id)
                    let probe = RemoteVideoFrameProbe {
                        // Only the track this probe was attached to may flip
                        // the flag: a late frame from a replaced track must not
                        // claim the new one is flowing.
                        guard pictureTracker.probed[id] === track else { return }
                        NSLog("SfuCallUi: remote video first frame rendered peer=%@", id)
                        pictureTracker.flowing.insert(id)
                        Self.refreshSolePicture(ui: ui, tracker: pictureTracker)
                    }
                    pictureTracker.probes[id] = probe
                    pictureTracker.probed[id] = track
                    track.add(probe)
                }
                Self.refreshSolePicture(ui: ui, tracker: pictureTracker)
            },
            onLocalVideoTrack: { track in
                // Local camera (video call or a mid-call publishVideo) ->
                // self-preview tile.
                ui.setLocalVideoTrack(track)
            },
            onVideoPublishState: { state in
                // B2a — drive the one UI surface `CallScreen` reads (the
                // camera-button spinner + the self-tile "Starting camera…"
                // hint), so the SFU path matches the 1×1 `driveFrom` path.
                ui.setVideoPublishState(Self.mapVideoPublishState(state))
                // Forward into the caller-set observer (captured `relay`, not
                // `self`, so this is safe to build before `session` is assigned).
                relay.handler?(state)
            },
            onServerError: { code, detail in
                // Was `{ _, _ in }` — an SFU error frame (a refused SDP, a bad
                // relay target) reached the app and was discarded, so a call
                // the server had already objected to looked, on this screen,
                // like a call that was merely quiet.
                NSLog("SfuCallUi: server error code=%@ detail=%@", "\(code)", detail)
            },
            onRemoteMediaState: { from, cameraOn in
                // Camera-off-cleanup: a remote peer broadcast its camera on/off
                // state. Flip that participant's roster `camOn` gate (keyed on
                // `"peer-<peerId>"`, the same tile id `onRemoteVideoTrack` uses).
                // This is the ONLY signal that clears a remote camera-OFF mute
                // (which fires no track event) — and re-shows the tile on
                // camera-back-on. UI-only; SFrame/seed/MLS untouched.
                let id = Self.participantId(forPeer: from)
                // Media-state is authoritative — record it so a later (racy)
                // track arrival for a muted peer defers to it (join-race guard).
                cameraTracker.lastKnownCameraOn[id] = cameraOn
                ui.setParticipantCamera(id, cameraOn)
            },
            onRemoteMicrophoneState: { from, microphoneOn in
                // The person's own word on their microphone: the mute mark on
                // their tile and in the participant list (group-call-grid
                // 7.2). Recorded so a tile built later starts from it.
                let id = Self.participantId(forPeer: from)
                cameraTracker.lastKnownMicOn[id] = microphoneOn
                ui.setParticipantMic(id, microphoneOn)
            },
            onUndecryptableReceiver: { streamId, _ in
                // One peer's stream will never decode. Mark that peer so its
                // tile says "Can't decrypt" rather than sitting blank, which is
                // what a bad uplink looks like. The call stays up: the other
                // participants are unaffected, and their media is fine.
                //
                // An absent stream id cannot be attributed to a tile. The SFU
                // pins the MSID to the source peer id on every forwarded track
                // (`services/sfu/src/media.rs`), so this is not expected; when
                // it happens the NSLog in the session is the whole record,
                // because inventing an attribution would put the badge on an
                // innocent peer.
                guard let streamId else { return }
                ui.markUndecryptable(Self.participantId(forPeer: streamId))
            },
            onRemoteLightVideoTrack: { track, peerId in
                // The light companion of that peer's camera (``LightStream``):
                // kept beside the main track for the peer's tile to draw, and
                // nothing else. No participant, no camera flag, no probe: it
                // is not what decides that there is a picture.
                ui.setRemoteLightVideoTrack(track, forParticipant: Self.participantId(forPeer: peerId))
            },
            onRemoteMiddleVideoTrack: { track, peerId in
                // That peer's middle track (ADR-0070 step 5): the heavy
                // picture a tile watches when the shared rule says `middle`.
                // No participant, no camera flag, no probe.
                ui.setRemoteMiddleVideoTrack(track, forParticipant: Self.participantId(forPeer: peerId))
            },
            onVideoGiven: { given in
                // What the SFU gives of each person (ADR-0070 step 6): a tile
                // shows the lower of that and what it wants.
                ui.setRemoteVideoGiven(byPeerId: given)
            },
            onScreenShareChanged: { current in
                // The fold's current share (ADR-0083, C-87): the share tile,
                // and the layout it switches to and back.
                ui.setScreenShare(
                    ScreenShareShown.of(current, sharerParticipantId: Self.participantId(forPeer:)))
            },
            onRemoteScreenVideoTrack: { track, peerId in
                screenTracker.attach(track, sharer: Self.participantId(forPeer: peerId), ui: ui)
            },
            onRemoteCallName: { peerId, name in
                // The name that peer typed for this call outranks every other
                // source (``CallTileName``); `nil` takes it back to them.
                let tile: String?
                if let peerNames {
                    tile = peerNames.setCallName(peerId, name)
                } else {
                    tile = name ?? ""
                }
                if let tile { ui.setParticipantName(Self.participantId(forPeer: peerId), tile) }
            },
            onCallChat: { peerId, seq, text in
                // A verified message in the call's chat (section 4.1.4).
                ui.chat.receive(peerId: peerId, seq: seq, text: text)
            },
            onCallChatPicture: { peerId, seq, picture in
                // A verified picture in the call's chat (section 4.1.4.1).
                ui.chat.receivePicture(peerId: peerId, seq: seq, picture: picture)
            }
        )
        let session = SfuCallSession(config: config, callbacks: callbacks)
        self.session = session
        // The name this device typed for the call: sent with every
        // announcement, shown on the own tile, changed from the call's
        // Settings sheet (`docs/ux/calls.md` section 4.1).
        session.setOwnCallName(ownCallName.name)
        ui.setCallNameControl(
            ownName: ownCallName.name,
            defaultName: localDisplayName,
            save: { [weak session] name in
                ownCallName.name = name
                if let callIdHex { CallNameMemory.remember(callIdHex: callIdHex, name: name) }
                session?.setOwnCallName(name)
                ui.setParticipantName(
                    "local", Self.ownTileName(callName: name, profileName: localDisplayName))
            })
        // The call's chat (`docs/ux/calls.md` section 4.1.4).
        ui.chat.setActions(
            send: { [weak session] text in session?.sendCallChat(text) ?? (seq: 0, sent: false) },
            resend: { [weak session] seq in session?.resendCallChat(seq: seq) ?? false })
        // Pictures in the call's chat (section 4.1.4.1).
        ui.chat.setPictureActions(
            reserveSeq: { [weak session] in session?.reserveCallChatSeq() ?? 0 },
            send: { [weak session] content, seq in session?.sendCallChat(content, seq: seq) ?? false })
        speaking.source = { [weak session] in await session?.sampleAudioLevels() }
        // What a tile shows of a person, for the SFU (``VideoWants``).
        ui.tileVideoQualitySink = { [weak session] tile, peerId, quality in
            session?.reportTileVideoQuality(tile: tile, peerId: peerId, quality: quality)
        }
    }

    /// Open the SFU connection + publish (delegates to the session).
    func connect() async throws {
        try await session.connect()
    }

    /// Tear down (the session drives the UI to `.ended` via its
    /// state callback). Idempotent.
    func hangUp() {
        speaking.stop()
        mediaTracker.lastKnownCameraOn.removeAll()
        mediaTracker.lastKnownMicOn.removeAll()
        session.hangUp()
    }

    /// Rotate the call key on a mid-call MLS epoch change (G-18,
    /// ADR-0029). The caller re-derives the per-call seed at the new
    /// epoch and passes it; every attached SFrame transform retains its
    /// previous key for the overlap window so in-flight frames still
    /// open, then drops it. No-op if the seed is unchanged. Mirrors the
    /// web `SfuCallUiHandle.rekey`.
    func rekey(newSeed: Data) {
        session.rekey(newSeed: newSeed)
        // The chip's number follows the key at once; a rekey before the call
        // connected is what the `connected` transition then shows.
        safetyNumber.rekey(newSeed, connected: session.state == .connected, ui: ui)
    }

    /// Mute / unmute the local mic — drives the real track + mirrors the
    /// store's local-participant flag.
    func setMicrophoneEnabled(_ on: Bool) {
        session.setMicrophoneEnabled(on)
        ui.setMic(on)
    }

    /// Enable / disable the local camera — drives the real track + mirrors
    /// the store's local-participant flag. Meaningful once a video sender
    /// exists (a video call, or after a mid-call ``publishVideo()``).
    func setCameraEnabled(_ on: Bool) {
        session.setCameraEnabled(on)
        ui.setCamera(on)
    }

    /// Turn the camera ON mid-call (piece B) — delegates to the session, which
    /// acquires the camera, SFrame-seals the new video sender, and
    /// renegotiates the first time (a call that started audio-only), or just
    /// re-enables an existing sender after. Idempotent + in-flight-guarded.
    /// Throws on a capture / attach failure so the caller can revert the
    /// toggle (fail-safe; the call stays up audio-only — invariant #4).
    func publishVideo() async throws {
        try await session.publishVideo()
    }

    // MARK: - Roster helpers

    /// B2a — map the SFU session's camera-on lifecycle onto the shared UI
    /// enum. Identity mapping (same cases); the explicit switch catches a
    /// future divergence at compile time.
    private static func mapVideoPublishState(
        _ s: SfuCallSession.VideoPublishState
    ) -> CallUiState.VideoPublishState {
        switch s {
        case .off: return .off
        case .starting: return .starting
        case .live: return .live
        case .failed: return .failed
        }
    }

    /// The roster participant id for an SFU peer. Internal (not private) so
    /// ``GroupCallPeerNames`` can re-label the same tile later without a
    /// second copy of the convention.
    static func participantId(forPeer peerId: String) -> String {
        "peer-\(peerId)"
    }

    // MARK: - Remote picture

    /// Detach the probe attached to `id`'s current track, if any. A probe must
    /// be removed from the exact track it was added to, so the track is held
    /// alongside it rather than looked up again.
    private static func detachProbe(id: String, tracker: RemotePictureTracker) {
        if let probe = tracker.probes[id], let track = tracker.probed[id] {
            track.remove(probe)
        }
        tracker.probes.removeValue(forKey: id)
        tracker.probed.removeValue(forKey: id)
    }

    /// Republish `CallUiState.remoteVideoFlowing` for the sole-remote case.
    ///
    /// That flag is what turns a one-other-person call into the full-screen
    /// video layout, and it only means anything when there IS exactly one other
    /// person: with two or more remotes the screen is a gallery whatever this
    /// says, and with nobody there is nothing to show. So it is derived from
    /// the roster every time either the roster or a picture changes, rather
    /// than latched — a peer leaving a three-way call turns the survivor into a
    /// sole remote whose picture was already flowing, and nothing else would
    /// notice.
    private static func refreshSolePicture(ui: CallUiState, tracker: RemotePictureTracker) {
        ui.setRemoteVideoFlowing(
            solePictureFlowing(
                soleRemoteId: ui.soleRemoteParticipantId, flowing: tracker.flowing))
    }

    /// The rule `refreshSolePicture` applies, separated so it can be tested
    /// without a live session: there is a sole-remote picture only when there
    /// is exactly one other person (the caller resolves that) AND that person's
    /// track has rendered a frame. No sole remote is no picture — never a
    /// latched leftover from when there was one.
    static func solePictureFlowing(soleRemoteId: String?, flowing: Set<String>) -> Bool {
        guard let soleRemoteId else { return false }
        return flowing.contains(soleRemoteId)
    }

    /// Join-race camera resolution (see `CameraStateTracker`): media-state is
    /// authoritative, so a video-track ARRIVAL defers to the last-known state —
    /// a known-muted peer stays off, an unknown peer defaults on (they
    /// published video), and a nil track (removal) is always off. Pure so it is
    /// unit-testable without a live `SfuCallSession`.
    static func joinRaceCameraOn(trackPresent: Bool, lastKnown: Bool?) -> Bool {
        trackPresent ? (lastKnown ?? true) : false
    }

    /// The own tile's name: the name typed for the call, else the profile
    /// name (`""` renders as the localized `You`).
    static func ownTileName(callName: String, profileName: String) -> String {
        callName.isEmpty ? profileName : callName
    }

    private static func localParticipant(
        _ name: String,
        audio: Bool,
        video: Bool
    ) -> CallUiState.Participant {
        CallUiState.Participant(
            id: "local",
            displayName: name,
            isLocal: true,
            micOn: audio,
            camOn: video,
            handRaised: false,
            quality: .good,
            speaking: false,
            screenSharing: false
        )
    }

    /// A remote peer's tile. `micOn` is what the person last announced;
    /// unmuted until their first media state arrives.
    static func remoteParticipant(
        _ name: String,
        peerId: String,
        micOn: Bool = true
    ) -> CallUiState.Participant {
        CallUiState.Participant(
            id: participantId(forPeer: peerId),
            displayName: name,
            isLocal: false,
            micOn: micOn,
            camOn: false,
            handRaised: false,
            quality: .good,
            speaking: false,
            screenSharing: false
        )
    }
}
