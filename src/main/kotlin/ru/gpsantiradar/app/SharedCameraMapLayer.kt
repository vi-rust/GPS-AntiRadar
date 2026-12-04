package ru.gpsantiradar.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import com.yandex.mapkit.Animation
import com.yandex.mapkit.ScreenPoint
import com.yandex.mapkit.geometry.LinearRing
import com.yandex.mapkit.geometry.Point
import com.yandex.mapkit.geometry.Polygon
import com.yandex.mapkit.map.CameraListener
import com.yandex.mapkit.map.CameraPosition
import com.yandex.mapkit.map.CameraUpdateReason
import com.yandex.mapkit.map.IconStyle
import com.yandex.mapkit.map.InputListener
import com.yandex.mapkit.map.MapObject
import com.yandex.mapkit.map.MapObjectDragListener
import com.yandex.mapkit.map.MapObjectCollection
import com.yandex.mapkit.map.MapObjectTapListener
import com.yandex.mapkit.map.MapWindow
import com.yandex.mapkit.map.PlacemarkMapObject
import com.yandex.mapkit.map.PolygonMapObject
import com.yandex.mapkit.map.RotationType
import com.yandex.runtime.image.ImageProvider
import java.lang.ref.WeakReference
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Camera, coverage and current-location objects owned by one MapWindow. */
class SharedCameraMapLayer(context: Context?, mapWindow: MapWindow?, host: Host?) {
    interface Host {
        fun postToUi(action: Runnable)
        fun onMarkerPresentationChanged()
        fun onCameraTapped(camera: CameraPoint, position: Point)
        fun onMapLongPressed(position: Point) {}
        fun userCameraDraggingEnabled(): Boolean = false
        fun onUserCameraMoved(camera: CameraPoint, position: Point) {}
    }

    private var queryContext: Context?
    private var resourceContext: Context?
    private var mapWindow: MapWindow?
    private var host: Host?
    private var map: com.yandex.mapkit.map.Map?
    private var cameraMarkerCollection: MapObjectCollection?
    private var cameraCoverageCollection: MapObjectCollection?
    private var locationCollection: MapObjectCollection?
    private var locationPlacemark: PlacemarkMapObject? = null
    private var cameraCoverageVisible = false
    private var mapCenteredOnGps = false
    private var nightMode = false
    private var followPausedUntil = 0L
    private var lastLatitude = Double.NaN
    private var lastLongitude = Double.NaN
    private var lastHeadingDegrees = 0f
    private var lastSpeedKmh = 0f
    private var activeCameraIds: Set<Long> = emptySet()
    private var appliedCoverageSettings: CoverageSettings? = null
    private var draggingUserCamera = false

    @Volatile
    private var initialLoadGeneration = 0

    @Volatile
    private var cameraLoadGeneration = 0

    @Volatile
    private var destroyed = false

    private val markerIcons = HashMap<String, ImageProvider>()
    private val clusterIcons = HashMap<Int, ImageProvider>()
    private val renderedCameras = HashMap<Long, CameraPoint>()
    private val renderedCameraCoverage = HashMap<Long, List<PolygonMapObject>>()
    private val renderedMarkerObjects = HashMap<String, PlacemarkMapObject>()
    private val renderedMarkerEntities = HashMap<String, MapMarkerLayout.Entity>()

    private val placemarkTapListener = MapObjectTapListener { mapObject, point ->
        val data = mapObject.userData
        val activeHost = this.host
        if (!destroyed && activeHost != null &&
            data is CameraPoint && mapObject is PlacemarkMapObject
        ) {
            activeHost.onCameraTapped(data, point)
            true
        } else {
            false
        }
    }
    private val placemarkTapListenerReference = WeakReference(placemarkTapListener)
    private val placemarkDragListener = object : MapObjectDragListener {
        override fun onMapObjectDragStart(mapObject: MapObject) {
            val camera = mapObject.userData as? CameraPoint
            if (!destroyed && camera?.userDefined == true && !camera.draggingLocked &&
                mapObject is PlacemarkMapObject
            ) {
                draggingUserCamera = true
                pauseFollowing()
            }
        }

        override fun onMapObjectDrag(mapObject: MapObject, point: Point) {
            if (draggingUserCamera && mapObject is PlacemarkMapObject) {
                mapObject.geometry = point
            }
        }

        override fun onMapObjectDragEnd(mapObject: MapObject) {
            val camera = mapObject.userData as? CameraPoint
            val position = (mapObject as? PlacemarkMapObject)?.geometry
            draggingUserCamera = false
            if (!destroyed && camera?.userDefined == true && !camera.draggingLocked && position != null) {
                host?.onUserCameraMoved(camera, position)
            }
        }
    }
    private val placemarkDragListenerReference = WeakReference<MapObjectDragListener>(placemarkDragListener)

