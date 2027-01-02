import Observation
import XCTest

/// SwiftUI now and then draws a view again within the call that tells it a value the view reads is changing, and tells
/// the view nothing after it: what the view reads there is what it goes on showing.
final class ObservedValueTests: XCTestCase {
    @MainActor
    func testAViewDrawnAsItHearsOfAChangeReadsTheNewValue() {
        let destination = ObservedValue("Home")
        nonisolated(unsafe) var drawn: String?
        withObservationTracking {
            _ = destination.value
        } onChange: {
            MainActor.assumeIsolated { drawn = destination.value }
        }
        destination.value = "Settings"
        XCTAssertEqual(drawn, "Settings")
    }
}
