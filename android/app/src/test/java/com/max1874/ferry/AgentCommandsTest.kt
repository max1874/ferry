package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test

class AgentCommandsTest {
    @Test fun aiStatusCarriesItsCommandCatalogueAndMediaVersion() {
        val status = IntegrationJson.ai("""{"enabled":true,"timeline_id":"${"a".repeat(32)}","timeline_name":"Agent","revision":"${"b".repeat(32)}",
            "can_operate":true,"online":true,"media_version":1,"commands":[{"command":"status","description":"Show"},{"command":"/queue","description":"Q"}]}""".toByteArray())
        assertEquals(listOf("/status", "/queue"), status.commands.map { it.command })
        assertEquals(1, status.mediaVersion)
        assertThrows(FerryProtocolException::class.java) {
            IntegrationJson.ai("""{"enabled":true,"timeline_id":"${"a".repeat(32)}","timeline_name":"Agent","revision":"r","can_operate":true,"online":true,
                "commands":[{"command":"status","description":""},{"command":"/status","description":""}]}""".toByteArray())
        }
        assertTrue(AgentCommands.isCommand(status, "/status"))
        assertTrue(!AgentCommands.isCommand(status, "/status now"))
        assertTrue(!AgentCommands.isCommand(status, "/queue clear")) // Only the expanded catalogue (with /next) has it.
        assertTrue(!AgentCommands.isCommand(status, "/pick abc"))
    }
}
