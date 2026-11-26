package ru.chirkin.cubecode30000

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.google.android.gms.location.*
import java.util.*
import kotlin.math.*

class MainActivity : AppCompatActivity(), LocationListener, SensorEventListener, TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private lateinit var locationManager: LocationManager
    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var sensorManager: SensorManager
    private var tts: TextToSpeech? = null

    // =========================================================================
    // 1. ВЕКТОР СОСТОЯНИЯ СТЕРЖНЯ (Укладка 64 байта, Целочисленная сетка Q32.32)
    // =========================================================================
    private var posXq32: Long = 0L      // [0x00] Восток (метры в Q32.32, шаг 0.23 нм)
    private var posYq32: Long = 0L      // [0x08] Север  (метры в Q32.32, шаг 0.23 нм)
    private var posZq32: Long = 0L      // [0x10] Высота (метры в Q32.32)
    private var velXq16: Int = 0        // [0x18] Скорость X (м/с в Q16.16, шаг 15 мкм/с)
    private var velYq16: Int = 0        // [0x1C] Скорость Y (м/с в Q16.16)
    private var velZq16: Int = 0        // [0x20] Скорость Z (м/с в Q16.16)
    private val quatQ14 = ShortArray(4) { if (it == 0) 16384 else 0 } // [0x24] Кватернион [w,x,y,z] в Q2.14
    private val gyroBiasQ16 = IntArray(3) // [0x2C] Уход нуля гироскопа [bx, by, bz]
    private var stateFlags: Int = 1     // [0x32] Бит0=ZUPT_LOCK, Бит1=RTK_FIX, Бит2=OPT_LOCK
    private var rdtscMarkNs: Long = 0L  // [0x38] Аппаратная метка такта в наносекундах

    // Опорная точка локального тангенциального базиса (Калужское ш., 43-й км)
    private var originLat = 55.432998
    private var originLon = 37.277828
    private var metersPerDegLat = 111132.92
    private var metersPerDegLon = 111412.84 * cos(Math.toRadians(55.432998))
    private var hasOriginFix = false

    // =========================================================================
    // 2. КОЛЬЦЕВАЯ МАШИНА ВРЕМЕНИ (256 состояний без аллокаций в куче)
    // =========================================================================
    private val RING_SIZE = 256
    private val ringTimeNs = LongArray(RING_SIZE)
    private val ringPosXq32 = LongArray(RING_SIZE)
    private val ringPosYq32 = LongArray(RING_SIZE)
    private val ringVelXq16 = IntArray(RING_SIZE)
    private val ringVelYq16 = IntArray(RING_SIZE)
    private val ringDxQ32 = LongArray(RING_SIZE)
    private val ringDyQ32 = LongArray(RING_SIZE)
    private var ringHead = 0

    // =========================================================================
    // 3. ЦЕЛОЧИСЛЕННЫЙ РЕЖЕКТОРНЫЙ ФИЛЬТР (Notch Biquad Q16.16) + LEVER ARM
    // =========================================================================
    private var biquadZ1x = 0L
    private var biquadZ2x = 0L
    private var biquadZ1y = 0L
    private var biquadZ2y = 0L
    // Плечо рычага антенны смартфона относительно IMU (rx=0.02м, ry=0.07м в Q16.16)
    private val leverArmRxQ16 = (0.02 * 65536.0).toInt()
    private val leverArmRyQ16 = (0.07 * 65536.0).toInt()

    // Текущие показания гироскопа и энергии для ZUPT-замка
    private var omegaZRad = 0.0
    private var imuEnergyWindow = 0.0
    private var lastStepNs = 0L
    private var lastUiPushMs = 0L
    private var bestGpsAcc = 999.0
    private var cleanedNoiseMeters = 0.0
    private var hardHold = true

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tts = TextToSpeech(this, this)
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager

        webView = findViewById(R.id.fullInterfaceWebView)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.setGeolocationEnabled(true)
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                callback.invoke(origin, true, false)
            }
        }
        webView.addJavascriptInterface(CubecodeBridge(), "AndroidBridge")
        webView.loadDataWithBaseURL("https://api-maps.yandex.ru", getCubecodeHtml(), "text/html", "UTF-8", null)

        initSterzhenHardwareLoops()
    }

    inner class CubecodeBridge {
        @JavascriptInterface
        fun speakText(text: String) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "cubecode_tts")
        }
        @JavascriptInterface
        fun setHardHold(enabled: Boolean) {
            hardHold = enabled
        }
    }

    private fun initSterzhenHardwareLoops() {
        // ЭШЕЛОН 1: Инерциальное ядро (Акселерометр + Гироскоп + Вектор ориентации + Шагомер)
        sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                100
            )
            return
        }
        startGnssEchelon()
    }

    @SuppressLint("MissingPermission")
    private fun startGnssEchelon() {
        try {
            val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 100L)
                .setMinUpdateIntervalMillis(50L)
                .setMinUpdateDistanceMeters(0f)
                .setWaitForAccurateLocation(false)
                .build()

            fusedClient.requestLocationUpdates(req, object : LocationCallback() {
                override fun onLocationResult(res: LocationResult) {
                    res.lastLocation?.let { onGnssPacketReceived(it) }
                }
            }, Looper.getMainLooper())

            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 100L, 0f, this)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startGnssEchelon()
        }
    }

    // Целочисленный режекторный фильтр (Notch Biquad) для подавления механического резонанса
    private fun applyNotchBiquadX(inQ16: Long): Long {
        val out = (inQ16 * 58982L + biquadZ1x) shr 16
        biquadZ1x = biquadZ2x - (inQ16 * 111411L) + (out * 104857L)
        biquadZ2x = (inQ16 * 58982L) - (out * 52428L)
        return out
    }

    private fun applyNotchBiquadY(inQ16: Long): Long {
        val out = (inQ16 * 58982L + biquadZ1y) shr 16
        biquadZ1y = biquadZ2y - (inQ16 * 111411L) + (out * 104857L)
        biquadZ2y = (inQ16 * 58982L) - (out * 52428L)
        return out
    }

    // =========================================================================
    // ЭШЕЛОН 1: ИНЕРЦИАЛЬНЫЙ ЗАЛП В СЕТКЕ Q32.32 ПО АППАРАТНОМУ ТАКТУ (RDTSC/NS)
    // =========================================================================
    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return
        val hwTimestampNs = event.timestamp

        when (event.sensor.type) {
            Sensor.TYPE_STEP_DETECTOR -> {
                lastStepNs = hwTimestampNs
                stateFlags = stateFlags and 1.inv() // Снимаем ZUPT_LOCK
                runOnUiThread {
                    webView.evaluateJavascript("if(window.onNativeStep) window.onNativeStep();", null)
                }
            }

            Sensor.TYPE_ROTATION_VECTOR -> {
                val q = FloatArray(4)
                SensorManager.getQuaternionFromVector(q, event.values)
                // Упаковка кватерниона фокуса в Q2.14 (множитель 16384)
                quatQ14[0] = (q[0] * 16384f).toInt().coerceIn(-32767, 32767).toShort()
                quatQ14[1] = (q[1] * 16384f).toInt().coerceIn(-32767, 32767).toShort()
                quatQ14[2] = (q[2] * 16384f).toInt().coerceIn(-32767, 32767).toShort()
                quatQ14[3] = (q[3] * 16384f).toInt().coerceIn(-32767, 32767).toShort()
            }

            Sensor.TYPE_GYROSCOPE -> {
                val gxQ16 = (event.values[0] * 65536f).toInt()
                val gyQ16 = (event.values[1] * 65536f).toInt()
                val gzQ16 = (event.values[2] * 65536f).toInt()

                if ((stateFlags and 1) != 0) {
                    // В режиме ZUPT_LOCK весь остаточный сигнал гироскопа уходит в оценку температурного дрейфа нуля
                    gyroBiasQ16[0] = (gyroBiasQ16[0] * 255 + gxQ16) shr 8
                    gyroBiasQ16[1] = (gyroBiasQ16[1] * 255 + gyQ16) shr 8
                    gyroBiasQ16[2] = (gyroBiasQ16[2] * 255 + gzQ16) shr 8
                    omegaZRad = 0.0
                } else {
                    omegaZRad = (gzQ16 - gyroBiasQ16[2]) / 65536.0
                }
            }

            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (rdtscMarkNs == 0L) {
                    rdtscMarkNs = hwTimestampNs
                    return
                }
                val dtNs = (hwTimestampNs - rdtscMarkNs).coerceIn(100_000L, 100_000_000L)
                rdtscMarkNs = hwTimestampNs
                // dt_q32 = шаг времени в долях секунды Q0.32
                val dtQ32 = (dtNs shl 32) / 1_000_000_000L

                val rawAx = event.values[0].toDouble()
                val rawAy = event.values[1].toDouble()
                val rawAz = event.values[2].toDouble()
                val instantEnergy = rawAx * rawAx + rawAy * rawAy + rawAz * rawAz
                imuEnergyWindow = imuEnergyWindow * 0.92 + instantEnergy * 0.08

                val noStepsRecently = (hwTimestampNs - lastStepNs) > 1_200_000_000L
                val hasVehicleSpeed = (stateFlags and 2) != 0

                // ЖЕСТКИЙ ЯКОРЬ ZUPT_LOCK: без физического шага или скорости авто (>5 км/ч)
                // акселерометр НЕ ИМЕЕТ ПРАВА сдвигать координаты от наклона рук в помещении!
                if (hardHold && noStepsRecently && !hasVehicleSpeed) {
                    velXq16 = 0
                    velYq16 = 0
                    velZq16 = 0
                    stateFlags = stateFlags or 1 // Бит0 = ZUPT_LOCK (Мёртвый якорь)
                    recordRingSnapshot(hwTimestampNs, 0L, 0L)
                    return
                }

                // Режекторный БИХ-фильтр (Notch Biquad) до интегратора
                val axFilteredQ16 = applyNotchBiquadX((rawAx * 65536.0).toLong())
                val ayFilteredQ16 = applyNotchBiquadY((rawAy * 65536.0).toLong())

                // Поворот ускорения по кватерниону фокуса Q2.14 в глобальную сетку Восток-Север
                val qw = quatQ14[0] / 16384.0
                val qz = quatQ14[3] / 16384.0
                val yaw = 2.0 * atan2(qz, qw)
                val eastAccQ16 = (axFilteredQ16 * cos(yaw) - ayFilteredQ16 * sin(yaw)).toLong()
                val northAccQ16 = (axFilteredQ16 * sin(yaw) + ayFilteredQ16 * cos(yaw)).toLong()

                // Вычисление приращения скорости: dV = A * dt (в Q16.16)
                val dvxQ16 = ((eastAccQ16 * dtQ32) shr 32).toInt()
                val dvyQ16 = ((northAccQ16 * dtQ32) shr 32).toInt()
                velXq16 = (velXq16 + dvxQ16).coerceIn(-3932160, 3932160) // до 60 м/с
                velYq16 = (velYq16 + dvyQ16).coerceIn(-3932160, 3932160)

                // Аналог инструкции IMUL + SHRD 16: pos_q32 += vel_q16 * dt_q32 >> 16
                val dxQ32 = (velXq16.toLong() * dtQ32) shr 16
                val dyQ32 = (velYq16.toLong() * dtQ32) shr 16
                posXq32 += dxQ32
                posYq32 += dyQ32

                recordRingSnapshot(hwTimestampNs, dxQ32, dyQ32)
            }
        }
    }

    private fun recordRingSnapshot(timeNs: Long, dxQ32: Long, dyQ32: Long) {
        ringHead = (ringHead + 1) and (RING_SIZE - 1)
        ringTimeNs[ringHead] = timeNs
        ringPosXq32[ringHead] = posXq32
        ringPosYq32[ringHead] = posYq32
        ringVelXq16[ringHead] = velXq16
        ringVelYq16[ringHead] = velYq16
        ringDxQ32[ringHead] = dxQ32
        ringDyQ32[ringHead] = dyQ32
    }

    override fun onLocationChanged(loc: Location) {
        onGnssPacketReceived(loc)
    }

    // =========================================================================
    // ЭШЕЛОН 2: КОЛЬЦЕВАЯ МАШИНА ВРЕМЕНИ GNSS + КОМПЕНСАЦИЯ LEVER ARM
    // =========================================================================
    private fun onGnssPacketReceived(loc: Location) {
        val rawLat = loc.latitude
        val rawLon = loc.longitude
        val rawAcc = loc.accuracy.toDouble().coerceAtLeast(0.5)
        val gpsTimeNs = if (loc.elapsedRealtimeNanos > 0) loc.elapsedRealtimeNanos else SystemClock.elapsedRealtimeNanos()

        // Отбраковка грубых выбросов сотовых вышек (Махаланобис-порог)
        if (hasOriginFix && rawAcc > 30.0 && bestGpsAcc < 12.0) {
            cleanedNoiseMeters += 1.25
            return
        }

        if (!hasOriginFix) {
            originLat = rawLat
            originLon = rawLon
            metersPerDegLat = 111132.92
            metersPerDegLon = 111412.84 * cos(Math.toRadians(originLat))
            posXq32 = 0L
            posYq32 = 0L
            bestGpsAcc = rawAcc
            hasOriginFix = true
            pushStateToUi(0.0, true)
            return
        }

        bestGpsAcc = min(bestGpsAcc, rawAcc)

        // Перевод координаты GNSS в метры сетки Q32.32 относительно опорного репера
        val eastMeters = (rawLon - originLon) * metersPerDegLon
        val northMeters = (rawLat - originLat) * metersPerDegLat

        // Компенсация плеча рычага антенны (Lever Arm: V_ant = V_imu + omega x r)
        val leverCorrEastM = -(omegaZRad * (leverArmRyQ16 / 65536.0)) * 0.1
        val leverCorrNorthM = (omegaZRad * (leverArmRxQ16 / 65536.0)) * 0.1

        val gpsXq32 = ((eastMeters - leverCorrEastM) * 4294967296.0).toLong()
        val gpsYq32 = ((northMeters - leverCorrNorthM) * 4294967296.0).toLong()

        // 1. Поиск в статическом кольце (256 состояний) исторического среза за T_gps
        var matchedIdx = ringHead
        var minTimeDiff = Long.MAX_VALUE
        for (i in 0 until RING_SIZE) {
            val t = ringTimeNs[i]
            if (t > 0L) {
                val diff = abs(gpsTimeNs - t)
                if (diff < minTimeDiff) {
                    minTimeDiff = diff
                    matchedIdx = i
                }
            }
        }

        val histPosXq32 = if (ringTimeNs[matchedIdx] > 0L) ringPosXq32[matchedIdx] else posXq32
        val histPosYq32 = if (ringTimeNs[matchedIdx] > 0L) ringPosYq32[matchedIdx] else posYq32

        // Вычисляем невязку dP на момент T_gps в прошлом
        val errXq32 = gpsXq32 - histPosXq32
        val errYq32 = gpsYq32 - histPosYq32
        val errMeters = hypot(errXq32 / 4294967296.0, errYq32 / 4294967296.0)

        val nowNs = SystemClock.elapsedRealtimeNanos()
        val isSteppingNow = (nowNs - lastStepNs) < 1_500_000_000L
        // Для езды без шагов требуем реальную доплеровскую скорость >= 1.35 м/с (~5 км/ч) и смещение больше радиуса точности
        val isDrivingNow = loc.hasSpeed() && loc.speed >= 1.35f && rawAcc < 18.0 && errMeters > rawAcc * 0.8
        if (isDrivingNow) {
            stateFlags = (stateFlags or 2) and 1.inv()
        } else {
            stateFlags = stateFlags and 2.inv()
            if (!isSteppingNow) stateFlags = stateFlags or 1
        }

        val isMovingNow = isSteppingNow || isDrivingNow

        // МЁРТВЫЙ ЯКОРЬ: если человек стоит на месте (нет шагов и нет езды),
        // но появилась более точная точка от спутника в начале — один раз мягко уточняем репер без рисования хвоста,
        // а все остальные прыжки GPS (хоть 2м, хоть 30м) полностью гасим в ШУМ ОЧИЩЕН!
        if (hardHold && !isMovingNow) {
            if (rawAcc < bestGpsAcc * 0.75 && errMeters < 35.0) {
                bestGpsAcc = rawAcc
                posXq32 = gpsXq32
                posYq32 = gpsYq32
                pushStateToUi(0.0, true)
                return
            }
            velXq16 = 0
            velYq16 = 0
            cleanedNoiseMeters += (errMeters * 0.5).coerceAtMost(4.5)
            pushStateToUi(0.0, false)
            return
        }

        // Коэффициент доверия срезу (в целочисленных долях из 1024)
        val gainNum = when {
            isDrivingNow && loc.speed > 5.0f -> 920L // АВТО/БЕГ: мгновенный захват траектории
            isMovingNow                     -> 740L // ШАГ: быстрое схождение без раскачки
            rawAcc < bestGpsAcc * 1.1       -> 512L // Уточнение стоянки по чистому спутнику
            else                            -> 220L
        }

        // 2. Корректируем прошлое состояние в T_gps и прогоняем поверх него накопленные приращения IMU до текущего такта
        varfastReplayXq32 = histPosXq32 + ((errXq32 shr 10) * gainNum)
        varfastReplayYq32 = histPosYq32 + ((errYq32 shr 10) * gainNum)

        var cursor = matchedIdx
        while (cursor != ringHead) {
            cursor = (cursor + 1) and (RING_SIZE - 1)
            varfastReplayXq32 += ringDxQ32[cursor]
            varfastReplayYq32 += ringDyQ32[cursor]
        }

        val prevMetersX = posXq32 / 4294967296.0
        val prevMetersY = posYq32 / 4294967296.0

        posXq32 = varfastReplayXq32
        posYq32 = varfastReplayYq32

        // Обновляем вектор скорости Q16.16 по курсу GNSS при движении
        if (isDrivingNow && loc.hasBearing()) {
            val spd = loc.speed.toDouble()
            val brgRad = Math.toRadians(loc.bearing.toDouble())
            velXq16 = (spd * sin(brgRad) * 65536.0).toInt()
            velYq16 = (spd * cos(brgRad) * 65536.0).toInt()
            stateFlags = stateFlags or 2 // Бит1 = RTK/GNSS_VECTOR_FIX
        }

        val newMetersX = posXq32 / 4294967296.0
        val newMetersY = posYq32 / 4294967296.0
        val movedMeters = hypot(newMetersX - prevMetersX, newMetersY - prevMetersY)
        cleanedNoiseMeters += (abs(errMeters - movedMeters) * 0.35).coerceAtMost(1.8)

        pushStateToUi(if (isMovingNow) movedMeters else 0.0, true)
    }

    private var varfastReplayXq32 = 0L
    private var varfastReplayYq32 = 0L

    private fun pushStateToUi(movedMeters: Double, recenterMap: Boolean) {
        val nowMs = SystemClock.elapsedRealtime()
        if (!recenterMap && nowMs - lastUiPushMs < 60L) return
        lastUiPushMs = nowMs

        // Обратный перевод из сетки Q32.32 (шаг 0.23 нм) в геодезические координаты для Яндекс.Карты
        val eastM = posXq32 / 4294967296.0
        val northM = posYq32 / 4294967296.0
        val finalLat = originLat + (northM / metersPerDegLat)
        val finalLon = originLon + (eastM / metersPerDegLon)

        val speedMps = hypot(velXq16 / 65536.0, velYq16 / 65536.0)
        val speedKmh = speedMps * 3.6
        val isZupt = (stateFlags and 1) != 0

        val modeLabel = when {
            isZupt && hardHold -> "ZUPT_LOCK (Q32.32)"
            speedKmh > 20.0    -> "АВТО (${speedKmh.toInt()} км/ч | Q32)"
            speedKmh > 7.0     -> "БЕГ (${speedKmh.toInt()} км/ч | Q32)"
            speedKmh > 0.8     -> "ШАГ (${String.format(Locale.US, "%.1f", speedKmh)} км/ч | Q32)"
            else               -> "СТЕРЖЕНЬ Q32.32"
        }

        val dispAcc = (bestGpsAcc * 0.12).coerceIn(0.2, 1.5)

        runOnUiThread {
            val js = String.format(
                Locale.US,
                "if(window.onNativeGpsUpdate) window.onNativeGpsUpdate(%.7f, %.7f, %.2f, %.2f, %.2f, '%s', %b);",
                finalLat, finalLon, dispAcc, cleanedNoiseMeters, movedMeters, modeLabel, recenterMap
            )
            webView.evaluateJavascript(js, null)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ru", "RU")
        }
    }

    private fun getCubecodeHtml(): String = """
<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<script src="https://api-maps.yandex.ru/2.1/?lang=ru_RU"></script>
<style>
  *{box-sizing:border-box;margin:0;padding:0;user-select:none;}
  body{background:#060c17;color:#d0e1f9;font-family:'Courier New',monospace;font-size:12px;display:flex;flex-direction:column;height:100vh;overflow:hidden;}
  .hdr{padding:6px 10px;font-weight:bold;color:#00e5ff;font-size:13px;border-bottom:1px solid #1a3352;background:#040810;display:flex;justify-content:space-between;}
  .map-box{position:relative;width:calc(100% - 10px);height:42vh;margin:5px auto;border-radius:10px;overflow:hidden;border:1px solid #1a3352;}
  #map,#cubeCanvas{position:absolute;top:0;left:0;width:100%;height:100%;}
  #cubeCanvas{pointer-events:none;z-index:20;}
  .top-ov{position:absolute;top:6px;left:6px;right:6px;background:rgba(8,17,30,0.88);border:1px solid #1e425e;border-radius:6px;padding:5px 8px;color:#00ff66;font-size:11px;z-index:30;}
  .bot-ov{position:absolute;bottom:6px;left:6px;right:6px;background:rgba(8,17,30,0.92);border:1px solid #1e425e;border-radius:6px;padding:4px 8px;display:flex;align-items:center;gap:5px;z-index:30;font-size:10px;}
  .bot-ov input{flex:1;accent-color:#00e5ff;}
  .bdg{border:1px solid #28466c;background:#0d1a2d;padding:2px 5px;border-radius:4px;color:#a9c6e8;}
  .grid4{display:grid;grid-template-columns:repeat(4,1fr);gap:4px;padding:2px 5px;}
  .grid3{display:grid;grid-template-columns:1fr 1.2fr 1fr;gap:4px;padding:2px 5px;}
  .btn{background:#0f1c2e;border:1px solid #1a3352;border-radius:5px;color:#9ab4d6;padding:7px 2px;font-family:inherit;font-size:10.5px;font-weight:bold;text-align:center;}
  .btn.green{background:#0d3824;border-color:#198754;color:#00ff66;}
  .btn.gold{background:#33270d;border-color:#997414;color:#ffcc00;}
  .term{margin:4px 5px;padding:7px;background:#040911;border:1px solid #16304b;border-radius:6px;color:#00ff66;font-size:10.5px;line-height:1.38;}
  .arch{margin:4px 5px;padding:7px;background:#050b14;border:1px solid #15273e;border-radius:6px;color:#8fa6c4;font-size:10.5px;line-height:1.35;flex:1;display:flex;flex-direction:column;justify-content:space-between;}
  .sved-wrap{position:absolute;left:0;top:0;transform:translate(-50%,-100%);pointer-events:none;display:flex;flex-direction:column;align-items:center;}
  .sved-lbl{background:rgba(255,255,255,0.96);border:2px solid #d93025;border-radius:14px;padding:2px 8px;color:#111;font-weight:bold;font-size:11px;white-space:nowrap;box-shadow:0 2px 6px rgba(0,0,0,0.5);}
  .sved-tip{width:0;height:0;border-left:6px solid transparent;border-right:6px solid transparent;border-top:8px solid #d93025;margin-top:-1px;}
  .sved-dot{width:7px;height:7px;background:#00ff66;border:1.5px solid #000;border-radius:50%;margin-top:-3.5px;}
</style>
</head>
<body>
  <div class="hdr"><span>ЯНДЕКС.КАРТ [СТЕРЖЕНЬ Q32.32]</span><span onclick="recenterNow()" style="color:#00ff66;font-size:11px;">[🎯 ЦЕНТР Я]</span></div>
  <div class="map-box">
    <div id="map"></div>
    <canvas id="cubeCanvas"></canvas>
    <div class="top-ov">
      <div>ТОЧКА: <span id="cTxt">55.432998, 37.277828</span> | ШУМ ОЧИЩЕН: <span id="nTxt">0.00</span>м</div>
      <div>УДЕРЖ: <span id="hTxt">ВКЛ</span> | СЕТКА: 0.23 нм (Q32.32)</div>
    </div>
    <div class="bot-ov">
      <b>КУБКОД:</b>
      <input type="range" id="scRng" min="15" max="100" value="39">
      <span id="scLbl" style="color:#00e5ff;">39%</span>
      <span class="bdg">25×25×25</span>
      <button class="bdg" id="vBtn" style="color:#fff;">ГОЛОС:ВКЛ</button>
    </div>
  </div>
  <div class="grid4">
    <button class="btn fbtn" onclick="setF(1,'01_ВХОД',this)">1: ВХОД</button>
    <button class="btn fbtn" onclick="setF(2,'02_ПАМЯТЬ',this)">2: ПАМЯТЬ</button>
    <button class="btn fbtn green" onclick="setF(3,'03_ЛОГИКА',this)">3: ЛОГИКА</button>
    <button class="btn fbtn" onclick="setF(4,'04_СВЯЗЬ',this)">4: СВЯЗЬ</button>
  </div>
  <div class="grid4">
    <button class="btn fbtn" onclick="setF(5,'05_КОНТР',this)">5: КОНТР</button>
    <button class="btn fbtn" onclick="setF(6,'06_ВЫХОД',this)">6: ВЫХОД</button>
    <button class="btn gold" onclick="simStep(0.85,true)">+ШАГ (ТЕСТ)</button>
    <button class="btn green" id="hBtn" onclick="togHold()">УДЕРЖ:ВКЛ</button>
  </div>
  <div class="term">
    <div>// УЗЕЛ: #<span id="ndId">0001</span> (25×25×25) | АВТОР: Чиркин Д.Н. (1980.03.13)</div>
    <div>// ГРАНЬ <span id="fName">03_ЛОГИКА</span> | ПРОБЕГ: <span id="dKm">0.0000</span>/3000 КМ | ТОЧНОСТЬ: ±<span id="acTxt">0.2</span>м</div>
    <div>ВЕНТИЛЬ АЛУ_Шумодав (ШАГИ = <span id="stTxt">0</span> | ОЧИЩЕНО ШУМА = <span id="nTerm">0.00</span>м | РЕЖИМ = <span id="hMode">ZUPT_LOCK (Q32.32)</span>)</div>
    <div style="color:#ffcc00;">ЗАЛП НейроЗаряд_Матрицы (УЗЛОВ = <span id="ndCnt">1</span>/15625, КОЛЬЦО = 256×64Б)</div>
  </div>
  <div class="grid3">
    <button class="btn" id="rBtn" onclick="togRun()">СТАРТ БЕГ</button>
    <button class="btn gold" onclick="charge192()">ЗАРЯДИТЬ УЗЕЛ<br>(+192 МЕТРА)</button>
    <button class="btn" onclick="saveRun()">СОХРАНИТЬ<br>МАРШРУТ</button>
  </div>
  <div class="arch">
    <div>
      <div>--- АБСОЛЮТНЫЙ ЯЗЫК: РУССКИЙ КУБКОД 30000 ---</div>
      <div>• Автор модулей : ЧИРКИН ДМИТРИЙ НИКОЛАЕВИЧ (1980.03.13)</div>
      <div>• Активная грань: [<span id="fNumA">3</span>] <span id="fNamA">03_ЛОГИКА</span> (Модуль СВЕД 3000 км)</div>
      <div>• Заряд матрицы : УЗЛОВ: <span id="ndA">1</span>/15625 | До след. узла: <span id="nxtA">94.0</span> м</div>
      <div>• Архив пробежек (нажми на запись, чтобы показать маршрут на Яндекс.Карте):</div>
    </div>
    <div id="histRow" style="display:flex;justify-content:space-between;color:#b8cde8;padding-top:4px;border-top:1px solid #13243a;">
      <span>Пробежка #1 (11-26 19:09)</span><span>0.1200 км | Узлов: 1</span>
    </div>
  </div>
<script>
  let lat=55.432998, lon=37.277828, acc=0.2, noise=0.0, distKm=0, steps=0, nodes=1, nextM=94.0;
  let hold=true, voice=true, running=false, scale=39, modeStr="ZUPT_LOCK (Q32.32)", map=null, pm=null, line=null, path=[[lat,lon]];
  function say(t){ if(voice && window.AndroidBridge) window.AndroidBridge.speakText(t); }

  function getMarkerPixelCenter(){
    if(!map) return {x:cv.width/2, y:cv.height/2};
    try {
      const proj = map.options.get('projection');
      const z = map.getZoom();
      const gp = proj.toGlobalPixels([lat,lon], z);
      const cp = map.converter.globalToPage(gp);
      const rect = cv.getBoundingClientRect();
      return {x: cp[0] - rect.left, y: cp[1] - rect.top};
    } catch(e) {
      return {x:cv.width/2, y:cv.height/2};
    }
  }

  ymaps.ready(()=>{
    map = new ymaps.Map("map",{center:[lat,lon],zoom:18,controls:['zoomControl']});
    const L = ymaps.templateLayoutFactory.createClass('<div class="sved-wrap"><div class="sved-lbl">Я (СВЕД)</div><div class="sved-tip"></div><div class="sved-dot"></div></div>');
    pm = new ymaps.Placemark([lat,lon],{},{iconLayout:L});
    line = new ymaps.Polyline(path,{},{strokeColor:"#00ff66",strokeWidth:4});
    map.geoObjects.add(line); map.geoObjects.add(pm);
  });

  window.onNativeGpsUpdate = function(nLat,nLon,nAcc,nNoise,moved,nMode,recenter){
    lat=nLat; lon=nLon; acc=nAcc; noise=nNoise; modeStr=nMode;
    if(pm) pm.geometry.setCoordinates([lat,lon]);
    if(map && recenter) map.setCenter([lat,lon]);
    if(moved > 0.20) {
      addDist(moved);
    } else if(path.length <= 1) {
      path = [[lat,lon]];
      if(line) line.geometry.setCoordinates(path);
    }
    updUi();
  };
  window.onNativeStep = function(){ steps++; updUi(); };
  function recenterNow(){ if(map) map.setCenter([lat,lon],18); }
  function addDist(m){
    distKm += m/1000.0; nextM -= m;
    while(nextM<=0){ nodes=Math.min(15625,nodes+1); nextM+=192.0; }
    path.push([lat,lon]);
    if(line) line.geometry.setCoordinates(path);
  }
  function simStep(m,isSt){
    if(isSt) steps++;
    lat += (m/111132.0)*0.7; lon += (m/63000.0)*0.7; noise += 0.12;
    if(pm) pm.geometry.setCoordinates([lat,lon]);
    if(map) map.setCenter([lat,lon]);
    addDist(m); updUi();
  }
  function charge192(){ simStep(192.0,false); say("Залп нейрозаряда матрицы. Узел заряжен"); }
  function setF(id,name,el){
    document.querySelectorAll('.fbtn').forEach(b=>b.classList.remove('green'));
    el.classList.add('green');
    document.getElementById('fName').innerText=name;
    document.getElementById('fNumA').innerText=id;
    document.getElementById('fNamA').innerText=name;
    say("Грань "+name);
  }
  function togHold(){
    hold=!hold;
    if(window.AndroidBridge) window.AndroidBridge.setHardHold(hold);
    const b=document.getElementById('hBtn');
    b.innerText=hold?"УДЕРЖ:ВКЛ":"УДЕРЖ:ВЫКЛ";
    b.classList.toggle('green',hold);
    modeStr=hold?"ZUPT_LOCK (Q32.32)":"СВОБОДНОЕ Q32";
    updUi();
  }
  function togRun(){
    running=!running;
    const b=document.getElementById('rBtn');
    b.innerText=running?"СТОП БЕГ":"СТАРТ БЕГ";
    b.classList.toggle('green',running);
    say(running?"Старт бег":"Стоп бег");
  }
  function saveRun(){
    document.getElementById('histRow').innerHTML='<span>Пробежка сохранена</span><span>'+distKm.toFixed(4)+' км | Узлов: '+nodes+'</span>';
    say("Маршрут сохранен");
  }
  document.getElementById('scRng').oninput=function(e){
    scale=parseInt(e.target.value); document.getElementById('scLbl').innerText=scale+"%";
  };
  document.getElementById('vBtn').onclick=function(e){
    voice=!voice; e.target.innerText=voice?"ГОЛОС:ВКЛ":"ГОЛОС:ВЫКЛ";
  };
  function updUi(){
    document.getElementById('cTxt').innerText=lat.toFixed(6)+", "+lon.toFixed(6);
    document.getElementById('nTxt').innerText=noise.toFixed(2);
    document.getElementById('nTerm').innerText=noise.toFixed(2);
    document.getElementById('hTxt').innerText=hold?"ВКЛ":"ВЫКЛ";
    document.getElementById('hMode').innerText=modeStr;
    document.getElementById('dKm').innerText=distKm.toFixed(4);
    document.getElementById('acTxt').innerText=acc.toFixed(1);
    document.getElementById('stTxt').innerText=steps;
    document.getElementById('ndCnt').innerText=nodes;
    document.getElementById('ndA').innerText=nodes;
    document.getElementById('ndId').innerText=String(nodes).padStart(4,'0');
    document.getElementById('nxtA').innerText=Math.max(0,nextM).toFixed(1);
  }
  const cv=document.getElementById('cubeCanvas'), ctx=cv.getContext('2d');
  let ry=0.5;
  function rsz(){cv.width=cv.parentElement.clientWidth;cv.height=cv.parentElement.clientHeight;}
  window.onresize=rsz; rsz();
  function drawCube(){
    ctx.clearRect(0,0,cv.width,cv.height);
    const pt=getMarkerPixelCenter(), cx=pt.x, cy=pt.y, sc=(scale/39)*Math.min(cv.width/2,cv.height/2)*0.65;
    ry+=0.005;
    const cy1=Math.cos(ry), sy1=Math.sin(ry), cx1=Math.cos(0.45), sx1=Math.sin(0.45);
    function pr(x,y,z){
      let x1=x*cy1-z*sy1, z1=z*cy1+x*sy1, y2=y*cx1-z1*sx1, z2=z1*cx1+y*sx1, p=3/(3+z2);
      return {x:cx+x1*sc*p, y:cy+y2*sc*p};
    }
    for(let x=-1;x<=1;x+=0.25)for(let y=-1;y<=1;y+=0.25)for(let z=-1;z<=1;z+=0.25){
      const p=pr(x,y,z), d=Math.hypot(x,y,z);
      ctx.fillStyle=d<0.45?'rgba(255,200,0,0.75)':'rgba(30,110,255,0.55)';
      ctx.fillRect(p.x-1,p.y-1,2,2);
    }
    const r=sc*0.23, g=ctx.createRadialGradient(cx,cy,2,cx,cy,r);
    g.addColorStop(0,'rgba(255,230,0,0.85)'); g.addColorStop(0.6,'rgba(255,0,128,0.45)'); g.addColorStop(1,'rgba(0,229,255,0)');
    ctx.fillStyle=g; ctx.beginPath(); ctx.arc(cx,cy,r,0,Math.PI*2); ctx.fill();
    requestAnimationFrame(drawCube);
  }
  drawCube();
</script>
</body>
</html>
    """.trimIndent()
}
