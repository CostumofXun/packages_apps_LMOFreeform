/*
 * Copyright (C) 2026 CostumofXun
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.sidebar.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserHandle
import com.libremobileos.sidebar.service.EdgeDockManager
import com.libremobileos.sidebar.service.SidebarService

/**
 * Static manifest-declared receiver so WMShell's queryBroadcastReceivers()
 * finds ACTION_HANG_UP_TASK reliably and pins the window as an edge icon pill
 * instead of falling back to minimizeTask().
 */
class HangUpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != EdgeDockManager.ACTION_HANG_UP_TASK) return
        val taskId = intent.getIntExtra(EdgeDockManager.EXTRA_TASK_ID, -1)
        val pkg = intent.getStringExtra(EdgeDockManager.EXTRA_PACKAGE_NAME) ?: return
        if (taskId < 0) return

        val manager = EdgeDockManager.activeInstance
        if (manager != null) {
            manager.hangUpTask(taskId, pkg)
            return
        }

        val svc = Intent(context, SidebarService::class.java).apply {
            action = EdgeDockManager.ACTION_HANG_UP_TASK
            putExtra(EdgeDockManager.EXTRA_TASK_ID, taskId)
            putExtra(EdgeDockManager.EXTRA_PACKAGE_NAME, pkg)
        }
        context.startServiceAsUser(svc, UserHandle(UserHandle.USER_CURRENT))
    }
}
