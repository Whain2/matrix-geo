package org.matrixgeo.ui

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.MotionEvent
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.matrixgeo.data.TrackPoint
import org.matrixgeo.ui.theme.MapTrackColor
import kotlin.math.cos
import kotlin.math.sin

/**
 * Трек собеседника на карте MapLibre с подложкой OpenFreeMap. Координаты точек на
 * сервер карт не уходят, но он получает запросы тайлов: видит, какой район и с
 * какого адреса смотрят. Кому это не подходит, переключается на схему без подложки
 * (TrackCanvas), она ничего в сеть не отправляет.
 *
 * MapView - обычный View со своим жизненным циклом, в Compose он встраивается через
 * AndroidView, а события жизненного цикла экрана передаются ему вручную: без
 * onStart/onStop карта не освобождает GL-контекст и не перестаёт рисовать в фоне.
 */
@Composable
fun TrackMap(
    points: List<TrackPoint>,
    follow: Boolean,
    onUserMoved: () -> Unit,
    description: String,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val userMoved by rememberUpdatedState(onUserMoved)
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    // Ключ набора точек, под который камера уже подогнана: при смене дня камера
    // показывает весь трек заново, а приход новой точки её не сбрасывает.
    var fittedFor by remember { mutableStateOf<String?>(null) }

    val mapView = remember {
        MapLibre.getInstance(context.applicationContext)
        MapView(context).apply {
            onCreate(null)
            disallowParentScroll()
            getMapAsync { m ->
                m.uiSettings.setRotateGesturesEnabled(false)
                m.uiSettings.setTiltGesturesEnabled(false)
                m.uiSettings.setLogoEnabled(false)
                m.setMaxZoomPreference(MAX_ZOOM)
                m.addOnCameraMoveStartedListener { reason ->
                    if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) userMoved()
                }
                m.setStyle(Style.Builder().fromUri(STYLE_URL)) { s ->
                    addTrackLayers(s)
                    style = s
                }
                map = m
            }
        }
    }

    // Карта лежит под строкой состояния, а низ закрывает карточка точки, поэтому
    // атрибуция OpenStreetMap переносится вверх, под строку состояния: прятать её
    // лицензия данных не разрешает.
    val density = LocalDensity.current
    val statusBar = WindowInsets.statusBars.getTop(density)
    LaunchedEffect(map, statusBar) {
        val m = map ?: return@LaunchedEffect
        val gap = with(density) { 8.dp.roundToPx() }
        m.uiSettings.attributionGravity = Gravity.TOP or Gravity.END
        m.uiSettings.setAttributionMargins(0, statusBar + gap, gap, 0)
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            val state = lifecycle.currentState
            if (state.isAtLeast(Lifecycle.State.RESUMED)) mapView.onPause()
            if (state.isAtLeast(Lifecycle.State.STARTED)) mapView.onStop()
            mapView.onDestroy()
        }
    }

    // Без своего описания TalkBack читает английскую подсказку MapLibre о жестах.
    AndroidView(factory = { mapView }, modifier = modifier, update = { it.contentDescription = description })

    LaunchedEffect(style, points, follow) {
        val s = style ?: return@LaunchedEffect
        val m = map ?: return@LaunchedEffect
        val ordered = points.sortedBy { it.fix.ts }
        updateSources(s, ordered)
        val last = ordered.lastOrNull() ?: return@LaunchedEffect
        val key = ordered.first().key
        when {
            fittedFor != key -> {
                fittedFor = key
                m.moveCamera(fitCamera(ordered))
            }

            follow -> m.animateCamera(CameraUpdateFactory.newLatLng(LatLng(last.fix.point.lat, last.fix.point.lon)))
        }
    }
}

// Карта внутри прокручиваемого экрана: без запрета вертикальный жест сдвигал бы
// экран, а не карту.
@SuppressLint("ClickableViewAccessibility")
private fun MapView.disallowParentScroll() {
    setOnTouchListener { v, e ->
        if (e.actionMasked == MotionEvent.ACTION_DOWN) v.parent?.requestDisallowInterceptTouchEvent(true)
        false
    }
}

private fun fitCamera(ordered: List<TrackPoint>) = if (ordered.size == 1) {
    CameraUpdateFactory.newLatLngZoom(LatLng(ordered[0].fix.point.lat, ordered[0].fix.point.lon), SINGLE_POINT_ZOOM)
} else {
    val bounds = LatLngBounds.Builder()
        .includes(ordered.map { LatLng(it.fix.point.lat, it.fix.point.lon) })
        .build()
    CameraUpdateFactory.newLatLngBounds(bounds, FIT_PADDING_PX)
}

