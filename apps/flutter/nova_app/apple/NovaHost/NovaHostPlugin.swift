import Foundation
#if canImport(FlutterMacOS)
import AppKit
import FlutterMacOS
#elseif canImport(Flutter)
import Flutter
import UIKit
#endif

/// NovaHost on macOS and iOS: the `nova/host` channels (apps/flutter/SPEC.md) on the shared Rust core.
/// The runner calls `NovaHostPlugin.attach(messenger:)` once its Flutter engine exists.
@MainActor
final class NovaHostPlugin {
    private static var shared: NovaHostPlugin?

    let engine: NovaEngine
    private let channel: NovaHostChannel
    private let app: AppBridge
    private var observers: [NSObjectProtocol] = []

    static func attach(messenger: FlutterBinaryMessenger) {
        guard shared == nil else { return }
        shared = NovaHostPlugin(messenger: messenger)
    }

    private init(messenger: FlutterBinaryMessenger) {
        let engine = NovaEngine()
        self.engine = engine
        let app = AppBridge(engine: engine)
        self.app = app
        channel = NovaHostChannel(
            messenger: messenger,
            bridges: [
                app,
                ChatBridge(engine: engine),
                ModelsBridge(engine: engine),
                VoiceBridge(engine: engine),
                RulesBridge(engine: engine),
            ]
        )
        let center = NotificationCenter.default
        #if os(macOS)
        let active = NSApplication.didBecomeActiveNotification
        let inactive = NSApplication.didResignActiveNotification
        #else
        let active = UIApplication.didBecomeActiveNotification
        let inactive = UIApplication.willResignActiveNotification
        #endif
        observers.append(center.addObserver(forName: active, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.setResumed(true) }
        })
        observers.append(center.addObserver(forName: inactive, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.setResumed(false) }
        })
    }

    private func setResumed(_ resumed: Bool) {
        if resumed { engine.onForeground() } else { engine.onBackground() }
        app.lifecycle.send(["resumed": resumed])
    }
}
