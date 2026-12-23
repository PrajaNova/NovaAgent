import NovaCore
import XCTest

@testable import NovaAgentMac

final class MemoryContextTests: XCTestCase {
    private let dog = MemoryRecord(key: "pet", text: "User's dog is called Biscuit", updatedAt: 1)
    private let cello = MemoryRecord(key: "instrument", text: "User plays the cello", updatedAt: 2)

    func testAllFactsWhenTheyFit() {
        let facts = MacMemoryContext.facts(records: [dog, cello], maxChars: 500)
        XCTAssertEqual(facts, "- User plays the cello\n- User's dog is called Biscuit")
    }

    /// No question picks the facts, so every turn gets the same system prompt.
    func testFactsThatDontFitAreTheNewest() {
        XCTAssertEqual(MacMemoryContext.facts(records: [dog, cello], maxChars: 40), "- User plays the cello")
        let allergy = MemoryRecord(key: "allergy", text: "User is allergic to peanuts", updatedAt: 0)
        XCTAssertEqual(
            MacMemoryContext.facts(records: [dog, cello, allergy], maxChars: 40),
            "- User is allergic to peanuts"
        )
    }
}
