package com.freehtmltoapk.shell

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Streams hardware sensors to the page as `fhta:sensor` / `fhta:compass` window events. */
class SensorHub(private val activity: MainActivity) : SensorEventListener {

    private val sm = activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val active = HashMap<String, Sensor>()
    private val lastSent = HashMap<String, Long>()
    private val minInterval = HashMap<String, Long>()
    private var compassOn = false
    private val rotation = FloatArray(9)
    private val orientation = FloatArray(3)

    private fun typeOf(name: String): Int? = when (name.lowercase()) {
        "accelerometer" -> Sensor.TYPE_ACCELEROMETER
        "gyroscope" -> Sensor.TYPE_GYROSCOPE
        "magnetometer" -> Sensor.TYPE_MAGNETIC_FIELD
        "light" -> Sensor.TYPE_LIGHT
        "proximity" -> Sensor.TYPE_PROXIMITY
        "pressure", "barometer" -> Sensor.TYPE_PRESSURE
        "gravity" -> Sensor.TYPE_GRAVITY
        "linear_acceleration" -> Sensor.TYPE_LINEAR_ACCELERATION
        "rotation" -> Sensor.TYPE_ROTATION_VECTOR
        "humidity" -> Sensor.TYPE_RELATIVE_HUMIDITY
        "temperature" -> Sensor.TYPE_AMBIENT_TEMPERATURE
        "steps" -> Sensor.TYPE_STEP_COUNTER
        "step_detector" -> Sensor.TYPE_STEP_DETECTOR
        else -> null
    }

    fun available(): String {
        val names = listOf("accelerometer", "gyroscope", "magnetometer", "light", "proximity", "pressure", "gravity",
            "linear_acceleration", "rotation", "humidity", "temperature", "steps", "step_detector")
        return JSONArray(names.filter { n -> typeOf(n)?.let { sm.getDefaultSensor(it) } != null }).toString()
    }

