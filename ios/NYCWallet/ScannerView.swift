import AVFoundation
import SwiftUI

struct ScannerView: View {
    let onCode: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var problem: String?

    var body: some View {
        NavigationStack {
            ZStack {
                if let problem {
                    Text(problem).multilineTextAlignment(.center).padding()
                } else {
                    Camera(onCode: onCode, onProblem: { problem = $0 }).ignoresSafeArea(edges: .bottom)
                }
            }
            .navigationTitle("Scan a code")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Cancel") { dismiss() } }
        }
    }
}

private struct Camera: UIViewControllerRepresentable {
    let onCode: (String) -> Void
    let onProblem: (String) -> Void

    func makeUIViewController(context: Context) -> CameraController {
        CameraController(onCode: onCode, onProblem: onProblem)
    }

    func updateUIViewController(_ controller: CameraController, context: Context) {}
}

private final class CameraController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    private let onCode: (String) -> Void
    private let onProblem: (String) -> Void
    private let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "camera")
    private lazy var preview = AVCaptureVideoPreviewLayer(session: session)
    private var isDone = false

    init(onCode: @escaping (String) -> Void, onProblem: @escaping (String) -> Void) {
        self.onCode = onCode
        self.onProblem = onProblem
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        preview.videoGravity = .resizeAspectFill
        view.layer.addSublayer(preview)
        Task { @MainActor in
            guard await AVCaptureDevice.requestAccess(for: .video) else {
                return onProblem("The camera is off for this app. Turn it on in Settings, or paste the address instead.")
            }
            start()
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        isDone = true
        queue.async { [session] in session.stopRunning() }
    }

    private func start() {
        guard !isDone else { return }
        let output = AVCaptureMetadataOutput()
        guard let camera = AVCaptureDevice.default(for: .video), let input = try? AVCaptureDeviceInput(device: camera),
              session.canAddInput(input), session.canAddOutput(output) else {
            return onProblem("This device has no camera the app can use. Paste the address instead.")
        }
        session.addInput(input)
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]
        queue.async { [session] in session.startRunning() }
    }

    nonisolated func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject],
                                    from connection: AVCaptureConnection) {
        guard let text = (objects.first as? AVMetadataMachineReadableCodeObject)?.stringValue else { return }
        // Delivered on the main queue, as asked for above.
        MainActor.assumeIsolated {
            guard !isDone else { return }
            isDone = true
            onCode(text)
        }
    }
}
