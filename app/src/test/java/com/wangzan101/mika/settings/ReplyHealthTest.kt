package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ReplyHealthTest {
    @Test fun oneProbeCompletionRecordsOneReply() = runBlocking {
        val reports = mutableListOf<String?>()
        val model = object : ChatModel {
            override val capabilities = Capabilities(true, false, 4096, false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>) =
                ModelReply(listOf(Part.Text("ok")), StopReason.EndTurn, null)
        }.trackReplies { reports += it }
        model.complete("", emptyList(), emptyList())
        assertEquals(listOf<String?>(null), reports)
    }

    @Test fun healthFollowsModelAndCredentialChangesClearAllModels() {
        val dir = Files.createTempDirectory("health").toFile()
        try {
            val ledger = ReplyLedger(dir.resolve("ledger"))
            ledger.record(nativeReplyId("p", "main"), null)
            ledger.record(nativeReplyId("p", "light"), "Rate limited")
            assertNull(ledger.records.value.getValue(nativeReplyId("p", "main")).failure)
            assertNull(ledger.records.value[nativeReplyId("p", "new")])
            ledger.clear("p")
            assertTrue(ledger.records.value.isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun statusCodesRequireAnHttpContext() {
        assertEquals("Model request failed", replyFailure(Exception("session 40120, request 429")))
        assertEquals("Authentication rejected", replyFailure(Exception("HTTP 403 Forbidden")))
        assertEquals("Rate limited", replyFailure(Exception("status: 429")))
    }

    @Test fun persistsLastReplyWithoutErrorBodiesAndResetsOnKeyChange() {
        val dir = Files.createTempDirectory("reply-health").toFile()
        try {
            val file = dir.resolve("ledger")
            val ledger = ReplyLedger(file)
            assertNull(ledger.records.value["p"])
            ledger.record("p", null)
            assertTrue(ReplyLedger(file).records.value.getValue("p").label().startsWith("Connected · replied"))
            ledger.record("p", replyFailure(ModelError.Auth(detail = "private detail")))
            assertEquals("Failed: Authentication rejected", ReplyLedger(file).records.value.getValue("p").label())
            assertFalse(file.readText().contains("private detail"))
            ledger.clear("p")
            assertNull(ReplyLedger(file).records.value["p"])
        } finally { dir.deleteRecursively() }
    }
}