    private val cameraListener = CameraListener {
            _: com.yandex.mapkit.map.Map,
            _: CameraPosition,
            reason: CameraUpdateReason,
            finished: Boolean,
        ->
        if (reason == CameraUpdateReason.GESTURES) pauseFollowing()
        if (finished) refreshVisible()
    }
    private val cameraListenerReference = WeakReference(cameraListener)
    private val inputListener = object : InputListener {
        override fun onMapTap(map: com.yandex.mapkit.map.Map, point: Point) = Unit

        override fun onMapLongTap(map: com.yandex.mapkit.map.Map, point: Point) {
            if (!destroyed && !draggingUserCamera && !isUserCameraAt(point)) {
                host?.onMapLongPressed(point)
            }
        }
    }
    private val inputListenerReference = WeakReference<InputListener>(inputListener)

    init {
        val checkedContext = requireNotNull(context) { "context is required" }
        val checkedWindow = requireNotNull(mapWindow) { "mapWindow is required" }
        val checkedHost = requireNotNull(host) { "host is required" }
        queryContext = checkedContext.applicationContext
        resourceContext = checkedContext
        this.mapWindow = checkedWindow
        this.host = checkedHost
        val activeMap = checkedWindow.map
        map = activeMap
        cameraCoverageCollection = activeMap.mapObjects.addCollection()
        cameraMarkerCollection = activeMap.mapObjects.addCollection()
        locationCollection = activeMap.mapObjects.addCollection()
        activeMap.addCameraListener(cameraListenerReference)
        activeMap.addInputListener(inputListenerReference)
    }

    fun loadInitial(moveToData: Boolean) {
        if (destroyed) return
        val queryContext = this.queryContext ?: return
        val generation = ++initialLoadGeneration
        Thread({
            val bounds = CameraDatabase(queryContext).use { it.bounds() }
            if (generation != initialLoadGeneration || destroyed) return@Thread
            val activeHost = host ?: return@Thread
            activeHost.postToUi {
                if (generation != initialLoadGeneration || destroyed) return@postToUi
                val activeMap = map ?: return@postToUi
                if (moveToData && bounds != null) {
                    val latitude = (bounds[0] + bounds[1]) / 2.0
                    val longitude = (bounds[2] + bounds[3]) / 2.0
                    activeMap.move(CameraPosition(Point(latitude, longitude), 7.5f, 0f, 0f))
                }
                refreshVisible()
            }
        }, "map-camera-load").start()
    }

    fun refreshVisible() {
        val activeMap = map
        val queryContext = this.queryContext
        if (destroyed || activeMap == null || queryContext == null) return
        val region = try {
            activeMap.visibleRegion
        } catch (_: RuntimeException) {
            return
        }
        val south = min(
            min(region.topLeft.latitude, region.topRight.latitude),
            min(region.bottomLeft.latitude, region.bottomRight.latitude),
        )
        val north = max(
            max(region.topLeft.latitude, region.topRight.latitude),
            max(region.bottomLeft.latitude, region.bottomRight.latitude),
        )
        val west = min(
            min(region.topLeft.longitude, region.bottomLeft.longitude),
            min(region.topRight.longitude, region.bottomRight.longitude),
        )
        val east = max(
            max(region.topLeft.longitude, region.bottomLeft.longitude),
            max(region.topRight.longitude, region.bottomRight.longitude),
        )

        val latPadding = (north - south) * 0.20
        val lonPadding = (east - west) * 0.20
        val querySouth = max(-90.0, south - latPadding)
        val queryNorth = min(90.0, north + latPadding)
        val queryWest = max(-180.0, west - lonPadding)
        val queryEast = min(180.0, east + lonPadding)
        val generation = ++cameraLoadGeneration

        Thread({
            val points = CameraDatabase(queryContext).use {
                it.withinBounds(querySouth, queryNorth, queryWest, queryEast, MAX_VISIBLE_MARKERS)
            }
            if (generation != cameraLoadGeneration || destroyed) return@Thread
            val activeHost = host ?: return@Thread
            activeHost.postToUi {
                if (generation == cameraLoadGeneration && !destroyed) renderCameraMarkers(points)
            }
        }, "visible-camera-load").start()
    }

    fun setNightMode(enabled: Boolean) {
        if (destroyed) return
        val markerColorsChanged = nightMode != enabled
        nightMode = enabled
        val activeMap = map
        if (activeMap != null && activeMap.isNightModeEnabled != enabled) {
            activeMap.isNightModeEnabled = enabled
        }
        val placemark = locationPlacemark
        if (markerColorsChanged && placemark != null && placemark.isValid) {
            placemark.setIcon(ImageProvider.fromBitmap(createLocationBitmap(nightMode)))
        }
    }

    /** Updates the position and suppresses redundant following below 1 km/h. */
    fun updateCurrentLocation(
        latitude: Double,
        longitude: Double,
        speedKmh: Float,
        headingDegrees: Float,
    ) {
        if (destroyed) return
        lastLatitude = latitude
        lastLongitude = longitude
        lastSpeedKmh = speedKmh
        lastHeadingDegrees = MapOrientation.stableHeading(lastHeadingDegrees, headingDegrees, speedKmh)
        updateLocationMarker()
        centerOnLocationFromGps(speedKmh)
    }

