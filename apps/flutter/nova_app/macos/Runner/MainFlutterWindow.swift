import Cocoa
import FlutterMacOS

class MainFlutterWindow: NSWindow {
  override func awakeFromNib() {
    let flutterViewController = FlutterViewController()
    let windowFrame = self.frame
    self.contentViewController = flutterViewController
    self.setFrame(windowFrame, display: true)
    self.title = "NovaAgent"
    self.minSize = NSSize(width: 400, height: 560)

    RegisterGeneratedPlugins(registry: flutterViewController)
    // NovaHost: the nova/host channels on the Rust core (apple/NovaHost).
    NovaHostPlugin.attach(messenger: flutterViewController.engine.binaryMessenger)

    super.awakeFromNib()
  }
}
