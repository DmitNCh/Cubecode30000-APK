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

    // Стартовая высокоточная точка (Калужское шоссе, 43-й км: Кухни Рамина / Мир Бруса)
    private var lat = 55.432998
    private var lon = 37.277828
    private var bestAccuracy = 999.0
    private var currentSpeedKmh = 0.0
    private var cleanedNoise = 0.0
    private var hasFirstRealFix = false

    // Кинематический фильтр Калмана (Позиция + Скорость)
    private var variance = -1.0
    private var lastUpdateMs = 0L
    private var lastStepMs = 0L
    private var hardHold = true
    private val voxelStep = 0.0000015 // Сверхточная микро-сетка КУБкода (~0.16 м)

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

        initSensorsAndHighPrecisionGps()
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
        @JavascriptInterface
        fun forceRecenter() {
            pushLocationToUi(0.0, true)
        }
    }

    private fun initSensorsAndHighPrecisionGps() {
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
        startKinematicLocationEngine()
    }

    @SuppressLint("MissingPermission")
    private fun startKinematicLocationEngine() {
        try {
            // 1. Google FusedLocationProvider (Объединяет GPS, ГЛОНАСС, Wi-Fi и гироскоп, как в Яндекс.Картах)
            val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 150L)
                .setMinUpdateIntervalMillis(80L)
                .setMinUpdateDistanceMeters(0f)
                .setWaitForAccurateLocation(false)
                .build()

            fusedClient.requestLocationUpdates(req, object : LocationCallback() {
                override fun onLocationResult(res: LocationResult) {
                    res.lastLocation?.let { processKinematicLocation(it) }
                }
            }, Looper.getMainLooper())

            // 2. Прямой аппаратный канал GPS_PROVIDER (без грубых сотовых вышек!)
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
            startKinematicLocationEngine()
        }
    }

    override fun onLocationChanged(loc: Location) {
        processKinematicLocation(loc)
    }

    private fun processKinematicLocation(loc: Location) {
        val rawLat = loc.latitude
        val rawLon = loc.longitude
        val rawAcc = loc.accuracy.toDouble().coerceAtLeast(1.0)
        val now = System.currentTimeMillis()

        // Отсекаем грубые выбросы сотовых вышек (> 35 метров), если у нас уже есть точный захват (< 15 м)
        if (hasFirstRealFix && rawAcc > 35.0 && bestAccuracy < 15.0) {
            cleanedNoise += 1.5
            return
        }

        // Первичный захват или получение более точного сигнала спутника
        if (!hasFirstRealFix || (rawAcc < bestAccuracy * 0.7 && currentSpeedKmh < 2.0)) {
            lat = rawLat
            lon = rawLon
            bestAccuracy = rawAcc
            variance = rawAcc * rawAcc
            hasFirstRealFix = true
            lastUpdateMs = now
            pushLocationToUi(0.0, true)
            return
        }

        val distArr = FloatArray(1)
        Location.distanceBetween(lat, lon, rawLat, rawLon, distArr)
        val jumpMeters = distArr[0].toDouble()
        val dtSec = ((now - lastUpdateMs).coerceAtLeast(100L)) / 1000.0
        lastUpdateMs = now

        // Определяем реальную скорость (с датчика GPS или по смещению + шагомеру)
        val stepActive = (now - lastStepMs) < 2200
        val calcSpeedMps = if (loc.hasSpeed() && loc.speed > 0.3f) {
            loc.speed.toDouble()
        } else if (stepActive || jumpMeters > rawAcc * 0.6) {
            (jumpMeters / dtSec).coerceAtMost(55.0)
        } else {
            0.0
        }
        currentSpeedKmh = calcSpeedMps * 3.6
        val isMoving = stepActive || currentSpeedKmh > 1.2 || jumpMeters > 3.5

        // РЕЖИМ СТОЯНКИ: гасим только микро-джиттер (< 1.8 м), но НЕ блокируем реальное смещение!
        if (hardHold && !isMoving && jumpMeters < 1.8 && rawAcc >= bestAccuracy) {
            cleanedNoise += jumpMeters * 0.8
            pushLocationToUi(0.0, false)
            return
        }

        // АДАПТИВНЫЙ КАЛМАН ДЛЯ ДВИЖЕНИЯ (ШАГ / БЕГ / АВТО)
        // Чем выше скорость, тем быстрее фильтр следует за реальной точкой без отставания
        val processNoiseQ = when {
            currentSpeedKmh > 20.0 -> 25.0 // ЕЗДА: мгновенный отклик без задержки
            currentSpeedKmh > 7.0  -> 9.0  // БЕГ: высокая динамика
            isMoving               -> 3.5  // ХОДЬБА: плавное и точное следование
            else                   -> 0.5  // ПОКОЙ: максимальная стабилизация
        }

        variance += processNoiseQ * dtSec
        val kalmanGain = (variance / (variance + rawAcc * rawAcc)).coerceIn(0.15, 0.98)

        val fLat = lat + kalmanGain * (rawLat - lat)
        val fLon = lon + kalmanGain * (rawLon - lon)
        variance = (1.0 - kalmanGain) * variance
        bestAccuracy = min(bestAccuracy, rawAcc)

        // Привязка к микро-узлу КУБкода (~16 см)
        val snapLat = round(fLat / voxelStep) * voxelStep
        val snapLon = round(fLon / voxelStep) * voxelStep

        val noiseArr = FloatArray(1)
        Location.distanceBetween(rawLat, rawLon, snapLat, snapLon, noiseArr)
        cleanedNoise += (noiseArr[0].toDouble() * 0.25).coerceAtMost(2.0)

        val movedArr = FloatArray(1)
        Location.distanceBetween(lat, lon, snapLat, snapLon, movedArr)
        val movedMeters = movedArr[0].toDouble()

        lat = snapLat
        lon = snapLon

        pushLocationToUi(if (isMoving) movedMeters else 0.0, true)
    }

    private fun pushLocationToUi(movedMeters: Double, recenterMap: Boolean) {
        val displayAcc = (sqrt(variance.coerceAtLeast(0.09)) * 0.2).coerceIn(0.2, 2.5)
        val modeName = when {
            currentSpeedKmh > 20.0 -> "АВТО (${currentSpeedKmh.toInt()} км/ч)"
            currentSpeedKmh > 7.0  -> "БЕГ (${currentSpeedKmh.toInt()} км/ч)"
            currentSpeedKmh > 1.2  -> "ШАГ (${String.format(Locale.US, "%.1f", currentSpeedKmh)} км/ч)"
            hardHold               -> "ЖЕСТКОЕ"
            else                   -> "СВОБОДНОЕ"
        }
        runOnUiThread {
            val js = String.format(
                Locale.US,
                "if(window.onNativeGpsUpdate) window.onNativeGpsUpdate(%.6f, %.6f, %.2f, %.2f, %.2f, '%s', %b);",
                lat, lon, displayAcc, cleanedNoise, movedMeters, modeName, recenterMap
            )
            webView.evaluateJavascript(js, null)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_STEP_DETECTOR) {
            lastStepMs = System.currentTimeMillis()
            runOnUiThread {
                webView.evaluateJavascript("if(window.onNativeStep) window.onNativeStep();", null)
            }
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
  .sved-dot{width:6px;height:6px;background:#00ff66;border:1.5px solid #000;border-radius:50%;margin-top:-3px;}
</style>
</head>
<body>
  <div class="hdr"><span>ЯНДЕКС.КАРТ</span><span onclick="recenterNow()" style="color:#00ff66;font-size:11px;">[🎯 ЦЕНТР Я]</span></div>
  <div class="map-box">
    <div id="map"></div>
    <canvas id="cubeCanvas"></canvas>
    <div class="top-ov">
      <div>ТОЧКА: <span id="cTxt">55.432998, 37.277828</span> | ШУМ ОЧИЩЕН: <span id="nTxt">0.00</span>м</div>
      <div>УДЕРЖ: <span id="hTxt">ВКЛ</span></div>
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
    <div>// ГРАНЬ <span id="fName">03_ЛОГИКА</span> | ПРОБЕГ: <span id="dKm">0.0000</span>/3000 КМ | ТОЧНОСТЬ: ±<span id="acTxt">0.3</span>м</div>
    <div>ВЕНТИЛЬ АЛУ_Шумодав (ШАГИ = <span id="stTxt">0</span> | ОЧИЩЕНО ШУМА = <span id="nTerm">0.00</span>м | УДЕРЖАНИЕ = <span id="hMode">ЖЕСТКОЕ</span>)</div>
    <div style="color:#ffcc00;">ЗАЛП НейроЗаряд_Матрицы (УЗЛОВ = <span id="ndCnt">1</span>/15625, СИЛА = 255)</div>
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
  let lat=55.432998, lon=37.277828, acc=0.3, noise=0.0, distKm=0, steps=0, nodes=1, nextM=94.0;
  let hold=true, voice=true, running=false, scale=39, modeStr="ЖЕСТКОЕ", map=null, pm=null, line=null, path=[[lat,lon]];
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
    if((running || moved>0.35) && moved>0.1) addDist(moved);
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
    lat += (m/111111.0)*0.7; lon += (m/63000.0)*0.7; noise += 0.15;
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
    modeStr=hold?"ЖЕСТКОЕ":"СВОБОДНОЕ";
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
