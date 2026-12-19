import Flutter
import UIKit

@main
@objc class AppDelegate: FlutterAppDelegate, FlutterImplicitEngineDelegate, UIDocumentPickerDelegate {
  private let exportDirectory = FileManager.default.temporaryDirectory.appendingPathComponent("ThinkOSCompanionExport", isDirectory: true)
  private var exportReply: FlutterResult?

  override func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
  ) -> Bool {
    try? FileManager.default.removeItem(at: exportDirectory)
    return super.application(application, didFinishLaunchingWithOptions: launchOptions)
  }

  func didInitializeImplicitFlutterEngine(_ engineBridge: FlutterImplicitEngineBridge) {
    GeneratedPluginRegistrant.register(with: engineBridge.pluginRegistry)
    if let registrar = engineBridge.pluginRegistry.registrar(forPlugin: "ThinkOSAlbumPhoto") { installAlbumPhotoChannel(registrar.messenger()) }
    if let registrar = engineBridge.pluginRegistry.registrar(forPlugin: "ThinkOSManagementFiles") {
      let channel = FlutterMethodChannel(name: "thinkos/management-files", binaryMessenger: registrar.messenger())
      channel.setMethodCallHandler { [weak self] call, reply in
        guard call.method == "saveJson" else { reply(FlutterMethodNotImplemented); return }
        guard let self else { reply(false); return }
        self.exportDocument(call, reply: reply)
      }
    }
  }

  private func exportDocument(_ call: FlutterMethodCall, reply: @escaping FlutterResult) {
    guard exportReply == nil else { reply(FlutterError(code: "busy", message: "正在导出文件", details: nil)); return }
    guard let args = call.arguments as? [String: Any],
          let name = args["name"] as? String, ["thinkos-backup.json", "thinkos-diagnostics.json"].contains(name),
          let bytes = (args["bytes"] as? FlutterStandardTypedData)?.data, bytes.count <= 1024 * 1024 else {
      reply(FlutterError(code: "invalid_export", message: "无法导出文件", details: nil)); return
    }
    let windows = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
      .filter { $0.activationState == .foregroundActive }.flatMap { $0.windows }
    guard var presenter = windows.first(where: { $0.isKeyWindow })?.rootViewController else {
      reply(FlutterError(code: "unavailable", message: "无法打开文件选择器", details: nil)); return
    }
    while let visible = presenter.presentedViewController { presenter = visible }
    let file = exportDirectory.appendingPathComponent(name)
    exportReply = reply
    do {
      if FileManager.default.fileExists(atPath: exportDirectory.path) {
        try FileManager.default.removeItem(at: exportDirectory)
      }
      try FileManager.default.createDirectory(at: exportDirectory, withIntermediateDirectories: true)
      try bytes.write(to: file, options: [.atomic, .completeFileProtection])
      let picker = UIDocumentPickerViewController(forExporting: [file], asCopy: true)
      picker.delegate = self
      presenter.present(picker, animated: true)
    } catch {
      finishExport(FlutterError(code: "write", message: "无法保存文件", details: nil))
    }
  }

  private func finishExport(_ result: Any) {
    try? FileManager.default.removeItem(at: exportDirectory)
    let reply = exportReply
    exportReply = nil
    reply?(result)
  }

  func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
    finishExport(!urls.isEmpty)
  }

  func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
    finishExport(false)
  }
}
