package com.libremobileos.freeform.server.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.Drawable
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.util.Slog
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.DisplayInfo
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.InputDevice
import android.view.GestureDetector
import android.view.IRotationWatcher
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.libremobileos.freeform.ILMOFreeformDisplayCallback
import com.libremobileos.freeform.server.Debug.dlog
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.SystemServiceHolder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class FreeformWindow(
    val handler: Handler,
    val context: Context,
    private val appConfig: AppConfig,
    val freeformConfig: FreeformConfig
): TextureView.SurfaceTextureListener, ILMOFreeformDisplayCallback.Stub(), View.OnTouchListener {

    var freeformTaskStackListener: FreeformTaskStackListener? = null
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val windowParams = WindowManager.LayoutParams()
    private val resourceHolder = RemoteResourceHolder(context, FREEFORM_PACKAGE)
    var freeformLayout: ViewGroup? = null
    var freeformRootView: ViewGroup? = null
    var freeformView: TextureView? = null
    private var topBarView: View? = null
    private var bottomBarView: View? = null
    private var pinViewRef: ImageView? = null
    private var aspectRatioViewRef: TextView? = null
    private var aspectRatioMenuView: View? = null
    private var savedSurfaceTexture: SurfaceTexture? = null
    private var isRelayeringForPin = false
    var veilView: ViewGroup? = null
    private var displayId = Display.INVALID_DISPLAY
    var defaultDisplayWidth = context.resources.displayMetrics.widthPixels
    var defaultDisplayHeight = context.resources.displayMetrics.heightPixels
    var defaultDisplayRotation = context.display.rotation
    private val hangUpGestureListener = HangUpGestureListener(this)
    private val defaultDisplayInfo = DisplayInfo()
    private val destroyRunnable = Runnable { destroy("destroyRunnable", true) }
    
    private var appPackageName: String = ""
    private var appIcon: Drawable? = null
    private var isInitialized = false

    private val rotationWatcher = object : IRotationWatcher.Stub() {
        override fun onRotationChanged(rotation: Int) {
            dlog(TAG, "onRotationChanged($rotation)")
            defaultDisplayWidth = context.resources.displayMetrics.widthPixels
            defaultDisplayHeight = context.resources.displayMetrics.heightPixels
            defaultDisplayRotation = context.display.rotation
            measureSize()
            handler.post {
                changeOrientation()
                if (freeformConfig.isHangUp) toHangUp()
                else makeSureFreeformInScreen()
            }
            measureScale()
            LMOFreeformServiceHolder.resizeFreeform(
                this@FreeformWindow,
                freeformConfig.freeformWidth,
                freeformConfig.freeformHeight,
                freeformConfig.densityDpi
            )
            freeformView?.surfaceTexture?.setDefaultBufferSize(
                freeformConfig.freeformWidth,
                freeformConfig.freeformHeight
            )
        }
    }

    companion object {
        private const val TAG = "LMOFreeform/FreeformWindow"
        private const val FREEFORM_PACKAGE = "com.libremobileos.freeform"
        private const val FREEFORM_LAYOUT = "view_freeform"
        private const val WINDOW_DESTROY_WAIT_MS = 10000L
    }

    init {
        if (LMOFreeformServiceHolder.ping()) {
            Slog.i(TAG, "FreeformWindow init")
            extractPackageInfo()
            populateFreeformConfig()
            handler.post {
                if (addFreeformView()) {
                    isInitialized = true
                } else {
                    destroy("init:addFreeform failed")
                }
            }
        } else {
            Slog.e(TAG, "FreeformWindow init failed: service not running")
            destroy("init:service not running")
        }
    }

    override fun onDisplayPaused() {
        //NOT USED
    }

    override fun onDisplayResumed() {
        //NOT USED
    }

    override fun onDisplayStopped() {
        //NOT USED
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        dlog(TAG, "onSurfaceTextureAvailable width:$width height:$height")
        savedSurfaceTexture = surfaceTexture
        if (displayId < 0) {
            LMOFreeformServiceHolder.createDisplay(freeformConfig, appConfig, Surface(surfaceTexture), this)
        }
        surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        if (isRelayeringForPin) {
            // Preserve live SurfaceTexture & Virtual Display while toggling Always-on-Top layer
            return false
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
        //NOT USED
    }

    override fun onDisplayAdd(displayId: Int) {
        Slog.i(TAG, "onDisplayAdd displayId=$displayId, $appConfig")
        handler.post {
            this.displayId = displayId
            freeformTaskStackListener = FreeformTaskStackListener(displayId, this)
            SystemServiceHolder.activityTaskManager.registerTaskStackListener(freeformTaskStackListener)
            if (appConfig.taskId != -1) {
                dlog(TAG, "moving taskId=${appConfig.taskId} to freeform display")
                freeformTaskStackListener!!.taskId = appConfig.taskId
                runCatching {
                    // TODO: find a new way for this since getTaskDescription was removed in fwb commit a7cae90a991e
                    // if (SystemServiceHolder.activityTaskManager.getTaskDescription(appConfig.taskId) == null) {
                    //     throw Exception("stale task")
                    // }
                    SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(appConfig.taskId, displayId)
                }
                .onFailure { e ->
                    Slog.e(TAG, "failed to move task ${appConfig.taskId}: $e, fallback to startApp")
                    startApp()
                }
            } else if (appConfig.userId == -100) {
                if (appConfig.pendingIntent == null) destroy("onDisplayAdd:userId=-100, but pendingIntent is null")
                else {
                    LMOFreeformServiceHolder.startPendingIntent(appConfig.pendingIntent, displayId)
                }
            } else {
                startApp()
            }

            val layout = freeformLayout
            if (layout == null) {
                Slog.e(TAG, "freeformLayout is null")
                destroy("onDisplayAdd:freeformLayout is null")
                return@post
            }
            val arrowBack = resourceHolder.getLayoutChildViewByTag<View>(layout, "arrowBack")
            if (null == arrowBack) {
                Slog.e(TAG, "right&rightScale view is null")
                destroy("onDisplayAdd:backView is null")
                return@post
            }
            arrowBack.setOnClickListener(RightViewClickListener(displayId))
        }
    }

    private fun startApp() {
        if (displayId == Display.INVALID_DISPLAY) {
            Slog.e(TAG, "cannot startApp: displayId not yet set!")
            return
        }
        if (LMOFreeformServiceHolder.startApp(context, appConfig, displayId).not())
            destroy("startApp failed")
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(view: View, event: MotionEvent): Boolean {
        val newEvent = MotionEvent.obtain(event)
        val scaleMatrix = Matrix().apply {
            setScale(freeformConfig.scale, freeformConfig.scale)
        }
        newEvent.transform(scaleMatrix)
        newEvent.setSource(InputDevice.SOURCE_TOUCHSCREEN)
        LMOFreeformServiceHolder.touch(newEvent, displayId)
        newEvent.recycle()
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            FreeformWindowManager.bringWindowToFrontIfNeeded(this)
        }
        return true
    }

    /**
     * get freeform screen dimen / freeform view dimen
     */
    private fun populateFreeformConfig() {
        measureSize()
        measureScale()
        context.display.getDisplayInfo(defaultDisplayInfo)
        val maxRefreshRate = context.display.supportedModes
            .maxOfOrNull { it.refreshRate } ?: defaultDisplayInfo.refreshRate
        freeformConfig.apply {
            refreshRate = maxRefreshRate
            presentationDeadlineNanos = if (maxRefreshRate > 0f) {
                (1_000_000_000L / maxRefreshRate).toLong()
            } else {
                defaultDisplayInfo.presentationDeadlineNanos
            }
            dlog(TAG, "populateFreeformConfig: $this")
        }
    }

    fun measureSize() {
        val isPortrait = defaultDisplayRotation == Surface.ROTATION_0 ||
                defaultDisplayRotation == Surface.ROTATION_180
        freeformConfig.apply {
            height = (defaultDisplayHeight * (if (isPortrait) 0.4 else 0.7)).roundToInt()
            width = if (isPortrait) {
                (defaultDisplayWidth * 0.7).roundToInt()
            } else {
                // Landscape: increase width by 1.6x while preserving aspect ratio base
                val baseWidth = defaultDisplayHeight * defaultDisplayHeight / defaultDisplayWidth
                (baseWidth * 1.6).roundToInt()
            }
            dlog(TAG, "measureSize: isPortrait=$isPortrait width=$width height=$height")
        }
    }

    fun measureScale() {
        freeformConfig.apply {
            // Render virtual display at exact 1:1 physical pixel size matching the TextureView
            // so text/UI inside Sidebar floating windows stays razor-sharp (zero bilinear blur)
            // and halves virtual-display GPU fill-rate overhead.
            scale = 1.0f
            freeformWidth = max(240, width)
            freeformHeight = max(240, height)
            dlog(TAG, "measureScale: 1:1 native scale=$scale freeformWidth=$freeformWidth freeformHeight=$freeformHeight")
        }
    }

    /**
     * Called in system handler
     */
    @SuppressLint("WrongConstant")
    private fun addFreeformView(): Boolean {
        dlog(TAG, "addFreeformView")
        val tmpFreeformLayout = resourceHolder.getLayout(FREEFORM_LAYOUT)!! ?: return false
        freeformLayout = tmpFreeformLayout
        freeformRootView = resourceHolder.getLayoutChildViewByTag<FrameLayout>(tmpFreeformLayout, "freeform_root") ?: return false
        veilView = resourceHolder.getLayoutChildViewByTag<FrameLayout>(tmpFreeformLayout, "veilView") ?: return false
        topBarView = resourceHolder.getLayoutChildViewByTag(tmpFreeformLayout, "topBarView") ?: return false
        bottomBarView = resourceHolder.getLayoutChildViewByTag(tmpFreeformLayout, "bottomBarView") ?: return false
        val moveTouchListener = MoveTouchListener(this)
        topBarView?.setOnTouchListener(moveTouchListener)
        bottomBarView?.setOnTouchListener(moveTouchListener)
        val appIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(tmpFreeformLayout, "appIcon")
        val packageNameView = resourceHolder.getLayoutChildViewByTag<TextView>(tmpFreeformLayout, "packageName")
        val aspectRatioView = resourceHolder.getLayoutChildViewByTag<TextView>(tmpFreeformLayout, "aspectRatioView")
        val maximizeView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "maximizeView")
        val minimizeView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "minimizeView")
        val pinView = resourceHolder.getLayoutChildViewByTag<ImageView>(tmpFreeformLayout, "pinView")
        val hangUpView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "hangUpView")
        val leftScaleView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "leftScaleView")
        val rightScaleView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "rightScaleView")
        val veilAppIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(tmpFreeformLayout, "veilAppIcon")
        if (null == minimizeView || null == leftScaleView || null == rightScaleView
                || null == maximizeView || null == pinView || null == appIconView || null == packageNameView
                || null == veilAppIconView) {
            Slog.e(TAG, "left&leftScale&rightScale view is null")
            destroy("addFreeformView:left&leftScale&rightScale view is null")
            return false
        }
        pinViewRef = pinView
        aspectRatioViewRef = aspectRatioView
        veilAppIconView.setImageDrawable(appIcon)
        appIconView.setImageDrawable(appIcon)
        packageNameView.text = appPackageName
        aspectRatioView?.text = freeformConfig.aspectRatioLabel
        aspectRatioView?.setOnClickListener(AspectRatioClickListener(this))
        minimizeView.setOnClickListener(LeftViewClickListener(this))
        maximizeView.setOnClickListener(MaximizeClickListener(this))
        pinView.setOnClickListener(PinClickListener(this))
        hangUpView?.setOnClickListener(HangUpClickListener(this))
        leftScaleView.setOnTouchListener(ScaleTouchListener(this, false))
        rightScaleView.setOnTouchListener(ScaleTouchListener(this))

        freeformView = FreeformTextureView(context).apply {
            setOnTouchListener(this@FreeformWindow)
            surfaceTextureListener = this@FreeformWindow
        }
        val rootView = freeformRootView ?: return false
        val view = freeformView ?: return false
        rootView.layoutParams = rootView.layoutParams.apply {
            width = freeformConfig.width
            height = freeformConfig.height
        }
        rootView.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        windowParams.apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            // Force HW acceleration inside system_server even when config_avoidGfxAccel=true
            // so TextureView gets a real SurfaceTexture & VirtualDisplay renders the app cleanly.
            privateFlags = WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    WindowManager.LayoutParams.PRIVATE_FLAG_FORCE_HARDWARE_ACCELERATED
            format = PixelFormat.RGBA_8888
            windowAnimations = android.R.style.Animation_Dialog
        }
        // Set initial positioning based on sidebar position
        setSidebarAwarePosition()
        
        runCatching {
            windowManager.addView(freeformLayout, windowParams)
            SystemServiceHolder.windowManager.watchRotation(rotationWatcher, Display.DEFAULT_DISPLAY)
        }.onFailure {
            Slog.e(TAG, "addView failed: $it")
            return false
        }
        freeformLayout?.post { FreeformWindowManager.updateActiveWindowSetting(context) }
        return true
    }

    /**
     * Toggle TRUE Always-on-Top pinning (stays above all other floating & Desktop windows,
     * below keyboard/status bar; does NOT shrink into hang-up mini window).
     */
    fun togglePin() {
        val layout = freeformLayout ?: return
        dismissAspectRatioMenu()
        freeformConfig.isPinned = !freeformConfig.isPinned
        val pinned = freeformConfig.isPinned
        pinViewRef?.apply {
            if (pinned) {
                setColorFilter(Color.parseColor("#80CBC4"), PorterDuff.Mode.SRC_IN)
            } else {
                clearColorFilter()
            }
        }
        val targetType = if (pinned) {
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        if (windowParams.type != targetType) {
            isRelayeringForPin = true
            runCatching {
                val st = savedSurfaceTexture ?: freeformView?.surfaceTexture
                windowManager.removeViewImmediate(layout)
                windowParams.type = targetType
                windowManager.addView(layout, windowParams)
                if (st != null && freeformView != null && freeformView!!.surfaceTexture != st) {
                    freeformView!!.setSurfaceTexture(st)
                }
            }.onFailure { Slog.e(TAG, "togglePin relayer failed: $it") }
            isRelayeringForPin = false
        }
        FreeformWindowManager.markWindowAsFront(getFreeformId())
    }

    fun dismissAspectRatioMenu() {
        aspectRatioMenuView?.let { menu ->
            runCatching { windowManager.removeViewImmediate(menu) }
            aspectRatioMenuView = null
        }
    }

    /**
     * Show Window Aspect Ratio picker matching Shinkai Project:
     * Original / Auto, 16:9, 16:10, 4:3, 1:1, 20:9, 21:9, 18:9, 19.5:9, 3:2, Free.
     * Rendered via dedicated WindowManager overlay (zero PopupMenu BadTokenException risk).
     */
    fun showAspectRatioMenu(anchor: View) {
        if (aspectRatioMenuView != null) {
            dismissAspectRatioMenu()
            return
        }
        val ratios = listOf(
            Triple("Original / Auto", "Auto", 0f),
            Triple("16:9", "16:9", 9f / 16f),
            Triple("16:10", "16:10", 10f / 16f),
            Triple("4:3", "4:3", 3f / 4f),
            Triple("1:1", "1:1", 1f),
            Triple("20:9", "20:9", 9f / 20f),
            Triple("21:9", "21:9", 9f / 21f),
            Triple("18:9", "18:9", 9f / 18f),
            Triple("19.5:9", "19.5:9", 9f / 19.5f),
            Triple("3:2", "3:2", 2f / 3f),
            Triple("Free", "Free", -1f)
        )
        runCatching {
            val density = context.resources.displayMetrics.density
            val dp = { v: Int -> (v * density).roundToInt() }

            val listLayout = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            val titleView = TextView(context).apply {
                text = "Window Aspect Ratio"
                setTextColor(Color.parseColor("#B0BEC5"))
                textSize = 11f
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
            listLayout.addView(titleView)

            ratios.forEach { (title, shortLabel, ratio) ->
                val isSelected = freeformConfig.aspectRatioLabel == shortLabel
                val itemView = TextView(context).apply {
                    text = if (isSelected) "●  $title" else title
                    setTextColor(if (isSelected) Color.parseColor("#80CBC4") else Color.WHITE)
                    textSize = 13f
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    setOnClickListener {
                        dismissAspectRatioMenu()
                        applyAspectRatio(shortLabel, ratio)
                    }
                }
                listLayout.addView(itemView)
            }

            val scrollView = ScrollView(context).apply {
                isVerticalScrollBarEnabled = true
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#EE1E1F22"))
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), Color.parseColor("#33FFFFFF"))
                }
                elevation = dp(10).toFloat()
                addView(listLayout)
                setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        dismissAspectRatioMenu()
                        true
                    } else {
                        false
                    }
                }
            }

            val anchorLoc = IntArray(2)
            anchor.getLocationOnScreen(anchorLoc)
            val menuW = dp(176)
            val menuH = min(dp(340), (defaultDisplayHeight * 0.72f).roundToInt())
            val menuX = (anchorLoc[0] - menuW / 2).coerceIn(dp(8), max(dp(8), defaultDisplayWidth - menuW - dp(8)))
            val menuY = (anchorLoc[1] + anchor.height + dp(4)).coerceIn(dp(8), max(dp(8), defaultDisplayHeight - menuH - dp(8)))

            val menuLp = WindowManager.LayoutParams().apply {
                type = if (freeformConfig.isPinned) {
                    WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
                } else {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                }
                width = menuW
                height = menuH
                gravity = Gravity.TOP or Gravity.START
                x = menuX
                y = menuY
                flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                privateFlags = WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY
                format = PixelFormat.TRANSLUCENT
            }
            windowManager.addView(scrollView, menuLp)
            aspectRatioMenuView = scrollView
        }.onFailure { Slog.e(TAG, "showAspectRatioMenu failed: $it") }
    }

    fun applyAspectRatio(shortLabel: String, ratio: Float) {
        val rootView = freeformRootView ?: return
        val fv = freeformView ?: return
        freeformConfig.aspectRatio = ratio
        freeformConfig.aspectRatioLabel = shortLabel
        aspectRatioViewRef?.text = shortLabel
        if (freeformConfig.isHangUp) return

        val maxW = (defaultDisplayWidth * 0.92f).roundToInt()
        val maxH = (defaultDisplayHeight * 0.84f).roundToInt()
        val minDim = 260

        when {
            ratio == 0f -> {
                measureSize()
            }
            ratio > 0f -> {
                val isLandscapeScreen = defaultDisplayWidth > defaultDisplayHeight
                val effectiveRatio = if (isLandscapeScreen && ratio < 1f) (1f / ratio) else ratio
                var newH = freeformConfig.height.coerceIn(minDim, maxH)
                var newW = (newH * effectiveRatio).roundToInt()
                if (newW > maxW) {
                    newW = maxW
                    newH = (newW / effectiveRatio).roundToInt().coerceIn(minDim, maxH)
                } else if (newW < minDim) {
                    newW = minDim
                    newH = (newW / effectiveRatio).roundToInt().coerceIn(minDim, maxH)
                }
                freeformConfig.width = newW
                freeformConfig.height = newH
            }
            else -> {
                // Free: keep current dimensions, unlock freeform drag resize
                return
            }
        }

        rootView.layoutParams = rootView.layoutParams.apply {
            width = freeformConfig.width
            height = freeformConfig.height
        }
        measureScale()
        LMOFreeformServiceHolder.resizeFreeform(
            this,
            freeformConfig.freeformWidth,
            freeformConfig.freeformHeight,
            freeformConfig.densityDpi
        )
        fv.surfaceTexture?.setDefaultBufferSize(
            freeformConfig.freeformWidth,
            freeformConfig.freeformHeight
        )
        makeSureFreeformInScreen()
        FreeformWindowManager.updateActiveWindowSetting(context)
    }

    /**
     * Called in system handler
     */
    @SuppressLint("ClickableViewAccessibility")
    fun handleHangUp() {
        val rootView = freeformRootView ?: return
        val layout = freeformLayout ?: return
        val topBar = topBarView ?: return
        val bottomBar = bottomBarView ?: return
        val view = freeformView ?: return
        
        if (freeformConfig.isHangUp) {
            windowParams.apply {
                x = freeformConfig.notInHangUpX
                y = freeformConfig.notInHangUpY
                flags = flags or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            }
            rootView.layoutParams.apply {
                width = freeformConfig.width
                height = freeformConfig.height
            }
            windowManager.updateViewLayout(layout, windowParams)
            topBar.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            freeformConfig.isHangUp = false
            view.setOnTouchListener(this)
            FreeformWindowManager.updateActiveWindowSetting(context)
        } else {
            freeformConfig.notInHangUpX = windowParams.x
            freeformConfig.notInHangUpY = windowParams.y
            toHangUp()
            topBar.visibility = View.GONE
            bottomBar.visibility = View.GONE
            freeformConfig.isHangUp = true
            FreeformWindowManager.updateActiveWindowSetting(context)
            val gestureDetector = GestureDetector(context, hangUpGestureListener)
            view.setOnTouchListener { _, event ->
                gestureDetector.onTouchEvent(event)
                if (event.action == MotionEvent.ACTION_UP) makeSureFreeformInScreen()
                true
            }
        }
    }

    /**
     * Called in system handler
     */
    fun toHangUp() {
        val rootView = freeformRootView ?: return
        val layout = freeformLayout ?: return
        
        windowParams.apply {
            x = (defaultDisplayWidth / 2 - freeformConfig.hangUpWidth / 2)
            y = -(defaultDisplayHeight / 2 - freeformConfig.hangUpHeight / 2)
            flags = flags xor WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        }
        rootView.layoutParams = rootView.layoutParams.apply {
            width = freeformConfig.hangUpWidth
            height = freeformConfig.hangUpHeight
        }
        runCatching { windowManager.updateViewLayout(layout, windowParams) }.onFailure { Slog.e(TAG, "$it") }
    }

    /**
     * Called in uiHandler
     */
    fun makeSureFreeformInScreen() {
        val rootView = freeformRootView ?: return
        
        if (!freeformConfig.isHangUp) {
            val maxWidth = defaultDisplayWidth
            val maxHeight = (defaultDisplayHeight * 0.9).roundToInt()
            if (rootView.layoutParams.width > maxWidth || rootView.layoutParams.height > maxHeight) {
                rootView.layoutParams = rootView.layoutParams.apply {
                    width = min(rootView.width, maxWidth)
                    height = min(rootView.height, maxHeight)
                }
            }
        }
        if (windowParams.x < -(defaultDisplayWidth / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.x, -(defaultDisplayWidth / 2), 300, true, this)
        else if (windowParams.x > (defaultDisplayWidth / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.x, (defaultDisplayWidth / 2), 300, true, this)
        if (windowParams.y < -(defaultDisplayHeight / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.y, -(defaultDisplayHeight / 2), 300, false, this)
        else if (windowParams.y > (defaultDisplayHeight / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.y, (defaultDisplayHeight / 2), 300, false, this)
        FreeformWindowManager.updateActiveWindowSetting(context)
    }

    /**
     * Change freeform orientation
     * Called in system handler
     */
    fun changeOrientation() {
        val rootView = freeformRootView ?: return
        
        rootView.layoutParams = rootView.layoutParams.apply {
            width = if (freeformConfig.isHangUp) freeformConfig.hangUpWidth else freeformConfig.width
            height = if (freeformConfig.isHangUp) freeformConfig.hangUpHeight else freeformConfig.height
        }
        FreeformWindowManager.updateActiveWindowSetting(context)
    }

    fun getFreeformId(): String {
        return "${appConfig.packageName},${appConfig.activityName},${appConfig.userId}"
    }

    fun matchesPackage(packageName: String, userId: Int): Boolean {
        return appConfig.packageName == packageName && appConfig.userId == userId
    }

    fun isActiveOverlayForTaskbar(): Boolean {
        if (freeformConfig.isHangUp) return false
        val density = context.resources.displayMetrics.density
        val chromeExtraPx = (52f * density).roundToInt()
        val totalHeight = freeformLayout?.height?.takeIf { it > 0 }
            ?: (freeformConfig.height + chromeExtraPx)
        // windowParams.y is centered relative to display height (default Gravity.CENTER).
        val bottomPx = (defaultDisplayHeight / 2) + windowParams.y + (totalHeight / 2)
        val taskbarPx = (56f * density).roundToInt()
        val marginPx = (4f * density).roundToInt()
        return bottomPx >= (defaultDisplayHeight - taskbarPx - marginPx)
    }

    /**
     * Un-hang (if minimized to edge) and raise this live floating window above sibling overlays
     * while preserving its SurfaceTexture and virtual display.
     */
    fun bringToFront() {
        handler.post {
            if (!isInitialized) return@post
            if (freeformConfig.isHangUp) {
                handleHangUp()
            }
            val layout = freeformLayout ?: return@post
            isRelayeringForPin = true
            runCatching {
                val st = savedSurfaceTexture ?: freeformView?.surfaceTexture
                windowManager.removeViewImmediate(layout)
                windowManager.addView(layout, windowParams)
                if (st != null && freeformView != null && freeformView!!.surfaceTexture != st) {
                    freeformView!!.setSurfaceTexture(st)
                }
            }.onFailure { Slog.e(TAG, "bringToFront relayer failed: $it") }
            isRelayeringForPin = false
            FreeformWindowManager.markWindowAsFront(getFreeformId())
            makeSureFreeformInScreen()
        }
    }

    fun close() {
        dlog(TAG, "close()")
        val taskId = freeformTaskStackListener?.taskId ?: -1
        if (taskId == -1) {
            destroy("window.close() no taskId")
            return
        }
        runCatching {
            SystemServiceHolder.activityTaskManager.removeTask(taskId)
            removeView()
        }.onFailure { exception ->
            Slog.e(TAG, "removeTask failed: ", exception)
            destroy("window.close() fallback")
        }
    }

    fun removeView(runDestroy: Boolean = true) {
        dlog(TAG, "removeView($runDestroy)")
        handler.removeCallbacks(destroyRunnable)
        handler.post { dismissAspectRatioMenu() }
        
        freeformLayout?.let { layout ->
            handler.post {
                runCatching {
                    if (layout.isAttachedToWindow) {
                        windowManager.removeViewImmediate(layout)
                        dlog(TAG, "removeView success")
                    }
                }.onFailure { exception ->
                    Slog.e(TAG, "removeView failed $exception")
                }
            }
        }
        
        // wait for onTaskRemoved(), but take it into our own hands in case its never triggered.
        if (runDestroy)
            handler.postDelayed(destroyRunnable, WINDOW_DESTROY_WAIT_MS)
    }

    fun destroy(callReason: String, shouldRemoveTask: Boolean = false) {
        Slog.i(TAG, "destroy ${getFreeformId()}, displayId=$displayId callReason: $callReason")
        
        if (!isInitialized) {
            Slog.w(TAG, "destroy called on uninitialized window")
            return
        }
        
        removeView(false)
        handler.removeCallbacks(destroyRunnable)
        
        freeformTaskStackListener?.let {
            SystemServiceHolder.activityTaskManager.unregisterTaskStackListener(it)
        }
        
        runCatching {
            SystemServiceHolder.windowManager.removeRotationWatcher(rotationWatcher)
        }.onFailure {
            Slog.e(TAG, "Failed to remove rotation watcher", it)
        }
        
        LMOFreeformServiceHolder.releaseFreeform(this)
        FreeformWindowManager.removeWindow(getFreeformId())
        
        freeformTaskStackListener?.taskId?.let {
            if (it != -1 && shouldRemoveTask) {
                Slog.i(TAG, "destroy: remove taskId $it again")
                runCatching { SystemServiceHolder.activityTaskManager.removeTask(it) }
            }
        }
        
        isInitialized = false
    }
    
    private fun extractPackageInfo() {
        try {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(appConfig.packageName, 0)
            appPackageName = pm.getApplicationLabel(ai).toString()
            appIcon = pm.getApplicationIcon(ai)
        } catch (e: Exception) {
            Slog.e(TAG, "Failed to retrieve app info: ${e.message}")
            appPackageName = ""
            appIcon = null
        }
    }
    
    private fun setSidebarAwarePosition() {
        val isLandscape = defaultDisplayWidth > defaultDisplayHeight
        val windowWidth = freeformConfig.width
        val windowHeight = freeformConfig.height
        val density = context.resources.displayMetrics.density
        val margin = 80 // pixels from edge
        // Cascade each concurrent floating window by +36 dp X/Y so multiple windows never stack
        // invisibly on top of each other.
        val cascadeSlot = FreeformWindowManager.getWindowCount() % 4
        val cascadeStepPx = (36f * density).roundToInt()
        val cascadeOffset = cascadeSlot * cascadeStepPx
        val maxX = max(0, (defaultDisplayWidth - windowWidth) / 2 - 16)
        val maxY = max(0, (defaultDisplayHeight - windowHeight) / 2 - 16)

        windowParams.apply {
            if (isLandscape) {
                val baseX = -(defaultDisplayWidth / 2) + (windowWidth / 2) + margin
                val baseY = -cascadeStepPx
                x = (baseX + cascadeOffset).coerceIn(-maxX, maxX)
                y = (baseY + cascadeOffset).coerceIn(-maxY, maxY)
            } else {
                val baseX = -cascadeStepPx / 2
                val baseY = -(defaultDisplayHeight / 8)
                x = (baseX + cascadeOffset).coerceIn(-maxX, maxX)
                y = (baseY + cascadeOffset).coerceIn(-maxY, maxY)
            }
        }

        val mode = if (isLandscape) "landscape (left side)" else "portrait (center)"
        dlog(TAG, "Orientation-aware positioning: $mode, slot=$cascadeSlot, windowX=${windowParams.x}, windowY=${windowParams.y}, screenSize=${defaultDisplayWidth}x${defaultDisplayHeight}")
    }
    
    private fun setDefaultPosition() {
        // Use the same left side positioning as default
        setSidebarAwarePosition()
    }
}
