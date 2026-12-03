package am.amsoft.carmode

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.app.ActivityManager
import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lives as long as the accessibility service is enabled. Being an accessibility service gives it
 * the two things this needs: it may start activities from the background, and it may press the
 * "Force stop" button in Settings to close Yandex Navigator.
 */
class CarModeService : AccessibilityService() {

    companion object {
        const val ACTION_TEST_CONNECT = "am.amsoft.carmode.TEST_CONNECT"
        const val ACTION_TEST_DISCONNECT = "am.amsoft.carmode.TEST_DISCONNECT"

        private const val CONNECT_DELAY_MS = 3_000L      // let the car's audio profile come up
        private const val DISCONNECT_DELAY_MS = 5_000L   // ignore short Bluetooth drops
        private const val FORCE_STOP_TIMEOUT_MS = 10_000L

        @Volatile var running = false
            private set
    }

    private enum class Step { IDLE, FIND_FORCE_STOP, CONFIRM, DISMISS_CARD }

    private val handler = Handler(Looper.getMainLooper())
    private var carConnected = false
    private var closeOnUnlock = false
    private var step = Step.IDLE
    private var stepDeadline = 0L
    private var stepStarted = 0L
    private var scrolls = 0
    private var swiped = false
    private var scrollAction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
    private var lastDistance = Int.MAX_VALUE
    private var cardLabels = ArrayDeque<String>()
    private var lastRect: Rect? = null
    private var swipeAttempts = 0
    private var swipedAt = 0L

