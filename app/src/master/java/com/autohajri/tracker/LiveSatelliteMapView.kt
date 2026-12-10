package com.autohajri.tracker

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * V11.15 High-Speed Reusable Interactive HD Satellite & Street Live Map.
 * Keeps a single WebView alive across tab updates and pushes 0ms JS pin/style updates
 * without ever reloading tiles or leaking WebView memory.
 */
@SuppressLint("SetJavaScriptEnabled")
class LiveSatelliteMapView(
    context: Context,
    private val centerLat: Double,
    private val centerLng: Double,
    private val factoryName: String,
    private val radiusMeters: Float,
    private val initialStyle: String,
    private val workersJson: String,
    private val selectedDeviceId: String,
    private var onWorkerTapped: (String) -> Unit
) : WebView(context) {

    @Volatile private var pageLoaded = false
    private var pendingUpdateJs: String? = null

    init {
        setBackgroundColor(Color.parseColor("#0B1120"))
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true

        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoaded = true
                pendingUpdateJs?.let { js ->
                    pendingUpdateJs = null
                    evaluateJavascript(js, null)
                }
            }
        }

        addJavascriptInterface(object {
            @JavascriptInterface
            fun onWorkerSelected(deviceId: String) {
                post { onWorkerTapped(deviceId) }
            }
        }, "AndroidMapBridge")

        loadDataWithBaseURL(
            "https://autohajri.local/",
            buildLeafletHtml(),
            "text/html",
            "UTF-8",
            null
        )
    }

    fun updateMapState(
        newWorkersJson: String,
        newSelectedId: String,
        newStyleMode: String,
        newRadiusMeters: Float,
        newOnWorkerTapped: (String) -> Unit
    ) {
        onWorkerTapped = newOnWorkerTapped
        val js = "if(window.updateAutoHajriMap){window.updateAutoHajriMap($newWorkersJson, ${JSONObject.quote(newSelectedId)}, ${JSONObject.quote(newStyleMode)}, $newRadiusMeters);}"
        if (pageLoaded) {
            post { evaluateJavascript(js, null) }
        } else {
            pendingUpdateJs = js
        }
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        when (event?.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return super.onTouchEvent(event)
    }

    private fun buildLeafletHtml(): String {
        val safeSelected = JSONObject.quote(selectedDeviceId)
        val safeStyle = JSONObject.quote(initialStyle)

        return """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no"/>
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"/>
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>
<style>
  html, body, #map { margin:0; padding:0; width:100%; height:100%; background:#0B1120; font-family:-apple-system,Roboto,sans-serif; overflow:hidden; }
  .leaflet-control-attribution { font-size:8px !important; background:rgba(15,23,42,0.55) !important; color:#CBD5E1 !important; }
  .leaflet-control-attribution a { color:#93C5FD !important; }
  .wk-wrap { position:relative; display:flex; flex-direction:column; align-items:center; transform:translate(-50%,-50%); }
  .wk-pin {
    width:32px; height:32px; border-radius:50%;
    display:flex; align-items:center; justify-content:center;
    color:#fff; font-weight:800; font-size:11px; letter-spacing:0.3px;
    border:2.5px solid #fff; box-shadow:0 3px 10px rgba(0,0,0,0.45);
    position:relative; z-index:2; transition:transform 0.15s ease;
  }
  .wk-pin.selected { border:3px solid #FDE047; transform:scale(1.18); box-shadow:0 0 0 4px rgba(253,224,71,0.35), 0 4px 14px rgba(0,0,0,0.6); }
  .wk-pulse {
    position:absolute; top:0; left:50%; width:32px; height:32px; margin-left:-16px;
    border-radius:50%; z-index:1; animation:pulseRing 2.1s infinite ease-out;
  }
  @keyframes pulseRing {
    0% { transform:scale(0.95); opacity:0.75; }
    100% { transform:scale(2.15); opacity:0; }
  }
  .wk-label {
    margin-top:2px; padding:1px 6px; border-radius:6px;
    background:rgba(15,23,42,0.88); color:#F8FAFC;
    font-size:9.5px; font-weight:700; white-space:nowrap;
    border:1px solid rgba(255,255,255,0.22); box-shadow:0 2px 6px rgba(0,0,0,0.4);
  }
  .wk-label.selected { background:#1E1B4B; color:#FDE047; border-color:#FDE047; }
  .fac-pin {
    width:26px; height:26px; border-radius:8px; background:#0F172A;
    border:2px solid #10B981; color:#10B981; font-size:13px;
    display:flex; align-items:center; justify-content:center;
    box-shadow:0 3px 10px rgba(0,0,0,0.5); transform:translate(-50%,-50%);
  }
  .map-fab-bar {
    position:fixed; right:10px; bottom:24px; z-index:999;
    display:flex; flex-direction:column; gap:7px;
  }
  .map-fab {
    background:rgba(15,23,42,0.88); color:#fff; border:1px solid rgba(255,255,255,0.22);
    border-radius:10px; padding:6px 10px; font-size:11px; font-weight:700;
    box-shadow:0 3px 10px rgba(0,0,0,0.35); cursor:pointer;
  }
  #offlineBanner {
    display:none; position:fixed; inset:0; z-index:1000; background:#0F172A;
    color:#E2E8F0; align-items:center; justify-content:center; flex-direction:column;
    text-align:center; padding:24px; font-size:13px;
  }
</style>
</head>
<body>
<div id="map"></div>
<div class="map-fab-bar">
  <button class="map-fab" onclick="centerFactory()">🎯 Factory</button>
  <button class="map-fab" onclick="fitAllWorkers()">🔍 Fit All</button>
</div>
<div id="offlineBanner">
  <div style="font-size:26px;margin-bottom:8px;">📡</div>
  <div style="font-weight:700;margin-bottom:4px;">Satellite Tiles Loading / Offline</div>
  <div style="color:#94A3B8;font-size:11.5px;">Switch to <b>Radar</b> mode above for instant offline compass view.</div>
</div>
<script>
(function(){
  if (typeof L === 'undefined') {
    document.getElementById('offlineBanner').style.display = 'flex';
    return;
  }
  var cLat = $centerLat;
  var cLng = $centerLng;
  var radM = $radiusMeters;
  var curStyle = $safeStyle;

  var map = L.map('map', { zoomControl: false, attributionControl: true }).setView([cLat, cLng], 17);

  var satLayer = L.tileLayer('https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}', {
    maxZoom: 19, attribution: 'Esri Satellite'
  });
  var satLabels = L.tileLayer('https://services.arcgisonline.com/ArcGIS/rest/services/Reference/World_Boundaries_and_Places/MapServer/tile/{z}/{y}/{x}', {
    maxZoom: 19, opacity: 0.78
  });
  var streetLayer = L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
    maxZoom: 19, attribution: 'OSM'
  });

  function applyStyle(styleMode) {
    if (map.hasLayer(satLayer)) map.removeLayer(satLayer);
    if (map.hasLayer(satLabels)) map.removeLayer(satLabels);
    if (map.hasLayer(streetLayer)) map.removeLayer(streetLayer);
    if (styleMode === 'STREET') {
      streetLayer.addTo(map);
    } else {
      satLayer.addTo(map);
      satLabels.addTo(map);
    }
    curStyle = styleMode;
  }
  applyStyle(curStyle);

  var floorCircle = L.circle([cLat, cLng], {
    radius: radM, color: '#10B981', weight: 2.2, fillColor: '#10B981', fillOpacity: 0.14
  }).addTo(map);
  var bufCircle = L.circle([cLat, cLng], {
    radius: Math.max(260, radM + 100), color: '#818CF8', weight: 1.5, dashArray: '6 5', fillOpacity: 0.0
  }).addTo(map);

  L.marker([cLat, cLng], {
    interactive: false,
    icon: L.divIcon({ className: '', html: '<div class="fac-pin">🏭</div>', iconSize: [26, 26] })
  }).addTo(map);

  var markerGroup = L.layerGroup().addTo(map);
  var boundsPts = [[cLat, cLng]];

  function renderPins(workers, selId, shouldPan) {
    markerGroup.clearLayers();
    boundsPts = [[cLat, cLng]];
    var selLatLng = null;
    workers.forEach(function(w) {
      var isSel = (w.id === selId);
      var pulseHtml = (w.zone === 'WORKING' || w.zone === 'FLOOR')
        ? '<div class="wk-pulse" style="background:' + w.color + ';"></div>'
        : '';
      var html = '<div class="wk-wrap">' + pulseHtml +
        '<div class="wk-pin' + (isSel ? ' selected' : '') + '" style="background:' + w.color + ';">' + w.initials + '</div>' +
        '<div class="wk-label' + (isSel ? ' selected' : '') + '">' + w.shortName + ' · ' + w.dist + '</div>' +
        '</div>';
      var m = L.marker([w.lat, w.lng], {
        zIndexOffset: isSel ? 900 : (w.zone === 'WORKING' ? 500 : 200),
        icon: L.divIcon({ className: '', html: html, iconSize: [0, 0] })
      }).addTo(markerGroup);
      m.on('click', function() {
        if (window.AndroidMapBridge && window.AndroidMapBridge.onWorkerSelected) {
          window.AndroidMapBridge.onWorkerSelected(w.id);
        }
      });
      if (w.distM < 3000) boundsPts.push([w.lat, w.lng]);
      if (isSel) selLatLng = [w.lat, w.lng];
    });
    if (shouldPan && selLatLng) {
      map.panTo(selLatLng, { animate: true, duration: 0.3 });
    }
  }

  renderPins($workersJson, $safeSelected, false);
  if (boundsPts.length > 1) {
    map.fitBounds(boundsPts, { padding: [38, 38], maxZoom: 17 });
  }

  window.updateAutoHajriMap = function(newWorkers, newSelId, newStyle, newRadius) {
    if (newStyle && newStyle !== curStyle) applyStyle(newStyle);
    if (newRadius && newRadius > 50) {
      floorCircle.setRadius(newRadius);
      bufCircle.setRadius(Math.max(260, newRadius + 100));
    }
    renderPins(newWorkers, newSelId, true);
  };

  window.centerFactory = function() {
    map.setView([cLat, cLng], 17, { animate: true });
  };
  window.fitAllWorkers = function() {
    if (boundsPts.length > 1) {
      map.fitBounds(boundsPts, { padding: [36, 36], maxZoom: 17, animate: true });
    } else {
      map.setView([cLat, cLng], 17, { animate: true });
    }
  };
})();
</script>
</body>
</html>
        """.trimIndent()
    }

    companion object {
        fun buildWorkersJson(
            projections: List<MapWorkerPin>,
            centerLat: Double,
            centerLng: Double
        ): String {
            val arr = JSONArray()
            val cosLat = kotlin.math.cos(Math.toRadians(centerLat)).coerceAtLeast(0.2)
            for (p in projections) {
                val useRealGps = p.hasRealGps && p.lat != 0.0 && p.lng != 0.0 &&
                    !(p.zone == "ROOM" && p.rawDistM <= 150f)
                val finalLat: Double
                val finalLng: Double
                if (useRealGps) {
                    finalLat = p.lat
                    finalLng = p.lng
                } else {
                    val dNorth = p.effectiveDistM * kotlin.math.cos(p.bearingRad)
                    val dEast = p.effectiveDistM * kotlin.math.sin(p.bearingRad)
                    finalLat = centerLat + (dNorth / 111_320.0)
                    finalLng = centerLng + (dEast / (111_320.0 * cosLat))
                }
                arr.put(JSONObject().apply {
                    put("id", p.deviceId)
                    put("initials", p.initials)
                    put("shortName", p.shortName)
                    put("dist", p.distLabel)
                    put("distM", p.effectiveDistM.toDouble())
                    put("zone", p.zone)
                    put("color", p.colorHex)
                    put("lat", finalLat)
                    put("lng", finalLng)
                })
            }
            return arr.toString()
        }
    }

    data class MapWorkerPin(
        val deviceId: String,
        val initials: String,
        val shortName: String,
        val distLabel: String,
        val effectiveDistM: Float,
        val rawDistM: Float,
        val bearingRad: Double,
        val zone: String,
        val colorHex: String,
        val lat: Double,
        val lng: Double,
        val hasRealGps: Boolean
    )
}