    /** Returns false when the sensor is missing (or step counting lacks permission). */
    fun start(name: String, intervalMs: Long): Boolean {
        val type = typeOf(name) ?: return false
        val sensor = sm.getDefaultSensor(type) ?: return false
        if ((type == Sensor.TYPE_STEP_COUNTER || type == Sensor.TYPE_STEP_DETECTOR) && Build.VERSION.SDK_INT >= 29 &&
            activity.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED
        ) {
            if (!activity.hasDeclared(Manifest.permission.ACTIVITY_RECOGNITION)) return false
            activity.requestRuntime(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION)) { ok -> if (ok) start(name, intervalMs) }
            return true
        }
        stop(name)
        active[name.lowercase()] = sensor
        minInterval[name.lowercase()] = intervalMs.coerceAtLeast(16)
        sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        return true
    }

    fun stop(name: String) {
        active.remove(name.lowercase())?.let { s -> if (active.values.none { it == s } && !(compassOn && s.type == Sensor.TYPE_ROTATION_VECTOR)) sm.unregisterListener(this, s) }
    }

    fun compass(on: Boolean): Boolean {
        val rv = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return false
        compassOn = on
        if (on) sm.registerListener(this, rv, SensorManager.SENSOR_DELAY_UI)
        else if (active.values.none { it.type == Sensor.TYPE_ROTATION_VECTOR }) sm.unregisterListener(this, rv)
        return true
    }

    fun pauseAll() = sm.unregisterListener(this)

    fun resumeAll() {
        active.values.toSet().forEach { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        if (compassOn) compass(true)
    }

    override fun onSensorChanged(e: SensorEvent) {
        val now = SystemClock.elapsedRealtime()
        if (compassOn && e.sensor.type == Sensor.TYPE_ROTATION_VECTOR && now - (lastSent["__compass"] ?: 0) >= 60) {
            lastSent["__compass"] = now
            SensorManager.getRotationMatrixFromVector(rotation, e.values)
            SensorManager.getOrientation(rotation, orientation)
            val heading = ((Math.toDegrees(orientation[0].toDouble()) + 360) % 360)
            activity.dispatchEvent("fhta:compass", JSONObject().put("heading", (heading * 10).roundToInt() / 10.0)
                .put("pitch", Math.toDegrees(orientation[1].toDouble())).put("roll", Math.toDegrees(orientation[2].toDouble())))
        }
        for ((name, sensor) in active) {
            if (sensor != e.sensor) continue
            if (now - (lastSent[name] ?: 0) < (minInterval[name] ?: 100)) continue
            lastSent[name] = now
            val values = JSONArray(); e.values.forEach { values.put(it.toDouble()) }
            val detail = JSONObject().put("type", name).put("values", values).put("accuracy", e.accuracy).put("t", now)
            if (e.values.size >= 3) detail.put("x", e.values[0].toDouble()).put("y", e.values[1].toDouble()).put("z", e.values[2].toDouble())
            else detail.put("value", e.values[0].toDouble())
            activity.dispatchEvent("fhta:sensor", detail)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

/** Fingerprint / face / device credential prompt (framework BiometricPrompt, API 28+). */
object Biometrics {
    /**
     * True when the device can authenticate right now. Never throws: apps built without the biometric
     * feature have USE_BIOMETRIC stripped, and the framework then raises SecurityException.
     */
    fun canAuthenticate(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val bm = ctx.getSystemService(android.hardware.biometrics.BiometricManager::class.java) ?: return false
            val ok = android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
            if (Build.VERSION.SDK_INT >= 30) {
                bm.canAuthenticate(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL) == ok
            } else {
                @Suppress("DEPRECATION") val r = bm.canAuthenticate()
                r == ok
            }
        } catch (e: SecurityException) {
            false
        } catch (e: Exception) {
            false
        }
    }

    fun authenticate(activity: MainActivity, title: String, subtitle: String, cb: (Boolean, String) -> Unit) {
        if (Build.VERSION.SDK_INT < 28) { cb(false, "unsupported"); return }
        try {
            val builder = android.hardware.biometrics.BiometricPrompt.Builder(activity)
                .setTitle(title.ifBlank { "Verify it's you" })
            if (subtitle.isNotBlank()) builder.setSubtitle(subtitle)
            if (Build.VERSION.SDK_INT >= 30) {
                builder.setAllowedAuthenticators(
                    android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                )
            } else if (Build.VERSION.SDK_INT >= 29) {
                @Suppress("DEPRECATION") builder.setDeviceCredentialAllowed(true)
            } else {
                // The system's own "Cancel" is already in the device language.
                builder.setNegativeButton(activity.getString(android.R.string.cancel), activity.mainExecutor) { _, _ -> cb(false, "cancelled") }
            }
            builder.build().authenticate(CancellationSignal(), activity.mainExecutor, object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?) = cb(true, "ok")
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) = cb(false, errString?.toString() ?: "error")
            })
        } catch (e: SecurityException) {
            cb(false, "unavailable") // USE_BIOMETRIC not declared in this build
        }
    }
}

/**
 * Local notifications, immediate or scheduled. Scheduled ones are persisted so they survive
 * reboots, app updates, clock/timezone changes and OEM force-stops (re-armed on boot and on
 * every app start). Supports repeating reminders and exact timing when the user allows it.
 */
