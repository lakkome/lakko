// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LakkoCore
import SwiftUI

#if DEBUG

/// `UiTestFixture.chatOpen` — the production ``ChatScreen`` over a short
/// canned conversation (an own voice message and an own video note, both
/// older than today), pushed from a list in a tab's navigation stack the way
/// the Chats tab pushes it, when the row is tapped.
///
/// Why: on iOS 27 a timeline that touched the top edge of the safe area was
/// drawn about 120 pt low while the screen was pushed and then jumped (once it
/// stayed low). Only a pushed production screen shows it, so the UI test opens
/// this one and reads where the date separator is drawn during and after the
/// push. The repository is never bootstrapped: no account, no network, only
/// its published state is set.
struct ChatOpenFixture: View {
    @StateObject private var chat: ChatRepository
    @StateObject private var contactsRepository: ContactsRepository
    @StateObject private var sync = DeviceGroupSyncRepository()
    @StateObject private var intake = InviteIntake()
    @State private var path: [String] = []
    @StateObject private var model: ChatViewModel
    @StateObject private var positions = SeparatorPositions()
    private let contacts: ContactsViewModel

    private static let groupIdHex = String(repeating: "ab", count: 32)

    init() {
        let chat = ChatRepository()
        let voice = AttachmentRef(
            blobId: Data(repeating: 0xB1, count: 32), key: Data(repeating: 0xB2, count: 32),
            nonce: Data(repeating: 0xB3, count: 12), mime: "audio/mp4", size: 8_192, name: "voice.m4a",
            kind: "voice", durationMs: 9_400, waveform: Data((0..<64).map { UInt8(($0 * 4) % 256) }))
        let note = AttachmentRef(
            blobId: Data(repeating: 0xC1, count: 32), key: Data(repeating: 0xC2, count: 32),
            nonce: Data(repeating: 0xC3, count: 12), mime: "video/mp4", size: 80_000, name: nil,
            kind: "video_note", durationMs: 5_000, waveform: nil, width: 480, height: 480)
        let messages = [
            ChatMessage(messageId: 301, direction: .outgoing, text: "", attachments: [voice],
                        createdAt: "2026-11-22T10:00:00Z", authorKeyB64: "me"),
            ChatMessage(messageId: 302, direction: .outgoing, text: "", attachments: [note],
                        createdAt: "2026-11-22T10:01:00Z", authorKeyB64: "me"),
        ]
        chat.state = ChatRepositoryState(
            threads: [ChatThread(groupIdHex: Self.groupIdHex, messages: messages, cursor: 302)],
            bootstrapped: true)
        _chat = StateObject(wrappedValue: chat)
        _model = StateObject(wrappedValue: ChatViewModel(repository: chat, groupIdHex: Self.groupIdHex))
        let contactsRepository = ContactsRepository(authRepository: AuthRepository())
        _contactsRepository = StateObject(wrappedValue: contactsRepository)
        contacts = ContactsViewModel(repository: contactsRepository, chatRepository: chat)
    }

    var body: some View {
        TabView {
            NavigationStack(path: $path) {
                List {
                    Button("Admin walk") { path = [Self.groupIdHex] }
                        .accessibilityIdentifier("open-chat")
                }
                .onAppear { DateSeparator.debugPositionProbe = { positions.record($0) } }
                .navigationTitle("Chats")
                .navigationDestination(for: String.self) { _ in
                    ChatScreen(viewModel: model, contacts: contacts, onBack: { path = [] })
                        .toolbar(.hidden, for: .tabBar)
                        // Every height the date separator was laid out at,
                        // for the UI test.
                        .overlay(alignment: .bottomLeading) {
                            Text(positions.line)
                                .font(.system(size: 1))
                                .opacity(0.01)
                                .accessibilityIdentifier("separator-positions")
                        }
                }
            }
            .tabItem { Text("Chats") }
        }
        .environmentObject(sync)
        .environmentObject(intake)
        .task {
            // For a screen recording, where nothing can tap: open by itself.
            guard ProcessInfo.processInfo.arguments.contains("-LakkoFixtureAutoOpen") else { return }
            try? await Task.sleep(for: .seconds(1.5))
            path = [Self.groupIdHex]
        }
    }
}

/// The tops the date separator was laid out at, in order, without repeats.
@MainActor
private final class SeparatorPositions: ObservableObject {
    @Published private(set) var line = ""
    private var tops: [Int] = []

    func record(_ minY: CGFloat) {
        let top = Int(minY.rounded())
        guard tops.last != top else { return }
        tops.append(top)
        line = tops.map(String.init).joined(separator: ",")
    }
}

#endif
