package app.dirhamrub.data

import android.app.StatusBarManager
import android.os.Build
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.appwidget.AppWidgetManager
import androidx.core.content.pm.ShortcutManagerCompat
import app.dirhamrub.R
import app.dirhamrub.domain.AppIcon
import app.dirhamrub.widget.QuoteWidget

/** Функции Pro, которые живут вне экрана приложения: значок, виджет и плитка в шторке. */
object ProFeatures {
    /** Launcher's confirmation remains in control; unsupported launchers use the screen's help. */
    fun requestWidget(context: Context): Boolean {
        val manager = AppWidgetManager.getInstance(context) ?: return false
        if (!manager.isRequestPinAppWidgetSupported) return false
        return try {
            manager.requestPinAppWidget(ComponentName(context, QuoteWidget::class.java), null, null)
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private val ALIASES = mapOf(
        AppIcon.CLASSIC to "app.dirhamrub.LauncherClassic",
        AppIcon.DARK to "app.dirhamrub.LauncherDark",
        AppIcon.GOLD to "app.dirhamrub.LauncherGold",
        AppIcon.EMERALD to "app.dirhamrub.LauncherEmerald",
        AppIcon.PLATINUM to "app.dirhamrub.LauncherPlatinum",
    )

    /**
     * Включить значок [icon] и выключить остальные (они — «входы» в одно и то же приложение). Значок уже такой —
     * ничего не трогаем: лаунчер не перерисовывает рабочий стол зря.
     */
    fun applyAppIcon(context: Context, icon: AppIcon): Boolean = runCatching {
        val pm = context.packageManager
        val target = ComponentName(context.packageName, ALIASES.getValue(icon))
        val changes = ALIASES.mapNotNull { (variant, name) ->
            val component = ComponentName(context.packageName, name)
            val current = pm.getComponentEnabledSetting(component)
            val enabled = current == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                (current == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && variant == AppIcon.CLASSIC)
            val desired = component == target
            if (enabled == desired) null else ComponentChange(component, desired, current)
        }.sortedByDescending { it.enable }
        if (Build.VERSION.SDK_INT >= 33) {
            if (changes.isNotEmpty()) pm.setComponentEnabledSettings(changes.map {
                PackageManager.ComponentEnabledSetting(it.component, it.state, PackageManager.DONT_KILL_APP)
            })
        } else {
            val applied = mutableListOf<ComponentChange>()
            try {
                for (change in changes) {
                    pm.setComponentEnabledSetting(change.component, change.state, PackageManager.DONT_KILL_APP)
                    applied += change
                }
            } catch (error: Exception) {
                var restored = true
                for (change in applied.asReversed()) {
                    // Keep the newly enabled alias if an old launcher entry couldn't be restored.
                    if (change.enable && !restored) continue
                    restored = runCatching {
                        pm.setComponentEnabledSetting(change.component, change.previous, PackageManager.DONT_KILL_APP)
                    }.isSuccess && restored
                }
                throw error
            }
        }
    }.isSuccess

    private data class ComponentChange(val component: ComponentName, val enable: Boolean, val previous: Int) {
        val state: Int get() = if (enable) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }

    /** Retire advertised dynamic actions; existing user-pinned intents remain valid. */
    fun retireShortcuts(context: Context) {
        runCatching { ShortcutManagerCompat.removeDynamicShortcuts(context, listOf("scan", "previous")) }
    }

    enum class TileResult { ADDED, ALREADY_ADDED, CANCELLED, MANUAL }

    fun requestCameraTile(context: Context, onResult: (TileResult) -> Unit) {
        if (Build.VERSION.SDK_INT < 33) {
            onResult(TileResult.MANUAL)
            return
        }
        val bar = context.getSystemService(StatusBarManager::class.java)
        if (bar == null) {
            onResult(TileResult.MANUAL)
            return
        }
        try {
            bar.requestAddTileService(
                ComponentName(context, app.dirhamrub.CameraTileService::class.java),
                context.getString(R.string.tile_camera),
                android.graphics.drawable.Icon.createWithResource(context, R.drawable.ic_camera_white),
                context.mainExecutor,
            ) { result ->
                onResult(when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> TileResult.ADDED
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> TileResult.ALREADY_ADDED
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> TileResult.CANCELLED
                    StatusBarManager.TILE_ADD_REQUEST_ERROR_REQUEST_IN_PROGRESS -> TileResult.CANCELLED
                    else -> TileResult.MANUAL
                })
            }
        } catch (_: RuntimeException) { onResult(TileResult.MANUAL) }
    }
}
