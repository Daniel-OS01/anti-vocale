package com.antivocale.app.work

import android.content.Context
import com.antivocale.app.BridgeApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** A separate switch keeps individual automation preferences intact across restarts. */
object AutomationPause {
    private val state = MutableStateFlow(false)
    val paused = state.asStateFlow()

    private fun store(context: Context) =
        context.getSharedPreferences("automation_control", Context.MODE_PRIVATE)

    fun initialize(context: Context) {
        state.value = store(context).getBoolean("paused", false)
    }

    fun set(app: BridgeApplication, value: Boolean) {
        store(app).edit().putBoolean("paused", value).apply()
        state.value = value
        app.applicationScope.launch(Dispatchers.IO) {
            try {
                ScheduledFolderScheduler.sync(app, app.scheduledFolderStore.folders())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("AutomationPause", "Schedule sync failed, will retry at startup", e)
            }
        }
    }
}