    /** Updates marker sizes and coverage for objects confirmed active by the tracking algorithm. */
    fun updateActiveCameras(cameraIds: LongArray) {
        if (destroyed) return
        val nextActiveCameraIds = cameraIds.filterTo(linkedSetOf()) { it >= 0L }
        if (activeCameraIds == nextActiveCameraIds) return
        val previousActiveCameraIds = activeCameraIds
        val changedCameraIds = previousActiveCameraIds + nextActiveCameraIds
        activeCameraIds = nextActiveCameraIds
        for ((key, entity) in renderedMarkerEntities) {
            if (entity.iconScale(previousActiveCameraIds) != entity.iconScale(nextActiveCameraIds)) {
                renderedMarkerObjects[key]?.setIconStyle(markerStyle(entity))
            }
        }
        if (coverageSettings().displayMode == ZoneDisplayMode.ACTIVE_ONLY) {
            rebuildCameraCoverage()
        } else {
            changedCameraIds.forEach(::refreshCoverageStyle)
        }
    }

    fun refreshCoverageSettings() {
        if (!destroyed) rebuildCameraCoverage()
    }

    fun refreshLocationMarkerStyle() {
        val placemark = locationPlacemark
        if (!destroyed && placemark != null && placemark.isValid) {
            placemark.setIconStyle(locationMarkerStyle())
        }
    }

    fun cameraState(): CarMapCameraState? {
        val activeMap = map
        if (destroyed || activeMap == null) return null
        val camera = activeMap.cameraPosition
        return CarMapCameraState(
            camera.target.latitude,
            camera.target.longitude,
            camera.zoom,
            camera.azimuth,
            camera.tilt,
            mapCenteredOnGps,
            max(0L, followPausedUntil - SystemClock.elapsedRealtime()),
        )
    }

    fun restoreCameraState(state: CarMapCameraState?) {
        val activeMap = map
        if (destroyed || activeMap == null || state == null || !state.isValid()) return
        initialLoadGeneration++
        activeMap.move(
            CameraPosition(
                Point(state.latitude, state.longitude),
                state.zoom,
                state.azimuth,
                state.tilt,
            ),
        )
        mapCenteredOnGps = state.centeredOnGps
        followPausedUntil = SystemClock.elapsedRealtime() + state.followPauseRemainingMs
        refreshVisible()
    }

    fun moveToCurrentLocation() {
        val activeMap = map
        if (destroyed || activeMap == null || lastLatitude.isNaN() || lastLongitude.isNaN()) return
        resumeFollowing()
        val current = activeMap.cameraPosition
        val azimuth = MapOrientation.cameraAzimuth(
            autoRotateMap(),
            lastSpeedKmh,
            lastHeadingDegrees,
            current.azimuth,
        )
        activeMap.move(
            CameraPosition(Point(lastLatitude, lastLongitude), 15f, azimuth, current.tilt),
            Animation(Animation.Type.SMOOTH, 0.55f),
        )
        mapCenteredOnGps = true
    }

    fun zoomBy(delta: Float) {
        zoomBy(delta, Animation(Animation.Type.SMOOTH, 0.35f))
    }

    fun zoomByImmediately(delta: Float) {
        zoomBy(delta, null)
    }

    /** Switches between a flat map and a tilted perspective without changing its viewport. */
    fun toggleMapDimension(): Boolean? {
        val activeMap = map
        if (destroyed || activeMap == null) return null
        val current = activeMap.cameraPosition
        val enable3d = current.tilt < MAP_3D_TILT_THRESHOLD
        val nextTilt = if (enable3d) MAP_3D_TILT else 0f
        activeMap.move(
            CameraPosition(current.target, current.zoom, current.azimuth, nextTilt),
            Animation(Animation.Type.SMOOTH, 0.35f),
        )
        return enable3d
    }

    /** Handles projected-surface clicks because they are not dispatched to MapView. */
    fun tapCameraAt(x: Float, y: Float): Boolean {
        val window = mapWindow
        if (destroyed || window == null || !x.isFinite() || !y.isFinite()) return false
        val candidates = ArrayList<MapMarkerHitTest.Candidate>()
        for (entity in renderedMarkerEntities.values) {
            val camera = entity.camera
            if (entity.cluster || camera == null) continue
            val screen = window.worldToScreen(Point(entity.latitude, entity.longitude))
            if (screen != null) {
                candidates.add(MapMarkerHitTest.Candidate(camera, screen.x, screen.y))
            }
        }
        val selected = MapMarkerHitTest.nearest(x, y, dp(28f), candidates)
        val activeHost = host
        if (selected == null || activeHost == null) return false
        activeHost.onCameraTapped(selected, Point(selected.latitude, selected.longitude))
        return true
    }

