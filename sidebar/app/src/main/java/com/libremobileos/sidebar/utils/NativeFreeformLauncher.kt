/*
 * Copyright (C) 2026 CostumofXun
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.sidebar.utils

import android.app.ActivityOptions
import android.app.ActivityTaskManager
import android.app.WindowConfiguration
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.UserHandle
import android.view.Display
import com.libremobileos.sidebar.bean.AppInfo
import kotlin.math.roundToInt

/**
 * Launches apps directly into Android 17 native Freeform / Desktop Windowing
 * (zero VirtualDisplay, zero TextureView copy overhead).
 */
object NativeFreeformLauncher {
    private const val TAG = "NativeFreeformLauncher"
    private val logger = Logger(TAG)
    private const val CASCADE_STEP_DP = 28
    private const val MAX_CASCADE_SLOTS = 5
    const val EXTRA_STANDALONE_FREEFORM = "com.libremobileos.sidebar.STANDALONE_FREEFORM"
    // Categories survive TaskInfo.baseIntent cloneFilter() (unlike extras, which WM strips).
    const val CATEGORY_STANDALONE_FREEFORM =
        "com.libremobileos.sidebar.category.STANDALONE_FREEFORM"

    fun launch(context: Context, appInfo: AppInfo) {
        val displayId = Display.DEFAULT_DISPLAY
        val atm = ActivityTaskManager.getService()

        // If the app already has an active freeform task on default display, bring it forward.
        val runningTasks = runCatching {
            atm.getTasks(20, false, false, displayId)
        }.getOrDefault(emptyList())

        val existing = runningTasks.firstOrNull { task ->
            task.baseActivity?.packageName == appInfo.packageName &&
                task.userId == appInfo.userId &&
                task.windowingMode == WindowConfiguration.WINDOWING_MODE_FREEFORM
        }
        if (existing != null) {
            logger.d("Focusing existing native freeform task=${existing.taskId} pkg=${appInfo.packageName}")
            runCatching {
                atm.moveTaskToFront(null, context.packageName, existing.taskId, 0, null)
            }.onFailure { e ->
                logger.e("moveTaskToFront failed for ${appInfo.packageName}", e)
            }
            return
        }

        val activeFreeformCount = runningTasks.count {
            it.windowingMode == WindowConfiguration.WINDOWING_MODE_FREEFORM
        }
        val bounds = computeInitialBounds(context, activeFreeformCount)

        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            addCategory(CATEGORY_STANDALONE_FREEFORM)
            component = ComponentName(appInfo.packageName, appInfo.activityName)
            putExtra(EXTRA_STANDALONE_FREEFORM, true)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
        }

        val options = ActivityOptions.makeBasic().apply {
            launchWindowingMode = WindowConfiguration.WINDOWING_MODE_FREEFORM
            launchBounds = bounds
            launchDisplayId = displayId
        }

        logger.d("Launching native freeform pkg=${appInfo.packageName} bounds=$bounds user=${appInfo.userId}")
        runCatching {
            context.startActivityAsUser(intent, options.toBundle(), UserHandle.of(appInfo.userId))
        }.onFailure { e ->
            logger.e("Failed to launch native freeform for ${appInfo.packageName}", e)
        }
    }

    private fun computeInitialBounds(context: Context, openCount: Int): Rect {
        val dm = context.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val isLandscape = sw > sh

        val winW = if (isLandscape) (sw * 0.44f).roundToInt() else (sw * 0.72f).roundToInt()
        val winH = if (isLandscape) (sh * 0.80f).roundToInt() else (sh * 0.56f).roundToInt()

        val cascadeSlot = (openCount % MAX_CASCADE_SLOTS) - (MAX_CASCADE_SLOTS / 2)
        val stepPx = (CASCADE_STEP_DP * dm.density).roundToInt()

        val left = (((sw - winW) / 2) + cascadeSlot * stepPx)
            .coerceIn(0, (sw - winW).coerceAtLeast(0))
        val top = (((sh - winH) / 2) + cascadeSlot * stepPx)
            .coerceIn(0, (sh - winH).coerceAtLeast(0))

        return Rect(left, top, left + winW, top + winH)
    }
}
