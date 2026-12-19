package moe.kiwi.thinkos

import android.app.Activity
import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.FrameMetrics
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import moe.kiwi.thinkos.core.Mode
import moe.kiwi.thinkos.core.SleepTaps
import moe.kiwi.thinkos.device.SleepBacklight
import moe.kiwi.thinkos.device.windowBrightness
import android.view.WindowManager
import android.view.Window
import moe.kiwi.thinkos.core.OnboardingPolicy
import moe.kiwi.thinkos.core.Theme
import moe.kiwi.thinkos.plugin.PluginPage
import moe.kiwi.thinkos.plugin.PluginWidget
import moe.kiwi.thinkos.service.KioskService
import moe.kiwi.thinkos.shell.CrashRecovery
import moe.kiwi.thinkos.shell.KioskPolicy
import moe.kiwi.thinkos.shell.KioskState
import moe.kiwi.thinkos.ui.ThinkStage
import moe.kiwi.thinkos.ui.LegalDialog
import moe.kiwi.thinkos.ui.UpdateDialog
import moe.kiwi.thinkos.ui.MiracastModuleDialog
import moe.kiwi.thinkos.ui.PluginConsentDialog
import moe.kiwi.thinkos.ui.NativeTouchConfirmation
import moe.kiwi.thinkos.ui.Palette
import moe.kiwi.thinkos.ui.SleepIntroView
import moe.kiwi.thinkos.ui.readableButtons
import org.json.JSONObject

class MainActivity : Activity(), RuntimeHost.Observer {
    private lateinit var host: RuntimeHost
    private lateinit var stage: ThinkStage
    private lateinit var sleepCurtain: View
    private lateinit var root: FrameLayout
    private var sleepIntro: SleepIntroView? = null
    private var sleeping = false
    private var sleepTaps: SleepTaps? = null
    private var sleepTouchStream = false
    private var normalTouchStream = false
    private var sleepForeground = false
    private var displayBrightness = 1f
    private var appliedScreenBrightness = Float.NaN
    private var lastBrightnessApplyAt = 0L
    private val brightnessHandler = Handler(Looper.getMainLooper())
    private val applyBrightness = Runnable { commitScreenBrightness() }
    private fun commitScreenBrightness() {
        if (isFinishing || isDestroyed) return
        val target = displayBrightness
        if (appliedScreenBrightness == target && window.attributes.screenBrightness == target) return
        appliedScreenBrightness = target
        lastBrightnessApplyAt = android.os.SystemClock.uptimeMillis()
        window.attributes = window.attributes.apply { screenBrightness = target }
    }
    private fun updateSleepBacklight() {
        SleepBacklight.set(this, sleeping && sleepForeground && hasWindowFocus() &&
            displayBrightness <= 0.03f && host.system.sleepBacklightVerified)
    }
    private var maintenance: AlertDialog? = null
    private var diagnosticDialog: AlertDialog? = null
    private var legal: LegalDialog? = null
    private var updates: UpdateDialog? = null
    private var miracastModule: MiracastModuleDialog? = null
    private var miracastRevision: Long? = null
    private var pluginConsent: PluginConsentDialog? = null
    private lateinit var kiosk: KioskPolicy
    private var reportedDrawn = false
    private var catalogDrawReported = false
    private var clockFrameReported = false
    private var clockFrameListener: Window.OnFrameMetricsAvailableListener? = null
    private var lastLocale: java.util.Locale = java.util.Locale.getDefault()
    private var storageRequest: Long? = null
    private var foreignLaunchPending = false
    private val hideBarsAgain = Runnable { if (!isFinishing && !isDestroyed && KioskState.ownsForegroundTask(taskId)) immersive() }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (BuildConfig.DEBUG) {
            TouchInjection.sink = { event -> dispatchTouchEvent(event) }
            TouchInjection.legalState = { legal?.debugState() ?: "{}" }
            TouchInjection.updateState = { updates?.debugState() ?: "{}" }
        }
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        immersive()
        // A keyboard brings Android's navigation bar (with a Back arrow) up and leaves it there when the keyboard goes away, because
        // the window keeps focus and so never asks for the bars to be hidden again. Ask again once it is gone.
        @Suppress("DEPRECATION")
        window.decorView.setOnSystemUiVisibilityChangeListener { visibility ->
            if (visibility and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION == 0) {
                window.decorView.removeCallbacks(hideBarsAgain)
                window.decorView.postDelayed(hideBarsAgain, 400)
            }
        }
        if (!(application as ThinkApplication).updateGuard.allowsRuntime) {
            setContentView(View(this).apply { setBackgroundColor(android.graphics.Color.BLACK) })
            return
        }
        host = (application as ThinkApplication).runtime
        kiosk = KioskPolicy(this)
        // Reading /sdcard/Music needs a runtime permission; as Device Owner we grant it without a dialog.
        kiosk.grantStorageRead()
        host.store.update { it.copy(safeMode = CrashRecovery.isSafeMode(this)) }
        stage = ThinkStage(this, host.store, host.router, { host.sensors.touch(fromStage = true) }, { showMaintenance() }, host.pageEvents, host::openSettings)
        stage.onStartupClockDraw = ::awaitStartupClockFrame
        stage.onPractice = host::practiceCompleted
        sleepCurtain = View(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        root = FrameLayout(this).apply { addView(stage); addView(sleepCurtain) }
        setContentView(root)
        stage.viewTreeObserver.addOnDrawListener(object : android.view.ViewTreeObserver.OnDrawListener {
            private var drawn = false
            override fun onDraw() {
                if (drawn) return
                drawn = true
                stage.post {
                    if (stage.viewTreeObserver.isAlive) stage.viewTreeObserver.removeOnDrawListener(this)
                    (application as ThinkApplication).updateGuard.frame()
                    host.plugins.registryAfterFirstFrame()
                    host.linkAfterFirstFrame()
                }
            }
        })
        host.observe(this)
        host.start()
        if (intent.hasCategory(Intent.CATEGORY_HOME) && !homeKeepsSetup()) host.router.homeKey()
        startForegroundService(Intent(this, KioskService::class.java))
        Log.i("ThinkOS", "Activity created; orientation=${resources.configuration.orientation}")
    }

