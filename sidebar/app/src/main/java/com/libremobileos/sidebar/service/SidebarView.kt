package com.libremobileos.sidebar.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Handler
import android.os.UserHandle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.ui.theme.SidebarTheme
import com.libremobileos.sidebar.utils.Logger
import kotlin.math.roundToInt

/**
 * @author KindBrave
 * @since 2023/9/26
 */
class SidebarView(
    private val context: Context,
    private val viewModel: ServiceViewModel,
    private val callback: Callback
) : SavedStateRegistryOwner {

    private var lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle get() = lifecycleRegistry

    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    private lateinit var composeView: View
    private var sidebarPositionX = 0
    private var sidebarPositionY = 0
    private var isShowing = false
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val layoutParams = LayoutParams()
    private val logger = Logger(TAG)
    private val handler = Handler()

    private val sharedPrefs by lazy {
        context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
    }

    companion object {
        private const val EDGE_MARGIN_DP = 8
        private const val PACKAGE = "com.libremobileos.freeform"
        private const val ACTION = "com.libremobileos.freeform.START_FREEFORM"
        private const val TAG = "SidebarView"
    }

    init {
        savedStateRegistryController.performRestore(null)
    }

    private fun launchAppInFreeform(appInfo: AppInfo) {
        val intent = Intent(ACTION).apply {
            setPackage(PACKAGE)
            putExtra("packageName", appInfo.packageName)
            putExtra("activityName", appInfo.activityName)
            putExtra("userId", appInfo.userId)
        }
        context.sendBroadcastAsUser(intent, UserHandle(UserHandle.USER_CURRENT))
        removeView()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showView() {
        if (isShowing) return

        if (lifecycle.currentState == Lifecycle.State.DESTROYED) {
            lifecycleRegistry = LifecycleRegistry(this)
        }

        initComposeView()

        layoutParams.apply {
            type = LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = LayoutParams.FLAG_NOT_FOCUSABLE or
                    LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    LayoutParams.FLAG_HARDWARE_ACCELERATED
            privateFlags = LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
            format = PixelFormat.RGBA_8888
            windowAnimations = android.R.style.Animation_Dialog
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        updateSidebarPosition()
        composeView.translationX = sidebarPositionX * 1.0f * 200
        composeView.setOnTouchListener { _, event ->
            logger.d("composeView: $event")
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                removeView()
                true
            } else {
                false
            }
        }

        handler.post {
            runCatching {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
                windowManager.addView(composeView, layoutParams)
                composeView.animate().translationX(0f).setDuration(300).start()
                isShowing = true
            }.onFailure {
                logger.e("failed to add sidebar view: ", it)
            }
        }
    }

    fun removeView(force: Boolean = false) {
        if (!isShowing && !force) return

        logger.d("removeView")
        handler.post {
            runCatching {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
                windowManager.removeViewImmediate(composeView)
                callback.onRemove()
                isShowing = false
            }.onFailure {
                logger.e("failed to remove sidebar view: $it")
            }
        }
    }

    fun updateSidebarPosition() {
        val screenHeight = context.resources.displayMetrics.heightPixels

        sidebarPositionX = sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_X, 1)
        sidebarPositionY = if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
            sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_Y_PORTRAIT, -screenHeight / 6)
        } else {
            0
        }

        val edgeMarginPx = (EDGE_MARGIN_DP * context.resources.displayMetrics.density).roundToInt()
        layoutParams.apply {
            width = LayoutParams.WRAP_CONTENT
            // Dynamic height: tightly wraps apps (capped at max 6 apps + scroll inside Compose)
            height = LayoutParams.WRAP_CONTENT
            gravity = (if (sidebarPositionX >= 0) Gravity.END else Gravity.START) or
                Gravity.CENTER_VERTICAL
            x = edgeMarginPx
            y = sidebarPositionY
        }

        logger.d("updateSidebarPosition: posX=$sidebarPositionX posY=$sidebarPositionY" +
                " gravity=${layoutParams.gravity} lp.x=${layoutParams.x} lp.y=${layoutParams.y}")

        if (isShowing) {
            handler.post {
                runCatching {
                    windowManager.updateViewLayout(composeView, layoutParams)
                }.onFailure { e ->
                    logger.e("failed to updateViewLayout: ", e)
                }
            }
        }
    }

    private fun initComposeView() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        composeView = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@SidebarView)
            setViewTreeSavedStateRegistryOwner(this@SidebarView)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                SidebarTheme {
                    SidebarComposeView(
                        viewModel = viewModel,
                        launchApp = { launchAppInFreeform(it) },
                        closeSidebar = { removeView() },
                        modifier = Modifier
                            .wrapContentHeight()
                            .wrapContentWidth()
                    )
                }
            }
        }
    }

    interface Callback {
        fun onRemove()
    }
}
