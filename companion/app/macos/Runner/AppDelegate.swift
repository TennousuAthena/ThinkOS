import Cocoa
import FlutterMacOS

@main
class AppDelegate: FlutterAppDelegate {
  override func applicationWillFinishLaunching(_ notification: Notification) {
    super.applicationWillFinishLaunching(notification)
    guard let name = Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String else { return }
    NSApp.mainMenu?.items.first?.title = name
    applicationMenu?.title = name
    if ProcessInfo.processInfo.environment["THINKOS_LINK_DIAGNOSTICS"] == "1" {
      let titles = ["event": "app.titles", "window": mainFlutterWindow?.title ?? "",
                    "menu": applicationMenu?.title ?? "", "application": NSRunningApplication.current.localizedName ?? ""]
      if let data = try? JSONSerialization.data(withJSONObject: titles) {
        FileHandle.standardOutput.write(data + Data([10]))
      }
    }
  }

  override func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
    return true
  }

  override func applicationSupportsSecureRestorableState(_ app: NSApplication) -> Bool {
    return true
  }
}
