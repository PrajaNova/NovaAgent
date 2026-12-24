import Flutter
import UIKit

@main
@objc class AppDelegate: FlutterAppDelegate, FlutterImplicitEngineDelegate {
  override func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
  ) -> Bool {
    return super.application(application, didFinishLaunchingWithOptions: launchOptions)
  }

  func didInitializeImplicitFlutterEngine(_ engineBridge: FlutterImplicitEngineBridge) {
    GeneratedPluginRegistrant.register(with: engineBridge.pluginRegistry)
    // NovaHost: the nova/host channels on the Rust core (apple/NovaHost).
    if let registrar = engineBridge.pluginRegistry.registrar(forPlugin: "NovaHost") {
      NovaHostPlugin.attach(messenger: registrar.messenger())
    }
  }
}
