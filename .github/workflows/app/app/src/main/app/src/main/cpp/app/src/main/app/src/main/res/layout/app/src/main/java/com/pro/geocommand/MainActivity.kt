package com.pro.geocommand

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.gdal.gdal.gdal
import org.gdal.gdalconst.gdalconstConstants
import org.gdal.ogr.FieldDefn
import org.gdal.ogr.ogr
import org.gdal.ogr.ogrConstants
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngQuad
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.ImageSource
import org.maplibre.android.style.sources.RasterDemSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.terrain.Terrain
import org.maplibre.geojson.Feature
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import kotlin.math.abs
import kotlin.math.floor

class MainActivity : AppCompatActivity() {

    companion object {
        init { System.loadLibrary("geocommand") }
    }

    external fun analyzeRfAndViewshedNative(
        demArray: FloatArray, width: Int, height: Int,
        txRow: Int, txCol: Int, txHeightMeters: Double,
        freqMhz: Double, txPowerDbm: Double, pixelSizeMeters: Double,
        maxSteps: Int, opticalOnly: Boolean
    ): IntArray

    external fun analyzeSlopeNative(
        demArray: FloatArray, width: Int, height: Int, pixelSizeMeters: Double
    ): IntArray

    external fun findOptimalPathNative(
        demArray: FloatArray, width: Int, height: Int,
        startR: Int, startC: Int, endR: Int, endC: Int,
        pixelSizeMeters: Double, maxSlopeDeg: Double
    ): IntArray

    data class DemModel(
        val filePath: String,
        val width: Int,
        val height: Int,
        val elevations: FloatArray,
        val geoTransform: DoubleArray,
        val terrainRgbPath: String
    )

    private lateinit var mapView: MapView
    private lateinit var map: MapLibreMap
    private lateinit var tvHud: TextView
    private var currentDem: DemModel? = null
    private var currentMode = "RF"
    private var routeStartPoint: LatLng? = null

