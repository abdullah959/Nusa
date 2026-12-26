package com.wangzan101.mika.smart.diag

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.BufferedReader
import java.io.EOFException
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AcpDiagnosticTest {
    @get:Rule val timeoutRule: Timeout = Timeout.seconds(30)

    private class Pipes {
        val clientOut = PipedOutputStream()
        val serverIn = PipedInputStream(clientOut, 1 shl 16)
        val serverOut = PipedOutputStream()
        val clientIn = PipedInputStream(serverOut, 1 shl 16)
        private val serverReader = BufferedReader(InputStreamReader(serverIn, Charsets.UTF_8))
        private val incoming = LinkedBlockingQueue<Any>()

        init {
            // One long-lived daemon reader: PipedInputStream marks the pipe broken if the reading thread exits.
            Thread({
                try {
                    while (true) {
                        val line = serverReader.readLine()
                        if (line == null) {
                            incoming.put(EOFException("client closed its stdout before replying"))
                            break
                        }
                        incoming.put(line)
                    }
                } catch (t: Throwable) {
                    runCatching { incoming.put(t) }
                }
            }, "acp-test-read").apply { isDaemon = true; start() }
        }

        /** Bounded read: a silent client fails the test in [timeoutMs] instead of hanging the worker forever. */
        fun readRequest(timeoutMs: Long = 3_000): JsonObject {
            val item = incoming.poll(timeoutMs, TimeUnit.MILLISECONDS)
                ?: throw AssertionError("Timed out after $timeoutMs ms waiting for a line from the ACP client")
            if (item is Throwable) throw AssertionError("Reading from ACP client failed: $item")
            return Json.parseToJsonElement(item as String).jsonObject
        }

        @Synchronized
        fun write(text: String) {
            serverOut.write(text.toByteArray(Charsets.UTF_8))
            serverOut.flush()
        }

        @Synchronized
        fun writeSplit(text: String, chunk: Int) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            var i = 0
            while (i < bytes.size) {
                val n = minOf(chunk, bytes.size - i)
                serverOut.write(bytes, i, n)
                serverOut.flush()
                i += n
            }
        }

        @Synchronized
        fun closeServerOut() {
            runCatching { serverOut.close() }
        }
    }

    @Test fun ndjsonDecoderHandlesSplitChunksCrlfAndOversize() {
        val lines = mutableListOf<String>()
        val oversize = mutableListOf<Int>()
        val decoder = NdjsonLineDecoder(maxLineBytes = 16, onLine = { lines += it }, onOversize = { oversize += it })
        val text = "{\"a\":\"héllo\"}\r\n\nsecond-line\n"
        val bytes = text.toByteArray(Charsets.UTF_8)
        // Split inside the UTF-8 multi-byte character and at awkward boundaries.
        decoder.feed(bytes.sliceArray(0..4))
        decoder.feed(bytes.sliceArray(5..bytes.size - 1))
        decoder.feed("12345678901234567890\nthird\n".toByteArray())
        decoder.finish()
        assertEquals(listOf("{\"a\":\"héllo\"}", "second-line", "third"), lines)
        assertEquals(1, oversize.size)
        assertTrue(oversize.single() >= 20)
    }

    @Test fun clientCorrelatesSplitResponseAcrossMalformedLineAndNotifications() = runBlocking {
        val p = Pipes()
        val client = AcpDiagnosticClient(p.clientIn, p.clientOut)
        try {
            val pending = async(Dispatchers.Default) {
                client.request("session/new", buildJsonObject { put("cwd", "/workspace") }, 3_000)
            }
            val req = p.readRequest()
            assertEquals("2.0", req["jsonrpc"]?.jsonPrimitive?.contentOrNull)
            assertEquals("session/new", req["method"]?.jsonPrimitive?.contentOrNull)
            val id = req["id"]!!.jsonPrimitive.longOrNull!!
            // Malformed stdout line must be recorded but not kill the connection.
            p.write("this-is-not-json\n")
            p.write("{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"s1\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Hel\"}}}}\n")
            val result = """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"s1","configOptions":[{"id":"model","name":"Model","type":"select","currentValue":"opencode/big-pickle","options":[{"value":"opencode/big-pickle","name":"Big Pickle"},{"value":"opencode/iceman-free","name":"Iceman"}]},{"id":"mode","name":"Mode","currentValue":"build","options":[{"value":"plan","name":"Plan"},{"value":"build","name":"Build"}]}]}}""" + "\n"
            p.writeSplit(result, 11)
            val res = withTimeout(2_000) { pending.await() }
            val summary = AcpResultParser.parseSession(res)
            assertEquals("s1", summary.sessionId)
            assertEquals("opencode/big-pickle", summary.option("model")?.currentValue)
            assertEquals(listOf("opencode/big-pickle", "opencode/iceman-free"), summary.option("model")?.options?.map { it.first })
            assertEquals("build", summary.option("mode")?.currentValue)
            assertEquals(1, client.malformedLines)
            assertEquals("this-is-not-json", client.lastMalformedLine)
            assertEquals(1, client.notifications.size)
            assertEquals("agent_message_chunk", AcpResultParser.updateType(client.notifications[0].params))
            assertEquals("Hel", AcpResultParser.updateText(client.notifications[0].params))
        } finally {
            client.close()
            p.closeServerOut()
        }
    }

    @Test fun updateTextCountsOnlyAgentMessageChunks() {
        fun params(kind: String) = kotlinx.serialization.json.Json.parseToJsonElement(
            "{\"sessionId\":\"s1\",\"update\":{\"sessionUpdate\":\"$kind\",\"content\":{\"type\":\"text\",\"text\":\"NUSA_OPENCODE_OK\"}}}",
        )
        assertEquals("NUSA_OPENCODE_OK", AcpResultParser.updateText(params("agent_message_chunk")))
        // Prompt echo and reasoning must never count as the model's real reply.
        assertEquals("", AcpResultParser.updateText(params("user_message_chunk")))
        assertEquals("", AcpResultParser.updateText(params("agent_thought_chunk")))
    }

    @Test fun processExitMidHandshakeFailsPendingRequestWithExitAndStderr() = runBlocking {
        supervisorScope {
            val p = Pipes()
            val client = AcpDiagnosticClient(p.clientIn, p.clientOut, exitCode = { 137 }, stderrTail = { "fatal stderr tail" })
            try {
                val pending = async(Dispatchers.Default) { client.request("initialize", null, 5_000) }
                p.readRequest()
                p.closeServerOut() // simulate stdout EOF/process death mid-handshake
                try {
                    withTimeout(2_000) { pending.await() }
                    fail("pending request should fail on stdout EOF")
                } catch (e: AcpProcessClosedException) {
                    assertTrue(e.message!!, e.message!!.contains("closed its stdout"))
                    assertTrue(e.message!!, e.message!!.contains("exit code 137"))
                    assertTrue(e.message!!, e.message!!.contains("fatal stderr tail"))
                }
                assertTrue(client.closed)
            } finally {
                client.close()
            }
        }
    }

    @Test fun requestTimeoutReportsMethodAndLateResponseDoesNotCrash() = runBlocking {
        supervisorScope {
            val p = Pipes()
            val client = AcpDiagnosticClient(p.clientIn, p.clientOut)
            try {
                val pending = async(Dispatchers.Default) { client.request("initialize", null, 80) }
                val req = p.readRequest()
                val id = req["id"]!!.jsonPrimitive.longOrNull!!
                try {
                    pending.await()
                    fail("timeout expected")
                } catch (e: AcpTimeoutException) {
                    assertEquals("initialize", e.method)
                    assertEquals(80L, e.timeoutMs)
                }
                // Late response for the timed-out id must be ignored; a new request still works.
                p.write("{\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{}}\n")
                val next = async(Dispatchers.Default) { client.request("ping", null, 1_000) }
                val req2 = p.readRequest()
                val id2 = req2["id"]!!.jsonPrimitive.longOrNull!!
                p.write("{\"jsonrpc\":\"2.0\",\"id\":$id2,\"result\":{\"ok\":true}}\n")
                val res = withTimeout(1_000) { next.await() }.jsonObject
                assertTrue(res["ok"]!!.jsonPrimitive.booleanOrNull == true)
            } finally {
                client.close()
                p.closeServerOut()
            }
        }
    }

    @Test fun remoteErrorCarriesCodeMessageAndData() = runBlocking {
        supervisorScope {
            val p = Pipes()
            val client = AcpDiagnosticClient(p.clientIn, p.clientOut)
            try {
                val pending = async(Dispatchers.Default) { client.request("session/prompt", null, 2_000) }
                val req = p.readRequest()
                val id = req["id"]!!.jsonPrimitive.longOrNull!!
                p.write("{\"jsonrpc\":\"2.0\",\"id\":$id,\"error\":{\"code\":-32000,\"message\":\"login required\",\"data\":{\"reason\":\"auth\"}}}\n")
                try {
                    pending.await()
                    fail("remote error expected")
                } catch (e: AcpRemoteError) {
                    assertEquals("session/prompt", e.method)
                    assertEquals(-32000, e.code)
                    assertEquals("login required", e.rpcMessage)
                    assertTrue(e.dataJson!!.contains("\"reason\":\"auth\""))
                    assertTrue(e.message!!.contains("login required"))
                }
            } finally {
                client.close()
                p.closeServerOut()
            }
        }
    }

    @Test fun agentPermissionRequestGetsCancelledAndUnexpectedRequestGetsError() = runBlocking {
        val p = Pipes()
        val client = AcpDiagnosticClient(p.clientIn, p.clientOut)
        try {
            p.write("{\"jsonrpc\":\"2.0\",\"id\":\"perm-1\",\"method\":\"session/request_permission\",\"params\":{\"sessionId\":\"s1\"}}\n")
            val permReply = p.readRequest()
            val outcome = permReply["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"]!!.jsonPrimitive.contentOrNull
            assertEquals("cancelled", outcome)
            assertEquals(1, client.permissionRequests)

            p.write("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"fs/read_text_file\",\"params\":{}}\n")
            val errReply = p.readRequest()
            assertEquals(-32601, errReply["error"]!!.jsonObject["code"]!!.jsonPrimitive.intOrNull)
            assertEquals(1, client.unsupportedRequests)
        } finally {
            client.close()
            p.closeServerOut()
        }
    }

    @Test fun permissionNeverGrantsPersistentAccess() {
        val p = Pipes()
        val client = AcpDiagnosticClient(p.clientIn, p.clientOut, permissionDecider = { true })
        try {
            p.write("""{"jsonrpc":"2.0","id":1,"method":"session/request_permission","params":{"options":[{"kind":"allow_always","optionId":"always"},{"kind":"allow_once","optionId":"once"}]}}""" + "\n")
            val outcome = p.readRequest()["result"]!!.jsonObject["outcome"]!!.jsonObject
            assertEquals("once", outcome["optionId"]!!.jsonPrimitive.content)
        } finally {
            client.close()
            p.closeServerOut()
        }
    }

    @Test fun parseModesAndConfigOptionsTolerateMissingFields() {
        val result = Json.parseToJsonElement(
            """{"sessionId":"s2","modes":{"currentModeId":"code","availableModes":[{"id":"plan","name":"Plan"},{"id":"code","name":"Code"}]},"configOptions":[{"id":"model","options":[{"value":"opencode/big-pickle"}]}]}""",
        )
        val session = AcpResultParser.parseSession(result)
        assertEquals("s2", session.sessionId)
        assertNull(session.option("model")?.currentValue) // currentValue absent, options still parsed
        assertEquals("big-pickle", session.option("model")?.options?.single()?.second?.substringAfter("/"))
        val modes = AcpResultParser.parseModes(result)!!
        assertEquals("code", modes.first)
        assertEquals(listOf("plan" to "Plan", "code" to "Code"), modes.second)
        assertNull(AcpResultParser.parseModes(Json.parseToJsonElement("{}")))
        assertNotNull(AcpResultParser.parseSession(Json.parseToJsonElement("{}")).raw)
        assertFalse(AcpResultParser.parseSession(Json.parseToJsonElement("{}")).raw.isEmpty())
    }

    @Test fun secretRedactorAndTailBufferRedactExplicitSecrets() {
        val buf = RedactedTailBuffer(maxChars = 100)
        buf.setSecrets(listOf("super-secret-key-123", "short"))
        buf.append("x".repeat(300))
        buf.append(" error: key super-secret-key-123 rejected; short ignored")
        val out = buf.text()
        assertFalse(out.contains("super-secret-key-123"))
        assertTrue(out.contains("[redacted]"))
        // "short" is 5 chars, so it is treated as a secret too and redacted.
        assertFalse(out.contains("short"))
        assertTrue(out.length <= 100)
    }
}
