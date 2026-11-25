import Foundation
import ImageIO

func renderAlbumPhoto(source: URL, destination: URL) throws {
    guard let input = CGImageSourceCreateWithURL(source as CFURL, nil),
          CGImageSourceGetCount(input) > 0 else { throw CocoaError(.fileReadCorruptFile) }
    let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                   kCGImageSourceCreateThumbnailWithTransform: true,
                                   kCGImageSourceThumbnailMaxPixelSize: 1600,
                                   kCGImageSourceShouldCacheImmediately: true]
    guard let pixels = CGImageSourceCreateThumbnailAtIndex(input, 0, options as CFDictionary),
          let output = CGImageDestinationCreateWithURL(destination as CFURL, "public.jpeg" as CFString, 1, nil) else {
        throw CocoaError(.fileReadCorruptFile)
    }
    CGImageDestinationAddImage(output, pixels, [kCGImageDestinationLossyCompressionQuality: 0.85] as CFDictionary)
    guard CGImageDestinationFinalize(output) else { throw CocoaError(.fileWriteUnknown) }
}

#if canImport(FlutterMacOS) || canImport(Flutter)
#if canImport(FlutterMacOS)
import FlutterMacOS
#else
import Flutter
#endif
func installAlbumPhotoChannel(_ messenger: FlutterBinaryMessenger) {
    let channel = FlutterMethodChannel(name: "thinkos/album-photo", binaryMessenger: messenger)
    channel.setMethodCallHandler { call, reply in
        guard call.method == "jpeg", let args = call.arguments as? [String: String],
              let source = args["source"], let destination = args["destination"] else { reply(FlutterMethodNotImplemented); return }
        DispatchQueue.global(qos: .utility).async {
            do {
                try renderAlbumPhoto(source: URL(fileURLWithPath: source), destination: URL(fileURLWithPath: destination))
                DispatchQueue.main.async { reply(true) }
            } catch {
                DispatchQueue.main.async { reply(FlutterError(code: "photo", message: "无法读取或转换照片", details: nil)) }
            }
        }
    }
}
#endif