    private fun zoomBy(delta: Float, animation: Animation?) {
        val activeMap = map
        if (destroyed || activeMap == null) return
        pauseFollowing()
        val current = activeMap.cameraPosition
        val zoom = max(2f, min(21f, current.zoom + delta))
        val next = CameraPosition(current.target, zoom, current.azimuth, current.tilt)
        if (animation == null) activeMap.move(next) else activeMap.move(next, animation)
    }

    fun pauseFollowing() {
        if (!destroyed) followPausedUntil = SystemClock.elapsedRealtime() + FOLLOW_PAUSE_MS
    }

    fun resumeFollowing() {
        if (!destroyed) followPausedUntil = 0L
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        initialLoadGeneration++
        cameraLoadGeneration++
        val activeMap = map
        if (activeMap != null) {
            try {
                activeMap.removeCameraListener(cameraListenerReference)
                activeMap.removeInputListener(inputListenerReference)
                removeOwnedCollection(cameraMarkerCollection)
                removeOwnedCollection(cameraCoverageCollection)
                removeOwnedCollection(locationCollection)
            } catch (_: RuntimeException) {
                // The MapWindow may already have been released by its host.
            }
        }
        renderedMarkerObjects.clear()
        renderedMarkerEntities.clear()
        renderedCameraCoverage.clear()
        renderedCameras.clear()
        activeCameraIds = emptySet()
        markerIcons.clear()
        clusterIcons.clear()
        locationPlacemark = null
        cameraMarkerCollection = null
        cameraCoverageCollection = null
        locationCollection = null
        map = null
        mapWindow = null
        host = null
        queryContext = null
        resourceContext = null
    }

    private fun removeOwnedCollection(collection: MapObjectCollection?) {
        if (collection != null && collection.isValid) {
            collection.parent.remove(collection)
        }
    }

    private fun renderCameraMarkers(points: List<CameraPoint?>?) {
        val activeMap = map ?: return
        val markerCollection = cameraMarkerCollection ?: return
        val coverageCollection = cameraCoverageCollection ?: return
        val validPoints = MapMarkerLayout.validCameras(points)
        val coverageDiff = CameraMarkerDiff.between(renderedCameras, validPoints)
        val entities = MapMarkerLayout.create(validPoints, activeMap.cameraPosition.zoom)
        val markerDiff = MapMarkerEntityDiff.between(renderedMarkerEntities, entities)
        val coverageSettings = coverageSettings()
        val showCoverage = activeMap.cameraPosition.zoom >= COVERAGE_MIN_ZOOM &&
            coverageSettings.displayMode != ZoneDisplayMode.NONE
        val coverageModeChanged = showCoverage != cameraCoverageVisible ||
            coverageSettings != appliedCoverageSettings
        val markerChanges = markerDiff.removeKeys.isNotEmpty() ||
            markerDiff.update.isNotEmpty() || markerDiff.add.isNotEmpty()
        if (!markerChanges && !coverageDiff.hasMarkerChanges() && !coverageModeChanged) return

        if (markerChanges) host?.onMarkerPresentationChanged()
        for (key in markerDiff.removeKeys) {
            renderedMarkerObjects.remove(key)?.let { markerCollection.remove(it) }
        }
        for (entity in markerDiff.update) {
            val marker = renderedMarkerObjects[entity.key]
            val previous = renderedMarkerEntities[entity.key]
            if (marker != null && previous != null) updateMarkerEntity(marker, previous, entity)
        }
        for (entity in markerDiff.add) {
            renderedMarkerObjects[entity.key] = addMarkerEntity(entity)
        }
        renderedMarkerEntities.clear()
        renderedMarkerEntities.putAll(markerDiff.desired)

        if (!coverageModeChanged) {
            for (id in coverageDiff.removeIds) removeCameraCoverage(id)
            for (camera in coverageDiff.addOrReplace) {
                if (showCoverage && shouldDisplayCoverage(camera.id, coverageSettings.displayMode)) {
                    renderedCameraCoverage[camera.id] = addCameraCoverage(camera, coverageSettings)
                }
            }
        }
        renderedCameras.clear()
        renderedCameras.putAll(coverageDiff.desired)

        if (coverageModeChanged) {
            rebuildCameraCoverage(coverageSettings)
        }
    }

    private fun addMarkerEntity(entity: MapMarkerLayout.Entity): PlacemarkMapObject {
        val collection = checkNotNull(cameraMarkerCollection)
        val point = Point(entity.latitude, entity.longitude)
        if (entity.cluster) {
            return collection.addPlacemark(
                point,
                clusterIcon(entity.memberIds.size),
                markerStyle(entity),
            )
        }
        val camera = checkNotNull(entity.camera)
        val marker = collection.addPlacemark(point, iconForCamera(camera), markerStyle(entity))
        if (camera.isCameraOrControl()) marker.direction = shootingBearing(camera)
        marker.userData = camera
        marker.addTapListener(placemarkTapListenerReference)
        configureUserCameraDragging(marker, camera)
        return marker
    }

