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
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var btnPermission: Button
    private lateinit var btnA11y: Button
    private lateinit var btnRestricted: Button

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
        root.addView(btnA11y)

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

        root.addView(CheckBox(this).apply {
            text = "Включать Яндекс Музыку"
            isChecked = Prefs.music(this@MainActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setMusic(this@MainActivity, v) }
        })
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
        status.text = buildString {
            appendLine(if (bt) "✅ Доступ к Bluetooth есть" else "❌ Нет доступа к Bluetooth")
            appendLine(if (a11y) "✅ Сервис включён" else "❌ Сервис выключен")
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
