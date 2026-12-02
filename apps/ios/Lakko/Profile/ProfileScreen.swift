// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import PhotosUI
import SwiftUI
import UIKit

/// Settings > Profile (UX `docs/ux/profile-screen.md`): the avatar, the name
/// and the username, each edited in place, and Save. One centred column.
/// Below the editor, Log out and Delete account (`docs/ux/settings.md`
/// section 3).
struct ProfileScreen: View {
    @StateObject private var model: ProfileEditModel
    @StateObject private var proof: FreshAuthProofModel
    /// The delete-account flow (auth `DELETE /account`, the passkey action
    /// ceremony on a 403, the discovery purge, then the local wipe).
    @StateObject private var accountDeletion: PasskeysViewModel
    let onLogout: () -> Void
    @State private var confirmingLogout = false
    @State private var confirmingDelete = false
    @ObservedObject private var l10n = Localization.shared
    @Environment(\.dismiss) private var dismiss

    /// The own account's id, hashed for the initials tint only.
    let tintIdentity: String

    @State private var menuOpen = false
    @State private var libraryOpen = false
    @State private var pickedItem: PhotosPickerItem?
    @State private var cropInput: AvatarCropInput?
    @State private var cameraOpen = false
    @State private var pickError: UiText?
    @FocusState private var focus: Field?
    /// Section 9.2 — the bottom of the Settings content column (wide).
    @Environment(\.lakkoIsContentRoot) private var isContentRoot

    enum Field: Hashable { case name, username }

