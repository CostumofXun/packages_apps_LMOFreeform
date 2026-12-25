package com.libremobileos.freeform.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.libremobileos.freeform.LMOFreeform
import com.libremobileos.freeform.LMOFreeformServiceManager
import com.libremobileos.freeform.utils.Debug
import com.libremobileos.freeform.utils.Logger
import kotlin.math.roundToInt

/**
 * @author KindBrave
 * @since 2023/9/19
 */
class StartFreeformReceiver : BroadcastReceiver() {
    private val logger = Logger(TAG)
    companion object {
        private const val TAG = "StartFreeformReceiver"
        private const val ACTION = "com.libremobileos.freeform.START_FREEFORM"
        private const val INITIAL_MAX_WIDTH = 840
        private const val INITIAL_MAX_HEIGHT = 1100
    }
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION) {
            if (Debug.isDebug) logger.d("onReceive ${intent.extras}")
            val packageName = intent.getStringExtra("packageName")
            val activityName = intent.getStringExtra("activityName")
            val userId = intent.getIntExtra("userId", 0)
            val taskId = intent.getIntExtra("taskId", -1)

            if (packageName != null && activityName != null) {
                val sp = context.getSharedPreferences(LMOFreeform.CONFIG, Context.MODE_PRIVATE)
                val screenWidth = context.resources.displayMetrics.widthPixels
                val screenHeight = context.resources.displayMetrics.heightPixels
                val screenDensityDpi = context.resources.displayMetrics.densityDpi
                val isLandscape = screenWidth > screenHeight
                val defaultWidth = (screenWidth * if (isLandscape) 0.42f else 0.65f).roundToInt()
                val defaultHeight = (screenHeight * if (isLandscape) 0.72f else 0.58f).roundToInt()

                val freeformWidth = sp.getInt("freeform_width", defaultWidth)
                    .coerceAtMost(INITIAL_MAX_WIDTH)
                val freeformHeight = sp.getInt("freeform_height", defaultHeight)
                    .coerceAtMost(INITIAL_MAX_HEIGHT)

                // Always launch as true LMOFreeform virtual-display floating overlay above all apps
                // (never fallback to native freeform which would hijack Desktop Mode).
                LMOFreeformServiceManager.createWindow(
                    packageName,
                    activityName,
                    userId,
                    taskId,
                    freeformWidth,
                    freeformHeight,
                    sp.getInt("freeform_dpi", screenDensityDpi),
                )
            }
        }
    }
}
