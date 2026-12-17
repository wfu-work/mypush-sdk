package com.xiaoxi.mypush.sdk.internal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xiaoxi.mypush.sdk.MyPush

/**
 * Restores MyPush foreground service and WorkManager offline pull after device reboot or app update.
 */
internal class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        if (!MyPush.ensureRestored(context)) return
        val cfg = MyPush.config ?: return
        val st = MyPush.store ?: return
        if (cfg.autoStartOnBoot && st.isServiceEnabled()) {
            MyPush.start()
        }
    }
}