object Notifier {
    const val CHANNEL = "default"
    private const val PREFS = "fhta_alarms"

    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Notifications", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    /** Returns false when the system refused (permission revoked or notifications blocked). */
    fun show(ctx: Context, id: Int, title: String, body: String, url: String?, bigText: String? = null): Boolean {
        ensureChannel(ctx)
        val open = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (!url.isNullOrBlank()) { open.action = Intent.ACTION_VIEW; open.data = android.net.Uri.parse(url) }
        val pi = PendingIntent.getActivity(ctx, id, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL) else Notification.Builder(ctx)
        val icon = ctx.resources.getIdentifier("ic_stat_notify", "drawable", ctx.packageName).takeIf { it != 0 } ?: ctx.applicationInfo.icon
        // Collapsed view shows the short message; the expanded view shows bigText when given.
        val n = b.setContentTitle(title).setContentText(body).setStyle(Notification.BigTextStyle().bigText(bigText?.takeIf { it.isNotBlank() } ?: body))
            .setSmallIcon(icon).setContentIntent(pi).setAutoCancel(true).build()
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return try {
            nm.notify(id, n)
            Build.VERSION.SDK_INT < 24 || nm.areNotificationsEnabled()
        } catch (e: SecurityException) {
            false // POST_NOTIFICATIONS revoked between scheduling and firing.
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Returns "exact" or "inexact" so pages can tell users when timing may drift. */
    fun schedule(ctx: Context, id: Int, title: String, body: String, atMillis: Long, url: String?, repeatMs: Long = 0, exact: Boolean = false): String {
        val record = JSONObject().put("id", id).put("title", title).put("body", body).put("at", atMillis)
            .put("url", url ?: "").put("repeat", repeatMs.coerceAtLeast(0)).put("exact", exact)
        prefs(ctx).edit().putString(id.toString(), record.toString()).apply()
        return arm(ctx, record)
    }

    private fun arm(ctx: Context, r: JSONObject): String {
        val id = r.getInt("id")
        val intent = Intent(ctx, NotifyReceiver::class.java).putExtra("id", id)
        val pi = PendingIntent.getBroadcast(ctx, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val at = r.getLong("at")
        val canExact = r.optBoolean("exact") && (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
        // Android caps an app at 500 alarms (IllegalStateException) and exact alarms can be revoked
        // (SecurityException): neither may crash the app, and the fallback itself is guarded too.
        return try {
            if (canExact) { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi); "exact" }
            else { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi); "inexact" }
        } catch (e: Exception) {
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi); "inexact" }.getOrDefault("failed")
        }
    }

    /** Fires a stored alarm and schedules its next repetition. */
    fun fire(ctx: Context, id: Int) {
        val raw = prefs(ctx).getString(id.toString(), null) ?: return
        val r = JSONObject(raw)
        if (Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            show(ctx, id, r.optString("title"), r.optString("body"), r.optString("url").ifBlank { null })
        }
        val repeat = r.optLong("repeat")
        if (repeat > 0) {
            var next = r.getLong("at") + repeat
            val now = System.currentTimeMillis()
            if (next <= now) next += ((now - next) / repeat + 1) * repeat // catch up after downtime
            r.put("at", next)
            prefs(ctx).edit().putString(id.toString(), r.toString()).apply()
            arm(ctx, r)
        } else prefs(ctx).edit().remove(id.toString()).apply()
    }

    /** Re-arms every stored alarm; missed one-shots fire once now, missed repeats catch up. */
    fun rearmAll(ctx: Context) {
        val now = System.currentTimeMillis()
        for ((key, value) in prefs(ctx).all) {
            val r = runCatching { JSONObject(value as String) }.getOrNull() ?: continue
            // One bad record (or a full alarm table) must not stop the rest, nor crash the boot receiver.
            runCatching { if (r.getLong("at") <= now) fire(ctx, key.toInt()) else arm(ctx, r) }
        }
    }

    fun list(ctx: Context): JSONArray = JSONArray(prefs(ctx).all.values.mapNotNull { runCatching { JSONObject(it as String) }.getOrNull() })

    fun cancel(ctx: Context, id: Int) {
        prefs(ctx).edit().remove(id.toString()).apply()
        val pi = PendingIntent.getBroadcast(ctx, id, Intent(ctx, NotifyReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        if (pi != null) { (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pi); pi.cancel() }
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(id)
    }

    /**
     * Cancels every notification scheduled with FreeApp.scheduleNotification (repeating ones included) and removes
     * the ones already shown. Returns how many were pending. Unreadable records are dropped too, so nothing that
     * was stored can fire afterwards.
     */
    fun cancelAll(ctx: Context): Int {
        val ids = prefs(ctx).all.keys.mapNotNull { it.toIntOrNull() }
        ids.forEach { cancel(ctx, it) }
        prefs(ctx).edit().clear().apply()
        return ids.size
    }

    fun canScheduleExact(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
}

class NotifyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { runCatching { Notifier.fire(context, intent.getIntExtra("id", 0)) } }
}

/** Protected system broadcasts only (boot, update, clock changes): re-arm stored reminders. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED ->
                runCatching { Notifier.rearmAll(context) }
        }
    }
}