    private fun updateMarkerEntity(
        marker: PlacemarkMapObject,
        previous: MapMarkerLayout.Entity,
        current: MapMarkerLayout.Entity,
    ) {
        if (previous.latitude.compareTo(current.latitude) != 0 ||
            previous.longitude.compareTo(current.longitude) != 0
        ) {
            marker.geometry = Point(current.latitude, current.longitude)
        }
        if (current.cluster) {
            if (previous.memberIds.size != current.memberIds.size) {
                marker.setIcon(clusterIcon(current.memberIds.size), markerStyle(current))
            } else if (previous.iconScale(activeCameraIds) != current.iconScale(activeCameraIds)) {
                marker.setIconStyle(markerStyle(current))
            }
            return
        }

        val oldCamera = checkNotNull(previous.camera)
        val newCamera = checkNotNull(current.camera)
        if (oldCamera.type != newCamera.type || oldCamera.userDefined != newCamera.userDefined) {
            marker.setIcon(iconForCamera(newCamera), markerStyle(current))
        }
        val oldDirection = if (oldCamera.isCameraOrControl()) shootingBearing(oldCamera) else 0f
        val newDirection = if (newCamera.isCameraOrControl()) shootingBearing(newCamera) else 0f
        if (oldDirection.compareTo(newDirection) != 0) marker.direction = newDirection
        marker.userData = newCamera
        configureUserCameraDragging(marker, newCamera)
    }

    private fun configureUserCameraDragging(marker: PlacemarkMapObject, camera: CameraPoint) {
        val enabled = camera.userDefined && !camera.draggingLocked &&
            host?.userCameraDraggingEnabled() == true
        marker.isDraggable = enabled
        if (enabled) marker.setDragListener(placemarkDragListenerReference)
    }

    private fun isUserCameraAt(point: Point): Boolean {
        val activeWindow = mapWindow ?: return false
        val pressed = activeWindow.worldToScreen(point) ?: return false
        val radius = dp(32f)
        val radiusSquared = radius * radius
        return renderedMarkerEntities.values.any { entity ->
            val camera = entity.camera
            if (entity.cluster || camera?.userDefined != true) return@any false
            val marker = activeWindow.worldToScreen(Point(entity.latitude, entity.longitude))
                ?: return@any false
            val dx = marker.x - pressed.x
            val dy = marker.y - pressed.y
            dx * dx + dy * dy <= radiusSquared
        }
    }

    private fun markerStyle(entity: MapMarkerLayout.Entity): IconStyle = IconStyle()
        .setAnchor(android.graphics.PointF(0.5f, 0.5f))
        .setRotationType(RotationType.NO_ROTATION)
        .setFlat(false)
        .setScale(entity.iconScale(activeCameraIds))
        .setZIndex(if (entity.cluster) 20f else 10f)

    private fun clusterIcon(count: Int): ImageProvider =
        clusterIcons.getOrPut(count) { createClusterIcon(count) }

    private fun removeCameraCoverage(id: Long) {
        val coverage = renderedCameraCoverage.remove(id) ?: return
        val collection = cameraCoverageCollection ?: return
        for (polygon in coverage) collection.remove(polygon)
    }

    private fun addCameraCoverage(
        camera: CameraPoint,
        settings: CoverageSettings = coverageSettings(),
    ): List<PolygonMapObject> {
        val result = ArrayList<PolygonMapObject>()
        if (!settings.objectScope.includes(camera)) return result
        val baseColor = markerColor(if (camera.isObservation()) OBSERVATION_MARKER else camera.type)
        val colors = MapVisualStyle.coverage(
            baseColor,
            camera.id,
            activeCameraIds,
            settings.zoneTransparencyPercent,
            settings.activeZoneTransparencyPercent,
        )
        val origin = Point(camera.latitude, camera.longitude)
        if (camera.dirType == 0) {
            addCoverageCircle(origin, camera.distanceMeters.toDouble(), colors.fillColor, colors.strokeColor, result)
            return result
        }
        val halfAngle = max(1f, camera.angleDegrees / 2f)
        addCoverageSector(
            origin,
            primaryCoverageBearing(camera),
            camera.distanceMeters.toDouble(),
            halfAngle,
            colors.fillColor,
            colors.strokeColor,
            result,
        )
        if (camera.hasReverseZone()) {
            addCoverageSector(
                origin,
                camera.direction,
                camera.reverseDistanceMeters.toDouble(),
                halfAngle,
                colors.fillColor,
                colors.strokeColor,
                result,
            )
        }
        return result
    }

    private fun refreshCoverageStyle(cameraId: Long) {
        val camera = renderedCameras[cameraId] ?: return
        val coverage = renderedCameraCoverage[cameraId] ?: return
        val settings = coverageSettings()
        val baseColor = markerColor(if (camera.isObservation()) OBSERVATION_MARKER else camera.type)
        val colors = MapVisualStyle.coverage(
            baseColor,
            camera.id,
            activeCameraIds,
            settings.zoneTransparencyPercent,
            settings.activeZoneTransparencyPercent,
        )
        for (polygon in coverage) {
            polygon.fillColor = colors.fillColor
            polygon.strokeColor = colors.strokeColor
        }
    }

