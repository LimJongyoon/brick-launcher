package com.brick.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.view.View
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * The phone's status drawn in the LCD style instead of One UI's status bar (which is hidden
 * while Brick is in front):
 *   `12:34                DND AL07:30 [CAM][MIC][✉3] BT VPN (wifi) 87%`
 * When the screen is too narrow, the least important marks are dropped first.
 */
@SuppressLint("ViewConstructor")
class StatusLine(context: Context, private val font: Typeface) : View(context) {

    var fg = 0; var dim = 0; var bg = 0

    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = font }
    private val box = Paint()
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT }

    private var battery = -1
    private var charging = false
    private var net = ""        // WIFI / DATA / ""
    private var netLevel = 0    // 0..4
    private var vpn = false
    private var bt = false
    private var dnd = false
    private val clock = SimpleDateFormat("HH:mm", Locale.KOREA)

    private val nm = context.getSystemService(NotificationManager::class.java)
    private val am = context.getSystemService(AlarmManager::class.java)

    private val batteryRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            i ?: return
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            battery = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
            invalidate()
        }
    }
    /** Clock, do-not-disturb, next alarm, Bluetooth: re-read everything on any of them. */
    private val stateRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { readState(); invalidate() }
    }
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val netCb = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) { readNet(caps) }
        override fun onLost(n: Network) { post { net = ""; netLevel = 0; vpn = false; invalidate() } }
    }
    private val notifyCb: () -> Unit = { invalidate() }

    // Camera / microphone in use by any app: the bar covers One UI's green privacy dot, so say it here.
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val camMgr = context.getSystemService(android.hardware.camera2.CameraManager::class.java)
    private val audio = context.getSystemService(android.media.AudioManager::class.java)
    private val camsInUse = HashSet<String>()
    private var mic = false
    private val camCb = object : android.hardware.camera2.CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(id: String) { if (camsInUse.add(id)) invalidate() }
        override fun onCameraAvailable(id: String) { if (camsInUse.remove(id)) invalidate() }
    }
    private val micCb = object : android.media.AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<android.media.AudioRecordingConfiguration>?) { readMic(configs) }
    }
    private fun readMic(configs: List<android.media.AudioRecordingConfiguration>?) {
        // Always-on wake-word listening (Bixby etc., source HOTWORD = 1999) isn't "the mic is on".
        val on = configs.orEmpty().any { it.clientAudioSource != 1999 }
        if (on != mic) { mic = on; invalidate() }
    }

    private fun readNet(caps: NetworkCapabilities) {
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val cell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val v = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val label = when { wifi -> "WIFI"; cell -> "DATA"; else -> "NET" }
        // signalStrength: dBm-ish RSSI (API 29+). Map -100..-55 to 0..4.
        val s = if (Build.VERSION.SDK_INT >= 29) caps.signalStrength else Int.MIN_VALUE
        val lvl = if (s == Int.MIN_VALUE) 4 else ((s + 100) / 11).coerceIn(0, 4)
        post { net = label; netLevel = lvl; vpn = v; invalidate() }
    }

    private fun readState() {
        dnd = runCatching { nm.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL }.getOrDefault(false)
        bt = btConnected()
    }

    @SuppressLint("MissingPermission")
    private fun btConnected(): Boolean {
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return false
        val a = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        return runCatching {
            a.isEnabled && (a.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED ||
                a.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED)
        }.getOrDefault(false)
    }

    /** Next alarm within a day, as "AL07:30". */
    private fun alarmText(): String? {
        val t = runCatching { am.nextAlarmClock?.triggerTime }.getOrNull() ?: return null
        val now = System.currentTimeMillis()
        return if (t - now in 0..24 * 3600_000L) "AL" + clock.format(t) else null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.registerReceiver(batteryRx, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        context.registerReceiver(stateRx, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK); addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        })
        runCatching { cm.registerDefaultNetworkCallback(netCb) }
        cm.activeNetwork?.let { n -> cm.getNetworkCapabilities(n)?.let { readNet(it) } }
        readState()
        NotifyService.listen(notifyCb)
        camsInUse.clear()
        runCatching { camMgr?.registerAvailabilityCallback(camCb, main) }
        runCatching { audio?.registerAudioRecordingCallback(micCb, main); readMic(audio?.activeRecordingConfigurations) }
    }

    override fun onDetachedFromWindow() {
        runCatching { context.unregisterReceiver(batteryRx) }
        runCatching { context.unregisterReceiver(stateRx) }
        runCatching { cm.unregisterNetworkCallback(netCb) }
        NotifyService.unlisten(notifyCb)
        runCatching { camMgr?.unregisterAvailabilityCallback(camCb) }
        runCatching { audio?.unregisterAudioRecordingCallback(micCb) }
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (26 * dp).toInt())
    }

    /** One mark on the right side. [keep]: higher survives longer when space runs out. */
    private class Mark(val keep: Int, val width: Float, val draw: (Canvas, Float) -> Unit)

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        paint.textSize = 12.5f * dp
        val base = h / 2f - (paint.descent() + paint.ascent()) / 2f
        paint.color = fg
        paint.textAlign = Paint.Align.LEFT
        val now = System.currentTimeMillis()
        val time = clock.format(now)
        canvas.drawText(time, 0f, base, paint)
        val leftEnd = paint.measureText(time)

        // Right side, listed right-to-left.
        val gap = 9 * dp
        val bw = BAR_W * dp; val bgap = BAR_GAP * dp
        fun barsW(n: Int) = n * (bw + bgap) - bgap
        fun word(s: String, keep: Int, c: Int = fg) = Mark(keep, paint.measureText(s)) { cv, r ->
            paint.color = c; paint.textAlign = Paint.Align.RIGHT; cv.drawText(s, r, base, paint)
        }
        val marks = ArrayList<Mark>()
        if (battery >= 0) {
            // Battery: just the number.
            marks += word("${battery}%" + if (charging) "+" else "", 100)
        }
        if (net == "WIFI") {
            marks += Mark(90, wifiW(h)) { cv, r -> wifi(cv, r, netLevel, h) }
        } else if (net == "DATA") {
            marks += Mark(90, signalW(h)) { cv, r -> signal(cv, r, cellLevel(), h) }
        } else if (net.isNotEmpty()) {
            val nw = paint.measureText(net)
            marks += Mark(90, nw + 4 * dp + barsW(4)) { cv, r ->
                val start = bars(cv, r, netLevel, 4, h)
                paint.color = fg; paint.textAlign = Paint.Align.RIGHT; cv.drawText(net, start - 4 * dp, base, paint)
            }
        }
        if (vpn) marks += word("VPN", 40)
        if (bt) marks += word("BT", 30)
        // Inverted block: ✉ count, camera / mic in use.
        fun block(s: String, keep: Int): Mark {
            val w = paint.measureText(s) + 8 * dp
            return Mark(keep, w) { cv, r ->
                box.color = fg
                cv.drawRect(r - w, 4 * dp, r, h - 4 * dp, box)
                paint.color = bg; paint.textAlign = Paint.Align.RIGHT
                cv.drawText(s, r - 4 * dp, base, paint)
            }
        }
        val n = NotifyService.total
        if (n > 0) marks += block("✉$n", 80)
        if (mic) marks += block("MIC", 95)
        if (camsInUse.isNotEmpty()) marks += block("CAM", 95)
        alarmText()?.let { marks += word(it, 50) }
        if (dnd) marks += word("DND", 60)

        // Drop the least important marks until everything fits next to the clock.
        val room = width - leftEnd - 14 * dp
        val shown = marks.toMutableList()
        while (shown.isNotEmpty() && shown.sumOf { it.width.toDouble() } + gap * (shown.size - 1) > room) {
            shown.remove(shown.minByOrNull { it.keep })
        }
        var x = width.toFloat()
        for (m in shown) { m.draw(canvas, x); x -= m.width + gap }
        paint.color = fg
    }

    // Mobile data: four bars rising left to right, lit by the phone's own 0..4 signal level.
    private val tm = context.getSystemService(android.telephony.TelephonyManager::class.java)
    private fun cellLevel(): Int =
        if (Build.VERSION.SDK_INT >= 28) runCatching { tm?.signalStrength?.level }.getOrNull() ?: netLevel else netLevel
    private fun signalW(h: Float) = 4 * (BAR_W * dp) + 3 * (BAR_GAP * dp)
    private fun signal(canvas: Canvas, right: Float, level: Int, h: Float) {
        val bw = BAR_W * dp; val gap = BAR_GAP * dp
        // Same height band as the battery bars; the tallest bar matches them.
        val bottom = h * 0.7f; val top = h * 0.3f
        var x = right - signalW(h)
        for (i in 0 until 4) {
            box.color = if (i < level) fg else dim
            val bt = bottom - (bottom - top) * (i + 1) / 4f
            canvas.drawRect(x, bt, x + bw, bottom, box)
            x += bw + gap
        }
    }

    // Wi-Fi fan: a dot and three arcs, lit from the dot outward by signal level (0..4).
    private fun wifiR(h: Float) = h * 0.44f
    private fun wifiW(h: Float) = wifiR(h) * 2f * 0.7071f + 2 * dp
    private fun wifi(canvas: Canvas, right: Float, level: Int, h: Float) {
        val r3 = wifiR(h)
        val cx = right - wifiW(h) / 2f
        val cy = h * 0.73f
        val stroke = r3 / 8f
        arc.strokeWidth = stroke
        box.color = if (level >= 1) fg else dim
        canvas.drawCircle(cx, cy - stroke * 0.4f, stroke * 1.1f, box)
        for (i in 1..3) {
            val rr = stroke * 1.6f + (r3 - stroke * 1.6f) * i / 3f - stroke / 2f
            arc.color = if (level >= i + 1) fg else dim
            canvas.drawArc(cx - rr, cy - rr, cx + rr, cy + rr, 225f, 90f, false, arc)
        }
    }

    /** Segment bars ending at [right]; returns the x where they start. */
    private fun bars(canvas: Canvas, right: Float, filled: Int, total: Int, h: Float): Float {
        val bw = BAR_W * dp; val gap = BAR_GAP * dp
        var x = right - total * (bw + gap) + gap
        val start = x
        for (i in 0 until total) {
            box.color = if (i < filled) fg else dim
            canvas.drawRect(x, h * 0.3f, x + bw, h * 0.7f, box)
            x += bw + gap
        }
        return start
    }

    private companion object {
        /** Segment bars (battery, mobile signal): thin and packed close, like LCD segments. */
        const val BAR_W = 2.5f
        const val BAR_GAP = 0.8f
    }
}
