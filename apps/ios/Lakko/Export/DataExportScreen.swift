// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import SwiftUI
import UIKit

/// Settings > Privacy > Your data > Export my data (`docs/ux/settings.md`
/// section 9): choose the parts, see their sizes, pick where the file goes,
/// watch it being made. Pushed on the Settings stack; the navigation bar's
/// back control returns to Settings (the Privacy section).
struct DataExportScreen: View {
    @StateObject private var runner: DataExportRunner
    @ObservedObject private var l10n = Localization.shared
    @Environment(\.dismiss) private var dismiss
    @State private var confirmingLeave = false

    init(source: @autoclosure @escaping () -> DataExportSource) {
        self._runner = StateObject(wrappedValue: DataExportRunner(source: source()))
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                switch runner.phase {
                case .choosing:
                    choose
                case .running(let step, let fraction):
                    progress(step: step, fraction: fraction)
                case .saving:
                    progress(step: l10n.t("export.progress.preparing"), fraction: 1)
                case .done(let name, let size):
                    done(name: name, size: size)
                case .failed:
                    failed
                }
            }
            .frame(maxWidth: 560, alignment: .leading)
            .padding(16)
            .frame(maxWidth: .infinity)
        }
        .background(Color.lakkoBackground)
        .navigationTitle(l10n.t("export.title"))
        .navigationBarTitleDisplayMode(.inline)
        // Leaving while the file is being made asks first (spec 9.2).
        .navigationBarBackButtonHidden(runner.isRunning)
        .toolbar {
            if runner.isRunning {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button { confirmingLeave = true } label: {
                        LkIconView(.chevronBack, size: 24)
                    }
                    .accessibilityLabel(l10n.t(
                        "settings.back_to_section", texts: ["section": l10n.t("settings.section.privacy")]))
                }
            }
        }
        .task { await runner.estimate() }
        .sheet(isPresented: Binding(
            get: { if case .saving = runner.phase { return true } else { return false } },
            // The dialog's own answer comes through its delegate; a sheet
            // swiped away without one is a cancel, decided a moment later.
            set: { shown in
                guard !shown else { return }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { runner.finishSaving(saved: false) }
            }
        )) {
            if case .saving(let url, _) = runner.phase {
                ExportSavePicker(url: url) { savedAt in
                    runner.finishSaving(saved: savedAt != nil, as: savedAt?.lastPathComponent)
                }
                    .ignoresSafeArea()
            }
        }
        .lakkoDialog(isPresented: $confirmingLeave, title: l10n.t("export.leave.title")) {
            [
                .danger(l10n.t("export.leave.stop")) {
                    runner.cancel()
                    dismiss()
                },
                .cancel(l10n.t("export.leave.keep")),
            ]
        }
    }

    // MARK: - Choose (9.1)

    private var choose: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(l10n.t("export.lede"))
                .font(.subheadline)
                .foregroundStyle(Color.lakkoTextMuted)
                .fixedSize(horizontal: false, vertical: true)
            VStack(spacing: 0) {
                ForEach(Array(ExportModel.Part.allCases.enumerated()), id: \.element) { i, part in
                    if i > 0 { Divider().padding(.leading, 48) }
                    partRow(part)
                }
            }
            .background(Color.lakkoSurface)
            .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.card))
            .overlay(RoundedRectangle(cornerRadius: LakkoRadius.card).stroke(Color.lakkoBorder, lineWidth: 1))
            Text(l10n.t("export.always_server"))
                .font(.footnote)
                .foregroundStyle(Color.lakkoTextMuted)
                .fixedSize(horizontal: false, vertical: true)
            AuthPrimaryButton(title: buttonTitle, disabled: runner.chosen.isEmpty) {
                runner.start()
            }
            .accessibilityIdentifier("export-button")
        }
    }

    private var buttonTitle: String {
        guard let sizes = runner.sizes, !runner.chosen.isEmpty else { return l10n.t("export.button") }
        return l10n.t(
            "export.button_total",
            texts: ["size": AttachmentBridge.formatSize(sizes.total(runner.chosen))])
    }

    private func partRow(_ part: ExportModel.Part) -> some View {
        let on = runner.chosen.contains(part)
        return Button {
            if on { runner.chosen.remove(part) } else { runner.chosen.insert(part) }
        } label: {
            HStack(alignment: .center, spacing: 12) {
                LkIconView(on ? .checkmarkCircleFill : .circle, size: 22)
                    .foregroundStyle(on ? Color.lakkoAccent : Color.lakkoTextMuted)
                VStack(alignment: .leading, spacing: 2) {
                    Text(l10n.t(part.titleKey))
                        .foregroundStyle(Color.lakkoText)
                    Text(l10n.t(part.subKey))
                        .font(.footnote)
                        .foregroundStyle(Color.lakkoTextMuted)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 8)
                if let bytes = runner.sizes?.bytes[part] {
                    Text(l10n.t("export.size_about", texts: ["size": AttachmentBridge.formatSize(bytes)]))
                        .font(.footnote)
                        .foregroundStyle(Color.lakkoTextMuted)
                } else {
                    ProgressView().controlSize(.small)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 12)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(on ? [.isSelected] : [])
        .accessibilityIdentifier("export-part-\(part.rawValue)")
    }

    // MARK: - Making the file (9.2)

    private func progress(step: String, fraction: Double) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            ProgressView(value: fraction)
                .tint(Color.lakkoAccent)
            Text(step)
                .font(.subheadline)
                .foregroundStyle(Color.lakkoText)
            AuthSecondaryButton(title: l10n.t("common.cancel")) { runner.cancel() }
        }
        .padding(.top, 8)
    }

    private func done(name: String, size: UInt64) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Label(l10n.t("export.done.title"), icon: .checkmarkCircleFill)
                .font(.headline)
                .foregroundStyle(Color.lakkoText)
            Text(l10n.t("export.done.file", texts: ["name": name, "size": AttachmentBridge.formatSize(size)]))
                .font(.subheadline)
                .foregroundStyle(Color.lakkoTextMuted)
            AuthPrimaryButton(title: l10n.t("common.done")) { dismiss() }
        }
        .padding(.top, 8)
    }

    private var failed: some View {
        VStack(alignment: .leading, spacing: 12) {
            Label(l10n.t("export.error.title"), icon: .exclamationCircle)
                .font(.headline)
                .foregroundStyle(Color.lakkoDanger)
            Text(l10n.t("export.error.body"))
                .font(.subheadline)
                .foregroundStyle(Color.lakkoTextMuted)
            AuthPrimaryButton(title: l10n.t("common.try_again")) {
                runner.reset()
                runner.start()
            }
        }
        .padding(.top, 8)
    }
}

/// The system's save dialog, the one system dialog the export uses (spec
/// 9.2): the document picker in export mode, MOVING the made file where the
/// person chooses.
struct ExportSavePicker: UIViewControllerRepresentable {
    let url: URL
    /// Where the file went, `nil` when the dialog was cancelled.
    let onFinish: (URL?) -> Void

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forExporting: [url], asCopy: false)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(onFinish: onFinish) }

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        private let onFinish: (URL?) -> Void

        init(onFinish: @escaping (URL?) -> Void) {
            self.onFinish = onFinish
        }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            onFinish(urls.first)
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            onFinish(nil)
        }
    }
}
