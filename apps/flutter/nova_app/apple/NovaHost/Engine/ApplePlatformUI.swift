import AVFoundation
import Contacts
import Foundation
import UniformTypeIdentifiers
import UserNotifications
#if os(macOS)
import AppKit
#else
import PhotosUI
import UIKit
#endif

enum PickedItem: Sendable {
    case url(URL, suggestedName: String?)
    case imageData(Data, name: String)
    case cancelled
}

/// Platform pickers for `attach.pick`: `NSOpenPanel` on macOS; `PHPickerViewController`,
/// `UIDocumentPickerViewController`, and `UIImagePickerController` (camera) on iOS.
@MainActor
enum ApplePicker {
    private static let fileContentTypes: [UTType] = [.pdf, .plainText, .json, .image, .data]
    private static var activeSession: AnyObject?

    static func pickPhoto() async -> PickedItem {
        #if os(macOS)
        return openPanel(types: [.image])
        #else
        return await presentPhotoPicker()
        #endif
    }

    static func pickFile() async -> PickedItem {
        #if os(macOS)
        return openPanel(types: fileContentTypes)
        #else
        return await presentDocumentPicker()
        #endif
    }

    #if os(iOS)
    static func takePhoto() async -> PickedItem {
        guard UIImagePickerController.isSourceTypeAvailable(.camera), let presenter = topViewController() else {
            return .cancelled
        }
        return await withCheckedContinuation { continuation in
            let delegate = CameraDelegate { result in
                activeSession = nil
                continuation.resume(returning: result)
            }
            activeSession = delegate
            let picker = UIImagePickerController()
            picker.sourceType = .camera
            picker.delegate = delegate
            picker.presentationController?.delegate = delegate
            presenter.present(picker, animated: true)
        }
    }

    private static func presentPhotoPicker() async -> PickedItem {
        guard let presenter = topViewController() else { return .cancelled }
        return await withCheckedContinuation { continuation in
            let delegate = PhotoPickerDelegate { result in
                activeSession = nil
                continuation.resume(returning: result)
            }
            activeSession = delegate
            var config = PHPickerConfiguration(photoLibrary: .shared())
            config.filter = .images
            config.selectionLimit = 1
            let picker = PHPickerViewController(configuration: config)
            picker.delegate = delegate
            picker.presentationController?.delegate = delegate
            presenter.present(picker, animated: true)
        }
    }

    private static func presentDocumentPicker() async -> PickedItem {
        guard let presenter = topViewController() else { return .cancelled }
        return await withCheckedContinuation { continuation in
            let delegate = DocumentPickerDelegate { result in
                activeSession = nil
                continuation.resume(returning: result)
            }
            activeSession = delegate
            let picker = UIDocumentPickerViewController(forOpeningContentTypes: fileContentTypes, asCopy: true)
            picker.allowsMultipleSelection = false
            picker.delegate = delegate
            picker.presentationController?.delegate = delegate
            presenter.present(picker, animated: true)
        }
    }

    static func topViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let window = scenes
            .flatMap(\.windows)
            .first(where: \.isKeyWindow)
            ?? scenes.flatMap(\.windows).first
        var top = window?.rootViewController
        while let presented = top?.presentedViewController {
            top = presented
        }
        return top
    }
    #else
    private static func openPanel(types: [UTType]) -> PickedItem {
        let panel = NSOpenPanel()
        panel.allowsMultipleSelection = false
        panel.canChooseDirectories = false
        panel.canChooseFiles = true
        panel.allowedContentTypes = types
        let response = panel.runModal()
        guard response == .OK, let url = panel.url else { return .cancelled }
        return .url(url, suggestedName: url.lastPathComponent)
    }
    #endif
}

#if os(iOS)
private final class PhotoPickerDelegate: NSObject, PHPickerViewControllerDelegate, UIAdaptivePresentationControllerDelegate {
    private var finished = false
    private let done: @MainActor (PickedItem) -> Void

    init(done: @escaping @MainActor (PickedItem) -> Void) { self.done = done }

    private func complete(_ item: PickedItem) {
        Task { @MainActor in
            guard !self.finished else { return }
            self.finished = true
            self.done(item)
        }
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let provider = results.first?.itemProvider else {
            complete(.cancelled)
            return
        }
        let typeId = provider.registeredTypeIdentifiers.first(where: { UTType($0)?.conforms(to: .image) == true })
            ?? UTType.image.identifier
        provider.loadDataRepresentation(forTypeIdentifier: typeId) { data, _ in
            if let data {
                self.complete(.imageData(data, name: "Photo"))
            } else {
                self.complete(.cancelled)
            }
        }
    }

    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        complete(.cancelled)
    }
}

