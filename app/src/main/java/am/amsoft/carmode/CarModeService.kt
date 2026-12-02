package am.amsoft.carmode

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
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

    private enum class Step { IDLE, FIND_FORCE_STOP, CONFIRM }

    private val handler = Handler(Looper.getMainLooper())
    private var carConnected = false
    private var closeOnUnlock = false
    private var step = Step.IDLE
    private var stepDeadline = 0L
    private var stepStarted = 0L

    private val closeRunnable = Runnable { closeNavigator() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> if (isCar(intent)) onCarConnected()
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (isCar(intent)) onCarDisconnected()
                ACTION_TEST_CONNECT -> { Prefs.log(context, "Тест: подключение"); onCarConnected() }
                ACTION_TEST_DISCONNECT -> { Prefs.log(context, "Тест: отключение"); onCarDisconnected() }
                Intent.ACTION_USER_PRESENT -> if (closeOnUnlock) {
                    closeOnUnlock = false
                    Prefs.log(context, "Телефон разблокирован — закрываю Навигатор")
                    handler.postDelayed({ closeNavigator() }, 1_000)
                }
            }
        }
    }

    override fun onServiceConnected() {
        running = true
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(ACTION_TEST_CONNECT)
            addAction(ACTION_TEST_DISCONNECT)
        }
        registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        Prefs.log(this, "Сервис запущен, жду «${Prefs.deviceName(this)}»")
    }

    override fun onDestroy() {
        running = false
        runCatching { unregisterReceiver(receiver) }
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
        if (carConnected) return
        carConnected = true

        if (Prefs.music(this)) {
            handler.postDelayed({ launch(Prefs.MUSIC_PKG) }, CONNECT_DELAY_MS)
            handler.postDelayed({ playMusic() }, CONNECT_DELAY_MS + 3_000)
            handler.postDelayed({ launch(Prefs.NAVI_PKG) }, CONNECT_DELAY_MS + 4_500)
        } else {
            handler.postDelayed({ launch(Prefs.NAVI_PKG) }, CONNECT_DELAY_MS)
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

    private fun playMusic() {
        // PLAY (not PLAY_PAUSE) is idempotent, so sending it two ways cannot toggle music off.
        mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val i = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(Prefs.MUSIC_PKG)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, KeyEvent.KEYCODE_MEDIA_PLAY))
            runCatching { sendBroadcast(i) }
        }
        Prefs.log(this, "Отправлена команда Play")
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
                    finishClose("Навигатор уже остановлен")
                    return
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) step = Step.CONFIRM
            }
            Step.CONFIRM -> {
                val ok = roots.firstNotNullOfOrNull { r ->
                    r.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull()
                        ?: findByText(r, "OK") ?: findByText(r, "ОК")
                } ?: return
                if (clickable(ok).performAction(AccessibilityNodeInfo.ACTION_CLICK)) finishClose("Навигатор остановлен")
            }
            Step.IDLE -> {}
        }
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
        handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 600)
    }
}