    private val closeRunnable = Runnable { closeNavigator() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> if (isCar(intent)) onCarConnected()
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (isCar(intent)) onCarDisconnected()
                Intent.ACTION_USER_PRESENT -> if (closeOnUnlock) {
                    closeOnUnlock = false
                    Prefs.log(context, "Телефон разблокирован — закрываю Навигатор")
                    handler.postDelayed({ closeNavigator() }, 1_000)
                }
            }
        }
    }

    /** Test broadcasts come only from our own MainActivity, so this one stays not exported. */
    private val testReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_TEST_CONNECT -> {
                    Prefs.log(context, "Тест: подключение")
                    carConnected = false   // a test must always run, even after an earlier test
                    onCarConnected()
                }
                ACTION_TEST_DISCONNECT -> { Prefs.log(context, "Тест: отключение"); onCarDisconnected() }
            }
        }
    }

    override fun onServiceConnected() {
        running = true
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // EXPORTED is required: ACL_* broadcasts are sent by the Bluetooth app (uid 1002), not
        // by the system, and a NOT_EXPORTED receiver silently drops them. They are protected
        // broadcasts, so no other app can fake them.
        registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        val testFilter = IntentFilter().apply {
            addAction(ACTION_TEST_CONNECT)
            addAction(ACTION_TEST_DISCONNECT)
        }
        registerReceiver(testReceiver, testFilter, Context.RECEIVER_NOT_EXPORTED)
        Prefs.log(this, "Сервис запущен, жду «${Prefs.deviceName(this)}»")
    }

    override fun onDestroy() {
        running = false
        runCatching { unregisterReceiver(receiver) }
        runCatching { unregisterReceiver(testReceiver) }
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onInterrupt() {}

    // ---------------------------------------------------------------- Bluetooth

    private fun isCar(intent: Intent): Boolean {
        val device: BluetoothDevice = intent.getParcelableExtra(
            BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
        ) ?: return false
        val name = try { device.name } catch (e: SecurityException) {
            Prefs.log(this, "Нет разрешения Bluetooth — не могу прочитать имя устройства")
            null
        } ?: return false
        val match = name.contains(Prefs.deviceName(this), ignoreCase = true)
        if (match) Prefs.log(this, "${intent.action?.substringAfterLast('.')}: $name")
        return match
    }

    private fun onCarConnected() {
        handler.removeCallbacks(closeRunnable)
        closeOnUnlock = false
        if (carConnected) {
            Prefs.log(this, "Уже подключено — пропускаю")
            return
        }
        carConnected = true

        when (Prefs.musicMode(this)) {
            Prefs.MUSIC_OPEN -> {
                // Open Yandex Music so Play surely reaches it, then put Navigator on top.
                handler.postDelayed({ launch(Prefs.MUSIC_PKG) }, CONNECT_DELAY_MS)
                handler.postDelayed({ playMusic() }, CONNECT_DELAY_MS + 3_000)
                handler.postDelayed({ launch(Prefs.NAVI_PKG) }, CONNECT_DELAY_MS + 4_500)
            }
            Prefs.MUSIC_BACKGROUND -> {
                // Music never shows its screen; Play goes to the last used player.
                handler.postDelayed({ launch(Prefs.NAVI_PKG) }, CONNECT_DELAY_MS)
                handler.postDelayed({ playMusic() }, CONNECT_DELAY_MS + 2_000)
            }
            else -> handler.postDelayed({ launch(Prefs.NAVI_PKG) }, CONNECT_DELAY_MS)
        }
    }

    private fun onCarDisconnected() {
        carConnected = false
        handler.removeCallbacksAndMessages(null)
        mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        if (Prefs.closeNavi(this)) handler.postDelayed(closeRunnable, DISCONNECT_DELAY_MS)
    }

    // ---------------------------------------------------------------- Launch & music

    private fun launch(pkg: String) {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            Prefs.log(this, "Приложение $pkg не установлено")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { startActivity(intent) }
            .onSuccess { Prefs.log(this, "Запущен $pkg") }
            .onFailure { Prefs.log(this, "Не удалось запустить $pkg: ${it.message}") }
    }

    private var browser: MediaBrowser? = null

    /**
     * Connects to Yandex Music's MediaBrowserService (what Android Auto uses) and presses Play,
     * so the right app plays even if another player was used last. Falls back to a Play key.
     */
    private fun playMusic() {
        browser?.disconnect()
        val component = android.content.ComponentName(
            Prefs.MUSIC_PKG, "${Prefs.MUSIC_PKG}.common.media.mediabrowser.MusicBrowserService"
        )
        var done = false
        val fallback = Runnable {
            if (done) return@Runnable
            done = true
            mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            Prefs.log(this, "Play отправлен системной кнопкой")
        }
        browser = MediaBrowser(this, component, object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                if (done) return
                done = true
                handler.removeCallbacks(fallback)
                val b = browser ?: return
                MediaController(this@CarModeService, b.sessionToken).transportControls.play()
                Prefs.log(this@CarModeService, "Яндекс Музыка включена в фоне")
                handler.postDelayed({ b.disconnect() }, 3_000)
            }
            override fun onConnectionFailed() {
                Prefs.log(this@CarModeService, "Яндекс Музыка не дала подключиться")
                handler.removeCallbacks(fallback)
                fallback.run()
            }
        }, null)
        handler.postDelayed(fallback, 6_000)
        runCatching { browser?.connect() }.onFailure { fallback.run() }
    }

    private fun mediaKey(code: Int) {
        val am = getSystemService(AudioManager::class.java)
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }

    // ---------------------------------------------------------------- Closing Navigator

    private fun closeNavigator() {
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            closeOnUnlock = true
            Prefs.log(this, "Экран заблокирован — закрою Навигатор после разблокировки")
            return
        }
        Prefs.log(this, "Закрываю Навигатор")
        performGlobalAction(GLOBAL_ACTION_HOME)
        handler.postDelayed({
            // Enough when Navigator has no foreground service; Force stop below covers the rest.
            getSystemService(ActivityManager::class.java).killBackgroundProcesses(Prefs.NAVI_PKG)

            step = Step.FIND_FORCE_STOP
            stepStarted = SystemClock.uptimeMillis()
            stepDeadline = stepStarted + FORCE_STOP_TIMEOUT_MS
            val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${Prefs.NAVI_PKG}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
            startActivity(details)
            handler.postDelayed(tick, 800)
        }, 700)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Settings on Android 17 is Jetpack Compose and does not reliably send events,
        // so the force-stop steps are driven by the polling loop in tick() instead.
    }

    private val tick = object : Runnable {
        override fun run() {
            if (step == Step.IDLE) return
            if (SystemClock.uptimeMillis() > stepDeadline) {
                finishClose("тайм-аут, кнопку не нашёл (шаг $step, окно: ${rootInActiveWindow?.packageName})")
                return
            }
            handleStep()
            if (step != Step.IDLE) handler.postDelayed(this, 400)
        }
    }

    private fun handleStep() {
        val roots = buildList {
            rootInActiveWindow?.let { add(it) }
            windows.mapNotNullTo(this) { it.root }
        }
        when (step) {
            Step.FIND_FORCE_STOP -> {
                val btn = roots.firstNotNullOfOrNull { findForceStop(it) } ?: return
                val target = clickable(btn)
                if (!btn.isEnabled || !target.isEnabled) {
                    // Settings enables the button only after it has checked whether the app runs.
                    if (SystemClock.uptimeMillis() - stepStarted < 2_500) return
                    Prefs.log(this, "Навигатор уже остановлен")
                    startDismissCard()
                    return
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) step = Step.CONFIRM
            }
            Step.CONFIRM -> {
                val ok = roots.firstNotNullOfOrNull { r ->
                    r.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull()
                        ?: findByText(r, "OK") ?: findByText(r, "ОК")
                } ?: return
                if (clickable(ok).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    Prefs.log(this, "Навигатор остановлен")
                    startDismissCard()
                }
            }
            Step.DISMISS_CARD -> dismissCardStep(roots)
            Step.IDLE -> {}
        }
    }

    // ---------------------------------------------------------------- Recents card

    /** Force stop leaves Navigator's card in Recents; swipe it away like a person would. */
    private fun startDismissCard() {
        step = Step.DISMISS_CARD
        // The Settings card is the App info page this service opened itself.
        cardLabels = ArrayDeque(listOf(appLabel("com.android.settings", "Settings"), appLabel(Prefs.NAVI_PKG, "Yandex Navi"),
            appLabel(Prefs.MUSIC_PKG, "Yandex Music")))
        resetCardSearch()
        stepDeadline = SystemClock.uptimeMillis() + 15_000
        handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_RECENTS) }, 500)
    }

    private fun appLabel(pkg: String, fallback: String) = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(fallback)

    private fun resetCardSearch() {
        scrolls = 0
        swiped = false
        scrollAction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        lastDistance = Int.MAX_VALUE
        lastRect = null
        swipeAttempts = 0
    }

    /** Current card is gone (or absent): move to the next label, or finish. */
    private fun nextCard(result: String) {
        Prefs.log(this, result)
        cardLabels.removeFirstOrNull()
        resetCardSearch()
        if (cardLabels.isEmpty()) finishClose("Готово")
    }

    private fun dismissCardStep(roots: List<AccessibilityNodeInfo>) {
        val launcher = roots.filter { it.packageName?.contains("launcher") == true }
        if (launcher.isEmpty()) {
            // Recents is not on screen yet, or something left it: never act on another app's screen.
            if (scrolls > 0 || swiped) finishClose("Недавние закрылись, прерываю")
            return
        }
        val label = cardLabels.firstOrNull() ?: return finishClose("Готово")

        val card = launcher.firstNotNullOfOrNull { findCard(it, label) }
        if (card == null) {
            if (swiped) { nextCard("Карточка «$label» убрана из недавних"); return }
            // Older cards sit off screen: scroll the carousel towards them.
            val scroller = launcher.firstNotNullOfOrNull { findScrollable(it) }
            // Our cards are the most recent ones, so they are never far away; do not wander off.
            if (scroller == null || scrolls >= 3 ||
                !scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                nextCard("Карточки «$label» в недавних нет")
                return
            }
            scrolls++
            return
        }
        val r = Rect().also { card.getBoundsInScreen(it) }
        val screenW = resources.displayMetrics.widthPixels
        if (r.left < 0 || r.right > screenW || r.width() < screenW / 3) {
            // Partly off screen: scroll until it is centred, turning back if we move away from it.
            val distance = kotlin.math.abs(r.centerX() - screenW / 2)
            if (distance >= lastDistance) {
                scrollAction = if (scrollAction == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            }
            lastDistance = distance
            android.util.Log.d("CarMode", "card $label $r dir=$scrollAction")
            launcher.firstNotNullOfOrNull { findScrollable(it) }?.performAction(scrollAction)
            if (++scrolls > 15) nextCard("Не смог докрутить до карточки «$label»")
            return
        }
        // Swipe only once the carousel has stopped moving: a card that slides under the finger
        // ignores the gesture.
        if (r != lastRect) { lastRect = r; return }
        if (swiped && SystemClock.uptimeMillis() - swipedAt < 1_500) return  // animation running
        if (swipeAttempts >= 3) { nextCard("Не смог смахнуть карточку «$label»"); return }
        swiped = true
        swipeAttempts++
        swipedAt = SystemClock.uptimeMillis()
        val path = Path().apply {
            moveTo(r.exactCenterX(), r.exactCenterY())
            lineTo(r.exactCenterX(), 0f)
        }
        dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 250)).build(),
            null, null
        )
    }

    private fun findCard(node: AccessibilityNodeInfo?, label: String, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 40) return null
        if (node.viewIdResourceName?.endsWith(":id/snapshot") == true &&
            node.contentDescription?.toString()?.startsWith(label, ignoreCase = true) == true
        ) return node
        for (i in 0 until node.childCount) findCard(node.getChild(i), label, depth + 1)?.let { return it }
        return null
    }

    private fun findScrollable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 40) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) findScrollable(node.getChild(i), depth + 1)?.let { return it }
        return null
    }

    private val forceStopLabels = listOf("force stop", "принудительно остановить", "остановить")

    private fun findForceStop(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        forceStopLabels.firstNotNullOfOrNull { label -> findByText(root, label) }

    /**
     * Walks the whole tree: findAccessibilityNodeInfosByText() returns nothing for Jetpack Compose
     * screens, which is what Settings is on Android 17.
     */
    private fun findByText(node: AccessibilityNodeInfo?, label: String, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 60) return null
        val t = (node.text ?: node.contentDescription)?.toString()?.trim()
        if (t != null && t.equals(label, ignoreCase = true)) return node
        for (i in 0 until node.childCount) {
            findByText(node.getChild(i), label, depth + 1)?.let { return it }
        }
        return null
    }

    private fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var n: AccessibilityNodeInfo? = node
        while (n != null && !n.isClickable) n = n.parent
        return n ?: node
    }

    private fun finishClose(result: String) {
        step = Step.IDLE
        Prefs.log(this, result)
        // Our own card needs no swipe: an app may remove its own tasks from Recents.
        runCatching {
            getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
        }
        handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 600)
    }
}
