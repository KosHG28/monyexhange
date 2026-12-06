package app.dirhamrub.data

import android.content.Context
import com.google.mlkit.common.MlKit

/** Shared by camera OCR and screenshot import, whichever asks for ML Kit first. */
internal object MlKitStartup {
    @Volatile private var initialized = false

    fun initialize(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (!initialized) {
                MlKit.initialize(context.applicationContext)
                initialized = true
            }
        }
    }
}
