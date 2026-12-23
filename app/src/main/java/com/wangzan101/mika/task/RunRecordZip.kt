package com.wangzan101.mika.task

import com.wangzan101.mika.about.Diagnostics
import com.wangzan101.mika.core.remote.RunExportRecord
import com.wangzan101.mika.core.remote.RunRecordExport
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunMetricsStore
import com.wangzan101.mika.core.run.record.RunSummary
import com.wangzan101.mika.record.RunRecordStore
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 「查看过程」里的「导出本次记录」:先用 [RunRecordStore.copyTo] 取一份快照(任务还在跑也不读到写了一半的目录),
 * 再按电脑拉取运行记录那一套([RunRecordExport])脱敏,和 Mika 自己的日志、崩溃记录(按诊断信息那一套脱敏)一起打成 zip。
 * 不带截图。
 */
object RunRecordZip {
    const val RECORD = "run.jsonl"
    const val DIAGNOSTICS = "diagnostics.txt"
    const val METRICS = "metrics.json"
    const val BUNDLE_RUNS = 5
    const val BUNDLE_METRICS = 20

    /**
     * 写进 [out]。[staging] 是临时目录,用完删掉;[logs] 是要一起带上的日志文件、[crashes] 是崩溃记录,
     * 在 zip 里分别放在 logs/、crash/ 下。记录不在了抛 [IOException]。
     */
    fun write(store: RunRecordStore, runId: String, staging: File, out: OutputStream, logs: List<File> = emptyList(), crashes: List<File> = emptyList()) {
        staging.deleteRecursively()
        try {
            val payload = recordJsonl(store, runId, staging) ?: throw IOException("Run is unavailable")
            ZipOutputStream(out).use { zip ->
                zip.text(RECORD, payload)
                zip.logsAndCrashes(logs, crashes)
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * Full diagnostics bundle for support: the diagnostics text, the latest [BUNDLE_RUNS] run records
     * (each redacted exactly like a single-run export, under runs/<runId>/run.jsonl), the latest
     * [BUNDLE_METRICS] run metrics, plus app logs and crash records. No screenshots.
     * A run that vanished mid-export is skipped instead of failing the whole bundle.
     */
    fun writeBundle(
        store: RunRecordStore, diagnostics: String, staging: File, out: OutputStream,
        logs: List<File> = emptyList(), crashes: List<File> = emptyList(),
    ) {
        staging.deleteRecursively()
        try {
            ZipOutputStream(out).use { zip ->
                zip.text(DIAGNOSTICS, Diagnostics.sanitize(diagnostics))
                zip.text(METRICS, Diagnostics.sanitize(RunMetricsStore.export(store.metrics.recent(BUNDLE_METRICS))))
                store.list().take(BUNDLE_RUNS).forEach { summary ->
                    val payload = runCatching { recordJsonl(store, summary.id, File(staging, summary.id)) }.getOrNull()
                    if (payload != null) zip.text("runs/${summary.id}/$RECORD", payload)
                }
                zip.logsAndCrashes(logs, crashes)
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    /** One run's redacted export payload from a staging snapshot, or null when the run is unavailable. */
    private fun recordJsonl(store: RunRecordStore, runId: String, staging: File): String? {
        if (!store.copyTo(runId, staging)) return null
        val summary = runCatching {
            RunEvent.json.decodeFromString(RunSummary.serializer(), File(staging, RunRecordStore.RUN_JSON).readText())
        }.getOrNull()
        val eventsFile = File(staging, RunRecordStore.EVENTS)
        val events = if (eventsFile.isFile) eventsFile.readLines().filter { it.isNotBlank() }
            .mapNotNull { runCatching { RunEvent.decode(it) }.getOrNull() } else emptyList()
        return RunRecordExport.of(RunExportRecord(null, null, summary?.let { runId }, summary, events)).jsonl
    }

    private fun ZipOutputStream.logsAndCrashes(logs: List<File>, crashes: List<File>) {
        logs.filter { it.isFile }.forEach { text("logs/${it.name}", Diagnostics.sanitize(it.readText())) }
        crashes.filter { it.isFile }.forEach { text("crash/${it.name}", Diagnostics.sanitize(it.readText())) }
    }

    private fun ZipOutputStream.text(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}
