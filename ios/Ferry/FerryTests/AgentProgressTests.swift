import XCTest
@testable import Ferry

extension FerryTests {
    private func progress(_ json: String) throws -> AgentProgressView { try AgentProgressView.decode(Data(json.utf8)) }

    func testAgentProgressDecodesTurnsAndBlocksAsStrictlyAsTheWeb() throws {
        let epoch = String(repeating: "e", count: 32), source = String(repeating: "a", count: 32), reply = String(repeating: "b", count: 32)
        let view = try progress(#"""
        {"epoch":"\#(epoch)","revision":7,"turns":[
          {"source":"\#(source)","state":"working","sequence":3,"blocks":[
            {"type":"thinking","text":"Reading"},
            {"type":"tool","name":"bash","input":"ls  -la\n /tmp","status":"running"},
            {"type":"tool","name":"read","input":"a.txt","output":"","status":"done"},
            {"type":"text","text":"Here"}]},
          {"source":"\#(reply)","state":"completed","message_id":"\#(reply)","sequence":9,"blocks":[]}]}
        """#)
        XCTAssertEqual(view.epoch, epoch)
        XCTAssertEqual(view.revision, 7)
        XCTAssertEqual(view.turns.count, 2)
        XCTAssertTrue(view.turns[0].working)
        XCTAssertNil(view.turns[0].messageID)
        XCTAssertEqual(view.turns[0].blocks, [.thinking("Reading"), .tool(name: "bash", input: "ls  -la\n /tmp", output: nil, status: .running),
                                              .tool(name: "read", input: "a.txt", output: "", status: .done), .text("Here")])
        XCTAssertEqual(view.turns[1].messageID, reply)
        XCTAssertEqual(AgentActivity.line("ls  -la\n /tmp"), "ls -la /tmp")

        let malformed = [
            #"{"epoch":"short","revision":1,"turns":[]}"#,
            #"{"epoch":"\#(epoch)","revision":-1,"turns":[]}"#,
            #"{"epoch":"\#(epoch)","revision":true,"turns":[]}"#,
            #"{"epoch":"\#(epoch)","revision":1.5,"turns":[]}"#,
            #"{"epoch":"\#(epoch)","revision":1,"turns":[{"source":"\#(source)","state":"working","message_id":"\#(reply)","sequence":1,"blocks":[]}]}"#,
            #"{"epoch":"\#(epoch)","revision":1,"turns":[{"source":"\#(source)","state":"completed","sequence":1,"blocks":[]}]}"#,
            #"{"epoch":"\#(epoch)","revision":1,"turns":[{"source":"\#(source)","state":"queued","sequence":1,"blocks":[]}]}"#,
            #"{"epoch":"\#(epoch)","revision":1,"turns":[{"source":"\#(source)","state":"working","sequence":1,"blocks":[{"type":"tool","name":"","input":"","status":"done"}]}]}"#,
            #"{"epoch":"\#(epoch)","revision":1,"turns":[{"source":"\#(source)","state":"working","sequence":1,"blocks":[{"type":"tool","name":"x","input":"","status":"waiting"}]}]}"#,
            #"{"epoch":"\#(epoch)","revision":1,"turns":[{"source":"\#(source)","state":"working","sequence":1,"blocks":[{"type":"image"}]}]}"#,
        ]
        for json in malformed { XCTAssertThrowsError(try progress(json), json) }
    }

    func testCompletedActivityKeepsTheWorkBeforeTheReplyWithTheWebsLabels() {
        XCTAssertNil(AgentActivity.summary([]))
        XCTAssertNil(AgentActivity.summary([.text("Final")]), "The reply already shows the final text")
        XCTAssertEqual(AgentActivity.summary([.thinking("x"), .text("Final")])?.label, "Activity · Thinking")
        XCTAssertEqual(AgentActivity.summary([.thinking("x"), .text("Final")])?.blocks, [.thinking("x")])
        XCTAssertEqual(AgentActivity.summary([.text("note"), .tool(name: "a", input: "", output: nil, status: .done), .text("Final")])?.label,
                       "Activity · 1 tool")
        let two = AgentActivity.summary([.tool(name: "a", input: "", output: nil, status: .done), .tool(name: "b", input: "", output: "o", status: .error)])
        XCTAssertEqual(two?.label, "Activity · 2 tools")
        XCTAssertEqual(AgentActivity.summary([.text("note"), .text("Final")])?.label, "Activity · Notes")
        XCTAssertEqual(AgentActivity.statusLabel(.error), "Failed")
    }

    func testProgressReplacesWorkingTurnsAndBoundsKeptActivity() throws {
        let model = makeModel(client: FerryClient())
        let epoch = String(repeating: "e", count: 32)
        func hex(_ n: Int) -> String { String(format: "%032x", n) }
        func view(_ turns: String) throws -> AgentProgressView { try progress(#"{"epoch":"\#(epoch)","revision":1,"turns":[\#(turns)]}"#) }

        model.applyAgentProgress(try view(#"{"source":"\#(hex(1))","state":"working","sequence":1,"blocks":[{"type":"thinking","text":"t"}]}"#))
        XCTAssertEqual(model.agent.progress.map(\.source), [hex(1)])
        // Completion: the Working bubble goes and the work stays under the reply.
        model.applyAgentProgress(try view(#"{"source":"\#(hex(1))","state":"completed","message_id":"\#(hex(2))","sequence":2,"blocks":[{"type":"thinking","text":"t"},{"type":"text","text":"Done"}]}"#))
        XCTAssertTrue(model.agent.progress.isEmpty)
        XCTAssertEqual(model.agent.activity[hex(2)]?.blocks, [.thinking("t")])

        for n in 0..<(AgentActivity.keep + 3) {
            model.applyAgentProgress(try view(#"{"source":"\#(hex(100 + n))","state":"completed","message_id":"\#(hex(200 + n))","sequence":1,"blocks":[{"type":"thinking","text":"t"}]}"#))
        }
        XCTAssertEqual(model.agent.activityOrder.count, AgentActivity.keep)
        XCTAssertNil(model.agent.activity[hex(2)], "The oldest kept activity goes first")
        XCTAssertNotNil(model.agent.activity[hex(200 + AgentActivity.keep + 2)])
    }
}
