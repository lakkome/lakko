// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import AVFoundation
import Foundation
import os

/// ADR-0047 — the one place voice / video-note capture and voice playback
/// touch `AVAudioSession`.
///
/// Three owners share the process's single audio session:
///
///   * a live call — WebRTC configures `.playAndRecord` / voice-chat itself and
///     must never be reconfigured underneath; recording is disabled during a
///     call (UX spec §6), and playback during one plays through the call's
///     session without touching it;
///   * `CallSoundController`, which leaves the session `.ambient` +
///     `.mixWithOthers` for its UI cues;
///   * media messages, here.
///
/// So a media owner takes the session only when no call is live, and hands it
/// back in the `.ambient` shape `CallSoundController` expects.
@MainActor
public enum MediaAudioSession {

    public enum Use {
        case record
        case playback
    }

    private static let log = Logger(subsystem: "me.lakko.media", category: "audio-session")
    private static var holders = MediaSessionHolders()

    /// Take the session for `use` on behalf of `holder` (the player or the
    /// recorder; its identity, so a second `begin` by the same holder is not a
    /// second hold). Returns `false` (and leaves the session alone) while a
    /// call is live; throws when the system refuses the category, which the
    /// caller treats as a failed capture.
    ///
    /// Several holders share the session: a voice message, a video note, an
    /// audio file and the recorder each hold it on their own, and the session
    /// stays active until the last one lets go. The category is the
    /// recorder's while it records, else playback's. Every mutation goes
    /// through ``CallAudioSession`` rather than `AVAudioSession` directly.
    /// WebRTC's `RTCAudioSession` is a locking proxy whose header forbids
    /// direct setters, and a media owner shares the process with the call
    /// stack's one long-lived audio device module — so a category applied
    /// behind its back outlives this recording and breaks the next call's
    /// microphone. Its activation count is kept balanced: one activation for
    /// the first holder, one deactivation for the last.
    @discardableResult
    public static func begin(_ use: Use, holder: AnyHashable, callActive: Bool) throws -> Bool {
        guard !callActive, !CallAudioSession.callOwnsSession else { return false }
        var next = holders
        let change = next.add(holder, use)
        switch change {
        case .none:
            break
        case let .activate(effective), let .recategorize(effective):
            guard applyCategory(effective) else { throw MediaAudioSessionError.categoryRefused }
        case .deactivate:
            break
        }
        holders = next
        if case .activate = change { CallAudioSession.setActive(true) }
        return true
    }

    /// `holder` lets go. The session is released when it was the last
    /// holder, restoring the `.ambient` shape the call cue controller relies
    /// on; otherwise it keeps playing for the others. A holder that holds
    /// nothing changes nothing.
    public static func end(holder: AnyHashable) {
        switch holders.remove(holder) {
        case .none, .activate:
            break
        case .deactivate:
            CallAudioSession.setActive(false)
            CallAudioSession.applyCuePosture()
        case let .recategorize(effective):
            if !applyCategory(effective) {
                log.error("could not put the session back to the remaining holders' category")
            }
        }
    }

    private static func applyCategory(_ use: Use) -> Bool {
        switch use {
        case .record:
            return CallAudioSession.apply(
                category: .playAndRecord,
                mode: .default,
                options: [.defaultToSpeaker, .allowBluetoothHFP]
            )
        case .playback:
            // A voice message the user tapped plays even in silent mode, like
            // any other deliberate playback.
            return CallAudioSession.apply(
                category: .playback,
                mode: .spokenAudio,
                options: [.duckOthers]
            )
        }
    }
}

/// Who holds the media session, and what each `add` / `remove` asks of it.
/// Pure, so the owner rule is testable without an audio session.
public struct MediaSessionHolders {
    public enum Change: Equatable {
        /// Nothing to do: the holder already held it, or held nothing.
        case none
        /// The first holder: set the category and activate.
        case activate(MediaAudioSession.Use)
        /// The holders' category changed (the recorder came or went).
        case recategorize(MediaAudioSession.Use)
        /// The last holder left: deactivate.
        case deactivate
    }

    private var uses: [AnyHashable: MediaAudioSession.Use] = [:]

    public init() {}

    /// The category the holders need now, or `nil` with none.
    public var effective: MediaAudioSession.Use? {
        if uses.isEmpty { return nil }
        return uses.values.contains(.record) ? .record : .playback
    }

    public var count: Int { uses.count }

    public mutating func add(_ holder: AnyHashable, _ use: MediaAudioSession.Use) -> Change {
        let before = effective
        uses[holder] = use
        let after = effective
        if before == nil, let after { return .activate(after) }
        if let after, after != before { return .recategorize(after) }
        return .none
    }

    public mutating func remove(_ holder: AnyHashable) -> Change {
        let before = effective
        guard uses.removeValue(forKey: holder) != nil else { return .none }
        guard let after = effective else { return .deactivate }
        // The recorder leaving while playback goes on: back to playback.
        return after != before ? .recategorize(after) : .none
    }
}

/// Why a media owner could not take the session.
public enum MediaAudioSessionError: Error {
    /// The system refused the category this use needs.
    case categoryRefused
}
