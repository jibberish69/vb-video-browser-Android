package app.videobrowser.player.data

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/**
 * 📴 Quick lock: while a private screen shows, turning the phone face down (or shaking it, per
 * ⚙ Settings) locks the private area, closes its screens and goes to the phone's home screen.
 */
object QuickLock {
    const val OFF = "off"
    const val FLIP = "flip"
    const val SHAKE = "shake"
    const val BOTH = "both"
    val choices = listOf(FLIP to "Turn the phone face down", SHAKE to "Shake it", BOTH to "Either", OFF to "Off")

    /**
     * Reads the accelerometer (m/s², the phone's x, y, z) and says when to lock: face down (lying
     * screen to the table, z near −9.8) for [FACE_DOWN_MS], or [SHAKES] hard jolts (over [SHAKE_G]
     * times gravity) within [SHAKE_WINDOW_MS].
     */
    class Detector(private val flip: Boolean, private val shake: Boolean) {
        private var downSince = -1L
        private val jolts = ArrayDeque<Long>()

        /** A sample at [t] ms. True: lock now (once; it starts over after). */
        fun sample(t: Long, x: Float, y: Float, z: Float): Boolean {
            if (flip) {
                val down = z < -FACE_DOWN_Z && kotlin.math.abs(x) < LEVEL && kotlin.math.abs(y) < LEVEL
                if (!down) downSince = -1L
                else if (downSince < 0) downSince = t
                else if (t - downSince >= FACE_DOWN_MS) { reset(); return true }
            }
            if (shake) {
                val g = kotlin.math.sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
                if (g > SHAKE_G && (jolts.isEmpty() || t - jolts.last() >= JOLT_GAP_MS)) jolts.addLast(t)
                while (jolts.isNotEmpty() && t - jolts.first() > SHAKE_WINDOW_MS) jolts.removeFirst()
                if (jolts.size >= SHAKES) { reset(); return true }
            }
            return false
        }

        fun reset() { downSince = -1L; jolts.clear() }
    }

    const val FACE_DOWN_Z = 8.0f
    const val LEVEL = 3.0f
    const val FACE_DOWN_MS = 500L
    const val SHAKE_G = 2.5f
    const val SHAKES = 3
    const val JOLT_GAP_MS = 120L
    const val SHAKE_WINDOW_MS = 1_500L

    private var manager: SensorManager? = null
    private var detector: Detector? = null
    private var app: Context? = null
    private val screens = LinkedHashSet<Activity>()

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) { feed(e.timestamp / 1_000_000, e.values[0], e.values[1], e.values[2]) }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** A private screen shows: watched from now on (if ⚙ Quick lock is on). */
    fun showing(activity: Activity) {
        screens += activity
        if (detector != null) return
        val mode = Prefs.quickLock
        if (mode == OFF) return
        val sm = activity.getSystemService(SensorManager::class.java) ?: return
        val sensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        detector = Detector(flip = mode == FLIP || mode == BOTH, shake = mode == SHAKE || mode == BOTH)
        app = activity.applicationContext
        manager = sm
        if (sensor != null) sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    /** A private screen went: no longer watched once none shows. */
    fun gone(activity: Activity) {
        screens -= activity
        if (screens.isNotEmpty()) return
        manager?.unregisterListener(listener)
        manager = null
        detector = null
    }

    /** A sample from the accelerometer (or a test). */
    fun feed(t: Long, x: Float, y: Float, z: Float) {
        val d = detector ?: return
        if (!d.sample(t, x, y, z)) return
        screens.firstOrNull()?.let { panic(it) }
    }

    fun panic(activity: Activity): Boolean {
        if (activity !in screens) return false
        val ctx = activity.applicationContext
        val open = screens.toList()
        Privacy.lock(LockCause.MANUAL)
        manager?.unregisterListener(listener)
        manager = null
        detector = null
        screens.clear()
        open.forEach { it.finish() }
        runCatching { ctx.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        return true
    }

    /** For tests. */
    fun resetForTest() { manager?.unregisterListener(listener); manager = null; detector = null; screens.clear(); app = null }
}
