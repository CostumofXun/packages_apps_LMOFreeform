/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.sidebar.service

import android.app.ActivityManager
import android.app.ActivityTaskManager
import android.app.Service
import android.app.TaskStackListener
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.ui.sidebar.SidebarPerAppConfigFragment
import com.libremobileos.sidebar.utils.Logger

/**
 * Event-driven service that monitors Display.DEFAULT_DISPLAY foreground task switches via
 * TaskStackListener (zero background polling) and automatically shows/hides the sidebar
 * for user-selected apps when master Sidebar is OFF.
 */
class SidebarMonitorService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val logger = Logger("SidebarMonitorService")
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var sharedPrefs: SharedPreferences

    private var listenerRegistered = false
    private var prefsRegistered = false
    private var lastSidebarState = false

    private val evaluateRunnable = Runnable { evaluateForegroundApp() }

    private val taskStackListener = object : TaskStackListener() {
        override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo?) {
            if (taskInfo != null && taskInfo.displayId != Display.DEFAULT_DISPLAY) {
                return
            }
            scheduleEvaluate()
        }

        override fun onTaskStackChanged() {
            scheduleEvaluate()
        }
    }

    override fun onCreate() {
        super.onCreate()
        logger.d("onCreate")
        sharedPrefs = applicationContext.getSharedPreferences(
            SidebarApplication.CONFIG, Context.MODE_PRIVATE
        )
        lastSidebarState = sharedPrefs.getBoolean(KEY_AUTO_ENABLED_TEMP, false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        logger.d("onStartCommand")
        if (!shouldRunMonitor()) {
            clearTempState()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!prefsRegistered) {
            sharedPrefs.registerOnSharedPreferenceChangeListener(this)
            prefsRegistered = true
        }
        if (!listenerRegistered) {
            runCatching {
                ActivityTaskManager.getService().registerTaskStackListener(taskStackListener)
                listenerRegistered = true
            }.onFailure { e ->
                logger.e("Failed to register TaskStackListener", e)
            }
        }
        scheduleEvaluate(0L)
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        logger.d("onDestroy")
        handler.removeCallbacks(evaluateRunnable)
        if (listenerRegistered) {
            runCatching {
                ActivityTaskManager.getService().unregisterTaskStackListener(taskStackListener)
            }.onFailure { e ->
                logger.e("Failed to unregister TaskStackListener", e)
            }
            listenerRegistered = false
        }
        if (prefsRegistered) {
            sharedPrefs.unregisterOnSharedPreferenceChangeListener(this)
            prefsRegistered = false
        }
        clearTempState()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        when (key) {
            SidebarService.SIDELINE,
            KEY_AUTO_ENABLE_SELECTED_APPS,
            SidebarPerAppConfigFragment.PREF_AUTO_APPS -> scheduleEvaluate(0L)
        }
    }

    private fun shouldRunMonitor(): Boolean {
        val masterEnabled = sharedPrefs.getBoolean(SidebarService.SIDELINE, false)
        val autoEnableEnabled = sharedPrefs.getBoolean(KEY_AUTO_ENABLE_SELECTED_APPS, false)
        return autoEnableEnabled && !masterEnabled
    }

    private fun scheduleEvaluate(delayMs: Long = 50L) {
        handler.removeCallbacks(evaluateRunnable)
        handler.postDelayed(evaluateRunnable, delayMs)
    }

    private fun evaluateForegroundApp() {
        if (!shouldRunMonitor()) {
            clearTempState()
            stopSelf()
            return
        }

        val foregroundPackage = getDefaultDisplayTopPackage() ?: return
        if (foregroundPackage == packageName) {
            // Keep current sidebar visibility while inside Sidebar's own UI/picker.
            return
        }

        val autoApps = sharedPrefs.getStringSet(
            SidebarPerAppConfigFragment.PREF_AUTO_APPS, emptySet()
        ) ?: emptySet()
        val shouldShow = autoApps.contains(foregroundPackage)

        if (shouldShow != lastSidebarState) {
            logger.d("Foreground app=$foregroundPackage -> auto sidebar=$shouldShow")
            lastSidebarState = shouldShow
            sharedPrefs.edit().putBoolean(KEY_AUTO_ENABLED_TEMP, shouldShow).apply()
        }
    }

    private fun getDefaultDisplayTopPackage(): String? {
        return runCatching {
            val tasks = ActivityTaskManager.getService().getTasks(
                10,
                false /* filterOnlyVisibleRecents */,
                false /* keepIntentExtra */,
                Display.DEFAULT_DISPLAY
            )
            val topTask = tasks?.firstOrNull {
                it != null && it.displayId == Display.DEFAULT_DISPLAY && it.isVisible
            } ?: tasks?.firstOrNull {
                it != null && it.displayId == Display.DEFAULT_DISPLAY
            }
            topTask?.topActivity?.packageName ?: topTask?.baseActivity?.packageName
        }.onFailure { e ->
            logger.e("Error querying top task on default display", e)
        }.getOrNull()
    }

    private fun clearTempState() {
        if (lastSidebarState || sharedPrefs.getBoolean(KEY_AUTO_ENABLED_TEMP, false)) {
            lastSidebarState = false
            sharedPrefs.edit().putBoolean(KEY_AUTO_ENABLED_TEMP, false).apply()
        }
    }

    companion object {
        const val KEY_AUTO_ENABLE_SELECTED_APPS = "sidebar_auto_enable_selected_apps"
        const val KEY_AUTO_ENABLED_TEMP = "sidebar_auto_enabled_temp"
    }
}
