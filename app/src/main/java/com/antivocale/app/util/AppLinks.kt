package com.antivocale.app.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

object AppLinks {
    const val SOURCE_CODE_URL = "https://github.com/Daniel-OS01/anti-vocale-plus"

    fun currentVersionName(context: Context): String? = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()

    fun openUrlOrToast(context: Context, url: String) {
        // TASK-693/CR5: startActivity + catch (no resolveActivity: it needs a
        // <queries> entry for browsers we do not declare; the try/catch
        // pattern works with whatever the platform resolves).
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            ToastCompat.show(context, com.antivocale.app.R.string.no_app_to_open_link)
        }
    }
}