    private fun rebuildCameraCoverage(settings: CoverageSettings = coverageSettings()) {
        val activeMap = map ?: return
        val collection = cameraCoverageCollection ?: return
        collection.clear()
        renderedCameraCoverage.clear()
        val showCoverage = activeMap.cameraPosition.zoom >= COVERAGE_MIN_ZOOM &&
            settings.displayMode != ZoneDisplayMode.NONE
        if (showCoverage) {
            for (camera in renderedCameras.values) {
                if (shouldDisplayCoverage(camera.id, settings.displayMode)) {
                    renderedCameraCoverage[camera.id] = addCameraCoverage(camera, settings)
                }
            }
        }
        cameraCoverageVisible = showCoverage
        appliedCoverageSettings = settings
    }

    private fun shouldDisplayCoverage(cameraId: Long, mode: ZoneDisplayMode): Boolean = when (mode) {
        ZoneDisplayMode.ALL -> true
        ZoneDisplayMode.ACTIVE_ONLY -> cameraId >= 0L && cameraId in activeCameraIds
        ZoneDisplayMode.NONE -> false
    }

    private fun addCoverageCircle(
        origin: Point,
        radiusMeters: Double,
        fill: Int,
        stroke: Int,
        result: MutableList<PolygonMapObject>,
    ) {
        if (radiusMeters <= 0) return
        val boundary = ArrayList<Point>()
        for (bearing in 0..360 step 10) boundary.add(destination(origin, bearing.toDouble(), radiusMeters))
        val polygon = Polygon(LinearRing(boundary), emptyList())
        val circle = checkNotNull(cameraCoverageCollection).addPolygon(polygon)
        circle.fillColor = fill
        circle.strokeColor = stroke
        circle.strokeWidth = 1.2f
        circle.isGeodesic = true
        circle.zIndex = 2f
        result.add(circle)
    }

    private fun addCoverageSector(
        origin: Point,
        bearing: Float,
        rangeMeters: Double,
        halfAngle: Float,
        fill: Int,
        stroke: Int,
        result: MutableList<PolygonMapObject>,
    ) {
        if (rangeMeters <= 0) return
        val boundary = ArrayList<Point>()
        boundary.add(origin)
        val step = max(1.5f, halfAngle / 5f)
        var offset = -halfAngle
        while (offset <= halfAngle) {
            boundary.add(destination(origin, (bearing + offset).toDouble(), rangeMeters))
            offset += step
        }
        boundary.add(destination(origin, (bearing + halfAngle).toDouble(), rangeMeters))
        boundary.add(origin)
        val polygon = Polygon(LinearRing(boundary), emptyList())
        val sector = checkNotNull(cameraCoverageCollection).addPolygon(polygon)
        sector.fillColor = fill
        sector.strokeColor = stroke
        sector.strokeWidth = 1.2f
        sector.isGeodesic = true
        sector.zIndex = 2f
        result.add(sector)
    }

    private fun destination(start: Point, bearingDegrees: Double, distanceMeters: Double): Point {
        val radius = 6371000.0
        val angularDistance = distanceMeters / radius
        val bearing = Math.toRadians(bearingDegrees)
        val latitude = Math.toRadians(start.latitude)
        val longitude = Math.toRadians(start.longitude)
        val destinationLatitude = asin(
            sin(latitude) * cos(angularDistance) +
                cos(latitude) * sin(angularDistance) * cos(bearing),
        )
        val destinationLongitude = longitude + atan2(
            sin(bearing) * sin(angularDistance) * cos(latitude),
            cos(angularDistance) - sin(latitude) * sin(destinationLatitude),
        )
        return Point(Math.toDegrees(destinationLatitude), Math.toDegrees(destinationLongitude))
    }

    private fun shootingBearing(camera: CameraPoint): Float {
        var result = camera.direction
        if (camera.dirType == 1 || camera.dirType == 2 || camera.dirType == 4) result += 180f
        result %= 360f
        return if (result < 0f) result + 360f else result
    }

    private fun primaryCoverageBearing(camera: CameraPoint): Float {
        val result = (camera.direction + 180f) % 360f
        return if (result < 0f) result + 360f else result
    }

    private fun iconForCamera(camera: CameraPoint): ImageProvider {
        val resourceId = cameraIconResource(camera.type)
        val key = "$resourceId:${camera.userDefined}"
        return markerIcons.getOrPut(key) {
            ImageProvider.fromBitmap(createCameraBitmap(resourceId, camera.userDefined))
        }
    }

