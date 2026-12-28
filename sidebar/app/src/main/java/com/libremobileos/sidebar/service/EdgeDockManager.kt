/*
 * Copyright (C) 2026 CostumofXun
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.sidebar.service

import android.annotation.SuppressLint
import android.app.ActivityTaskManager
import android.app.TaskStackListener
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.ImageView
import com.libremobileos.sidebar.utils.Logger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lightweight native edge hang-up dock.
 * Moves a freeform task to the back (zero VirtualDisplay / zero texture copy)
 * and keeps a tiny 44dp icon pill anchored at the screen edge to restore it in 1 tap.
 */
class EdgeDockManager(private val context: Context) {
    private val logger = Logger(TAG)
    private val handler = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val pm = context.packageManager

    private data class DockEntry(
        val taskId: Int,
        val packageName: String,
        val view: ImageView,
        val lp: LayoutParams,
    )

    private val entries = LinkedHashMap<Int, DockEntry>()
    private var started = false

    private val hangUpReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_HANG_UP_TASK) return
            val taskId = intent.getIntExtra(EXTRA_TASK_ID, -1)
            val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME) ?: return
            if (taskId >= 0) {
                hangUpTask(taskId, pkg)
            }
        }
    }

    private val taskStackListener = object : TaskStackListener() {
        override fun onTaskRemoved(taskId: Int) {
            handler.post { removePill(taskId) }
        }
    }

    companion object {
        private const val TAG = "EdgeDockManager"
        const val ACTION_HANG_UP_TASK = "com.libremobileos.sidebar.ACTION_HANG_UP_TASK"
        const val EXTRA_TASK_ID = "taskId"
        const val EXTRA_PACKAGE_NAME = "packageName"
        private const val PILL_SIZE_DP = 44
        private const val PILL_GAP_DP = 52
        private const val PILL_PAD_DP = 6
        private const val EDGE_OFFSET_DP = 6
        private const val DRAG_SLOP_PX = 12f
        private const val MAX_DOCKED_PILLS = 5
    }

    fun start() {
        if (started) return
        val filter = IntentFilter(ACTION_HANG_UP_TASK)
        context.registerReceiver(
            hangUpReceiver,
            filter,
            android.Manifest.permission.INTERNAL_SYSTEM_WINDOW,
            handler,
            Context.RECEIVER_EXPORTED,
        )
        runCatching {
            ActivityTaskManager.getService().registerTaskStackListener(taskStackListener)
        }.onFailure { e ->
            logger.e("Failed to register TaskStackListener", e)
        }
        started = true
        logger.d("EdgeDockManager started")
    }

    fun stop() {
        if (!started) return
        runCatching { context.unregisterReceiver(hangUpReceiver) }
        runCatching {
            ActivityTaskManager.getService().unregisterTaskStackListener(taskStackListener)
        }
        handler.post {
            val ids = entries.keys.toList()
            ids.forEach { removePill(it) }
        }
        started = false
    }

    @SuppressLint("ClickableViewAccessibility")
    fun hangUpTask(taskId: Int, packageName: String) {
        handler.post {
            if (entries.containsKey(taskId)) {
                sendTaskToBack(taskId)
                return@post
            }
            if (entries.size >= MAX_DOCKED_PILLS) {
                entries.keys.firstOrNull()?.let { removePill(it) }
            }

            val icon = runCatching {
                pm.getApplicationIcon(packageName)
            }.getOrElse {
                runCatching { pm.defaultActivityIcon }.getOrNull()
            } ?: return@post

            val density = context.resources.displayMetrics.density
            val sizePx = (PILL_SIZE_DP * density).roundToInt()
            val padPx = (PILL_PAD_DP * density).roundToInt()
            val gapPx = (PILL_GAP_DP * density).roundToInt()
            val edgePx = (EDGE_OFFSET_DP * density).roundToInt()

            val pillView = ImageView(context).apply {
                setImageDrawable(icon)
                setPadding(padPx, padPx, padPx, padPx)
                scaleType = ImageView.ScaleType.FIT_CENTER
                elevation = 6f * density
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(225, 28, 32, 40))
                    setStroke((1 * density).roundToInt(), Color.argb(90, 255, 255, 255))
                }
            }

            val slotIndex = entries.size
            val lp = LayoutParams(
                sizePx,
                sizePx,
                LayoutParams.TYPE_APPLICATION_OVERLAY,
                LayoutParams.FLAG_NOT_FOCUSABLE or
                    LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                privateFlags = LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS or
                    LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                x = edgePx
                y = (slotIndex - 1) * gapPx
            }

            var downRawY = 0f
            var startLpY = 0
            var moved = false
            pillView.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawY = ev.rawY
                        startLpY = lp.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = ev.rawY - downRawY
                        if (abs(dy) > DRAG_SLOP_PX) moved = true
                        if (moved) {
                            val halfH = context.resources.displayMetrics.heightPixels / 2 - sizePx
                            lp.y = (startLpY + dy.roundToInt()).coerceIn(-halfH, halfH)
                            runCatching { wm.updateViewLayout(pillView, lp) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            restoreTask(taskId)
                        }
                        true
                    }
                    else -> false
                }
            }
            pillView.setOnLongClickListener {
                removePill(taskId)
                true
            }

            runCatching {
                wm.addView(pillView, lp)
                entries[taskId] = DockEntry(taskId, packageName, pillView, lp)
                sendTaskToBack(taskId)
                logger.d("Hung up task=$taskId pkg=$packageName")
            }.onFailure { e ->
                logger.e("Failed to add hang-up pill for task=$taskId", e)
            }
        }
    }

    private fun restoreTask(taskId: Int) {
        removePill(taskId)
        runCatching {
            ActivityTaskManager.getService().moveTaskToFront(
                null,
                context.packageName,
                taskId,
                0,
                null,
            )
            logger.d("Restored task=$taskId")
        }.onFailure { e ->
            logger.e("Failed to restore task=$taskId", e)
        }
    }

    private fun sendTaskToBack(taskId: Int) {
        runCatching {
            ActivityTaskManager.getService().moveRootTaskToDisplayOnTopOrBottom(
                taskId,
                Display.DEFAULT_DISPLAY,
                false,
            )
        }.onFailure { e ->
            logger.e("Failed to move task=$taskId to back", e)
        }
    }

    private fun removePill(taskId: Int) {
        val entry = entries.remove(taskId) ?: return
        runCatching { wm.removeViewImmediate(entry.view) }
    }
}