    override fun onResume() {
        super.onResume()
        if (!::host.isInitialized) return
        sleepForeground = true
        updateSleepBacklight()
        KioskState.noteResumed(taskId)
        if (BuildConfig.DEBUG) TouchInjection.stageState = { stage.debugState().toString() }
        if (KioskState.returningBeforeTimeout()) host.sensors.touch()
        if (storageRequest == null) KioskState.maintenanceUntil = 0 else KioskState.allowSystemSettings()
        immersive()
        KioskState.leaveForeign()
        KioskState.foreignFromSetup = false
        KioskState.setupForeignTarget = null
        kiosk.apply(this, host.system.kioskLock, host.system.panelEnabled)   // coming back from Android's settings locks again
        if (BuildConfig.DEBUG) moe.kiwi.thinkos.perf.InputTrace.window(window)
        stage.start()
        host.replayPractice()
        host.foreignPanel.sync()
    }
    override fun onPause() {
        if (!::host.isInitialized) { super.onPause(); return }
        sleepForeground = false
        sleepTaps?.reset()
        updateSleepBacklight()
        pluginConsent?.dismiss()
        miracastModule?.dismiss()
        dismissSleepIntro()
        if (BuildConfig.DEBUG && KioskState.ownsForegroundTask(taskId)) TouchInjection.stageState = null
        KioskState.notePaused(taskId)
        if (BuildConfig.DEBUG) moe.kiwi.thinkos.perf.InputTrace.window(null)
        stage.stop()
        host.foreignPanel.sync()
        super.onPause()
    }
    override fun onDestroy() {
        brightnessHandler.removeCallbacks(applyBrightness)
        clockFrameListener?.let(window::removeOnFrameMetricsAvailableListener)
        clockFrameListener = null
        if (BuildConfig.DEBUG) { TouchInjection.sink = null; TouchInjection.legalState = null; TouchInjection.updateState = null }
        if (!::host.isInitialized) { super.onDestroy(); return }
        // An Activity cannot leave Lua suspended on a permission dialog it is no longer able to show.
        storageRequest?.let(host::storagePermissionHostClosed)
        storageRequest = null
        SleepBacklight.set(this, false)
        host.removeObserver(this)
        maintenance?.dismiss()
        diagnosticDialog?.dismiss()
        legal?.dismiss()
        updates?.dismiss()
        miracastModule?.dismiss()
        pluginConsent?.dismiss()
        super.onDestroy()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::host.isInitialized) return
        miracastModule?.dismiss()
        stage.requestLayout()
        if (newConfig.locales[0] != lastLocale) { lastLocale = newConfig.locales[0]; host.localeChanged() }
        Log.i("ThinkOS", "Configuration changed without Activity recreation: ${newConfig.orientation}")
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!::host.isInitialized) return
        // The Home key always means "take me home": it also leaves the settings page, an app's page and the control sheet.
        if (intent.hasCategory(Intent.CATEGORY_HOME)) {
            onSystemHome()
            if (!homeKeepsSetup()) host.router.homeKey()
        }
        if (BuildConfig.DEBUG && intent.hasExtra("debug.orientation")) {
            requestedOrientation = moe.kiwi.thinkos.core.DeviceOrientation.forced(intent.getIntExtra("debug.orientation", android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR))
        }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::host.isInitialized) return
        if (!hasFocus) sleepTaps?.reset()
        updateSleepBacklight()
        if (hasFocus) {
            host.takeSleepIntro()?.let(::onSleepIntro)
            immersive()
            if (KioskState.mayRelock()) kiosk.relock(this, host.system.kioskLock)
        }
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) sleepTouchStream = sleeping
        if (sleeping || sleepTouchStream) {
            sleepTouchStream = action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL
            val taps = sleepTaps
            when (action) {
                MotionEvent.ACTION_DOWN -> if (event.pointerCount == 1 && event.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN))
                    taps?.begin(event.getPointerId(0), event.x, event.y, event.eventTime)
                MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1) {
                    repeat(event.historySize) { taps?.move(event.getPointerId(0), event.getHistoricalX(it), event.getHistoricalY(it)) }
                    taps?.move(event.getPointerId(0), event.x, event.y)
                } else taps?.cancelGesture()
                MotionEvent.ACTION_UP -> if (event.pointerCount == 1 &&
                    taps?.end(event.getPointerId(0), event.x, event.y, event.eventTime) == true) host.sensors.wakeFromTouch()
                else -> taps?.cancelGesture()
            }
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) {
            normalTouchStream = true
            if (::host.isInitialized) host.sensors.touch()
            if (sleeping) return true
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) normalTouchStream = false
        return super.dispatchTouchEvent(event)
    }
    /** Back peels one layer off what is over the page sequence; on the sequence itself it does nothing (ADR-040). */
    @Deprecated("Kiosk keeps the device on its home page")
    override fun onBackPressed() {
        if (sleepIntro != null) dismissSleepIntro() else if (::stage.isInitialized && !sleeping) stage.back()
    }
    override fun onSleepIntro(confirmed: () -> Unit): Boolean {
        if (sleeping || isFinishing || isDestroyed || !KioskState.ownsForegroundTask(taskId)) return false
        dismissSleepIntro()
        stage.closePanel()
        val intro = SleepIntroView(this, host.store.current.theme, confirm = { dismissSleepIntro(); confirmed() }, cancel = ::dismissSleepIntro)
        sleepIntro = intro
        root.addView(intro, root.indexOfChild(sleepCurtain))
        stage.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        nativeWindowsChanged()
        return true
    }
    private fun dismissSleepIntro() {
        val intro = sleepIntro ?: return
        sleepIntro = null
        root.removeView(intro)
        stage.importantForAccessibility = if (sleeping) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        nativeWindowsChanged()
    }
    override fun onUnattended() = dismissSleepIntro()

    private fun immersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }
    override fun onDeckLayout() { stage.layoutChanged() }
    override fun onCatalog(pages: List<PluginPage>, widgets: List<PluginWidget>) {
        stage.updateCatalog(pages, widgets)
        if (!reportedDrawn && pages.isNotEmpty()) {
            reportedDrawn = true
            stage.post {
                reportFullyDrawn()
                catalogDrawReported = true
                if (clockFrameReported) stage.warmStartupWallpaper()
            }
        }
    }
    private fun awaitStartupClockFrame(frameMillis: Long) {
        if (clockFrameReported || clockFrameListener != null) return
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val vsyncMillis = metrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP) / 1_000_000
            if (clockFrameListener == null || vsyncMillis < frameMillis || metrics.getMetric(FrameMetrics.TOTAL_DURATION) <= 0L) {
                return@OnFrameMetricsAvailableListener
            }
            clockFrameListener?.let(window::removeOnFrameMetricsAvailableListener)
            clockFrameListener = null
            if (vsyncMillis != frameMillis) return@OnFrameMetricsAvailableListener
            clockFrameReported = true
            if (BuildConfig.DEBUG) Log.i("ThinkOS", "Startup clock frame: $vsyncMillis")
            if (catalogDrawReported) stage.warmStartupWallpaper()
        }
        clockFrameListener = listener
        window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
    }
    override fun onState(pluginId: String, state: JSONObject) { stage.updatePluginState(pluginId, state) }
    override fun onOrientationRequest(value: Int) {
        requestedOrientation = value
    }
    override fun onKioskPolicy(locked: Boolean, panel: Boolean) { kiosk.apply(this, locked, panel) }
    override fun onPanelClose() { stage.closePanel() }
    override fun onPractice(pluginId: String, name: String?, text: String) {
        if (name == null || host.router.onboardingOpen && host.router.currentPage?.pluginId == pluginId) {
            stage.setPractice(name, text)
        }
    }
    private fun homeKeepsSetup() = OnboardingPolicy.homeKeepsSetup(KioskState.foreignFromSetup, host.router.onboardingOpen)
    override fun onSystemHome() {
        maintenance?.dismiss(); diagnosticDialog?.dismiss(); legal?.dismiss(); updates?.dismiss(); miracastModule?.dismiss(); pluginConsent?.dismiss()
        dismissSleepIntro()
        stage.prepareSystemHome()
    }
    override fun onOpenAndroid(target: String): Boolean {
        if (sleeping) return false
        val action = when (target) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "locale" -> Settings.ACTION_LOCALE_SETTINGS
            "date" -> Settings.ACTION_DATE_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "settings" -> Settings.ACTION_SETTINGS
            else -> return false
        }
        KioskState.setupForeignTarget = if (host.router.onboardingOpen) target else null
        return launchOutside(Intent(action))
    }
    override fun onOpenAndroidApp(packageName: String, result: (Boolean) -> Unit): Boolean {
        if (sleeping) return false
        if (!KioskState.ownsForegroundTask(taskId) || foreignLaunchPending) return false
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null) { showOpenFailure(packageName); result(false); return true }
        return launchOutside(intent, result)
    }

    /**
     * Hands the screen to one of Android's own screens or apps at the user's request (ADR-035). The lock ends first (it would
     * refuse to start another app), ThinkOS's watchdog is told to leave the foreground alone for the configured time, and
     * coming back, by Home or by that timeout, locks again.
     */
    private fun launchOutside(intent: Intent, result: (Boolean) -> Unit = {}): Boolean {
        if (!KioskState.ownsForegroundTask(taskId) || foreignLaunchPending) return false
        foreignLaunchPending = true
        KioskState.foreignFromSetup = host.router.onboardingOpen
        try { host.beforeForeignLaunch() }
        catch (error: RuntimeException) {
            foreignLaunchPending = false; KioskState.foreignFromSetup = false
            Log.w("ThinkOS", "Unable to prepare the media session for an external app", error)
            showOpenFailure(intent.component?.packageName ?: "Android")
            result(false); return true
        }
        KioskState.enterForeign(host.system.appsReturnAfterMillis)
        kiosk.leaveLock(this)
        window.decorView.postDelayed({
            if (isFinishing || isDestroyed || !KioskState.ownsForegroundTask(taskId)) {
                if (KioskState.foregroundTaskId == taskId) KioskState.leaveForeign()
                foreignLaunchPending = false; KioskState.foreignFromSetup = false; result(false); return@postDelayed
            }
            var opened = false
            try { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); opened = true }
            catch (error: Exception) {
                Log.w("ThinkOS", "Unable to open $intent", error)
                KioskState.foreignFromSetup = false
                KioskState.leaveForeign()
                kiosk.apply(this, host.system.kioskLock, host.system.panelEnabled)
                showOpenFailure(intent.component?.packageName ?: "Android")
            }
            finally { foreignLaunchPending = false }
            result(opened)
        }, 250)
        return true
    }
    private fun showOpenFailure(packageName: String) {
        val title = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString() }.getOrDefault(packageName)
        android.widget.Toast.makeText(this, getString(R.string.apps_open_failed, title), android.widget.Toast.LENGTH_SHORT).show()
    }
    override fun onSettingsUnavailable() { showMaintenance() }
    override fun onAbout() {
        if (sleeping) return
        if (isFinishing || isDestroyed || legal?.isShowing == true || miracastModule != null) return
        legal = LegalDialog(this, Palette.forTheme(host.store.current.theme)) {
            host.sensors.touch()
            host.router.noteInteraction()
        }.apply {
            setOnDismissListener { legal = null; nativeWindowsChanged(); immersive() }
            show()
        }
        nativeWindowsChanged()
    }
    override fun onRenderSettingsChanged() { stage.refreshSettings() }
    override fun onSleepBacklightSettingChanged() = updateSleepBacklight()
    override fun onPluginConsent(request: moe.kiwi.thinkos.plugin.RegistryConsent, result: (Boolean) -> Unit): Boolean {
        if (sleeping) return false
        if (isFinishing || isDestroyed || !KioskState.ownsForegroundTask(taskId) ||
            !window.decorView.hasWindowFocus() || pluginConsent != null || miracastModule != null ||
            listOf(maintenance, diagnosticDialog, legal, updates).any { it?.isShowing == true }) return false
        val prompt = PluginConsentDialog(this, request, Palette.forTheme(host.store.current.theme)) { accepted ->
            pluginConsent = null
            nativeWindowsChanged()
            immersive()
            if (accepted) { host.sensors.touch(); host.router.noteInteraction() }
            result(accepted)
        }
        pluginConsent = prompt
        return try { prompt.show(); nativeWindowsChanged(); true }
        catch (error: RuntimeException) {
            pluginConsent = null
            nativeWindowsChanged()
            Log.w("ThinkOS", "Cannot show plugin confirmation", error)
            false
        }
    }
    private var pairingDialog: moe.kiwi.thinkos.link.LinkPairingDialog? = null
    override fun onLinkPairing(): Boolean {
        if (isFinishing || isDestroyed || !hasWindowFocus()) return false
        pairingDialog?.dismiss()
        pairingDialog = moe.kiwi.thinkos.link.LinkPairingDialog(this, host.link).also { it.show() }
        return true
    }

    private var localSendDialog: moe.kiwi.thinkos.localsend.LocalSendDialog? = null
    override fun onLocalSendPrompt(): Boolean {
        if (sleeping || isFinishing || isDestroyed || !hasWindowFocus() || !KioskState.ownsForegroundTask(taskId)) return false
        localSendDialog?.dismiss()
        localSendDialog = moe.kiwi.thinkos.localsend.LocalSendDialog(this, host.localsend, Palette.forTheme(host.store.current.theme)).also { it.show() }
        return true
    }

    override fun onLinkIdentify(name: String) {
        if (!isFinishing && !isDestroyed && hasWindowFocus()) android.widget.Toast.makeText(this, name, android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onLinkCapture(): java.util.concurrent.CompletableFuture<android.graphics.Bitmap?>? {
        if (isFinishing || isDestroyed || !hasWindowFocus() || !KioskState.ownsForegroundTask(taskId)) return null
        val content = findViewById<android.view.View>(android.R.id.content)
        if (content.width <= 0 || content.height <= 0 || content.width.toLong() * content.height > 4194304L) return null
        val bitmap = android.graphics.Bitmap.createBitmap(content.width, content.height, android.graphics.Bitmap.Config.ARGB_8888)
        val result = java.util.concurrent.CompletableFuture<android.graphics.Bitmap?>()
        val location = IntArray(2)
        content.getLocationInWindow(location)
        val area = android.graphics.Rect(location[0], location[1], location[0] + content.width, location[1] + content.height)
        try {
            android.view.PixelCopy.request(window, area, bitmap, { status ->
                if (status == android.view.PixelCopy.SUCCESS && hasWindowFocus() && !isDestroyed && KioskState.ownsForegroundTask(taskId)) {
                    if (!result.complete(bitmap)) bitmap.recycle()
                } else {
                    bitmap.recycle()
                    result.complete(null)
                }
            }, content.handler)
        } catch (error: IllegalArgumentException) {
            bitmap.recycle()
            result.complete(null)
        }
        return result
    }

    override fun onLinkAlert(title: String, body: String, ambient: Boolean) { banner(title, body, ambient) }

    override fun onLocalSendNotice(title: String, body: String): Boolean = banner(title, body, false)

    private fun banner(title: String, body: String, ambient: Boolean): Boolean {
        if (sleeping || isFinishing || isDestroyed || !hasWindowFocus() || !KioskState.ownsForegroundTask(taskId)) return false
        val container = findViewById<android.widget.FrameLayout>(android.R.id.content)
        val banner = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER
            setBackgroundColor(Palette.forTheme(host.store.current.theme).bg)
        }
        val iconSize = (resources.displayMetrics.density * 72).toInt()
        if (ambient) banner.addView(android.widget.ImageView(this).apply { setImageResource(android.R.drawable.ic_dialog_info); contentDescription = title }, iconSize, iconSize)
        for ((value, size) in listOf(title to 32f, body to 18f)) if (value.isNotEmpty()) banner.addView(android.widget.TextView(this).apply {
            text = value; textSize = size; gravity = android.view.Gravity.CENTER; setTextColor(Palette.forTheme(host.store.current.theme).primary)
        })
        container.addView(banner, android.widget.FrameLayout.LayoutParams(-1, -2, if (ambient) android.view.Gravity.CENTER else android.view.Gravity.TOP))
        banner.postDelayed({ container.removeView(banner) }, 4000)
        return true
    }

    override fun onUpdates(): Boolean {
        if (sleeping) return false
        if (isFinishing || isDestroyed || !KioskState.ownsForegroundTask(taskId) || miracastModule != null) return false
        if (updates?.isShowing == true) return true
        updates = UpdateDialog(this, Palette.forTheme(host.store.current.theme), host.updates::publicStatus,
            host.updates.changes, host.updates::manual,
            readRepair = { host.updates.repairState.value }, inspectRepair = host.updates::inspectRepair,
            repair = host.updates::repair) {
            host.sensors.touch(); host.router.noteInteraction()
        }.apply { setOnDismissListener { updates = null; nativeWindowsChanged(); immersive() }; show() }
        nativeWindowsChanged()
        return true
    }
    override fun onMiracastFeature(expectedRevision: Long): Boolean {
        if (sleeping) return false
        if (host.settings.revision() != expectedRevision) return false
        if (miracastModule != null) {
            if (miracastRevision == expectedRevision) return true
            miracastModule?.dismiss()
        }
        if (isFinishing || isDestroyed || !KioskState.ownsForegroundTask(taskId) ||
            !window.decorView.hasWindowFocus() || pluginConsent != null ||
            listOf(maintenance, diagnosticDialog, legal, updates).any { it?.isShowing == true }) return false
        val token = host.updates.openMiracastFeature(expectedRevision)
        lateinit var prompt: MiracastModuleDialog
        prompt = MiracastModuleDialog(this, Palette.forTheme(host.store.current.theme), token,
            host.updates.featureState,
            prepare = { tap -> host.updates.prepareMiracastFeature(token, tap) },
            install = { fingerprint, tap -> host.updates.installMiracastFeature(token, fingerprint, tap) },
            revoke = { host.updates.closeMiracastFeature(token) },
            ownsForeground = {
                !isFinishing && !isDestroyed && KioskState.ownsForegroundTask(taskId) &&
                    (miracastModule?.isShowing == true || window.decorView.hasWindowFocus()) &&
                    pluginConsent == null && listOf(maintenance, diagnosticDialog, legal, updates).none { it?.isShowing == true }
            }, changed = { nativeWindowsChanged() },
            interaction = { host.sensors.touch(); host.router.noteInteraction() },
            closed = {
                if (miracastModule === prompt) { miracastModule = null; miracastRevision = null }
                nativeWindowsChanged(); immersive()
            })
        miracastModule = prompt
        miracastRevision = expectedRevision
        return try { prompt.open(); true }
        catch (error: RuntimeException) {
            prompt.dismiss(); Log.w("ThinkOS", "Cannot show casting component prompt", error); false
        }
    }
    override fun onTileAnimation(pluginId: String, name: String) { stage.playTileAnimation(pluginId, name) }
    override fun onLocaleChanged() {
        // A debug locale is process-local. The Activity may own a separate Resources
        // instance from the Application; native dialogs must follow the plugin UI too.
        val locale = java.util.Locale.getDefault()
        if (resources.configuration.locales[0] != locale) {
            @Suppress("DEPRECATION")
            resources.updateConfiguration(android.content.res.Configuration(resources.configuration).apply {
                setLocale(locale)
            }, resources.displayMetrics)
        }
        stage.layoutDirection = if (android.text.TextUtils.getLayoutDirectionFromLocale(locale) == 1)
            android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
        stage.localeChanged()
        legal?.refresh()
        updates?.refresh()
    }
    override fun onStoragePermissionRequest(requestId: Long): Boolean {
        if (sleeping) return false
        if (isFinishing || isDestroyed || storageRequest != null) return false
        storageRequest = requestId
        KioskState.allowSystemSettings() // The watchdog must not cover Android's permission dialog.
        return try {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), STORAGE_PERMISSION_REQUEST)
            true
        } catch (error: RuntimeException) {
            storageRequest = null
            false
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != STORAGE_PERMISSION_REQUEST) return
        val request = storageRequest ?: return
        storageRequest = null
        val index = permissions.indexOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        host.storagePermissionResult(request, index >= 0 && grantResults.getOrNull(index) == PackageManager.PERMISSION_GRANTED)
        if (KioskState.resumed) KioskState.maintenanceUntil = 0
        immersive()
    }
    override fun onDisplayMode(mode: Mode) {
        val next = mode == Mode.SLEEP
        if (next == sleeping) return
        sleeping = next
        sleepTaps = if (sleeping) SleepTaps(ViewConfiguration.get(this).scaledTouchSlop.toFloat(),
            ViewConfiguration.getLongPressTimeout(), host.system.sleepTapDebounce, host.system.sleepTapReset) else null
        if (sleeping) {
            if (normalTouchStream) {
                val now = android.os.SystemClock.uptimeMillis()
                val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                normalTouchStream = false
                sleepTouchStream = true
            }
            dismissSleepIntro()
            stage.interruptForSleep()
            maintenance?.dismiss()
            diagnosticDialog?.dismiss()
            legal?.dismiss()
            updates?.dismiss()
            miracastModule?.dismiss()
            pluginConsent?.dismiss()
        }
        sleepCurtain.visibility = if (sleeping) View.VISIBLE else View.GONE
        stage.importantForAccessibility = if (sleeping) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        updateSleepBacklight()
    }
    override fun onBrightness(value: Float) {
        val next = windowBrightness(value)
        displayBrightness = next
        val now = android.os.SystemClock.uptimeMillis()
        val elapsed = now - lastBrightnessApplyAt
        // Window.setAttributes triggers a synchronous relayoutWindow() Binder IPC that stalls SurfaceFlinger.
        // Coalesce rapid consecutive slider/fade updates to <= 5 Hz while applying initial/final/sleep steps immediately.
        if (sleeping || appliedScreenBrightness.isNaN() || elapsed >= BRIGHTNESS_IPC_INTERVAL_MS) {
            brightnessHandler.removeCallbacks(applyBrightness)
            commitScreenBrightness()
        } else {
            brightnessHandler.removeCallbacks(applyBrightness)
            brightnessHandler.postDelayed(applyBrightness, BRIGHTNESS_IPC_INTERVAL_MS - elapsed)
        }
        if (sleeping && displayBrightness == 0.03f) updateSleepBacklight()
    }
    override fun onError(pluginId: String, message: String) {
        // Failed packages preserve the previous working page. Details are available in maintenance.
        Log.w("ThinkOS", "Plugin error shown in diagnostics: $pluginId")
    }

    private fun nativeDialogTheme() = if (host.store.current.theme == Theme.LIGHT)
        android.R.style.Theme_Material_Light_Dialog_Alert else android.R.style.Theme_Material_Dialog_Alert

    /** The recovery menu is native on purpose: it must work when the settings plugin does not. */
    private fun showMaintenance() {
        if (sleeping) return
        miracastModule?.dismiss()
        if (maintenance?.isShowing == true) return
        val state = host.store.current
        val diagnostics = host.plugins.diagnostics().joinToString("\n") { it.toString() }
        val actions = arrayOf(
            getString(R.string.maintenance_diagnostics), getString(R.string.maintenance_restore_plugins),
            getString(R.string.maintenance_reset_settings), getString(R.string.maintenance_android_settings),
            getString(R.string.maintenance_exit_safe_mode),
            getString(R.string.maintenance_licenses),
            getString(R.string.update_check),
            getString(R.string.maintenance_remove_management),
        )
        val theme = nativeDialogTheme()
        maintenance = AlertDialog.Builder(this, theme).setTitle(getString(R.string.maintenance_title))
            .setItems(actions) { _, index ->
                when (index) {
                    0 -> {
                        val diagnosticTheme = nativeDialogTheme()
                        diagnosticDialog = AlertDialog.Builder(this, diagnosticTheme).setTitle(getString(R.string.maintenance_diag_title))
                            .setMessage(getString(R.string.maintenance_diag_body, BuildConfig.VERSION_NAME, state.attention, state.theme, state.deck.page,
                                if (CrashRecovery.isSafeMode(this)) "✓" else "–", diagnostics))
                            .setPositiveButton(getString(R.string.maintenance_back), null).create().also { dialog ->
                                dialog.setOnDismissListener { diagnosticDialog = null; nativeWindowsChanged(); immersive() }
                                dialog.show(); dialog.readableButtons(diagnosticTheme)
                                nativeWindowsChanged()
                            }
                    }
                    1 -> {
                        host.plugins.restoreFactory()
                        android.widget.Toast.makeText(this, getString(R.string.maintenance_restored), android.widget.Toast.LENGTH_SHORT).show()
                    }
                    2 -> {
                        host.settings.resetAll()
                        android.widget.Toast.makeText(this, getString(R.string.maintenance_settings_reset), android.widget.Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        KioskState.allowSystemSettings()
                        kiosk.release(this)
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    }
                    4 -> {
                        CrashRecovery.clearSafeMode(this)
                        CrashRecovery.schedule(this, 1_000)
                        Process.killProcess(Process.myPid())
                    }
                    5 -> onAbout()
                    6 -> onUpdates()
                    7 -> confirmManagementExit()
                }
            }.setNegativeButton(getString(R.string.maintenance_back), null).create()
        maintenance?.setOnDismissListener { nativeWindowsChanged(); immersive() }
        maintenance?.show()
        maintenance?.readableButtons(theme)
        nativeWindowsChanged()
    }

    /** No Lua, intent, debug command or ordinary click callback can approve
     * this identity change: approval consumes a new native touch release. */
    private fun confirmManagementExit() {
        if (isFinishing || isDestroyed || !KioskState.ownsForegroundTask(taskId)) return
        val theme = nativeDialogTheme()
        val dialog = AlertDialog.Builder(this, theme)
            .setTitle(getString(R.string.maintenance_remove_management))
            .setMessage(getString(R.string.maintenance_remove_management_body))
            .setPositiveButton(getString(R.string.maintenance_remove_management_confirm), null)
            .setNegativeButton(getString(R.string.plugins_cancel), null).create()
        diagnosticDialog = dialog
        var gate: moe.kiwi.thinkos.ui.NativeTouchGate? = null
        dialog.setOnShowListener {
            dialog.readableButtons(theme)
            gate = NativeTouchConfirmation.bind(dialog) {
                if (!KioskState.ownsForegroundTask(taskId) || isFinishing || isDestroyed) return@bind
                dialog.dismiss()
                val outcome = kiosk.surrender(this, host.system.kioskLock, host.system.panelEnabled)
                host.foreignPanel.sync()
                val message = when {
                    !outcome.released -> R.string.maintenance_remove_management_failed
                    !outcome.complete -> R.string.maintenance_remove_management_partial
                    else -> R.string.maintenance_remove_management_done
                }
                val result = AlertDialog.Builder(this, theme)
                    .setTitle(getString(R.string.maintenance_remove_management))
                    .setMessage(getString(message)).setPositiveButton(getString(R.string.maintenance_back), null).create()
                diagnosticDialog = result
                result.setOnDismissListener { if (diagnosticDialog === result) diagnosticDialog = null; nativeWindowsChanged(); immersive() }
                result.show(); result.readableButtons(theme); nativeWindowsChanged()
            }
        }
        dialog.setOnDismissListener { gate?.cancel(); if (diagnosticDialog === dialog) diagnosticDialog = null; nativeWindowsChanged(); immersive() }
        dialog.show(); nativeWindowsChanged()
    }

    private fun nativeWindowsChanged() {
        if (::host.isInitialized) host.updates.nativeWindow(pluginConsent?.dialog?.isShowing == true || sleepIntro != null ||
            listOf(maintenance, diagnosticDialog, legal, updates, miracastModule).any { it?.isShowing == true })
    }

    private companion object {
        const val STORAGE_PERMISSION_REQUEST = 1027
        const val BRIGHTNESS_IPC_INTERVAL_MS = 200L
    }

    /** Debug builds only (set in onCreate): the way the debug receiver puts a touch through exactly the path a finger takes. */
    object TouchInjection {
        @Volatile var sink: ((MotionEvent) -> Unit)? = null
        @Volatile var legalState: (() -> String)? = null
        @Volatile var updateState: (() -> String)? = null
        @Volatile var stageState: (() -> String)? = null
    }
}