private final class DocumentPickerDelegate: NSObject, UIDocumentPickerDelegate, UIAdaptivePresentationControllerDelegate {
    private var finished = false
    private let done: @MainActor (PickedItem) -> Void

    init(done: @escaping @MainActor (PickedItem) -> Void) { self.done = done }

    private func complete(_ item: PickedItem) {
        guard !finished else { return }
        finished = true
        done(item)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else {
            complete(.cancelled)
            return
        }
        complete(.url(url, suggestedName: url.lastPathComponent))
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        complete(.cancelled)
    }

    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        complete(.cancelled)
    }
}

private final class CameraDelegate: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate, UIAdaptivePresentationControllerDelegate {
    private var finished = false
    private let done: @MainActor (PickedItem) -> Void

    init(done: @escaping @MainActor (PickedItem) -> Void) { self.done = done }

    private func complete(_ item: PickedItem) {
        guard !finished else { return }
        finished = true
        done(item)
    }

    func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
        picker.dismiss(animated: true)
        guard let image = info[.originalImage] as? UIImage, let data = image.jpegData(compressionQuality: 0.92) else {
            complete(.cancelled)
            return
        }
        complete(.imageData(data, name: "Scan"))
    }

    func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
        picker.dismiss(animated: true)
        complete(.cancelled)
    }

    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        complete(.cancelled)
    }
}
#endif

/// `text.share` and `files.share` via `NSSharingServicePicker` (macOS) / `UIActivityViewController` (iOS).
@MainActor
enum AppleShare {
    static func shareText(_ text: String) {
        present(items: [text])
    }

    static func shareFile(path: String) -> Bool {
        guard FileManager.default.isReadableFile(atPath: path) else { return false }
        return present(items: [URL(fileURLWithPath: path)])
    }

    @discardableResult
    private static func present(items: [Any]) -> Bool {
        #if os(macOS)
        guard let window = NSApp.keyWindow ?? NSApp.mainWindow ?? NSApp.windows.first,
              let view = window.contentView
        else { return false }
        let picker = NSSharingServicePicker(items: items)
        let mouse = window.convertPoint(fromScreen: NSEvent.mouseLocation)
        let point = view.convert(mouse, from: nil)
        let anchor: NSRect
        if view.bounds.contains(point) {
            anchor = NSRect(x: point.x, y: point.y, width: 1, height: 1)
        } else {
            anchor = NSRect(x: view.bounds.midX, y: view.bounds.midY, width: 1, height: 1)
        }
        picker.show(relativeTo: anchor, of: view, preferredEdge: .minY)
        return true
        #else
        guard let presenter = ApplePicker.topViewController() else { return false }
        let sheet = UIActivityViewController(activityItems: items, applicationActivities: nil)
        if let popover = sheet.popoverPresentationController {
            popover.sourceView = presenter.view
            popover.sourceRect = CGRect(x: presenter.view.bounds.midX, y: presenter.view.bounds.midY, width: 0, height: 0)
            popover.permittedArrowDirections = []
        }
        presenter.present(sheet, animated: true)
        return true
        #endif
    }
}

/// `perm.status` and `perm.request` on macOS and iOS.
/// Only keys that exist on this platform are included so the Dart PhoneControls screen hides the rest:
/// - macOS: `contacts`, `microphone`, `files` (always true, app is not sandboxed), `showNotifications`.
/// - iOS: `contacts`, `microphone`, `showNotifications`.
/// `calendar` (no Apple tool reads EventKit), `screenControl`, `readNotifications`, and `shizuku` are omitted.
enum ApplePermissions {
    static func contactsAuthorized() -> Bool {
        let status = CNContactStore.authorizationStatus(for: .contacts)
        if status == .authorized { return true }
        #if os(iOS)
        if #available(iOS 18.0, *), status == .limited { return true }
        #endif
        return false
    }

    static func microphoneAuthorized() -> Bool {
        AVCaptureDevice.authorizationStatus(for: .audio) == .authorized
    }

    static func notificationsAuthorized() async -> Bool {
        guard Bundle.main.bundleURL.pathExtension == "app" else { return false }
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        switch settings.authorizationStatus {
        case .authorized, .provisional:
            return true
        #if os(iOS)
        case .ephemeral:
            return true
        #endif
        default:
            return false
        }
    }