private fun addTrackLayers(s: Style) {
    // lineMetrics нужен для градиента вдоль линии (line-progress).
    s.addSource(GeoJsonSource(SRC_LINE, EMPTY, GeoJsonOptions().withLineMetrics(true)))
    s.addSource(GeoJsonSource(SRC_POINTS, EMPTY))
    s.addSource(GeoJsonSource(SRC_ACC, EMPTY))
    s.addSource(GeoJsonSource(SRC_LAST, EMPTY))
    s.addLayer(
        FillLayer(SRC_ACC, SRC_ACC).withProperties(
            PropertyFactory.fillColor(COLOR_NEW),
            PropertyFactory.fillOpacity(0.15f),
        ),
    )
    s.addLayer(
        LineLayer(SRC_LINE, SRC_LINE).withProperties(
            PropertyFactory.lineWidth(4f),
            PropertyFactory.lineCap("round"),
            PropertyFactory.lineJoin("round"),
            PropertyFactory.lineGradient(
                Expression.interpolate(
                    Expression.linear(),
                    Expression.lineProgress(),
                    Expression.stop(0, Expression.color(COLOR_OLD)),
                    Expression.stop(1, Expression.color(COLOR_NEW)),
                ),
            ),
        ),
    )
    s.addLayer(
        CircleLayer(SRC_POINTS, SRC_POINTS).withProperties(
            PropertyFactory.circleRadius(3.5f),
            PropertyFactory.circleColor(
                Expression.interpolate(
                    Expression.linear(),
                    Expression.get("t"),
                    Expression.stop(0, Expression.color(COLOR_OLD)),
                    Expression.stop(1, Expression.color(COLOR_NEW)),
                ),
            ),
            PropertyFactory.circleStrokeColor(COLOR_WHITE),
            PropertyFactory.circleStrokeWidth(1f),
        ),
    )
    s.addLayer(
        CircleLayer(SRC_LAST, SRC_LAST).withProperties(
            PropertyFactory.circleRadius(8f),
            PropertyFactory.circleColor(COLOR_NEW),
            PropertyFactory.circleStrokeColor(COLOR_WHITE),
            PropertyFactory.circleStrokeWidth(2f),
        ),
    )
}

private fun updateSources(s: Style, ordered: List<TrackPoint>) {
    val first = ordered.firstOrNull()?.fix?.ts ?: 0L
    val span = ((ordered.lastOrNull()?.fix?.ts ?: 0L) - first).coerceAtLeast(1L).toDouble()
    val coords = JSONArray().apply { ordered.forEach { put(lonLat(it)) } }
    val line = if (ordered.size < 2) {
        EMPTY
    } else {
        feature(JSONObject().put("type", "LineString").put("coordinates", coords)).toString()
    }
    s.getSourceAs<GeoJsonSource>(SRC_LINE)?.setGeoJson(line)
    s.getSourceAs<GeoJsonSource>(SRC_POINTS)?.setGeoJson(
        collection(
            ordered.map {
                feature(point(it), JSONObject().put("t", (it.fix.ts - first) / span))
            },
        ).toString(),
    )
    val last = ordered.lastOrNull()
    s.getSourceAs<GeoJsonSource>(SRC_LAST)?.setGeoJson(last?.let { feature(point(it)).toString() } ?: EMPTY)
    val acc = last?.fix?.point?.accuracyM
    s.getSourceAs<GeoJsonSource>(SRC_ACC)?.setGeoJson(
        if (last == null || acc == null) EMPTY else feature(circle(last, acc)).toString(),
    )
}

private fun lonLat(p: TrackPoint) = JSONArray().put(p.fix.point.lon).put(p.fix.point.lat)

private fun point(p: TrackPoint) = JSONObject().put("type", "Point").put("coordinates", lonLat(p))

/** Многоугольник-круг радиусом r метров: так погрешность совпадает с масштабом при любом увеличении. */
private fun circle(p: TrackPoint, r: Double): JSONObject {
    val lat = p.fix.point.lat
    val lon = p.fix.point.lon
    val ring = JSONArray()
    for (i in 0..CIRCLE_STEPS) {
        val a = 2 * Math.PI * i / CIRCLE_STEPS
        ring.put(
            JSONArray()
                .put(lon + r * sin(a) / (M_PER_DEG * cos(Math.toRadians(lat))))
                .put(lat + r * cos(a) / M_PER_DEG),
        )
    }
    return JSONObject().put("type", "Polygon").put("coordinates", JSONArray().put(ring))
}

private fun feature(geometry: JSONObject, props: JSONObject = JSONObject()) =
    JSONObject().put("type", "Feature").put("geometry", geometry).put("properties", props)

private fun collection(features: List<JSONObject>) =
    JSONObject().put("type", "FeatureCollection").put("features", JSONArray(features))

// Тот же стиль, что у Element Web стенда: бесплатный, без ключа API.
private const val STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
private const val EMPTY = """{"type":"FeatureCollection","features":[]}"""
private const val SRC_LINE = "mg-line"
private const val SRC_POINTS = "mg-points"
private const val SRC_ACC = "mg-acc"
private const val SRC_LAST = "mg-last"

// Старые точки того же цвета, только прозрачнее: второй акцентный цвет на карте
// читался бы как отдельный смысл.
private val COLOR_NEW = MapTrackColor.toArgb()
private val COLOR_OLD = MapTrackColor.copy(alpha = 0.3f).toArgb()
private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
private const val M_PER_DEG = 111_195.0
private const val CIRCLE_STEPS = 48
private const val MAX_ZOOM = 18.0
private const val SINGLE_POINT_ZOOM = 16.0
private const val FIT_PADDING_PX = 80