    private fun cameraIconResource(type: Int): Int = when (type) {
        1 -> R.drawable.cam_type_1
        2 -> R.drawable.cam_type_2
        3 -> R.drawable.cam_type_3
        4 -> R.drawable.cam_type_4
        5 -> R.drawable.cam_type_5
        6 -> R.drawable.cam_type_6
        7 -> R.drawable.cam_type_7
        10 -> R.drawable.cam_type_10
        11 -> R.drawable.cam_type_11
        12 -> R.drawable.cam_type_12
        13 -> R.drawable.cam_type_13
        14 -> R.drawable.cam_type_14
        15 -> R.drawable.cam_type_15
        16 -> R.drawable.cam_type_16
        17 -> R.drawable.cam_type_17
        18 -> R.drawable.cam_type_18
        41 -> R.drawable.cam_type_41
        42 -> R.drawable.cam_type_42
        43 -> R.drawable.cam_type_43
        61 -> R.drawable.cam_type_61
        62 -> R.drawable.cam_type_62
        63 -> R.drawable.cam_type_63
        64 -> R.drawable.cam_type_64
        65 -> R.drawable.cam_type_65
        103 -> R.drawable.cam_type_103
        104 -> R.drawable.cam_type_104
        105 -> R.drawable.cam_type_105
        106 -> R.drawable.cam_type_106
        107 -> R.drawable.cam_type_107
        108 -> R.drawable.cam_type_108
        171 -> R.drawable.cam_type_171
        172 -> R.drawable.cam_type_172
        701 -> R.drawable.cam_type_701
        702 -> R.drawable.cam_type_702
        703 -> R.drawable.cam_type_703
        704 -> R.drawable.cam_type_704
        705 -> R.drawable.cam_type_705
        706 -> R.drawable.cam_type_706
        707 -> R.drawable.cam_type_707
        709 -> R.drawable.cam_type_709
        710 -> R.drawable.cam_type_710
        711 -> R.drawable.cam_type_711
        else -> R.drawable.cam_type_0
    }

