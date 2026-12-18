package com.realnaymul.prohorbell

import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.media.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.*

data class Block(val start: Int, val end: Int, val interval: Int, val days: Int)

object Store {
    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("prohor", Context.MODE_PRIVATE)
    fun blocks(c: Context): MutableList<Block> {
        val s = prefs(c).getString("blocks", null) ?: return mutableListOf(Block(8 * 60, 23 * 60, 15, 127))
        val a = JSONArray(s)
        return MutableList(a.length()) { i ->
            val o = a.getJSONObject(i)
            Block(o.getInt("s"), o.getInt("e"), o.getInt("i"), o.getInt("d"))
        }
    }
    fun saveBlocks(c: Context, list: List<Block>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("s", it.start).put("e", it.end).put("i", it.interval).put("d", it.days)) }
        prefs(c).edit().putString("blocks", a.toString()).apply()
    }
}

object Bell {
    private const val CH = "bell"

    private fun pending(c: Context): PendingIntent = PendingIntent.getBroadcast(
        c, 0, Intent(c, BellReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun nextTime(c: Context, from: Long): Long? {
        val blocks = Store.blocks(c)
        for (d in 0..7) {
            val day = Calendar.getInstance().apply {
                timeInMillis = from
                add(Calendar.DAY_OF_YEAR, d)
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            val dow = day.get(Calendar.DAY_OF_WEEK)
            var best: Long? = null
            for (b in blocks) {
                if (b.days and (1 shl (dow - 1)) == 0) continue
                var m = ((b.start + b.interval - 1) / b.interval) * b.interval
                while (m <= b.end) {
                    val t = day.timeInMillis + m * 60_000L
                    if (t > from) {
                        if (best == null || t < best) best = t
                        break
                    }
                    m += b.interval
                }
            }
            if (best != null) return best
        }
        return null
    }

    fun schedule(c: Context) {
        val p = Store.prefs(c)
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pending(c))
        if (!p.getBoolean("on", false)) { p.edit().putLong("next", 0).apply(); return }
        val from = max(System.currentTimeMillis(), p.getLong("pause", 0) - 1)
        val t = nextTime(c, from)
        if (t == null) { p.edit().putLong("next", 0).apply(); return }
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pending(c))
        else
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pending(c))
        p.edit().putLong("next", t).apply()
    }

    fun shouldSkip(c: Context): Boolean {
        val p = Store.prefs(c)
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        fun on(k: String) = p.getBoolean(k, true)
        if (on("m_call") && (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION)) return true
        val f = nm.currentInterruptionFilter
        if (on("m_dnd") && f != NotificationManager.INTERRUPTION_FILTER_ALL && f != NotificationManager.INTERRUPTION_FILTER_UNKNOWN) return true
        if (on("m_air") && Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1) return true
        if (on("m_silent") && am.ringerMode == AudioManager.RINGER_MODE_SILENT) return true
        if (on("m_vib") && am.ringerMode == AudioManager.RINGER_MODE_VIBRATE) return true
        if (on("m_rec") && am.activeRecordingConfigurations.isNotEmpty()) return true
        return false
    }

    fun playDing(c: Context, done: () -> Unit = {}) {
        val vol = Store.prefs(c).getInt("vol", 60) / 100f
        val rate = 44100
        val n = (rate * 1.5).toInt()
        val buf = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() / rate
            val env = exp(-3.0 * t) * min(1.0, t / 0.005)
            val v = (sin(2 * PI * 880 * t) + 0.35 * sin(2 * PI * 1760 * t) + 0.15 * sin(2 * PI * 2640 * t)) / 1.5 * env
            buf[i] = (v * 32767 * 0.9).toInt().toShort()
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(n * 2)
            .build()
        track.write(buf, 0, n)
        track.setVolume(vol)
        track.play()
        Handler(Looper.getMainLooper()).postDelayed({
            try { track.release() } catch (e: Exception) { }
            done()
        }, 1800)
    }

