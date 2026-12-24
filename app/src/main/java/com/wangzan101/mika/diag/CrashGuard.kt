package com.wangzan101.mika.diag

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import java.io.File

/**
 * 进程一起来就装上:全局没接住的异常写进 [CrashRecords](再交给原来的 handler,系统照常弹窗、结束进程);
 * Android 11+ 读系统记下的上次退出原因,把 ANR、native 崩溃、低内存被杀补进同一份记录;
 * 崩溃时顺带把环形日志([MikaLog])落盘。然后数一下最近是不是连着崩([crashLoop]),启动时据此跳过自动拉起的后台活。
 */
object CrashGuard {
    private const val TAG = "MikaCrash"
    private const val TRACE_MAX = 64 * 1024
    private const val EXITS_MAX = 16

    @Volatile private var records: CrashRecords? = null

    /** 这次进程起来时最近 10 分钟里已经连着崩了好几次。 */
    @Volatile var crashLoop: Boolean = false
        private set

    fun dir(app: Application) = File(app.filesDir, "crash")

    fun records(app: Application): CrashRecords = records ?: CrashRecords(dir(app)).also { records = it }

    fun install(app: Application) {
        val store = records(app)
        val process = runCatching { Application.getProcessName() }.getOrNull() ?: app.packageName
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { store.recordUncaught(thread, error, process) }
            runCatching { MikaLog.e(TAG, "uncaught exception on ${thread.name}", error) }
            runCatching { MikaLog.flush() }
            if (previous != null) previous.uncaughtException(thread, error)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { store.importExits(exits(app)) }.onFailure { MikaLog.w(TAG, "could not read process exit reasons", it) }
        }
        crashLoop = store.inCrashLoop()
        if (crashLoop) MikaLog.w(TAG, "crash loop: skipping background auto start this launch")
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun exits(app: Application): List<CrashRecords.Exit> {
        val am = app.getSystemService(ActivityManager::class.java) ?: return emptyList()
        return am.getHistoricalProcessExitReasons(app.packageName, 0, EXITS_MAX).mapNotNull { info ->
            val kind = when (info.reason) {
                ApplicationExitInfo.REASON_ANR -> CrashRecords.Kind.Anr
                ApplicationExitInfo.REASON_CRASH_NATIVE -> CrashRecords.Kind.Native
                ApplicationExitInfo.REASON_LOW_MEMORY -> CrashRecords.Kind.LowMemory
                // Java 崩溃已由 handler 当场写过,不再记一遍
                else -> return@mapNotNull null
            }
            CrashRecords.Exit(
                atMs = info.timestamp,
                kind = kind,
                process = info.processName ?: app.packageName,
                description = info.description.orEmpty(),
                details = "importance: ${info.importance}\npss: ${info.pss} KB\nrss: ${info.rss} KB\nstatus: ${info.status}",
                // ANR 给文本线程堆栈;native 给二进制 tombstone(proto),抽出里面可读的符号/abort 文本,诊断才看得到原因
                trace = {
                    when (kind) {
                        CrashRecords.Kind.Anr -> readTrace(info)
                        CrashRecords.Kind.Native -> readNativeTrace(info)
                        else -> null
                    }
                },
            )
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun readTrace(info: ApplicationExitInfo): String? = info.traceInputStream?.use { input ->
        val buf = ByteArray(TRACE_MAX)
        var n = 0
        while (n < TRACE_MAX) {
            val r = input.read(buf, n, TRACE_MAX - n)
            if (r < 0) break
            n += r
        }
        String(buf, 0, n)
    }

    /** native tombstone 是二进制 protobuf;抽出里面可读的符号/原因行,够定位崩在哪个库/哪一行。 */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun readNativeTrace(info: ApplicationExitInfo): String? = runCatching {
        info.traceInputStream?.use { input ->
            val buf = ByteArray(NATIVE_TRACE_MAX)
            var n = 0
            while (n < NATIVE_TRACE_MAX) {
                val r = input.read(buf, n, NATIVE_TRACE_MAX - n)
                if (r < 0) break
                n += r
            }
            if (n == 0) return@use null
            val text = String(buf, 0, n, Charsets.ISO_8859_1)
            PRINTABLE.findAll(text).map { it.value }.take(NATIVE_LINES_MAX).joinToString("\n")
        }?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private const val NATIVE_TRACE_MAX = 256 * 1024
    private const val NATIVE_LINES_MAX = 400
    private val PRINTABLE = Regex("[ -~]{4,}")
}
