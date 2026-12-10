// SPDX-License-Identifier: Apache-2.0
import Foundation

#if !SKIP_BRIDGE
/// Launches the full-screen CameraX + ML Kit barcode scanner on Android.
///
/// On iOS use ``BarcodeScannerView`` instead. Typical cross-platform usage:
///
/// ```swift
/// #if os(Android)
/// Color.clear.onAppear {
///     AndroidBarcodeScanner.scan(formatMask: AndroidBarcodeScanner.formatCode128) { code in /* … */ }
/// }
/// #else
/// BarcodeScannerView(formats: [.code128]) { code in /* … */ }
/// #endif
/// ```
public struct AndroidBarcodeScanner {

    /// ML Kit `Barcode.FORMAT_*` bitmask constants for ``scan(formatMask:completion:)``.
    public static let formatAll: Int = 0
    public static let formatCode128: Int = 1
    public static let formatCode39: Int = 2
    public static let formatCode93: Int = 4
    public static let formatDataMatrix: Int = 16
    public static let formatEAN13: Int = 32
    public static let formatEAN8: Int = 64
    public static let formatITF: Int = 128
    public static let formatQR: Int = 256
    public static let formatUPCE: Int = 1024
    public static let formatPDF417: Int = 2048
    public static let formatAztec: Int = 4096

    /// Launches the scanner accepting all ML Kit formats. `completion` is called once
    /// with the scanned value, or `nil` if the user cancelled or scanning failed.
    public static func scan(completion: @escaping @Sendable (String?) -> Void) {
        scan(formatMask: formatAll, completion: completion)
    }

    /// Launches the scanner restricted to the given ML Kit `Barcode.FORMAT_*` bitmask
    /// (pass `0` / ``formatAll`` for all formats). `completion` is called once with the
    /// consensus-confirmed value, or `nil` if the user cancelled or scanning failed.
    public static func scan(formatMask: Int, completion: @escaping @Sendable (String?) -> Void) {
        #if SKIP
        let ctx = ProcessInfo.processInfo.androidContext
        skip.barcode.ScanHostActivity.clearResult()
        skip.barcode.ScanHostActivity.launch(ctx, formatMask)

        Task.detached {
            // Poll the static result slot for up to ~60s.
            for _ in 0..<600 {
                if skip.barcode.ScanHostActivity.hasResult() {
                    let resultCode = skip.barcode.ScanHostActivity.getResultCode()
                    let barcode = skip.barcode.ScanHostActivity.getBarcode()
                    skip.barcode.ScanHostActivity.clearResult()
                    completion(resultCode == android.app.Activity.RESULT_OK ? barcode : nil)
                    return
                }
                try? await Task.sleep(nanoseconds: 100_000_000)
            }
            completion(nil)
        }
        #else
        completion(nil)
        #endif
    }
}
#endif
