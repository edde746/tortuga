import XCTest

/// What the shader tests share (`PlayerTests`, Pointer and tvOS): whether a preset changed the picture of the test
/// addon's small movie (tortuga-small, h264-small.mkv: 640x360, so every screen and window enlarges it enough for the
/// presets that only run on an enlarged picture), paused at Letterbox.
extension TortugaUITestCase {
    /// The screen with the shaders off, to compare with (`requireShaded`), once it has settled.
    func unshadedScreen() -> ScreenPixels? {
        screenSettles()
        guard let pixels = ScreenPixels() else {
            fail("no screenshot of the picture without shaders")
            return nil
        }
        return pixels
    }

    /// Waits for the picture to differ from `off` (`unshadedScreen`) with the shader preset `name` picked, and with Off
    /// picked to look like it again: the option's value alone doesn't tell whether the shaders run.
    func requireShaded(_ name: String, from off: ScreenPixels) {
        screenSettles()
        let bars = barsOfThePicture
        var changed = 1.0
        let expected = waitUntil(10) {
            changed = ScreenPixels()?.changedShare(in: bars, from: off, tolerance: 6) ?? 1
            return name == "Off" ? changed < 0.002 : changed > 0.01
        }
        let share = String(format: "%.2f %%", changed * 100)
        let note = XCTAttachment(string: "\(name): \(share) of the bars at \(bars) differ from Off")
        note.name = "shaders: \(name) against Off"
        note.lifetime = .keepAlways
        add(note)
        if !expected {
            fail(name == "Off" ? "back to Off, \(share) of the paused picture's bars differ from before" : "\(name) changed only \(share) of the paused picture's bars")
        }
    }

    /// The left third of the picture's colour bars and their names: all edges, the same in every frame, and clear of the
    /// controls over it.
    private var barsOfThePicture: CGRect {
        let video = element("player.video").frame
        let width = min(video.width, video.height * 16 / 9)
        let height = width * 9 / 16
        return CGRect(
            x: video.midX - width / 2 + width * 0.04, y: video.midY - height / 2 + height * 0.24,
            width: width * 0.32, height: height * 0.37
        )
    }
}
