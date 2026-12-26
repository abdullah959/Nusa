package com.wangzan101.mika.smart.engine

import com.wangzan101.mika.smart.diag.AcpNotification
import com.wangzan101.mika.smart.diag.AcpResultParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class EngineTurnTest {
    @Test fun onlySilentBuildFailuresCanSwitchBrains() {
        assertTrue(canFallback(EngineMode.Code, false, 0))
        assertFalse(canFallback(EngineMode.Plan, false, 0))
        assertFalse(canFallback(EngineMode.Code, true, 0))
        assertFalse(canFallback(EngineMode.Code, false, 1))
        assertEquals(600_000L, PROMPT_TIMEOUT_MS)
    }

    @Test fun codingRequestsStayInWorkspace() {
        for (text in listOf("Fix scroll lag", "Implement tap to refresh", "Add my feed to the page", "call 3 tools")) {
            assertFalse(text, PhoneTaskHint.isPhoneTask(text))
        }
        assertTrue(PhoneTaskHint.isPhoneTask("Please tap Settings"))
        assertTrue(PhoneTaskHint.isPhoneTask("scroll down"))
    }

    @Test fun switchingModelsKeepsSessionAndUsesNewEffortsWithoutAnExtraPrompt() = runBlocking {
        val initial = AcpResultParser.parseSession(Json.parseToJsonElement(
            """{"sessionId":"s","configOptions":[{"id":"model","currentValue":"a","options":[{"name":"group","options":[{"value":"b"}]}]}]}"""))
        val switched = initial.selectOption("model", "b") { method, params ->
            assertEquals("session/set_config_option", method)
            assertEquals("s", params.jsonObject.getValue("sessionId").jsonPrimitive.content)
            assertEquals("b", params.jsonObject.getValue("value").jsonPrimitive.content)
            Json.parseToJsonElement("""{"configOptions":[{"id":"model","currentValue":"b"},{"id":"effort","options":[{"value":"low"},{"value":"max"}]}]}""")
        }
        assertEquals("s", switched.sessionId)
        assertEquals(listOf("low", "max"), switched.option("effort")!!.options.map { it.first })
        assertSame(switched, switched.selectOption("model", "b") { _, _ -> error("unnecessary RPC") })
    }

    @Test fun switchingRejectsUnconfirmedModel() = runBlocking {
        val summary = AcpResultParser.parseSession(Json.parseToJsonElement(
            """{"sessionId":"s","configOptions":[{"id":"model","currentValue":"a","options":[{"value":"b"}]}]}"""))
        val error = runCatching { summary.selectOption("model", "b") { _, _ -> Json.parseToJsonElement("{}") } }.exceptionOrNull()
        assertTrue(error is EngineSelectionError)
    }

    @Test fun finalChunkFinishesBeforeReturn() = runBlocking {
        val seen = mutableListOf<String>()
        streamTurn({ emit ->
            emit(AcpNotification("tool", null))
            delay(5)
            emit(AcpNotification("reply", null))
        }) { delay(15); seen += it.method }
        assertEquals(listOf("tool", "reply"), seen)
    }

    @Test fun toolOnlyAndCancelledAreNotSuccessfulReplies() {
        assertNotNull(turnFailure("end_turn", false))
        assertNotNull(turnFailure("cancelled", true))
        assertNotNull(turnFailure(null, true))
        assertNull(turnFailure("end_turn", true))
    }

    @Test fun toolCallsStayInWorkspace() {
        assertFalse(PhoneTaskHint.isPhoneTask("Please call the read tool"))
        assertFalse(PhoneTaskHint.isPhoneTask("tool call to list files"))
        assertTrue(PhoneTaskHint.isPhoneTask("call +123456789"))
    }

    @Test fun skillReplacementRemovesStaleFilesAndRejectsTraversal() {
        val home = Files.createTempDirectory("engine-test").toFile()
        try {
            syncSkills(home, mapOf("one/SKILL.md" to "first".toByteArray()))
            syncSkills(home, mapOf("two/SKILL.md" to "second".toByteArray(), "two/scripts/run" to byteArrayOf(2)))
            assertFalse(home.resolve("skills/one").exists())
            assertEquals("second", home.resolve("skills/two/SKILL.md").readText())
            assertTrue(runCatching { syncSkills(home, mapOf("../bad/SKILL.md" to "bad".toByteArray())) }.isFailure)
            assertFalse(home.resolve("bad").exists())
            assertArrayEquals(byteArrayOf(2), home.resolve("skills/two/scripts/run").readBytes())
            assertTrue(runCatching { syncSkills(home, mapOf("two/../../bad" to byteArrayOf())) }.exceptionOrNull() is EngineUnavailable)
        } finally { home.deleteRecursively() }
    }
}
