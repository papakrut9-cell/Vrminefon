package ru.vrminefon.bridge

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import android.view.WindowManager
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class HeadFusion(
    private val context: Context? = null,
    private val useGameRotationVector: Boolean = false,
    private val isRightController: Boolean = true
) : SensorEventListener {

    @Volatile var qx = 0f; private set
    @Volatile var qy = 0f; private set
    @Volatile var qz = 0f; private set
    @Volatile var qw = 1f; private set

    fun quaternion(): FloatArray = floatArrayOf(qx, qy, qz, qw)

    private var rawQx = 0f
    private var rawQy = 0f
    private var rawQz = 0f
    private var rawQw = 1f
    @Volatile private var yawOffset = 0f

    private var lastGyroNs = 0L
    private val accel = FloatArray(3)
    private var hasAccel = false

    private val rotMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)

    private var sensorManager: SensorManager? = null

    fun start(sm: SensorManager): Boolean {
        stop(sm)
        sensorManager = sm
        lastGyroNs = 0L
        hasAccel = false
        rawQx = 0f; rawQy = 0f; rawQz = 0f; rawQw = 1f
        qx = 0f; qy = 0f; qz = 0f; qw = 1f

        if (useGameRotationVector) {
            val rv = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            if (rv != null) {
                return sm.registerListener(this, rv, SensorManager.SENSOR_DELAY_FASTEST)
            }
        }
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        var ok = false
        if (gyro != null) ok = sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_FASTEST) || ok
        if (acc != null) sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_FASTEST)
        return ok
    }

    fun stop(sm: SensorManager? = null) {
        (sm ?: sensorManager)?.unregisterListener(this)
        sensorManager = null
        lastGyroNs = 0L
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                val rotation = getDisplayRotation()
                val (axisX, axisY) = when (rotation) {
                    Surface.ROTATION_90 -> Pair(SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X)
                    Surface.ROTATION_270 -> Pair(SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X)
                    Surface.ROTATION_180 -> Pair(SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y)
                    else -> Pair(SensorManager.AXIS_X, SensorManager.AXIS_Y)
                }
                SensorManager.remapCoordinateSystem(rotMatrix, axisX, axisY, remappedMatrix)
                matrixToOpenXrQuat(remappedMatrix)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                accel.set(0, event.values.get(0))
                accel.set(1, event.values.get(1))
                accel.set(2, event.values.get(2))
                hasAccel = true
            }
            Sensor.TYPE_GYROSCOPE -> {
                if (lastGyroNs == 0L) {
                    lastGyroNs = event.timestamp
                    return
                }
                val dt = (event.timestamp - lastGyroNs) / 1_000_000_000f
                lastGyroNs = event.timestamp
                if (dt <= 0f || dt > 0.25f) return

                val sign = if (isRightController) 1f else -1f
                // Joy-Con held vertically like a VR wand (L/R trigger forward, stick/buttons up)
                val gx = -sign * event.values.get(0)
                val gy = event.values.get(2)
                val gz = sign * event.values.get(1)

                integrateGyro(gx, gy, gz, dt)
                if (hasAccel) {
                    correctWithGravity(
                        -sign * accel.get(0),
                        accel.get(2),
                        sign * accel.get(1)
                    )
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun getDisplayRotation(): Int {
        val ctx = context ?: return Surface.ROTATION_90
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return Surface.ROTATION_90
        return wm.defaultDisplay?.rotation ?: Surface.ROTATION_90
    }

    private fun matrixToOpenXrQuat(m: FloatArray) {
        // Remapped Android device axes when held upright in Cardboard:
        // +X = Right, +Y = Up, -Z = Forward (looking out through back camera)
        // Android World axes: Row 0 = East (+X), Row 1 = North (-Z), Row 2 = Up (+Y)
        // So OpenXR rotation matrix simply permutes world rows: (Row 0, Row 2, -Row 1)!
        val m00 = m.get(0);  val m01 = m.get(1);  val m02 = m.get(2)
        val m10 = m.get(6);  val m11 = m.get(7);  val m12 = m.get(8)
        val m20 = -m.get(3); val m21 = -m.get(4); val m22 = -m.get(5)

        val trace = m00 + m11 + m22
        var x: Float; var y: Float; var z: Float; var w: Float
        if (trace > 0f) {
            val s = 0.5f / sqrt(trace + 1.0f)
            w = 0.25f / s
            x = (m21 - m12) * s
            y = (m02 - m20) * s
            z = (m10 - m01) * s
        } else if (m00 > m11 && m00 > m22) {
            val s = 2.0f * sqrt(1.0f + m00 - m11 - m22)
            w = (m21 - m12) / s
            x = 0.25f * s
            y = (m01 + m10) / s
            z = (m02 + m20) / s
        } else if (m11 > m22) {
            val s = 2.0f * sqrt(1.0f + m11 - m00 - m22)
            w = (m02 - m20) / s
            x = (m01 + m10) / s
            y = 0.25f * s
            z = (m12 + m21) / s
        } else {
            val s = 2.0f * sqrt(1.0f + m22 - m00 - m11)
            w = (m10 - m01) / s
            x = (m02 + m20) / s
            y = (m12 + m21) / s
            z = 0.25f * s
        }
        applyRawAndPublish(x, y, z, w)
    }

    private fun integrateGyro(wx: Float, wy: Float, wz: Float, dt: Float) {
        val half = 0.5f * dt
        val dx = wx * half; val dy = wy * half; val dz = wz * half
        val nx = rawQx + rawQw * dx + rawQy * dz - rawQz * dy
        val ny = rawQy + rawQw * dy + rawQz * dx - rawQx * dz
        val nz = rawQz + rawQw * dz + rawQx * dy - rawQy * dx
        val nw = rawQw - rawQx * dx - rawQy * dy - rawQz * dz
        applyRawAndPublish(nx, ny, nz, nw)
    }

    private fun correctWithGravity(ax: Float, ay: Float, az: Float) {
        val norm = sqrt(ax * ax + ay * ay + az * az)
        if (norm < 7.0f || norm > 13.0f) return
        val ux = ax / norm; val uy = ay / norm; val uz = az / norm
        val vx = 2f * (rawQx * rawQy - rawQw * rawQz)
        val vy = rawQw * qw - rawQx * rawQx + rawQy * rawQy - rawQz * rawQz
        val vz = 2f * (rawQy * rawQz + rawQw * rawQx)

        val ex = uy * vz - uz * vy
        val ey = uz * vx - ux * vz
        val ez = ux * vy - uy * vx
        val alpha = 0.02f
        integrateGyro(ex * alpha * 50f, ey * alpha * 50f, ez * alpha * 50f, 0.02f)
    }

    private fun applyRawAndPublish(x: Float, y: Float, z: Float, w: Float) {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !w.isFinite()) return
        val n2 = x * x + y * y + z * z + w * w
        if (n2 < 1e-12f) return
        val inv = 1f / sqrt(n2)
        rawQx = x * inv; rawQy = y * inv; rawQz = z * inv; rawQw = w * inv

        val half = yawOffset * 0.5f
        val cy = cos(half); val sy = sin(half)
        qx = cy * rawQx + sy * rawQz
        qy = cy * rawQy + sy * rawQw
        qz = cy * rawQz - sy * rawQx
        qw = cy * rawQw - sy * rawQy
    }

    fun recenter() {
        val currentYaw = atan2(
            2f * (rawQw * rawQy + rawQx * rawQz),
            1f - 2f * (rawQy * rawQy + rawQz * rawQz)
        )
        yawOffset = -currentYaw
        applyRawAndPublish(rawQx, rawQy, rawQz, rawQw)
    }
}
