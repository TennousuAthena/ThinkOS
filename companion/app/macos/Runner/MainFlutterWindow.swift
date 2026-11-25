import Cocoa
import FlutterMacOS
import Network
import dnssd

class MainFlutterWindow: NSWindow {
  override func awakeFromNib() {
    let flutterViewController = FlutterViewController()
    let windowFrame = self.frame
    self.contentViewController = flutterViewController
    self.setFrame(windowFrame, display: true)

    RegisterGeneratedPlugins(registry: flutterViewController)
    let discovery = FlutterEventChannel(name: "thinkos/link-browse", binaryMessenger: flutterViewController.engine.binaryMessenger)
    discovery.setStreamHandler(LinkBrowser())
    installAlbumPhotoChannel(flutterViewController.engine.binaryMessenger)
    let sources = FlutterMethodChannel(name: "thinkos/transfer-source", binaryMessenger: flutterViewController.engine.binaryMessenger)
    var openSources: [String: URL] = [:]
    sources.setMethodCallHandler { call, reply in
      guard let value = call.arguments as? String else { reply(FlutterMethodNotImplemented); return }
      let options: URL.BookmarkCreationOptions = [.withSecurityScope, .securityScopeAllowOnlyReadAccess]
      do {
        switch call.method {
        case "bookmark":
          let url = URL(fileURLWithPath: value)
          reply(try url.bookmarkData(options: options).base64EncodedString())
        case "open":
          guard let data = Data(base64Encoded: value) else { throw CocoaError(.fileReadCorruptFile) }
          var stale = false
          let url = try URL(resolvingBookmarkData: data, options: [.withSecurityScope, .withoutUI], relativeTo: nil, bookmarkDataIsStale: &stale)
          guard url.startAccessingSecurityScopedResource() else { throw CocoaError(.fileReadNoPermission) }
          let bookmark: String
          do { bookmark = stale ? try url.bookmarkData(options: options).base64EncodedString() : value }
          catch { url.stopAccessingSecurityScopedResource(); throw error }
          let handle = UUID().uuidString
          openSources[handle] = url
          reply(["path": url.path, "handle": handle, "bookmark": bookmark])
        case "close":
          openSources.removeValue(forKey: value)?.stopAccessingSecurityScopedResource()
          reply(nil)
        default: reply(FlutterMethodNotImplemented)
        }
      } catch { reply(FlutterError(code: "source_unavailable", message: "请重新选择来源文件。", details: nil)) }
    }

    super.awakeFromNib()
  }
}

private final class LinkBrowser: NSObject, FlutterStreamHandler {
  private var active: NWBrowser?

  func onListen(withArguments arguments: Any?, eventSink sink: @escaping FlutterEventSink) -> FlutterError? {
    active?.cancel()
    let browser = NWBrowser(for: .bonjour(type: "_thinkos-link._tcp", domain: "local."), using: .tcp)
    active = browser
    func publish(_ results: Set<NWBrowser.Result>) {
      let names = results.compactMap { result -> String? in
        guard case let .service(name, _, _, _) = result.endpoint else { return nil }
        return name
      }
      sink(["state": "ready", "services": Array(Set(names).sorted().prefix(64))])
    }
    browser.stateUpdateHandler = { [weak self, weak browser] state in
      guard let browser, self?.active === browser else { return }
      switch state {
      case .ready: publish(browser.browseResults)
      case .waiting(let error), .failed(let error):
        let denied = error == .dns(DNSServiceErrorType(kDNSServiceErr_PolicyDenied)) || error == .posix(.EACCES) || error == .posix(.EPERM)
        sink(["state": denied ? "denied" : "unavailable"])
      default: break
      }
    }
    browser.browseResultsChangedHandler = { [weak self, weak browser] results, _ in
      guard let browser, self?.active === browser, case .ready = browser.state else { return }
      publish(results)
    }
    browser.start(queue: .main)
    return nil
  }

  func onCancel(withArguments arguments: Any?) -> FlutterError? {
    active?.cancel()
    active = nil
    return nil
  }
}
