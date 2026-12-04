import XCTest
@testable import Ferry

extension FerryTests {
    func testLocalAIStatusCarriesItsCommandCatalogueAndMediaVersion() throws {
        func status(_ extra: String) throws -> LocalAIStatus {
            try IntegrationJSON.ai(Data(#"{"enabled":true,"timeline_id":"\#(CommandsFixture.agent)","timeline_name":"Agent","revision":"\#(CommandsFixture.work)","can_operate":true,"online":true\#(extra)}"#.utf8))
        }
        let listed = try status(#","media_version":1,"commands":[{"command":"status","description":"Show"},{"command":"/queue","description":"Q"}]"#)
        XCTAssertEqual(listed.commands, [AICommand(command: "/status", description: "Show"), AICommand(command: "/queue", description: "Q")])
        XCTAssertEqual(listed.mediaVersion, 1)
        XCTAssertNil(try status(#","commands":[]"#).mediaVersion, "Online alone does not allow file turns")
        XCTAssertThrowsError(try status(#","commands":[{"command":"status","description":""},{"command":"/status","description":""}]"#), "Duplicate")
        XCTAssertThrowsError(try status(#","commands":[{"command":"Status","description":""}]"#))
        XCTAssertThrowsError(try status(#","commands":[{"command":"status"}]"#), "A description is required")
        XCTAssertThrowsError(try status(#","media_version":2,"commands":[]"#))
        XCTAssertThrowsError(try status(#","media_version":"1","commands":[]"#))
    }

    func testCommandDetectionUsesOnlyTheAdvertisedPublicWireForms() throws {
        let full = try CommandsFixture.status(commands: ["status", "sessions", "name", "model", "thinking", "queue", "next", "pick", "view"])
        XCTAssertEqual(AgentCommands.catalogue(full).map(\.command), ["/status", "/sessions", "/name", "/model", "/thinking", "/queue", "/next"],
                       "Ticket verbs belong only to registered reply buttons")
        for text in ["/status", "/sessions", "/sessions active", "/sessions page 2", "/sessions 12", "/sessions abcdefgh-1234",
                     "/name My session", "/model gpt-4.1:mini/x", "/thinking high", "/queue", "/queue clear"] {
            XCTAssertTrue(AgentCommands.isCommand(full, text), text)
        }
        for text in ["status", "/Status", "/status now", "/status\n", "/sessions 0", "/sessions page 1000", "/name  double", "/name trailing ",
                     "/name " + String(repeating: "é", count: 41), "/model -bad", "/thinking extreme", "/queue clear now",
                     "/pick " + CommandsFixture.id(1), "/view " + CommandsFixture.id(1), "/unknown"] {
            XCTAssertFalse(AgentCommands.isCommand(full, text), text)
        }
        let legacy = try CommandsFixture.status(commands: ["status", "queue"])
        XCTAssertTrue(AgentCommands.isCommand(legacy, "/queue"))
        XCTAssertFalse(AgentCommands.isCommand(legacy, "/queue clear"), "Only the expanded catalogue (with /next) has it")
        XCTAssertFalse(AgentCommands.isCommand(nil, "/status"))
        XCTAssertEqual(AgentCommands.matches(full, draft: "/s").map(\.command), ["/status", "/sessions"])
        XCTAssertEqual(AgentCommands.matches(full, draft: "").count, 7)
        XCTAssertTrue(AgentCommands.matches(full, draft: "/status now").isEmpty, "Completion never replaces a sentence")
        XCTAssertTrue(AgentCommands.matches(full, draft: "/st\nx").isEmpty)
    }

}

private enum CommandsFixture {
    static let work = String(repeating: "b", count: 32)
    static let agent = String(repeating: "c", count: 32)
    static func id(_ n: Int) -> String { String(format: "%032x", n) }
    static func status(online: Bool = true, media: Bool = true, revision: String = CommandsFixture.work, timeline: String = CommandsFixture.agent,
                       commands: [String] = ["status", "queue", "next"]) throws -> LocalAIStatus {
        var object: [String: Any] = ["enabled": true, "timeline_id": timeline, "timeline_name": "Agent", "revision": revision,
                                     "can_operate": true, "online": online,
                                     "commands": commands.map { ["command": $0, "description": "Run \($0)"] }]
        if media { object["media_version"] = 1 }
        return try IntegrationJSON.ai(JSONSerialization.data(withJSONObject: object))
    }
}