    private val demPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { importDemFile(it) }
    }

    private val mbtilesPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { importOfflineMbtiles(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        gdal.AllRegister()
        ogr.RegisterAll()
        setContentView(R.layout.activity_main)

        tvHud = findViewById(R.id.tvHud)
        mapView = findViewById(R.id.mapView)
        mapView.onCreate(savedInstanceState)

        mapView.getMapAsync { maplibreMap ->
            map = maplibreMap
            map.setStyle(Style.Builder().fromUri("https://maplibre.org")) {
                map.cameraPosition = CameraPosition.Builder()
                    .target(LatLng(15.3694, 44.2066))
                    .zoom(11.0)
                    .tilt(60.0)
                    .build()
            }

            map.addOnCameraMoveListener {
                val pos = map.cameraPosition.target ?: return@addOnCameraMoveListener
                val elevText = getElevationAt(pos.latitude, pos.longitude)
                tvHud.text = String.format("LAT: %.5f | LON: %.5f | ELEV: %s | TILT: %.0f°",
                    pos.latitude, pos.longitude, elevText, map.cameraPosition.tilt)
            }

            map.addOnMapLongClickListener { point ->
                if (currentMode == "RF") showRfDialogAndRun(point)
                else executeRouting(point)
                true
            }
        }

        findViewById<Button>(R.id.btnImportDem).setOnClickListener { demPicker.launch("*/*") }
        findViewById<Button>(R.id.btnImportMbtiles).setOnClickListener { mbtilesPicker.launch("*/*") }
        findViewById<Button>(R.id.btnContours).setOnClickListener { drawContours() }
        findViewById<Button>(R.id.btnSlope).setOnClickListener { runSlopeAnalysis() }

        val btnToggle = findViewById<Button>(R.id.btnToggleMode)
        btnToggle.setOnClickListener {
            currentMode = if (currentMode == "RF") "ROUTE" else "RF"
            routeStartPoint = null
            btnToggle.text = if (currentMode == "RF") "5. وضع: بث RF / رؤية" else "5. وضع: أقرب طريق آمن"
            Toast.makeText(this, "تم التبديل إلى: ${btnToggle.text}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun getElevationAt(lat: Double, lon: Double): String {
        val dem = currentDem ?: return "N/A"
        val c = ((lon - dem.geoTransform[0]) / dem.geoTransform[1]).toInt()
        val r = ((lat - dem.geoTransform[3]) / dem.geoTransform[5]).toInt()
        return if (r in 0 until dem.height && c in 0 until dem.width) {
            String.format("%.0f m", dem.elevations[r * dem.width + c])
        } else "N/A"
    }

    private fun importOfflineMbtiles(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val mbtilesFile = File(cacheDir, "offline_basemap.mbtiles")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(mbtilesFile).use { output -> input.copyTo(output) }
            }
            withContext(Dispatchers.Main) {
                map.getStyle { style ->
                    style.removeLayer("mbtiles-layer")
                    style.removeSource("mbtiles-src")
                    style.addSource(RasterSource("mbtiles-src", "mbtiles://${mbtilesFile.absolutePath}", 256))
                    style.addLayer(RasterLayer("mbtiles-layer", "mbtiles-src"))
                }
                Toast.makeText(this@MainActivity, "تم تفعيل الخريطة الأساسية Offline!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun importDemFile(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) { Toast.makeText(this@MainActivity, "جاري بناء التضاريس 3D...", Toast.LENGTH_SHORT).show() }
            val tempFile = File(cacheDir, "input_dem.tif")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output -> input.copyTo(output) }
            }

            val ds = gdal.Open(tempFile.absolutePath, gdalconstConstants.GA_ReadOnly) ?: return@launch
            val width = ds.rasterXSize
            val height = ds.rasterYSize
            val band = ds.GetRasterBand(1)
            val elevations = FloatArray(width * height)
            band.ReadRaster(0, 0, width, height, elevations)
            val geoTransform = DoubleArray(6)
            ds.GetGeoTransform(geoTransform)

            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(width * height)
            for (i in elevations.indices) {
                val encoded = floor((elevations[i] + 10000.0) * 10.0).toInt()
                pixels[i] = Color.rgb((encoded shr 16) and 0xFF, (encoded shr 8) and 0xFF, encoded and 0xFF)
            }
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            val rgbFile = File(cacheDir, "terrain_3d.png")
            FileOutputStream(rgbFile).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            ds.delete()

            val dem = DemModel(tempFile.absolutePath, width, height, elevations, geoTransform, rgbFile.absolutePath)
            withContext(Dispatchers.Main) {
                currentDem = dem
                map.getStyle { style ->
                    style.removeSource("dem-src")
                    style.addSource(RasterDemSource("dem-src", "file://${dem.terrainRgbPath}", 256))
                    style.setTerrain(Terrain("dem-src").apply { setExaggeration(1.5f) })
                }
                val centerLat = dem.geoTransform[3] + (dem.height / 2) * dem.geoTransform[5]
                val centerLon = dem.geoTransform[0] + (dem.width / 2) * dem.geoTransform[1]
                map.cameraPosition = CameraPosition.Builder().target(LatLng(centerLat, centerLon)).zoom(12.0).tilt(60.0).build()
                Toast.makeText(this@MainActivity, "تم تفعيل الـ DEM ثلاثي الأبعاد!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showRfDialogAndRun(point: LatLng) {
        val dem = currentDem ?: run {
            Toast.makeText(this, "يرجى استيراد ملف DEM أولاً!", Toast.LENGTH_SHORT).show()
            return
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 40, 50, 10)
        }
        val etFreq = EditText(this).apply { hint = "التردد (MHz)"; setText("100.5") }
        val etPower = EditText(this).apply { hint = "قوة الإرسال (dBm)"; setText("50.0") }
        val etHeight = EditText(this).apply { hint = "ارتفاع الهوائي (متر)"; setText("30.0") }
        val etRadius = EditText(this).apply { hint = "نصف القطر (كم)"; setText("30.0") }
        val cbOptical = CheckBox(this).apply { text = "خط الرؤية البصري فقط (Viewshed)" }

