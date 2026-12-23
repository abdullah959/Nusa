package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunMetrics
import com.wangzan101.mika.core.run.record.RunSummary
import com.wangzan101.mika.record.RunRecordStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunRecordZipTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = "sk-" + "a1B2c3D4e5F6g7H8i9J0k1L2"
    private val runId = "20261207-033700-abc123"

    /** 打出来的 zip 有脱敏后的记录、日志和崩溃记录,不带截图,里面不再有 Key;临时目录用完删掉。 */
    @Test fun zipCarriesRedactedRecordLogsAndCrashes() {
        val files = tmp.root.resolve("files")
        val dir = files.resolve("runs/$runId").also { it.mkdirs() }
        dir.resolve(RunRecordStore.RUN_JSON).writeText(RunEvent.json.encodeToString(RunSummary.serializer(),
            RunSummary(id = runId, goal = "打开设置 $key", startedAtMs = 10, endedAtMs = 30, outcome = "failed")))
        dir.resolve(RunRecordStore.EVENTS).writeText(buildString {
            appendLine(RunEvent.encode(RunEvent.TaskStarted(10, "打开设置 $key", "main", null)))
            appendLine(RunEvent.encode(RunEvent.TaskEnded(30, "failed", "没办成")))
        })
        dir.resolve("screens").mkdirs()
        dir.resolve("screens/0001.jpg").writeBytes(byteArrayOf(1, 2, 3))
        val log = tmp.newFile("recent.log").apply { writeText("W/Task: request failed key=$key from 192.168.1.20:5555\n") }
        val crash = tmp.newFile("1790000000000-crash.txt").apply { writeText("kind: crash\nheadline: boom\n") }
        val staging = tmp.root.resolve("staging")

        val out = ByteArrayOutputStream()
        RunRecordZip.write(RunRecordStore(files, { null }, 30, { 1L }) { it }, runId, staging, out, listOf(log), listOf(crash))

        val entries = unzip(out.toByteArray())
        assertEquals(setOf(RunRecordZip.RECORD, "logs/recent.log", "crash/1790000000000-crash.txt"), entries.keys)
        assertTrue(entries.values.none { key in it })
        assertTrue(entries.getValue(RunRecordZip.RECORD).contains("task_ended"))
        assertFalse(entries.getValue("logs/recent.log").contains("192.168.1.20"))
        assertFalse(staging.exists())
    }

    /** Full bundle: diagnostics, metrics, only the latest five runs, logs and crashes; keys redacted everywhere. */
    @Test fun bundleCarriesLatestFiveRunsDiagnosticsAndMetrics() {
        val files = tmp.root.resolve("files")
        val ids = (1..6).map { "2026120$it-033700-abc12$it" }
        ids.forEach { id ->
            val dir = files.resolve("runs/$id").also { it.mkdirs() }
            dir.resolve(RunRecordStore.RUN_JSON).writeText(RunEvent.json.encodeToString(RunSummary.serializer(),
                RunSummary(id = id, goal = "goal $key", startedAtMs = 10, endedAtMs = 30, outcome = "failed")))
            dir.resolve(RunRecordStore.EVENTS).writeText(
                RunEvent.encode(RunEvent.TaskEnded(30, "failed", "failed $key")) + "\n")
        }
        val store = RunRecordStore(files, { null }, 30, { 1L }) { it }
        store.metrics.append(RunMetrics(runId = ids.last(), goal = "goal $key", startedAtMs = 10))
        val log = tmp.newFile("recent.log").apply { writeText("W/Task: key=$key\n") }
        val crash = tmp.newFile("1790000000000-crash.txt").apply { writeText("kind: crash\n") }
        val staging = tmp.root.resolve("bundle-staging")

        val out = ByteArrayOutputStream()
        RunRecordZip.writeBundle(store, "diagnostics key=$key", staging, out, listOf(log), listOf(crash))

        val entries = unzip(out.toByteArray())
        val expected = setOf(RunRecordZip.DIAGNOSTICS, RunRecordZip.METRICS, "logs/recent.log", "crash/1790000000000-crash.txt") +
            ids.takeLast(5).map { "runs/$it/${RunRecordZip.RECORD}" }
        assertEquals(expected, entries.keys)
        assertTrue(entries.values.none { key in it })
        assertFalse(staging.exists())
    }

    @Test(expected = IOException::class)
    fun missingRunFails() {
        RunRecordZip.write(RunRecordStore(tmp.root.resolve("files"), { null }, 30, { 1L }) { it }, runId, tmp.root.resolve("s"), ByteArrayOutputStream())
    }

    private fun unzip(bytes: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                out[e.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        return out
    }
}
