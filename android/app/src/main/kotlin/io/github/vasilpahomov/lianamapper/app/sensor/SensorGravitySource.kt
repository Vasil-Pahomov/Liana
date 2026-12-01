package io.github.vasilpahomov.lianamapper.app.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import io.github.vasilpahomov.lianamapper.base.rig.GravityReading
import io.github.vasilpahomov.lianamapper.base.rig.GravitySource
import io.github.vasilpahomov.lianamapper.base.sensor.deviceUpToCameraFrame

/**
 * "Up" in the camera frame from the accelerometer, and the heading of the camera from the game rotation vector.
 *
 * The raw accelerometer is used, not TYPE_GRAVITY: the fused gravity sensor lags after the phone has been moved,
 * which it just was when a station begins, and at rest the two agree.
 *
 * The sensors run between [start] and [stop] (the capture screen being in the foreground); [begin] starts them
 * when that has not been done. The heading is tracked all the time the sensors run, so that turns of more than
 * half a circle between two stations are not lost.
 *
 * @param sensorOrientationDeg the clockwise rotation between the raw camera image and the natural orientation
 *   of the device, asked for at the end of every station: `{ camera.rotationDegrees }` of CameraFrameSource
 *   (on a foldable it may change with the fold state)
 */
class SensorGravitySource(
    context: Context,
    private val sensorOrientationDeg: () -> Int,
) : GravitySource {

    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val rotationVector: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    private val accumulator = GravityAccumulator()
    private val heading = HeadingTracker()

    /** guards [thread] */
    private val lock = Any()
    private var thread: HandlerThread? = null

    val hasAccelerometer: Boolean get() = accelerometer != null

    /** The game rotation vector needs a gyroscope; without it [headingDeg] is NaN. */
    val hasRotationVector: Boolean get() = rotationVector != null

    val isRunning: Boolean get() = synchronized(lock) { thread != null }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val values = event.values
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> if (values.size >= 3) {
                    accumulator.add(values[0].toDouble(), values[1].toDouble(), values[2].toDouble())
                }

                Sensor.TYPE_GAME_ROTATION_VECTOR -> if (values.size >= 3) {
                    val w = if (values.size >= 4) values[3].toDouble() else Double.NaN
                    heading.update(headingFromRotationVector(values[0].toDouble(), values[1].toDouble(), values[2].toDouble(), w))
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Starts listening to the sensors; harmless when they run already. */
    fun start() {
        synchronized(lock) {
            if (thread != null) return
            // a thread of its own: the readings must not wait behind the drawing of the UI
            val sensorThread = HandlerThread("liana-sensors").also { it.start() }
            val handler = Handler(sensorThread.looper)
            accelerometer?.let { sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME, handler) }
            rotationVector?.let { sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME, handler) }
            thread = sensorThread
        }
    }

    /** Stops the sensors; the heading starts from a new zero at the next [start]. */
    fun stop() {
        synchronized(lock) {
            val sensorThread = thread ?: return
            thread = null
            sensorManager.unregisterListener(listener)
            sensorThread.quitSafely()
            heading.reset()
        }
    }

    override fun begin() {
        start()
        accumulator.begin()
    }

    override fun end(): GravityReading? {
        val mean = accumulator.end() ?: return null
        return GravityReading(
            upInCamera = deviceUpToCameraFrame(mean.x, mean.y, mean.z, sensorOrientationDeg()),
            spreadDeg = mean.spreadDeg,
            samples = mean.samples,
        )
    }

    /** Degrees, continuous (not wrapped to a circle); NaN without the sensor or before its first reading. */
    override fun headingDeg(): Double = heading.headingDeg
}
