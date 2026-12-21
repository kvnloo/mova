import GRDB
import XCTest
@testable import MovaLocalAccessCore

final class SleepFreshnessTests: XCTestCase {
    private func latest(_ url: URL) throws -> JSONValue? {
        let request = MovaCLIQueryRequest(
            toolName: "data_freshness", arguments: [:],
            configuration: LocalAccessConfiguration(databasePath: url.path)
        )
        return try MovaCLIQuery.dispatch(request).objectValue?["latestSleepSession"]
    }

    func testLatestCompletedEndAcrossSelectedSourcesOnly() throws {
        let url = try TemporaryDatabase.seeded()
        XCTAssertEqual(try latest(url)?.objectValue?["ts"], .int(2000))
        let queue = try DatabaseQueue(path: url.path)
        try queue.write { db in
            try db.execute(sql: """
                INSERT INTO sleepSession(deviceId, startTs, endTs) VALUES
                    ('my-whoop-mova', 3000, 4000), ('other', 4500, 5000),
                    ('my-whoop', 6000, 5500), ('my-whoop', 7000, 'bad'),
                    ('my-whoop', 8000, 99999999999), ('my-whoop', 'bad', 9000)
                """)
        }
        let result = try XCTUnwrap(try latest(url)?.objectValue)
        XCTAssertEqual(result["ts"], .int(4000))
        XCTAssertNotNil(result["iso"])
        XCTAssertNotNil(result["ageSeconds"])
    }

    func testNoSleepDataDoesNotBreakFreshness() throws {
        let url = try TemporaryDatabase.seeded()
        let queue = try DatabaseQueue(path: url.path)
        for sql in ["DELETE FROM sleepSession", "DROP TABLE sleepSession", "CREATE TABLE sleepSession(id TEXT)"] {
            try queue.write { db in try db.execute(sql: sql) }
            XCTAssertEqual(try latest(url), .null)
        }
    }
}
