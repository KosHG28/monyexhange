package app.dirhamrub.ui.camera

import android.util.Log
import kotlinx.coroutines.CancellationException

/** Parser setup and individual results may fail without making the whole screen unusable. */
internal inline fun <T> recoverOcr(tag: String, block: () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Log.e(tag, "OCR failed", error)
    null
} catch (error: LinkageError) {
    Log.e(tag, "OCR initialization failed", error)
    null
}
