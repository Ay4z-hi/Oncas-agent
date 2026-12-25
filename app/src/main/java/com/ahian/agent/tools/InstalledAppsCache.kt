package com.ahian.agent.tools

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ResolveInfo
import android.os.Build
import android.util.Log

/**
 * One in-memory list of launchable apps for the whole app. It is filled once at startup
 * and refreshed when an app is installed, removed or updated, so no command re-queries
 * the PackageManager.
 */
object InstalledAppsCache {

    @Volatile
    private var cached: List<String> = emptyList()

    @Volatile
    private var receiver: BroadcastReceiver? = null

    @Synchronized
    fun start(context: Context) {
        val app = context.applicationContext
        refresh(app)
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        val created = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                refresh(context ?: app)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(created, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(created, filter)
            }
            receiver = created
        } catch (t: Throwable) {
            Log.w(TAG, "Could not watch package changes", t)
        }
    }

    fun refresh(context: Context) {
        cached = query(context)
    }

    fun names(): List<String> {
        if (cached.isEmpty()) return emptyList()
        return cached
    }

    fun summary(): String = cached.joinToString(", ")

    fun launchables(context: Context): List<ResolveInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return context.packageManager.queryIntentActivities(intent, 0)
    }

    private fun query(context: Context): List<String> {
        val pm = context.packageManager
        return launchables(context)
            .map { it.loadLabel(pm).toString().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
    }

    private const val TAG = "AhianApps"
}
