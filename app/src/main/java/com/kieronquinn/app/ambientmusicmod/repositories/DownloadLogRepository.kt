package com.kieronquinn.app.ambientmusicmod.repositories

import android.content.Context
import android.util.Log
import com.google.android.`as`.oss.http.service.AstreaCacheBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

interface DownloadLogRepository {
    val logs: StateFlow<List<String>>
    fun logInfo(tag: String, message: String)
    fun logWarn(tag: String, message: String, throwable: Throwable? = null)
    fun logError(tag: String, message: String, throwable: Throwable? = null)
    suspend fun getFullLogText(): String
    suspend fun clearLogs()
    fun refreshFromBridge()
}

class DownloadLogRepositoryImpl(
    context: Context
) : DownloadLogRepository {

    companion object {
        private const val MAX_TAIL_BYTES = 256L * 1024L
        private const val MAX_MEM_LINES = 500
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logFile = File(context.filesDir, "logs/amm_download_diagnostics.log")

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    override val logs: StateFlow<List<String>> = _logs.asStateFlow()

    init {
        AstreaCacheBridge.setLogFile(logFile)
        ioScope.launch {
            try {
                logFile.parentFile?.mkdirs()
                if (logFile.exists()) {
                    _logs.value = readTailLines(logFile, MAX_MEM_LINES)
                }
            } catch (e: Exception) {
                Log.w("DownloadLogRepo", "Failed to read initial log file", e)
            }
        }
    }

    override fun logInfo(tag: String, message: String) {
        Log.i(tag, message)
        AstreaCacheBridge.appendLog(tag, "INFO: $message")
        refreshFromBridgeAsync()
    }

    override fun logWarn(tag: String, message: String, throwable: Throwable?) {
        Log.w(tag, message, throwable)
        val suffix = throwable?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: ""
        AstreaCacheBridge.appendLog(tag, "WARN: $message$suffix")
        refreshFromBridgeAsync()
    }

    override fun logError(tag: String, message: String, throwable: Throwable?) {
        Log.e(tag, message, throwable)
        val suffix = throwable?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: ""
        AstreaCacheBridge.appendLog(tag, "ERROR: $message$suffix")
        refreshFromBridgeAsync()
    }

    private fun refreshFromBridgeAsync() {
        val bridgeLogs = AstreaCacheBridge.getMemoryLogs()
        if (bridgeLogs.isNotEmpty()) {
            _logs.value = bridgeLogs
        }
    }

    override fun refreshFromBridge() {
        val bridgeLogs = AstreaCacheBridge.getMemoryLogs()
        if (bridgeLogs.isNotEmpty()) {
            _logs.value = bridgeLogs
        } else {
            ioScope.launch {
                if (logFile.exists()) {
                    try {
                        _logs.value = readTailLines(logFile, MAX_MEM_LINES)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    override suspend fun getFullLogText(): String = withContext(Dispatchers.IO) {
        try {
            if (logFile.exists()) {
                val lines = readTailLines(logFile, 1500)
                if (lines.isNotEmpty()) {
                    return@withContext lines.joinToString("\n")
                }
            }
            val mem = AstreaCacheBridge.getMemoryLogs()
            if (mem.isNotEmpty()) {
                mem.joinToString("\n")
            } else {
                "No download log entries recorded yet."
            }
        } catch (e: Exception) {
            "Failed to read download logs: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    override suspend fun clearLogs() = withContext(Dispatchers.IO) {
        AstreaCacheBridge.clearLogs()
        _logs.value = emptyList()
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        logInfo("DownloadLog", "Logs cleared at ${sdf.format(Date())}")
    }

    private fun readTailLines(file: File, maxLines: Int): List<String> {
        val length = file.length()
        if (length <= 0L) return emptyList()
        val start = (length - MAX_TAIL_BYTES).coerceAtLeast(0L)
        val buffer = ByteArray((length - start).toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(buffer)
        }
        val text = String(buffer, Charsets.UTF_8)
        val lines = text.lines()
        val trimmed = if (start > 0L && lines.size > 1) lines.drop(1) else lines
        return trimmed.filter { it.isNotEmpty() }.takeLast(maxLines)
    }
}
