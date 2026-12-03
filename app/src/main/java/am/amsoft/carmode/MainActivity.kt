package am.amsoft.carmode

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var btnPermission: Button
    private lateinit var btnA11y: Button
    private lateinit var btnRestricted: Button
    private lateinit var btnNotif: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (handleTestIntent(intent)) return

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }

        status = TextView(this).apply { textSize = 16f }
        root.addView(status)

        btnPermission = button("1. Разрешить доступ к Bluetooth") {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        }
        btnRestricted = button("2. Разрешить ограниченные настройки (если пункт 3 серый)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        btnA11y = button("3. Включить CarMode в «Специальных возможностях»") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        root.addView(btnPermission)
        root.addView(btnRestricted)
        btnNotif = button("4. Дать доступ к уведомлениям (чтобы включать музыку в фоне)") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        root.addView(btnA11y)
        root.addView(btnNotif)

        root.addView(label("Имя Bluetooth автомобиля (часть имени):"))
        val name = EditText(this).apply {
            setText(Prefs.deviceName(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
        }
        root.addView(name)
        root.addView(button("Сохранить имя") {
            Prefs.setDeviceName(this, name.text.toString().ifBlank { Prefs.DEFAULT_DEVICE })
            refresh()
        })

        root.addView(label("Яндекс Музыка при подключении:"))
        val modes = listOf(
            Prefs.MUSIC_BACKGROUND to "Включать в фоне (открывается только Навигатор)",
            Prefs.MUSIC_OFF to "Не включать музыку",
        )
        val group = RadioGroup(this)
        modes.forEachIndexed { i, (mode, title) ->
            group.addView(RadioButton(this).apply {
                id = i + 1
                text = title
                isChecked = Prefs.musicMode(this@MainActivity) == mode
            })
        }
        group.setOnCheckedChangeListener { _, id -> Prefs.setMusicMode(this, modes[id - 1].first) }
        root.addView(group)

        root.addView(CheckBox(this).apply {
            text = "Закрывать Навигатор при отключении"
            isChecked = Prefs.closeNavi(this@MainActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setCloseNavi(this@MainActivity, v) }
        })

        val tests = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tests.addView(button("Тест: сел в машину") { sendTest(CarModeService.ACTION_TEST_CONNECT) },
            LinearLayout.LayoutParams(0, -2, 1f))
        tests.addView(button("Тест: вышел") { sendTest(CarModeService.ACTION_TEST_DISCONNECT) },
            LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(tests)

        root.addView(label("Журнал:"))
        log = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 12f }
        root.addView(log)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleTestIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) refresh()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        refresh()
    }

    /** `adb shell am start -n am.amsoft.carmode/.MainActivity --es test connect|disconnect` */
    private fun handleTestIntent(i: Intent?): Boolean {
        val action = when (i?.getStringExtra("test")) {
            "connect" -> CarModeService.ACTION_TEST_CONNECT
            "disconnect" -> CarModeService.ACTION_TEST_DISCONNECT
            else -> return false
        }
        sendTest(action)
        finish()
        return true
    }

    private fun sendTest(action: String) {
        sendBroadcast(Intent(action).setPackage(packageName))
        moveTaskToBack(true)
    }

    private fun refresh() {
        val bt = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val a11y = isServiceEnabled()
        btnPermission.visibility = if (bt) View.GONE else View.VISIBLE
        btnRestricted.visibility = if (a11y) View.GONE else View.VISIBLE
        btnA11y.visibility = if (a11y) View.GONE else View.VISIBLE
        val notif = getSystemService(android.app.NotificationManager::class.java)
            .isNotificationListenerAccessGranted(ComponentName(this, MediaListener::class.java))
        btnNotif.visibility = if (notif) View.GONE else View.VISIBLE
        status.text = buildString {
            appendLine(if (bt) "✅ Доступ к Bluetooth есть" else "❌ Нет доступа к Bluetooth")
            appendLine(if (a11y) "✅ Сервис включён" else "❌ Сервис выключен")
            appendLine(if (notif) "✅ Доступ к уведомлениям есть" else "❌ Нет доступа к уведомлениям (музыка в фоне)")
            appendLine("Жду устройство: «${Prefs.deviceName(this@MainActivity)}»")
            if (bt && a11y) append("Всё готово — можно ехать 🚗")
        }
        log.text = Prefs.readLog(this)
    }

    private fun isServiceEnabled(): Boolean {
        val me = ComponentName(this, CarModeService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        return enabled.split(':').any { it.equals(me, ignoreCase = true) }
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
    }
}
