// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import SwiftUI

/// `docs/ux/navigation.md` section 9.2 — Lakko's sheets, menus and dialogs
/// keep their phone form, centred on the window at most 560 wide (chosen).
/// Applied to the content of every `.sheet` in the app.
///
/// A sheet takes the width the system gives a page sheet, capped at 560: on
/// a phone that is the phone's width, unchanged; in a wide window (an iPad,
/// the iPhone Duo's inner screen) it is a centred sheet no wider than 560.
/// `presentationSizing` exists from iOS 18; on iOS 17 sheets keep the
/// system's width.
struct LakkoSheetWidth: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content.presentationSizing(LakkoSheetSizing())
        } else {
            content
        }
    }
}

/// The page-sheet size with its width capped (section 9.2).
@available(iOS 18.0, *)
struct LakkoSheetSizing: PresentationSizing {
    static let maxWidth: CGFloat = 560

    func proposedSize(
        for root: PresentationSizingRoot, context: PresentationSizingContext
    ) -> ProposedViewSize {
        let page = PagePresentationSizing.page.proposedSize(for: root, context: context)
        return ProposedViewSize(
            width: min(page.width ?? Self.maxWidth, Self.maxWidth), height: page.height)
    }
}

extension View {
    /// A Lakko sheet's width rule (section 9.2). Put on a sheet's content.
    func lakkoSheetWidth() -> some View {
        modifier(LakkoSheetWidth())
    }
}
