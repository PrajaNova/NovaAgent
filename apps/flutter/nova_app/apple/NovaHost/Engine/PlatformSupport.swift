import CoreGraphics
import Foundation
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// The few places where macOS and iOS differ, so the tools and the host stay one code base.
enum PlatformSupport {
    #if os(macOS)
    static let name = "macos"
    static let osName = "macOS"
    #else
    static let name = "ios"
    static let osName = "iOS"
    #endif

    /// The user's home on macOS (the app isn't sandboxed); the app's own home on iOS.
    static var home: URL { URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true) }

    static var deviceName: String {
        #if os(macOS)
        return Host.current().localizedName ?? "Mac"
        #else
        return onMain { UIDevice.current.name }
        #endif
    }

    /// Opens a URL in its default app. Safe from any thread.
    static func open(_ url: URL) -> Bool {
        #if os(macOS)
        return NSWorkspace.shared.open(url)
        #else
        return onMain {
            guard UIApplication.shared.canOpenURL(url) else { return false }
            UIApplication.shared.open(url)
            return true
        }
        #endif
    }

    #if os(macOS)
    static func font(ofSize size: CGFloat) -> NSFont { NSFont.systemFont(ofSize: size) }
    static var black: NSColor { NSColor.black }
    #else
    static func font(ofSize size: CGFloat) -> UIFont { UIFont.systemFont(ofSize: size) }
    static var black: UIColor { UIColor.black }
    #endif

    static func onMain<T>(_ block: () -> T) -> T {
        if Thread.isMainThread { return block() }
        return DispatchQueue.main.sync(execute: block)
    }
}
