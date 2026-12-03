package am.amsoft.carmode

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Prefs {
    const val NAVI_PKG = "ru.yandex.yandexnavi"
    const val MUSIC_PKG = "ru.yandex.music"
    const val DEFAULT_DEVICE = "HandsFreeLink"

    private const val FILE = "carmode"
    private const val MAX_LOG_LINES = 40

    private fun sp(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun deviceName(c: Context): String = sp(c).getString("device", DEFAULT_DEVICE) ?: DEFAULT_DEVICE
    fun setDeviceName(c: Context, v: String) = sp(c).edit().putString("device", v.trim()).apply()

    const val MUSIC_OFF = "off"
    const val MUSIC_BACKGROUND = "background"  // play without showing Yandex Music

    fun musicMode(c: Context): String = when (sp(c).getString("musicMode", null)) {
        MUSIC_OFF -> MUSIC_OFF
        null -> if (sp(c).getBoolean("music", true)) MUSIC_BACKGROUND else MUSIC_OFF
        else -> MUSIC_BACKGROUND   // includes the removed "open" mode
    }
    fun setMusicMode(c: Context, v: String) = sp(c).edit().putString("musicMode", v).apply()

    fun closeNavi(c: Context) = sp(c).getBoolean("close", true)
    fun setCloseNavi(c: Context, v: Boolean) = sp(c).edit().putBoolean("close", v).apply()

    fun log(c: Context, msg: String) {
        val ts = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(Date())
        val lines = (listOf("$ts  $msg") + readLog(c).lines()).filter { it.isNotBlank() }.take(MAX_LOG_LINES)
        sp(c).edit().putString("log", lines.joinToString("\n")).apply()
        android.util.Log.i("CarMode", msg)
    }

    fun readLog(c: Context): String = sp(c).getString("log", "") ?: ""
}
