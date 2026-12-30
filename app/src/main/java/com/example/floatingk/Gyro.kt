package com.example.floatingk

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.os.SystemClock
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * حاقن جيروسكوب حقيقي (تجريبي، يحتاج روت).
 * يشتغل كعملية root منفصلة عبر app_process: يفعّل وضع حقن الحساسات في النظام، ويقرأ من FIFO سطور
 * "G wx wy wz" (rad/s) اللي يكتبها مساعد C++ حسب حركة إصبعك في المربع، ويحقنها كقراءات جيروسكوب.
 * ملاحظات: يشتغل بس لو الجوال (HAL الحساسات) يدعم الحقن. وأثناء الحقن الحساسات الحقيقية تتعطل
 * (بما فيها الدوران التلقائي)، فما يصير "جوال + مربع" مع بعض. للجمع استخدم وضع الكاميرا بالسحب.
 */
object GyroInjector {
    @JvmStatic
    fun main(args: Array<String>) {
        val fifo = args.getOrNull(0)
        if (fifo == null) {
            println("ERR no fifo")
            return
        }
        var sm: SensorManager? = null
        var init: java.lang.reflect.Method? = null
        try {
            try {
                Looper.prepareMainLooper()
            } catch (_: Throwable) {
            }
            val atc = Class.forName("android.app.ActivityThread")
            val at = atc.getMethod("systemMain").invoke(null)
            val ctx = atc.getMethod("getSystemContext").invoke(at) as Context
            val mgr = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            sm = mgr
            val gyro = mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            if (gyro == null) {
                println("ERR ما فيه جيروسكوب بالجوال")
                return
            }
            val i = SensorManager::class.java.getDeclaredMethod(
                "initDataInjection", Boolean::class.javaPrimitiveType
            )
            i.isAccessible = true
            init = i
            val enabled = i.invoke(mgr, true) as Boolean
            if (!enabled) {
                println("ERR النظام رفض تفعيل حقن الحساسات (initDataInjection)")
                return
            }
            val inj = SensorManager::class.java.getDeclaredMethod(
                "injectSensorData", Sensor::class.java, FloatArray::class.java,
                Int::class.javaPrimitiveType, Long::class.javaPrimitiveType
            )
            inj.isAccessible = true
            // قراءة تجريبية: لو الـ HAL رفضها يعني ما يدعم الحقن
            val ok = inj.invoke(
                mgr, gyro, floatArrayOf(0f, 0f, 0f), SensorManager.SENSOR_STATUS_ACCURACY_HIGH,
                SystemClock.elapsedRealtimeNanos()
            ) as Boolean
            if (!ok) {
                println("ERR الجوال (HAL الحساسات) ما يدعم حقن البيانات")
                return
            }
            println("READY")
            System.out.flush()
            val reader = BufferedReader(InputStreamReader(FileInputStream(fifo)))
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("G ")) continue
                val p = line.split(" ")
                if (p.size < 4) continue
                val v = floatArrayOf(
                    p[1].toFloatOrNull() ?: 0f, p[2].toFloatOrNull() ?: 0f, p[3].toFloatOrNull() ?: 0f
                )
                inj.invoke(
                    mgr, gyro, v, SensorManager.SENSOR_STATUS_ACCURACY_HIGH,
                    SystemClock.elapsedRealtimeNanos()
                )
            }
        } catch (t: Throwable) {
            println("ERR " + (t.cause?.message ?: t.toString()))
        } finally {
            // نرجّع الحساسات الحقيقية مهما صار
            try {
                val m = sm
                val i = init
                if (m != null && i != null) i.invoke(m, false)
            } catch (_: Throwable) {
            }
            try {
                Runtime.getRuntime().exec(arrayOf("dumpsys", "sensorservice", "enable")).waitFor()
            } catch (_: Throwable) {
            }
        }
    }
}

/** يشغّل ويوقف حاقن الجيروسكوب (عملية root) */
object GyroBridge {
    private var proc: Process? = null

    fun prepareFifo(sh: ShellApi, fifo: String) {
        sh.run("rm -f $fifo; mkfifo $fifo && chmod 666 $fifo")
    }

    /** يرجع null لو نجح، أو رسالة خطأ */
    fun start(sh: ShellApi, apk: String, fifo: String): String? {
        if (proc?.isAlive == true) return null
        val di = sh.run("dumpsys sensorservice data_injection android").trim()
        val p = sh.spawn("CLASSPATH='$apk' app_process /system/bin com.example.floatingk.GyroInjector $fifo")
        val q = LinkedBlockingQueue<String>()
        Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { q.put(it) }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
        var first: String? = null
        val end = System.currentTimeMillis() + 10000
        while (System.currentTimeMillis() < end) {
            val l = q.poll(500, TimeUnit.MILLISECONDS) ?: continue
            if (l.startsWith("READY") || l.startsWith("ERR")) {
                first = l
                break
            }
        }
        if (first == null || !first.startsWith("READY")) {
            runCatching { p.destroy() }
            sh.run("dumpsys sensorservice enable")
            return "حاقن الجيروسكوب فشل: " + (first ?: "ما رد") + (if (di.isNotBlank()) " | " + di.take(100) else "")
        }
        proc = p
        return null
    }

    fun stop(sh: ShellApi) {
        val p = proc ?: return
        proc = null
        runCatching { p.destroy() }
        runCatching { sh.run("dumpsys sensorservice enable") }
    }

    fun running(): Boolean = proc?.isAlive == true
}
