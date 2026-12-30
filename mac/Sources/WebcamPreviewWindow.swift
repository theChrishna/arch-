import AppKit
import CoreImage
import CoreVideo
import SwiftUI

/// Lightweight native preview window for the encrypted phone/tablet webcam stream.
/// Also works cleanly with OBS Window Capture as a backup to the 127.0.0.1:49558 H.264 feed.
@MainActor
final class WebcamPreviewWindowController {
    private var window: NSWindow?
    private let viewModel = WebcamPreviewViewModel()
    private unowned let receiver: WebcamReceiver

    init(receiver: WebcamReceiver) {
        self.receiver = receiver
        self.viewModel.rotationDegrees = receiver.rotationDegrees
        self.viewModel.isMirrored = receiver.isMirrored
    }

    func show() {
        if let existing = window {
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        let view = WebcamPreviewView(receiver: receiver, model: viewModel)
        let hosting = NSHostingView(rootView: view)
        let win = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 800, height: 480),
            styleMask: [.titled, .closable, .resizable, .miniaturizable],
            backing: .buffered,
            defer: false
        )
        win.title = "Instant Hotspot — Phone Webcam"
        win.center()
        win.contentView = hosting
        win.isReleasedWhenClosed = false
        win.contentMinSize = NSSize(width: 420, height: 260)
        win.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        self.window = win
    }

    func updateFrame(_ pixelBuffer: CVPixelBuffer) {
        guard window?.isVisible == true else { return }
        viewModel.rotationDegrees = receiver.rotationDegrees
        viewModel.isMirrored = receiver.isMirrored
        viewModel.render(pixelBuffer)
    }
}

@MainActor
private final class WebcamPreviewViewModel: ObservableObject {
    @Published var cgImage: CGImage?
    @Published var rotationDegrees: Int = 0
    @Published var isMirrored: Bool = false

    private let ciContext = CIContext(options: [.useSoftwareRenderer: false])

    func render(_ pixelBuffer: CVPixelBuffer) {
        var image = CIImage(cvPixelBuffer: pixelBuffer)
        let w = image.extent.width
        let h = image.extent.height
        guard w > 0, h > 0 else { return }

        if isMirrored {
            image = image.transformed(by: CGAffineTransform(scaleX: -1, y: 1).translatedBy(x: -w, y: 0))
        }
        switch rotationDegrees % 360 {
        case 90:
            image = image.oriented(.right)
        case 180:
            image = image.oriented(.down)
        case 270:
            image = image.oriented(.left)
        default:
            break
        }
        if let cg = ciContext.createCGImage(image, from: image.extent) {
            self.cgImage = cg
        }
    }
}

private struct WebcamPreviewView: View {
    @ObservedObject var receiver: WebcamReceiver
    @ObservedObject var model: WebcamPreviewViewModel

    var body: some View {
        VStack(spacing: 0) {
            ZStack {
                Color.black
                if let cg = model.cgImage {
                    Image(decorative: cg, scale: 1.0)
                        .resizable()
                        .aspectRatio(contentMode: .fit)
                } else {
                    VStack(spacing: 6) {
                        Image(systemName: "video.slash")
                            .font(.system(size: 32))
                            .foregroundColor(.secondary)
                        Text(receiver.statusText)
                            .font(.callout)
                            .foregroundColor(.secondary)
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)

            HStack(spacing: 10) {
                Text("\(receiver.videoSizeText) · \(receiver.fpsText)")
                    .font(.caption)
                    .foregroundColor(.secondary)
                if receiver.obsConnectedCount > 0 {
                    Text("· OBS connected (\(receiver.obsConnectedCount))")
                        .font(.caption)
                        .foregroundColor(.green)
                }
                Spacer()
                Button("Rotate 90°") { receiver.rotateClockwise() }
                    .controlSize(.small)
                Button(receiver.isMirrored ? "Unmirror" : "Mirror") { receiver.toggleMirror() }
                    .controlSize(.small)
                Button("Copy OBS URL") { receiver.copyObsStreamURL() }
                    .controlSize(.small)
                Button("Open OBS") { receiver.openOBS() }
                    .controlSize(.small)
            }
            .padding(8)
            .background(Color(NSColor.windowBackgroundColor))
        }
    }
}
