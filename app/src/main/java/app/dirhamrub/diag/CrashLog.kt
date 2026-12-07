package app.dirhamrub.diag

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime

/**
 * Записывает необработанное исключение в файл, чтобы показать его при следующем запуске:
 * так отчёт о падении можно скопировать прямо с телефона, без adb.
 */
object CrashLog {
    private const val FILE = "last_crash.txt"
    private const val SEEN = "last_crash_seen.txt"
    private const val HANDLED = "last_handled_error.txt"

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(app, previous))
    }

    /** Новое падение, ещё не показанное (диалог при запуске). */
    fun read(context: Context): String? =
        file(context).takeIf { it.exists() }?.runCatching { readText() }?.getOrNull()

    /** Показали — убираем из «нового», но храним как последнее: его видно в настройках. */
    fun clear(context: Context) {
        val new = file(context)
        if (new.exists()) runCatching {
            Files.move(new.toPath(), seen(context).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Последняя ошибка для журнала. Обработанная ошибка не открывает диалог при запуске. */
    fun last(context: Context): String? =
        read(context) ?: latestSeen(context)?.runCatching { readText() }?.getOrNull()

    fun lastTimestamp(context: Context): String? =
        sequenceOf(file(context), latestSeen(context)).filterNotNull().firstNotNullOfOrNull { path ->
            runCatching { path.bufferedReader().use { it.readLine() } }.getOrNull()
        }

    fun recordHandled(context: Context, operation: String, error: Throwable) {
        runCatching { handled(context).writeText(report(context, Thread.currentThread(), error, operation)) }
    }

    /** «Очистить» в настройках. */
    fun forget(context: Context) {
        file(context).delete()
        seen(context).delete()
        handled(context).delete()
    }

    private fun seen(context: Context) = File(context.applicationContext.filesDir, SEEN)

    private fun handled(context: Context) = File(context.applicationContext.filesDir, HANDLED)

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    private fun latestSeen(context: Context): File? =
        listOf(seen(context), handled(context)).filter(File::isFile).maxByOrNull(File::lastModified)

    private fun report(context: Context, thread: Thread, error: Throwable, operation: String? = null): String {
        val version = context.packageManager.getPackageInfo(context.packageName, 0)
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }
        return buildString {
            appendLine("Время: ${LocalDateTime.now()}")
            appendLine("Версия: ${version.versionName} (${versionCode(version)})")
            appendLine("Устройство: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Поток: ${thread.name}")
            if (operation != null) appendLine("Операция: $operation")
            appendLine()
            append(trace)
        }
    }

    @Suppress("DEPRECATION")
    private fun versionCode(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    private class Handler(
        private val context: Context,
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            runCatching { file(context).writeText(report(context, thread, error)) }
            previous?.uncaughtException(thread, error)
        }
    }
}
