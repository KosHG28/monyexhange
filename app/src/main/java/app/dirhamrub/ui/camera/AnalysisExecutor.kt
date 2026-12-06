package app.dirhamrub.ui.camera

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Accept late ML Kit completions forever, but release the worker's stack after camera idle. */
internal fun newAnalysisExecutor(idleMillis: Long = 15_000, threadName: String = "price-analysis"): ThreadPoolExecutor = ThreadPoolExecutor(
    0, 1, idleMillis, TimeUnit.MILLISECONDS, LinkedBlockingQueue(),
    { task -> Thread(task, threadName).apply { isDaemon = true } },
)