    static func status() async -> [String: Any] {
        let notifications = await notificationsAuthorized()
        var out: [String: Any] = [
            "contacts": contactsAuthorized(),
            "microphone": microphoneAuthorized(),
            "showNotifications": notifications,
        ]
        #if os(macOS)
        out["files"] = true
        #endif
        return out
    }

    /// Asks the system prompt when allowed (status `.notDetermined`), else opens System Settings / app settings.
    /// Returns `{granted, openedSettings}` like Android `PermBridge`, or `{supported: false}` for absent keys.
    static func request(_ permission: String) async -> [String: Any] {
        switch permission {
        case "contacts":
            let status = CNContactStore.authorizationStatus(for: .contacts)
            if status == .notDetermined {
                let granted = (try? await CNContactStore().requestAccess(for: .contacts)) ?? false
                return ["granted": granted, "openedSettings": false]
            }
            let opened = openSettings(for: "contacts")
            return ["granted": contactsAuthorized(), "openedSettings": opened]

        case "microphone":
            let status = AVCaptureDevice.authorizationStatus(for: .audio)
            if status == .notDetermined {
                let granted = await AVCaptureDevice.requestAccess(for: .audio)
                return ["granted": granted, "openedSettings": false]
            }
            let opened = openSettings(for: "microphone")
            return ["granted": microphoneAuthorized(), "openedSettings": opened]

        case "showNotifications":
            guard Bundle.main.bundleURL.pathExtension == "app" else {
                return ["granted": false, "openedSettings": false]
            }
            let center = UNUserNotificationCenter.current()
            let settings = await center.notificationSettings()
            if settings.authorizationStatus == .notDetermined {
                let granted = (try? await center.requestAuthorization(options: [.alert, .sound])) ?? false
                return ["granted": granted, "openedSettings": false]
            }
            let opened = openSettings(for: "showNotifications")
            let granted = await notificationsAuthorized()
            return ["granted": granted, "openedSettings": opened]

        case "files":
            #if os(macOS)
            let opened = openSettings(for: "files")
            return ["granted": true, "openedSettings": opened]
            #else
            return unsupported
            #endif

        default:
            return unsupported
        }
    }

    static func openSettings(for permission: String) -> Bool {
        #if os(macOS)
        let urlString: String
        switch permission {
        case "contacts":
            urlString = "x-apple.systempreferences:com.apple.preference.security?Privacy_Contacts"
        case "microphone":
            urlString = "x-apple.systempreferences:com.apple.preference.security?Privacy_Microphone"
        case "files":
            urlString = "x-apple.systempreferences:com.apple.preference.security?Privacy_FilesAndFolders"
        case "showNotifications":
            urlString = "x-apple.systempreferences:com.apple.Notifications-Settings.extension"
        default:
            return false
        }
        guard let url = URL(string: urlString) else { return false }
        return PlatformSupport.open(url)
        #else
        let urlString: String
        if permission == "showNotifications", #available(iOS 16.0, *) {
            urlString = UIApplication.openNotificationSettingsURLString
        } else {
            urlString = UIApplication.openSettingsURLString
        }
        guard let url = URL(string: urlString) else { return false }
        return PlatformSupport.open(url)
        #endif
    }
}

/// `contacts.names` via the Contacts framework.
enum AppleContacts {
    static let permissionMessage = "Allow contacts access to pick a contact"

    static func names() async throws -> [String] {
        let store = CNContactStore()
        let status = CNContactStore.authorizationStatus(for: .contacts)
        let allowed = ApplePermissions.contactsAuthorized()
        if !allowed {
            if status == .notDetermined {
                let granted = (try? await store.requestAccess(for: .contacts)) ?? false
                if !granted {
                    throw HostError(code: "needsPermission", message: permissionMessage)
                }
            } else {
                throw HostError(code: "needsPermission", message: permissionMessage)
            }
        }

        return await Task.detached {
            let keys: [CNKeyDescriptor] = [CNContactFormatter.descriptorForRequiredKeys(for: .fullName)]
            let request = CNContactFetchRequest(keysToFetch: keys)
            var seen = Set<String>()
            var out: [String] = []
            try? store.enumerateContacts(with: request) { contact, _ in
                guard let name = CNContactFormatter.string(from: contact, style: .fullName)?
                    .trimmingCharacters(in: .whitespacesAndNewlines),
                    !name.isEmpty,
                    seen.insert(name).inserted
                else { return }
                out.append(name)
            }
            return out.sorted { $0.localizedCaseInsensitiveCompare($1) == .orderedAscending }
        }.value
    }
}
