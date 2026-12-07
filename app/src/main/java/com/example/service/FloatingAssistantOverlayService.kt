package com.example.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.routines.UserPreferencesRepository
import com.example.routines.UserPrefsState
import com.example.ui.GlassmorphicFloatingOrb
import com.example.ui.VoiceOverlayActivity
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.OmniVoiceTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/**
 * Lightweight, zero-mic-idle system overlay service rendering a draggable, edge-snapping
 * Compose Material 3 glassmorphic orb that adapts live to Light/Dark themes.
 * Tapping launches the translucent VoiceOverlayActivity on demand over any app.
 */
class FloatingAssistantOverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner {

    companion object {
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context): Boolean {
            if (!Settings.canDrawOverlays(context)) return false
            val intent = Intent(context, FloatingAssistantOverlayService::class.java)
            context.startService(intent)
            return true
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingAssistantOverlayService::class.java))
        }
    }

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private var windowManager: WindowManager? = null
    private var overlayView: ComposeView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private lateinit var prefsRepository: UserPreferencesRepository

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performAttach()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        prefsRepository = UserPreferencesRepository(applicationContext)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager

        if (!Settings.canDrawOverlays(this) || windowManager == null) {
            stopSelf()
            return
        }

        attachOverlayBubble()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (overlayView == null) {
            attachOverlayBubble()
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Re-snap horizontally on screen rotation or foldable state change
        snapOrbToNearestEdge()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun attachOverlayBubble() {
        val wm = windowManager ?: return
        val metrics = resources.displayMetrics
        val marginPx = (14 * metrics.density).roundToInt()

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (metrics.widthPixels - (78 * metrics.density).roundToInt()).coerceAtLeast(marginPx)
            y = (metrics.heightPixels * 0.42f).roundToInt()
        }
        layoutParams = params

        val composeView = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@FloatingAssistantOverlayService)
            setViewTreeSavedStateRegistryOwner(this@FloatingAssistantOverlayService)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)

            setContent {
                val prefs by prefsRepository.userPrefsFlow.collectAsStateWithLifecycle(initialValue = UserPrefsState())
                val themeMode = AppThemeMode.fromKey(prefs.themeMode)

                OmniVoiceTheme(themeMode = themeMode) {
                    GlassmorphicFloatingOrb(
                        size = 58.dp,
                        isPulsing = true,
                        testTagName = "system_floating_glass_orb",
                        modifier = Modifier
                            .padding(6.dp)
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onTap = { launchVoiceOverlay() },
                                    onLongPress = { stopSelf() }
                                )
                            }
                            .pointerInput(Unit) {
                                detectDragGestures(
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        moveOrbBy(dragAmount.x.roundToInt(), dragAmount.y.roundToInt())
                                    },
                                    onDragEnd = { snapOrbToNearestEdge() },
                                    onDragCancel = { snapOrbToNearestEdge() }
                                )
                            }
                    )
                }
            }
        }

        runCatching {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            wm.addView(composeView, params)
            overlayView = composeView
            _isRunning.value = true
        }.onFailure {
            stopSelf()
        }
    }

    private fun moveOrbBy(dx: Int, dy: Int) {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        val wm = windowManager ?: return
        val metrics = resources.displayMetrics
        val viewWidth = view.width.takeIf { it > 0 } ?: (70 * metrics.density).roundToInt()
        val viewHeight = view.height.takeIf { it > 0 } ?: (70 * metrics.density).roundToInt()

        params.x = (params.x + dx).coerceIn(0, (metrics.widthPixels - viewWidth).coerceAtLeast(0))
        params.y = (params.y + dy).coerceIn(
            (32 * metrics.density).roundToInt(),
            (metrics.heightPixels - viewHeight - (48 * metrics.density).roundToInt()).coerceAtLeast(0)
        )
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun snapOrbToNearestEdge() {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        val wm = windowManager ?: return
        val metrics = resources.displayMetrics
        val marginPx = (10 * metrics.density).roundToInt()
        val viewWidth = view.width.takeIf { it > 0 } ?: (70 * metrics.density).roundToInt()
        val centerX = params.x + viewWidth / 2
        params.x = if (centerX < metrics.widthPixels / 2) {
            marginPx
        } else {
            (metrics.widthPixels - viewWidth - marginPx).coerceAtLeast(marginPx)
        }
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun launchVoiceOverlay() {
        val intent = Intent(this, VoiceOverlayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(VoiceOverlayActivity.EXTRA_AUTO_LISTEN, true)
        }
        runCatching { startActivity(intent) }
    }

    override fun onDestroy() {
        _isRunning.value = false
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        overlayView?.let { view ->
            runCatching { windowManager?.removeViewImmediate(view) }
        }
        overlayView = null
        layoutParams = null
        super.onDestroy()
    }
}
