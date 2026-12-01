// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import SwiftUI

/// What the conversation list keeps when a change of window width moves it
/// between the Chats stack (narrow) and the list column (wide)
/// (`docs/ux/navigation.md` section 9.4): the search text and the archive
/// opened from the "Archived" bar. Held by the session's models, written as
/// the list changes, read when the list is built again. Not published: the
/// list owns the live values; this only carries them across a rebuild.
@MainActor
final class ChatListMemory {
    var searchText = ""
    var archiveTag: String?

    /// The row at the top of the list when it was last at rest, by row id
    /// rather than by offset (lines and rows reflow at a new width). Read
    /// when the list is built again, to scroll it back there.
    private(set) var topRowId: String?
    /// The rows the list shows now, with their place in the list.
    private var visible: [String: Int] = [:]
    private var generation = 0

    func rowAppeared(_ id: String, index: Int) {
        visible[id] = index
        settle()
    }

    func rowDisappeared(_ id: String) {
        visible[id] = nil
        settle()
    }

    /// The top row is taken once the list has been still for a moment, so
    /// the burst of rows leaving when the list is taken down (a change of
    /// width) never overwrites it: the rebuilt list's own rows arrive within
    /// that moment and supersede the burst.
    private func settle() {
        generation += 1
        let mark = generation
        let candidate = visible.min { $0.value < $1.value }?.key
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { [weak self] in
            guard let self, self.generation == mark, let candidate else { return }
            self.topRowId = candidate
        }
    }
}

/// What the contacts list keeps when a change of window width moves it
/// between the Contacts stack and the list column (section 9.4): its search
/// text.
@MainActor
public final class ContactsListMemory {
    public var searchText = ""
    public init() {}
}

/// Chats in a wide window with no conversation open
/// (`docs/ux/navigation.md` section 9.2): the hint `chats.empty.select` as a
/// pill centred on the page surface, as on web.
struct ChatsSelectHint: View {
    @ObservedObject private var l10n = Localization.shared

    var body: some View {
        ZStack {
            Color.lakkoBackground.ignoresSafeArea()
            Text(l10n.t("chats.empty.select"))
                .font(.system(size: 15))
                .foregroundStyle(Color.lakkoTextMuted)
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
                .background(Capsule().fill(Color.lakkoSurface))
                .overlay(Capsule().stroke(Color.lakkoBorder, lineWidth: 1))
                .multilineTextAlignment(.center)
                .padding(24)
        }
    }
}
