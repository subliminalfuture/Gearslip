package app.seb3thehacker.gearslip.autocompat

import android.content.Context
import app.seb3thehacker.gearslip.AppSettings

/** Opt-in only. Default Gearslip setup still asks users to disable Google's competing client. */
object AutoCompatSettings {
    private const val KEY = "android-auto-compat-enabled"
    fun enabled(context: Context) = AppSettings.getString(context, KEY, "false") == "true"
    fun setEnabled(context: Context, enabled: Boolean) = AppSettings.putString(context, KEY, enabled.toString())
    fun autoConnect(context: Context) = AppSettings.getString(context, "$KEY-auto-connect", "false") == "true"
    fun setAutoConnect(context: Context, enabled: Boolean) = AppSettings.putString(context, "$KEY-auto-connect", enabled.toString())
    fun layout(context: Context) = runCatching {
        AutoCompatLayout.valueOf(AppSettings.getString(context, "$KEY-layout", AutoCompatLayout.FULL.name))
    }.getOrDefault(AutoCompatLayout.FULL)
    fun setLayout(context: Context, layout: AutoCompatLayout) = AppSettings.putString(context, "$KEY-layout", layout.name)
}

enum class AutoCompatLayout(val videoShare: Float) { FULL(1f), TWO_THIRDS(2f / 3f), HALF(0.5f) }