    @Suppress("DEPRECATION")
    fun vibrate(c: Context) {
        val v = c.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        v.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    fun notify(c: Context) {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CH) == null) {
            val ch = NotificationChannel(CH, "Bell", NotificationManager.IMPORTANCE_DEFAULT)
            ch.setSound(null, null)
            ch.enableVibration(false)
            nm.createNotificationChannel(ch)
        }
        val open = PendingIntent.getActivity(c, 1, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(c, CH)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Prohor Bell")
            .setContentText("Is what I'm doing right now what I planned?")
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter(60_000L)
            .build()
        try { nm.notify(1, n) } catch (e: SecurityException) { }
    }
}

class BellReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val p = Store.prefs(c)
        val pr = goAsync()
        var async = false
        try {
            val active = p.getBoolean("on", false) && System.currentTimeMillis() >= p.getLong("pause", 0)
            Bell.schedule(c)
            if (active && !Bell.shouldSkip(c)) {
                Bell.notify(c)
                if (p.getBoolean("vibOnly", false)) Bell.vibrate(c)
                else { Bell.playDing(c) { pr.finish() }; async = true }
            }
        } catch (e: Exception) { }
        if (!async) pr.finish()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { Bell.schedule(c) }
}

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private val p by lazy { Store.prefs(this) }
    private val dayNames = arrayOf("Sat", "Sun", "Mon", "Tue", "Wed", "Thu", "Fri")
    private val dayDow = intArrayOf(7, 1, 2, 3, 4, 5, 6)
    private val intervals = intArrayOf(5, 10, 15, 20, 30, 60)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(40))
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        Bell.schedule(this)
        build()
    }

    private fun refresh() { Bell.schedule(this); root.post { build() } }

    private fun build() {
        root.removeAllViews()
        val now = System.currentTimeMillis()
        addTitle("Prohor Bell", 26f)

        root.addView(Switch(this).apply {
            text = "Bell ON"
            textSize = 20f
            isChecked = p.getBoolean("on", false)
            setOnCheckedChangeListener { _, v -> p.edit().putBoolean("on", v).apply(); refresh() }
        })
        val next = p.getLong("next", 0)
        val pause = p.getLong("pause", 0)
        addText(when {
            !p.getBoolean("on", false) -> "Bell is off"
            next == 0L -> "No upcoming bell (check time blocks)"
            else -> "Next bell: " + fmt(next)
        })
        if (pause > now) {
            addText("Paused until " + fmt(pause))
            addButton("Resume now") { p.edit().putLong("pause", 0).apply(); refresh() }
        } else {
            addButton("Pause 1 hour") { p.edit().putLong("pause", now + 3_600_000L).apply(); refresh() }
        }

        addTitle("Time blocks", 18f)
        val blocks = Store.blocks(this)
        blocks.forEachIndexed { idx, bl ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply {
                text = "${hm(bl.start)}–${hm(bl.end)} · every ${bl.interval} min\n${days(bl.days)}"
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(this).apply {
                text = "Delete"
                isAllCaps = false
                setOnClickListener { blocks.removeAt(idx); Store.saveBlocks(this@MainActivity, blocks); refresh() }
            })
            root.addView(row)
        }
        addButton("+ Add time block") { addBlock() }

        addTitle("Bell sound", 18f)
        addText("Volume")
        root.addView(SeekBar(this).apply {
            max = 100
            progress = p.getInt("vol", 60)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) { p.edit().putInt("vol", v).apply() }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        addButton("Test sound") { Bell.playDing(this) }
        addText("If it is too quiet, also raise the phone's Alarm volume.")
        addToggle("Vibrate only (no sound)", "vibOnly", false)

        addTitle("Don't ring during", 18f)
        addToggle("Calls (phone, WhatsApp, Messenger)", "m_call", true)
        addToggle("Do Not Disturb", "m_dnd", true)
        addToggle("Flight mode", "m_air", true)
        addToggle("Silent mode", "m_silent", true)
        addToggle("Vibrate mode", "m_vib", true)
        addToggle("Recording (mic in use)", "m_rec", true)

        addTitle("Setup for on-time bells", 18f)
        val am = getSystemService(ALARM_SERVICE) as AlarmManager
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
            addButton("Allow exact alarms") { tryStart(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))) }
        addButton("Turn off battery optimization") { tryStart(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
        addButton("Open app settings") { tryStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        addText("Redmi/Xiaomi: enable Autostart, and set Battery saver to No restrictions.")

        root.addView(TextView(this).apply {
            text = "\nProhor Bell v1.0 · Created by MD NAYMUL ISLAM (realNaymul)"
            textSize = 12f
            setTextColor(0xFF888888.toInt())
            gravity = Gravity.CENTER
        })
    }

    private fun addBlock() {
        TimePickerDialog(this, { _, h1, m1 ->
            TimePickerDialog(this, { _, h2, m2 ->
                val labels = intervals.map { "Every $it min" }.toTypedArray()
                AlertDialog.Builder(this).setTitle("Bell interval").setItems(labels) { _, w ->
                    val checked = BooleanArray(7) { true }
                    AlertDialog.Builder(this).setTitle("Days")
                        .setMultiChoiceItems(dayNames, checked) { _, i, v -> checked[i] = v }
                        .setPositiveButton("Save") { _, _ ->
                            val s = h1 * 60 + m1
                            val e = h2 * 60 + m2
                            var mask = 0
                            for (i in 0 until 7) if (checked[i]) mask = mask or (1 shl (dayDow[i] - 1))
                            if (e <= s || mask == 0) {
                                Toast.makeText(this, "End must be after start, and pick at least one day", Toast.LENGTH_LONG).show()
                            } else {
                                val list = Store.blocks(this)
                                list.add(Block(s, e, intervals[w], mask))
                                Store.saveBlocks(this, list)
                                refresh()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }.show()
            }, 23, 0, false).apply { setTitle("End time") }.show()
        }, 8, 0, false).apply { setTitle("Start time") }.show()
    }

    private fun days(mask: Int): String {
        if (mask == 127) return "Every day"
        return dayNames.indices.filter { mask and (1 shl (dayDow[it] - 1)) != 0 }.joinToString(", ") { dayNames[it] }
    }
    private fun hm(m: Int): String {
        val h = m / 60
        val mm = m % 60
        val h12 = if (h % 12 == 0) 12 else h % 12
        return String.format(Locale.US, "%d:%02d %s", h12, mm, if (h < 12) "AM" else "PM")
    }
    private fun fmt(t: Long): String = SimpleDateFormat("EEE h:mm a", Locale.getDefault()).format(t)
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun tryStart(i: Intent) { try { startActivity(i) } catch (e: Exception) { Toast.makeText(this, "Not available on this phone", Toast.LENGTH_SHORT).show() } }

    private fun addTitle(t: String, size: Float) {
        root.addView(TextView(this).apply { text = t; textSize = size; setPadding(0, dp(18), 0, dp(6)); setTypeface(typeface, android.graphics.Typeface.BOLD) })
    }
    private fun addText(t: String) {
        root.addView(TextView(this).apply { text = t; textSize = 15f; setPadding(0, dp(4), 0, dp(4)) })
    }
    private fun addButton(t: String, f: () -> Unit) {
        root.addView(Button(this).apply { text = t; isAllCaps = false; setOnClickListener { f() } })
    }
    private fun addToggle(label: String, key: String, def: Boolean) {
        root.addView(Switch(this).apply {
            text = label
            textSize = 16f
            isChecked = p.getBoolean(key, def)
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, v -> p.edit().putBoolean(key, v).apply() }
        })
    }
}