    init(
        model: @autoclosure @escaping () -> ProfileEditModel,
        proof: @autoclosure @escaping () -> FreshAuthProofModel,
        accountDeletion: @autoclosure @escaping () -> PasskeysViewModel,
        onLogout: @escaping () -> Void,
        tintIdentity: String
    ) {
        self._model = StateObject(wrappedValue: model())
        self._proof = StateObject(wrappedValue: proof())
        self._accountDeletion = StateObject(wrappedValue: accountDeletion())
        self.onLogout = onLogout
        self.tintIdentity = tintIdentity
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 20) {
                avatar
                    .padding(.top, 24)
                nameRow
                usernameRow
                saveBlock
                accountCards
            }
            .frame(maxWidth: 480)
            .padding(.horizontal, 16)
            .frame(maxWidth: .infinity)
        }
        .background(Color.lakkoBackground)
        .navigationTitle(l10n.t("settings.section.profile"))
        .navigationBarTitleDisplayMode(.inline)
        // Section 6: while something is pending the system back (and its
        // swipe) gives way to one that asks first.
        // `docs/ux/navigation.md` section 9.2 — beside the Settings list in a
        // wide window Profile covers nothing and carries no back icon.
        .navigationBarBackButtonHidden(model.hasPending || model.saving || isContentRoot)
        .toolbar {
            if (model.hasPending || model.saving) && !isContentRoot {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button {
                        if model.requestLeave({ dismiss() }) { dismiss() }
                    } label: {
                        LkIconView(.chevronBack, size: 24)
                    }
                    .accessibilityLabel(l10n.t("common.back"))
                }
            }
        }
        .onAppear {
            ProfileLeaveGuard.shared.active = model
        }
        .onDisappear {
            if ProfileLeaveGuard.shared.active === model { ProfileLeaveGuard.shared.active = nil }
        }
        .task {
            await proof.opened()
            // ADR-0076 — a rename started earlier is finished here first.
            await model.finishOwedRename()
        }
        .onChange(of: focus) { old, _ in
            // Leaving a field closes it when its text is valid (sections 3, 4).
            if old == .name { model.closeName() }
            if old == .username { model.closeUsername() }
        }
        .sheet(isPresented: $menuOpen) {
            Group {
                photoMenu
            }
            .lakkoSheetWidth()
        }
        .photosPicker(
            isPresented: $libraryOpen, selection: $pickedItem,
            matching: .any(of: [.images, .videos]), preferredItemEncoding: .current)
        .onChange(of: pickedItem) { _, item in
            guard let item else { return }
            pickedItem = nil
            Task { await loadPicked(item) }
        }
        .fullScreenCover(item: $cropInput) { input in
            AvatarCropScreen(
                input: input,
                onUse: { media in
                    cropInput = nil
                    model.usePhoto(media)
                },
                onCancel: { cropInput = nil })
        }
        .fullScreenCover(isPresented: $cameraOpen) {
            AvatarCameraScreen(
                onCaptured: { input in
                    cameraOpen = false
                    // The crop opens once the camera cover is gone.
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { cropInput = input }
                },
                onClose: { cameraOpen = false })
        }
        .lakkoDialog(
            isPresented: $confirmingLogout,
            title: l10n.t("settings.account.log_out.title"),
            message: l10n.t("settings.account.log_out.body")
        ) {
            [.danger(l10n.t("settings.account.log_out"), perform: onLogout), .cancel()]
        }
        // UX 17.3 — the app's own dialog: it carries the proof block.
        .sheet(isPresented: $confirmingDelete) {
            // Opens showing its whole content (the dialog sizes its own
            // detent to what it holds), capped like every Lakko sheet.
            DeleteAccountDialog(viewModel: accountDeletion, onClose: { confirmingDelete = false })
                .lakkoSheetWidth()
        }
        .overlay {
            if model.leaveRequested {
                unsavedDialog
            } else if model.needsProof {
                proofDialog
            }
        }
    }

    // MARK: - Avatar (section 2)

    private var avatar: some View {
        ZStack(alignment: .bottomTrailing) {
            avatarPicture
                .frame(width: 112, height: 112)
            Button { menuOpen = true } label: {
                LkIconView(.pencil, size: 14, relativeTo: nil)
                    .foregroundStyle(Color.lakkoAccentForeground)
                    .frame(width: 32, height: 32)
                    .background(Circle().fill(Color.lakkoAccent))
                    .overlay(Circle().stroke(Color.lakkoBackground, lineWidth: 2))
            }
            .buttonStyle(.plain)
            .disabled(model.saving)
            .accessibilityLabel(l10n.t("profile.avatar.change"))
        }
    }

    @ViewBuilder
    private var avatarPicture: some View {
        let initialsName = model.shownName ?? model.shownUsername ?? ""
        switch model.pending.photo {
        case .set(let media):
            PendingAvatarPicture(media: media, size: 112)
        case .removed:
            InitialsAvatar(name: initialsName, identity: tintIdentity, size: 112, placeholderIcon: .personFill)
        case .unchanged:
            InitialsAvatar(
                name: initialsName, identity: tintIdentity, size: 112, placeholderIcon: .personFill,
                photo: model.saved.avatar == nil ? nil : .own, playsVideo: true)
        }
    }

    private var photoMenu: some View {
        VStack(spacing: 0) {
            menuRow(l10n.t("profile.avatar.menu.library"), icon: .photoStack) {
                menuOpen = false
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { libraryOpen = true }
            }
            if AvatarCameraScreen.hasCamera {
                Divider()
                menuRow(l10n.t("profile.avatar.menu.camera"), icon: .camera) {
                    menuOpen = false
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { cameraOpen = true }
                }
            }
            if model.showsPhoto {
                Divider()
                menuRow(l10n.t("profile.avatar.menu.remove"), icon: .trash, destructive: true) {
                    menuOpen = false
                    model.removePhoto()
                }
            }
        }
        .padding(.vertical, 8)
        .presentationDetents([.height(model.showsPhoto ? 200 : 140)])
        .presentationDragIndicator(.visible)
    }

    private func menuRow(
        _ title: String, icon: LkIcon, destructive: Bool = false, action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: 12) {
                LkIconView(icon, size: 20).frame(width: 24)
                Text(title)
                Spacer()
            }
            .font(.body)
            .foregroundStyle(destructive ? Color.lakkoDanger : Color.lakkoText)
            .padding(.horizontal, 20)
            .frame(minHeight: 52)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    // MARK: - Name (section 3)

    @ViewBuilder
    private var nameRow: some View {
        if model.nameEdit.isOpen {
            VStack(spacing: 6) {
                TextField(l10n.t("settings.profile.name.label"), text: $model.nameEdit.text)
                    .font(.title2.weight(.semibold))
                    .multilineTextAlignment(.center)
                    .textInputAutocapitalization(.words)
                    .submitLabel(.done)
                    .focused($focus, equals: .name)
                    .onSubmit { model.closeName(); if !model.nameEdit.isOpen { focus = nil } }
                    .onChange(of: model.nameEdit.text) { _, _ in model.nameTextChanged() }
                    .onKeyPress(.escape) {
                        model.revertName()
                        focus = nil
                        return .handled
                    }
                    .padding(.vertical, 8)
                    .padding(.horizontal, 12)
                    .background(RoundedRectangle(cornerRadius: LakkoRadius.control).fill(Color.lakkoSurface))
                if let reason = model.nameReason {
                    Text(reason).font(.footnote).foregroundStyle(Color.lakkoDanger)
                }
            }
        } else {
            Button(action: openName) {
                HStack(spacing: 8) {
                    if let name = model.shownName {
                        Text(name)
                            .font(.title2.weight(.semibold))
                            .foregroundStyle(Color.lakkoText)
                    } else {
                        Text(l10n.t("profile.name.add"))
                            .font(.title2.weight(.semibold))
                            .foregroundStyle(Color.lakkoTextMuted)
                    }
                    LkIconView(.pencil, size: 20, label: l10n.t("profile.name.change"))
                        .foregroundStyle(Color.lakkoAccent)
                }
                .multilineTextAlignment(.center)
            }
            .buttonStyle(.plain)
            .disabled(model.saving)
        }
    }

    private func openName() {
        model.openName()
        focus = .name
        // The current text is selected (section 3).
        DispatchQueue.main.async {
            UIApplication.shared.sendAction(#selector(UIResponder.selectAll(_:)), to: nil, from: nil, for: nil)
        }
    }

    // MARK: - Username (section 4)

    @ViewBuilder
    private var usernameRow: some View {
        if model.saved.username == nil {
            Text(l10n.t("profile.username.none"))
                .font(.body)
                .foregroundStyle(Color.lakkoTextMuted)
        } else if model.usernameEdit.isOpen {
            VStack(spacing: 6) {
                HStack(spacing: 2) {
                    Text("@").foregroundStyle(Color.lakkoTextMuted)
                    TextField(l10n.t("auth.username.label"), text: $model.usernameEdit.text)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .textContentType(.username)
                        .submitLabel(.done)
                        .focused($focus, equals: .username)
                        .onSubmit { model.closeUsername(); if !model.usernameEdit.isOpen { focus = nil } }
                        .onChange(of: model.usernameEdit.text) { _, _ in model.usernameTextChanged() }
                        .onKeyPress(.escape) {
                            model.revertUsername()
                            focus = nil
                            return .handled
                        }
                }
                .padding(.vertical, 8)
                .padding(.horizontal, 12)
                .background(RoundedRectangle(cornerRadius: LakkoRadius.control).fill(Color.lakkoSurface))
                if let reason = model.usernameReason {
                    Text(reason).font(.footnote).foregroundStyle(Color.lakkoDanger)
                }
                if model.renameTurnsOffRecoveryEmail {
                    Text(l10n.t("recovery_email.username_change"))
                        .font(.footnote).foregroundStyle(Color.lakkoDanger)
                        .multilineTextAlignment(.center)
                }
                if model.renameAsksForRecoveryEmail {
                    // UX 19.1c — the recovery email is the last second way
                    // in: it moves to the new name, typed once.
                    Text(l10n.t("protect.username_email"))
                        .font(.footnote).foregroundStyle(Color.lakkoTextMuted)
                        .multilineTextAlignment(.center)
                    TextField(l10n.t("recovery_email.field"), text: $model.recoveryAddress)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.emailAddress)
                        .textContentType(.emailAddress)
                        .padding(.vertical, 8)
                        .padding(.horizontal, 12)
                        .background(
                            RoundedRectangle(cornerRadius: LakkoRadius.control).fill(Color.lakkoSurface))
                }
            }
        } else {
            Button {
                model.openUsername()
                if model.usernameEdit.isOpen { focus = .username }
            } label: {
                HStack(spacing: 8) {
                    usernameLabel
                    LkIconView(.pencil, size: 20, label: l10n.t("profile.username.change"))
                        .foregroundStyle(Color.lakkoAccent)
                }
            }
            .buttonStyle(.plain)
            .disabled(model.saving)
        }
    }

    private var usernameLabel: some View {
        Text("@\(model.shownUsername ?? "")")
            .font(.body)
            .foregroundStyle(Color.lakkoTextMuted)
    }

    // MARK: - Save (section 5)

    private var saveBlock: some View {
        VStack(spacing: 8) {
            AuthPrimaryButton(
                title: l10n.t("common.save"),
                busy: model.saving,
                busyTitle: l10n.t("profile.save.saving"),
                disabled: !model.canSave,
                action: {
                    focus = nil
                    model.save()
                })
            if let notice = model.notice {
                Text(notice.text).font(.footnote).foregroundStyle(Color.lakkoTextMuted)
                    .multilineTextAlignment(.center)
            }
            if let error = model.error ?? pickError {
                Text(error.text).font(.footnote).foregroundStyle(Color.lakkoDanger)
                    .multilineTextAlignment(.center)
            }
        }
        .padding(.top, 8)
    }

    // MARK: - Log out and Delete account (`docs/ux/settings.md` section 3)

    /// Unsaved changes are asked about first; the action follows the answer.
    private func afterUnsaved(_ action: @escaping () -> Void) {
        if model.requestLeave(action) { action() }
    }

    private var accountCards: some View {
        VStack(spacing: 16) {
            // Section 3 (amended 2026-12-02): one button, nothing around it.
            AuthSecondaryButton(
                title: l10n.t("settings.account.log_out"), icon: .logout,
                disabled: accountDeletion.isBusy
            ) {
                afterUnsaved { confirmingLogout = true }
            }
            .accessibilityIdentifier("profile-log-out")
            VStack(alignment: .leading, spacing: 8) {
                Text(l10n.t("settings.account.delete.confirm"))
                    .font(.headline)
                    .foregroundStyle(Color.lakkoDanger)
                Text(l10n.t("settings.account.delete.sub"))
                    .font(.footnote)
                    .foregroundStyle(Color.lakkoTextMuted)
                    .fixedSize(horizontal: false, vertical: true)
                Button {
                    afterUnsaved { confirmingDelete = true }
                } label: {
                    HStack(spacing: 8) {
                        if accountDeletion.isBusy { ProgressView().controlSize(.small) }
                        Text(l10n.t("settings.account.delete.confirm"))
                            .font(.body.weight(.medium))
                    }
                    .foregroundStyle(Color.lakkoDanger)
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .overlay(
                        RoundedRectangle(cornerRadius: LakkoRadius.control)
                            .stroke(Color.lakkoDanger, lineWidth: 1))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(accountDeletion.isBusy)
                .accessibilityIdentifier("profile-delete-account")
            }
            .modifier(ProfileCard(danger: true))
        }
        .padding(.top, 16)
        .padding(.bottom, 24)
    }

    // MARK: - Library pick

    private func loadPicked(_ item: PhotosPickerItem) async {
        pickError = nil
        let isVideo = item.supportedContentTypes.contains { $0.conforms(to: .movie) }
        if isVideo {
            guard let movie = try? await item.loadTransferable(type: PickedMovie.self),
                  let source = await AvatarVideoSource.load(movie.url) else {
                pickError = .key("profile.video.unusable")
                return
            }
            cropInput = .video(source)
        } else {
            guard let data = try? await item.loadTransferable(type: Data.self),
                  let image = UIImage(data: data), let cg = AvatarJPEG.upright(image) else {
                pickError = .key("profile.save.error.generic")
                return
            }
            cropInput = .photo(cg)
        }
    }

    // MARK: - Dialogs (in-app, never the system's)

    private var unsavedDialog: some View {
        LakkoDialog(onOutside: { model.answerLeave(.cancel) }) {
            Text(l10n.t("profile.unsaved.title"))
                .font(.headline).foregroundStyle(Color.lakkoText)
            Text(l10n.t("profile.unsaved.body"))
                .font(.subheadline).foregroundStyle(Color.lakkoTextMuted)
                .multilineTextAlignment(.center)
            AuthPrimaryButton(title: l10n.t("profile.unsaved.save")) { model.answerLeave(.save) }
            AuthSecondaryButton(title: l10n.t("profile.unsaved.discard")) { model.answerLeave(.discard) }
            Button(l10n.t("profile.unsaved.cancel")) { model.answerLeave(.cancel) }
                .foregroundStyle(Color.lakkoAccent)
                .frame(minHeight: 44)
        }
    }

    private var proofDialog: some View {
        LakkoDialog(onOutside: { cancelProof() }) {
            Text(l10n.t("profile.username.change"))
                .font(.headline).foregroundStyle(Color.lakkoText)
            FreshAuthBlock(model: proof, onSubmit: confirmProof)
            AuthPrimaryButton(
                title: l10n.t("common.continue"),
                busy: proof.layout.working,
                disabled: !proof.layout.ready && !proof.layout.mainOpensPasskey,
                action: confirmProof)
            Button(l10n.t("common.cancel")) { cancelProof() }
                .foregroundStyle(Color.lakkoAccent)
                .frame(minHeight: 44)
        }
    }

    private func confirmProof() {
        Task {
            guard await proof.ensure() else { return }
            model.proofConfirmed()
        }
    }

    private func cancelProof() {
        proof.closed()
        model.proofCancelled()
    }
}

/// A pending picture before Save (section 2.4): the video plays muted and
/// looped, else the still.
struct PendingAvatarPicture: View {
    let media: PendingAvatarMedia
    let size: CGFloat

    var body: some View {
        Group {
            if let url = media.videoFile {
                LoopingVideoView(url: url)
            } else if let image = UIImage(data: media.stillJPEG) {
                Image(uiImage: image).resizable().scaledToFill()
            } else {
                Color.lakkoSurfaceSunken
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
        .accessibilityHidden(true)
    }
}

/// A card of the profile page: the surface, a hairline, the card radius.
private struct ProfileCard: ViewModifier {
    let danger: Bool

    func body(content: Content) -> some View {
        content
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.lakkoSurface)
            .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.card))
            .overlay(
                RoundedRectangle(cornerRadius: LakkoRadius.card)
                    .stroke(danger ? Color.lakkoDanger.opacity(0.4) : Color.lakkoBorder, lineWidth: 1))
    }
}
