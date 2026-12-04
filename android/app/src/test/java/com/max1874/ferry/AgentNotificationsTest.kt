package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentNotificationsTest {
    private val origin = "http://10.0.0.2:42817"
    private val timeline = "0123456789abcdef0123456789abcdef"
    private val receipt = "fedcba9876543210fedcba9876543210"
    private val wait = AgentWait(origin, timeline, "Agent", receipt, 0)

    private class State {
        var token: String? = "original"
        var foreground = false
        var allowed = true
        var hidden = false
        var now = 0L
        var prefs = NotificationPrefs(showPreview = true)
        val posted = mutableListOf<FerryAlert>()
        val environment = WaitEnvironment(clock = { now }, sleep = { error("Unexpected next round") },
            session = { token }, foreground = { foreground }, allowed = { allowed }, prefs = { prefs }, hidePreview = { hidden },
            post = { credential, alerts -> assertEquals("original", credential); posted += alerts })
    }

    private fun reply() = FerryMessage.Text("%032x".format(1), 1, "Agent", DeviceKind.MAC,
        "2026-08-30T10:00:00Z", "Private result", agent = true)

    @Test fun lateAgentReplyRechecksLockBeforeDelivery() = runTest {
        val response = CompletableDeferred<MessagesPage>()
        val entered = CompletableDeferred<Unit>()
        val service = object : FerryService by FerryClient(NoContent) {
            override suspend fun arrivals(endpoint: ServerEndpoint, token: String, after: Long, limit: Int): MessagesPage {
                entered.complete(Unit); return response.await()
            }
        }
        val state = State()
        val pass = async { followAgentTurn(service, MemoryNotificationStore(), wait, state.environment) }
        runCurrent(); assertTrue(entered.isCompleted)
        state.hidden = true
        response.complete(MessagesPage(listOf(reply()), 1))
        assertEquals(WaitEnd.Replied, pass.await())
        assertEquals(listOf(FerryAlert(timeline, true, "The Agent replied")), state.posted)
    }

    @Test fun lateAgentReplyCannotFollowAReplacementCredential() = runTest {
        val response = CompletableDeferred<MessagesPage>()
        val entered = CompletableDeferred<Unit>()
        val service = object : FerryService by FerryClient(NoContent) {
            override suspend fun arrivals(endpoint: ServerEndpoint, token: String, after: Long, limit: Int): MessagesPage {
                assertEquals("original", token); entered.complete(Unit); return response.await()
            }
            override suspend fun interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String): AiReceipt =
                error("The replaced session must not read a receipt")
        }
        val state = State()
        val store = MemoryNotificationStore()
        val pass = async { followAgentTurn(service, store, wait, state.environment) }
        runCurrent(); assertTrue(entered.isCompleted)
        state.token = "replacement"
        response.complete(MessagesPage(listOf(reply()), 1))
        assertEquals(WaitEnd.Stopped, pass.await())
        assertTrue(state.posted.isEmpty())
        assertEquals(0L, store.cursor(origin, timeline))
    }

    @Test fun lateFailedReceiptCannotPostAfterWaitIsInvalidated() = runTest {
        for (change in listOf<(State) -> Unit>(
            { it.token = null }, { it.foreground = true }, { it.allowed = false },
            { it.prefs = it.prefs.copy(agentReplies = false) }, { it.now = AGENT_WAIT_LIMIT_MS }
        )) {
            val response = CompletableDeferred<AiReceipt>()
            val entered = CompletableDeferred<Unit>()
            var arrivalCalls = 0
            val service = object : FerryService by FerryClient(NoContent) {
                override suspend fun arrivals(endpoint: ServerEndpoint, token: String, after: Long, limit: Int): MessagesPage {
                    arrivalCalls++; return MessagesPage(emptyList(), 0)
                }
                override suspend fun interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String): AiReceipt {
                    entered.complete(Unit); return response.await()
                }
            }
            val state = State()
            val pass = async { followAgentTurn(service, MemoryNotificationStore(), wait, state.environment) }
            runCurrent(); assertTrue(entered.isCompleted)
            change(state)
            response.complete(AiReceipt(receipt, "failed"))
            assertEquals(WaitEnd.Stopped, pass.await())
            assertTrue(state.posted.isEmpty())
            assertEquals("No second feed request after invalidation", 1, arrivalCalls)
        }
    }

    private object NoContent : ContentStore {
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", "application/octet-stream", 0)
        override fun open(uri: String) = ByteArrayInputStream(ByteArray(0))
        override fun create(uri: String) = ByteArrayOutputStream()
        override fun delete(uri: String) = true
    }
}