    private fun createCameraBitmap(resourceId: Int, userDefined: Boolean): Bitmap {
        val size = dp(if (userDefined) 48 else 42)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val padding = if (userDefined) dp(4) else 0
        if (userDefined) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = USER_MARKER_OUTLINE
                style = Paint.Style.STROKE
                strokeWidth = dp(2.5f)
            }
            val halfStroke = paint.strokeWidth / 2f
            canvas.drawRoundRect(
                halfStroke,
                halfStroke,
                size - halfStroke,
                size - halfStroke,
                dp(8f),
                dp(8f),
                paint,
            )
        }
        val context = checkNotNull(resourceContext)
        var drawable: Drawable? = context.getDrawable(resourceId)
        if (drawable == null) drawable = context.getDrawable(R.drawable.cam_type_0)
        drawable?.let {
            it.setBounds(padding, padding, size - padding, size - padding)
            it.draw(canvas)
        }
        return bitmap
    }

    private fun markerColor(type: Int): Int = when (type) {
        OBSERVATION_MARKER -> Color.rgb(70, 125, 165)
        16 -> Color.rgb(115, 115, 115)
        3, 10, 18, 103 -> Color.rgb(220, 55, 48)
        5, 104, 105, 108 -> Color.rgb(195, 65, 155)
        41, 42, 43 -> Color.rgb(236, 160, 20)
        107 -> Color.rgb(35, 115, 220)
        17, 171, 172 -> Color.rgb(145, 75, 190)
        else -> Color.rgb(238, 103, 28)
    }

    private fun createClusterIcon(count: Int): ImageProvider {
        val size = dp(42)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.argb(245, 255, 255, 255)
        canvas.drawCircle(size / 2f, size / 2f, size * 0.48f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(3).toFloat()
        paint.color = GREEN
        canvas.drawCircle(size / 2f, size / 2f, size * 0.42f, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(35, 35, 35)
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = dp(if (count > 999) 10 else 13).toFloat()
        val fm = paint.fontMetrics
        val baseline = size / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(count.toString(), size / 2f, baseline, paint)
        return ImageProvider.fromBitmap(bitmap)
    }

    private fun updateLocationMarker() {
        val collection = locationCollection
        if (lastLatitude.isNaN() || lastLongitude.isNaN() || collection == null) return
        val point = Point(lastLatitude, lastLongitude)
        var placemark = locationPlacemark
        if (placemark == null || !placemark.isValid) {
            placemark = collection.addPlacemark(
                point,
                ImageProvider.fromBitmap(createLocationBitmap(nightMode)),
                locationMarkerStyle(),
            )
            placemark.zIndex = 100f
            locationPlacemark = placemark
        }
        placemark.geometry = point
        placemark.direction = lastHeadingDegrees
    }

    private fun createLocationBitmap(nightMode: Boolean): Bitmap {
        val size = dp(42)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val center = size / 2f
        val outline = Path().apply {
            moveTo(center, dp(2).toFloat())
            lineTo(dp(38).toFloat(), dp(36).toFloat())
            lineTo(center, dp(29).toFloat())
            lineTo(dp(4).toFloat(), dp(36).toFloat())
            close()
        }

        paint.style = Paint.Style.STROKE
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = dp(3).toFloat()
        paint.color = Color.WHITE
        canvas.drawPath(outline, paint)

        paint.style = Paint.Style.FILL
        paint.color = MapVisualStyle.locationPrimaryColor(nightMode)
        canvas.drawPath(outline, paint)

        val highlight = Path().apply {
            moveTo(center, dp(2).toFloat())
            lineTo(center, dp(29).toFloat())
            lineTo(dp(4).toFloat(), dp(36).toFloat())
            close()
        }
        paint.color = MapVisualStyle.locationHighlightColor(nightMode)
        canvas.drawPath(highlight, paint)
        return bitmap
    }

    private fun locationMarkerStyle(): IconStyle = IconStyle()
        .setAnchor(android.graphics.PointF(0.5f, 0.5f))
        .setRotationType(RotationType.ROTATE)
        .setFlat(true)
        .setScale(locationArrowScale())
        .setZIndex(100f)

    private fun locationArrowScale(): Float {
        val stored = resourceContext?.getSharedPreferences(
            AppSettings.PREFERENCES,
            Context.MODE_PRIVATE,
        )?.getInt(
            AppSettings.LOCATION_ARROW_SCALE,
            AppSettings.DEFAULT_LOCATION_ARROW_SCALE_TENTHS,
        ) ?: AppSettings.DEFAULT_LOCATION_ARROW_SCALE_TENTHS
        return AppSettings.locationArrowScale(stored)
    }

    private fun centerOnLocationFromGps(speedKmh: Float) {
        val activeMap = map
        if (activeMap == null || lastLatitude.isNaN() || lastLongitude.isNaN()) return
        if (SystemClock.elapsedRealtime() < followPausedUntil) return
        if (mapCenteredOnGps && speedKmh < 1f) return
        val current = activeMap.cameraPosition
        val zoom = if (mapCenteredOnGps) current.zoom else 15f
        val azimuth = MapOrientation.cameraAzimuth(
            autoRotateMap(),
            speedKmh,
            lastHeadingDegrees,
            current.azimuth,
        )
        activeMap.move(
            CameraPosition(Point(lastLatitude, lastLongitude), zoom, azimuth, current.tilt),
            Animation(Animation.Type.SMOOTH, 0.45f),
        )
        mapCenteredOnGps = true
    }

    private fun autoRotateMap(): Boolean = resourceContext?.getSharedPreferences(
        AppSettings.PREFERENCES,
        Context.MODE_PRIVATE,
    )?.getBoolean(AppSettings.AUTO_ROTATE_MAP, AppSettings.DEFAULT_AUTO_ROTATE_MAP) == true

    private fun coverageSettings(): CoverageSettings {
        val preferences = resourceContext?.getSharedPreferences(
            AppSettings.PREFERENCES,
            Context.MODE_PRIVATE,
        )
        return CoverageSettings(
            ZoneDisplayMode.fromStored(
                preferences?.getString(AppSettings.ZONE_DISPLAY_MODE, ZoneDisplayMode.ALL.name),
            ),
            ZoneObjectScope.fromStored(
                preferences?.getString(
                    AppSettings.ZONE_OBJECT_SCOPE,
                    ZoneObjectScope.CAMERAS_ONLY.name,
                ),
            ),
            AppSettings.clampZoneTransparency(
                preferences?.getInt(
                    AppSettings.ZONE_TRANSPARENCY,
                    AppSettings.DEFAULT_ZONE_TRANSPARENCY_PERCENT,
                ) ?: AppSettings.DEFAULT_ZONE_TRANSPARENCY_PERCENT,
            ),
            AppSettings.clampZoneTransparency(
                preferences?.getInt(
                    AppSettings.ACTIVE_ZONE_TRANSPARENCY,
                    AppSettings.DEFAULT_ACTIVE_ZONE_TRANSPARENCY_PERCENT,
                ) ?: AppSettings.DEFAULT_ACTIVE_ZONE_TRANSPARENCY_PERCENT,
            ),
        )
    }

    private fun dp(value: Int): Int = (
        value * checkNotNull(resourceContext).resources.displayMetrics.density
    ).roundToInt()

    private fun dp(value: Float): Float =
        value * checkNotNull(resourceContext).resources.displayMetrics.density

    companion object {
        private const val OBSERVATION_MARKER = -1
        private const val MAX_VISIBLE_MARKERS = 5000
        private const val COVERAGE_MIN_ZOOM = 13f
        private const val FOLLOW_PAUSE_MS = 7000L
        private const val MAP_3D_TILT = 45f
        private const val MAP_3D_TILT_THRESHOLD = 1f
        private val GREEN = Color.rgb(0, 166, 82)
        private val USER_MARKER_OUTLINE = Color.rgb(0, 150, 255)
    }

    private data class CoverageSettings(
        val displayMode: ZoneDisplayMode,
        val objectScope: ZoneObjectScope,
        val zoneTransparencyPercent: Int,
        val activeZoneTransparencyPercent: Int,
    )
}
