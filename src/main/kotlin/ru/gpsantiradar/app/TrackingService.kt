package ru.gpsantiradar.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

class TrackingService : Service(), LocationListener {
    private lateinit var locationManager: LocationManager
    private lateinit var database: CameraDatabase
    private lateinit var soundPlayer: StrelkaSoundPlayer
    private val preferences by lazy { getSharedPreferences(AppSettings.PREFERENCES, MODE_PRIVATE) }
    private val audioSettings by lazy { AlertAudioSettings(preferences) }
    private val audioSettingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (AlertAudioSettings.affectsAudio(key)) soundPlayer.stopPlayback()
    }
    private var previousGps: Location? = null
    private var lastRadarScan: Location? = null
    private var radarHeading = Float.NaN
    private var displayedCameraId = -1L
    private val alertTracker = StrelkaAlertTracker()
    private val radarScanGate = RadarScanGate()
    private val gpsSignalFilter = GpsSignalFilter()

    override fun onCreate() {
        super.onCreate()
        database = CameraDatabase(this)
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        soundPlayer = StrelkaSoundPlayer(this)
        preferences.registerOnSharedPreferenceChangeListener(audioSettingsListener)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTracking()
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification("Ожидание сигнала GPS"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification("Ожидание сигнала GPS"))
        }
        startTracking()
        return START_STICKY
    }

    private fun startTracking() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }
        locationManager.removeUpdates(this)
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this)
        } catch (_: RuntimeException) {
        }
        try {
            locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000L, 5f, this)
        } catch (_: RuntimeException) {
        }
    }

    override fun onLocationChanged(location: Location) {
        onStrelkaLocationChanged(location)
    }

    private fun onStrelkaLocationChanged(location: Location) {
        val gpsLocation = LocationManager.GPS_PROVIDER == location.provider
        if (!gpsLocation && hasRecentGpsFix()) return

        val now = SystemClock.elapsedRealtime()
        val stabilized = gpsSignalFilter.update(
            rawLatitude = location.latitude,
            rawLongitude = location.longitude,
            rawAccuracyMeters = if (location.hasAccuracy()) location.accuracy else Float.NaN,
            isGpsProvider = gpsLocation,
            rawSpeedMetersPerSecond = location.speed.takeIf { location.hasSpeed() },
            speedAccuracyMetersPerSecond = location.speedAccuracyMetersPerSecond
                .takeIf { location.hasSpeedAccuracy() },
            measuredHeadingDegrees = location.bearing.takeIf { location.hasBearing() },
            elapsedRealtimeMillis = now,
        )
        val speedKmh = stabilized.speedKmh
        val trackingLocation = Location(location).apply {
            latitude = stabilized.latitude
            longitude = stabilized.longitude
            accuracy = stabilized.accuracyMeters
        }
        val visualHeading = stabilized.headingDegrees.takeIf(Float::isFinite) ?: 0f
        val previousScan = lastRadarScan
        val movementSinceScan = if (previousScan == null) {
            Double.MAX_VALUE
        } else {
            Geo.distanceMeters(
                previousScan.latitude,
                previousScan.longitude,
                trackingLocation.latitude,
                trackingLocation.longitude,
            )
        }
        val scanDecision = radarScanGate.assess(
            now,
            trackingLocation.hasAccuracy(),
            trackingLocation.accuracy,
            movementSinceScan,
        )
        var proposedRadarHeading = radarHeading
        if (scanDecision.scanRequested && previousScan != null) {
            val measuredHeading = Geo.bearing(
                previousScan.latitude,
                previousScan.longitude,
                trackingLocation.latitude,
                trackingLocation.longitude,
            )
            proposedRadarHeading = if (radarHeading.isNaN()) {
                measuredHeading
            } else {
                averageHeading(radarHeading, measuredHeading)
            }
        }
        val headings = HeadingSelection.forStrelka(
            visualHeading,
            radarHeading,
            proposedRadarHeading,
            scanDecision.scanRequested,
            previousScan != null,
        )
        val alertHeading = headings.alertHeading
        (application as? GpsAntiRadarApplication)?.routeManager()?.updateLocation(
            trackingLocation.latitude,
            trackingLocation.longitude,
            headings.visualHeading,
            if (location.hasAccuracy()) location.accuracy else Float.NaN,
            now,
        ) { event -> soundPlayer.playTripEvent(event, audioSettings.profile) }
        val overspeedThresholdKmh = AppSettings.clampOverspeedThreshold(
            getSharedPreferences(AppSettings.PREFERENCES, MODE_PRIVATE).getInt(
                AppSettings.OVERSPEED_THRESHOLD,
                AppSettings.DEFAULT_OVERSPEED_THRESHOLD_KMH,
            ),
        )
        var nearest: CameraPoint? = null
        var nearestDistance = Double.MAX_VALUE
        var nearestAlertDistance = 0
        var retainedDisplayed: CameraPoint? = null
        var retainedDisplayedDistance = Double.MAX_VALUE
        var retainedDisplayedAlertDistance = 0

        val observations = ArrayList<StrelkaAlertTracker.Observation>()
        var candidates = database.nearby(
            trackingLocation.latitude,
            trackingLocation.longitude,
            StrelkaAlertAlgorithm.SEARCH_RADIUS_METERS.toDouble(),
        )
        val candidatesUnavailable = candidates == null
        val scanPerformed = scanDecision.scanRequested && !candidatesUnavailable
        if (candidates == null) candidates = emptyList()
        for (`object` in candidates) {
            val alertDistance = StrelkaAlertAlgorithm.activationDistance(`object`)
            if (alertDistance == 0) continue
            val distance = Geo.distanceMeters(
                trackingLocation.latitude,
                trackingLocation.longitude,
                `object`.latitude,
                `object`.longitude,
            )
            if (distance > StrelkaAlertAlgorithm.SEARCH_RADIUS_METERS) continue
            val bearing = Geo.bearing(
                trackingLocation.latitude,
                trackingLocation.longitude,
                `object`.latitude,
                `object`.longitude,
            )
            val matchesZone = StrelkaAlertAlgorithm.matchesZone(
                `object`,
                distance,
                alertHeading,
                bearing,
            )
            val dropImmediately = StrelkaAlertAlgorithm.mustDropImmediately(
                `object`,
                speedKmh,
                distance,
                alertHeading,
                bearing,
            )
            observations.add(
                StrelkaAlertTracker.Observation(
                    `object`,
                    distance.roundToInt(),
                    alertDistance,
                    matchesZone,
                    dropImmediately,
                ),
            )

            val relevant = !dropImmediately &&
                (matchesZone || StrelkaAlertAlgorithm.matchesDirectionForAcquisition(`object`, alertHeading))
            if (relevant && `object`.id == displayedCameraId) {
                retainedDisplayed = `object`
                retainedDisplayedDistance = distance
                retainedDisplayedAlertDistance = alertDistance
            }
            if (relevant && distance < nearestDistance) {
                nearest = `object`
                nearestDistance = distance
                nearestAlertDistance = alertDistance
            }
        }

        val alertUpdate: StrelkaAlertTracker.Update
        if (scanPerformed) {
            alertUpdate = alertTracker.update(observations, speedKmh, scanDecision.gpsRecovered)
            radarScanGate.accept(scanDecision)
            if (previousScan != null) radarHeading = proposedRadarHeading
            lastRadarScan = Location(trackingLocation)
        } else {
            alertUpdate = alertTracker.snapshot()
        }
        if (candidatesUnavailable && alertUpdate.closestTracking != null) {
            val tracked = alertUpdate.closestTracking!!
            nearest = tracked.`object`
            nearestDistance = tracked.distanceMeters.toDouble()
            nearestAlertDistance = tracked.activationDistance
        }
        val displayCandidate = alertUpdate.displayCandidate(speedKmh, overspeedThresholdKmh)
        if (displayCandidate != null) {
            nearest = displayCandidate.`object`
            nearestDistance = displayCandidate.distanceMeters.toDouble()
            nearestAlertDistance = displayCandidate.activationDistance
        }
        val proposed = nearest
        val retained = retainedDisplayed
        if (proposed != null && retained != null && proposed.id != retained.id) {
            val proposedIsActive = alertUpdate.activeCameraIds.contains(proposed.id)
            val retainedIsActive = alertUpdate.activeCameraIds.contains(retained.id)
            val proposedIsOverspeed = proposedIsActive && StrelkaAlertAlgorithm.isOverspeeding(
                proposed,
                speedKmh,
                overspeedThresholdKmh,
            )
            val retainedIsOverspeed = retainedIsActive && StrelkaAlertAlgorithm.isOverspeeding(
                retained,
                speedKmh,
                overspeedThresholdKmh,
            )
            val accuracyMargin = if (trackingLocation.hasAccuracy()) {
                trackingLocation.accuracy * OBJECT_SWITCH_ACCURACY_FACTOR
            } else {
                0f
            }
            val switchMargin = max(OBJECT_SWITCH_MIN_MARGIN_METERS, accuracyMargin.toDouble())
            val keepRetained = when {
                retainedIsOverspeed != proposedIsOverspeed -> retainedIsOverspeed
                retainedIsActive && !proposedIsActive -> true
                retainedIsActive == proposedIsActive ->
                    nearestDistance + switchMargin >= retainedDisplayedDistance
                else -> false
            }
            if (keepRetained) {
                nearest = retained
                nearestDistance = retainedDisplayedDistance
                nearestAlertDistance = retainedDisplayedAlertDistance
            }
        }
        displayedCameraId = nearest?.id ?: -1L
        var finishedObject: CameraPoint? = null
        for (exited in alertUpdate.exited) {
            if (exited.entryHandled && audioSettings.soundFor(exited.`object`.type) != AlertSound.SILENT) {
                finishedObject = exited.`object`
                break
            }
        }
        if (finishedObject != null && alertUpdate.activeCount == 0) {
            soundPlayer.objectFinished(finishedObject, audioSettings.soundFor(finishedObject.type))
        }

        val alertState = runAlertSequence(
            alertUpdate,
            speedKmh,
            overspeedThresholdKmh,
            scanPerformed,
            nearest,
            nearestDistance,
            nearestAlertDistance,
        )
        sendUpdate(
            trackingLocation,
            speedKmh,
            headings.visualHeading,
            nearest,
            nearestDistance,
            nearestAlertDistance,
            alertState,
            alertUpdate.activeCameraIds,
        )

        val line = if (nearest == null) {
            "${speedKmh.roundToInt()} km/h"
        } else {
            "${nearest.typeName()} - ${formatDistance(nearestDistance)}"
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, notification(line))
        if (gpsLocation) previousGps = Location(location)
    }

    private fun runAlertSequence(
        update: StrelkaAlertTracker.Update,
        speedKmh: Float,
        overspeedThresholdKmh: Int,
        scanPerformed: Boolean,
        nearest: CameraPoint?,
        nearestDistance: Double,
        nearestAlertDistance: Int,
    ): String {
        val overspeed = update.overspeedCandidate(speedKmh, overspeedThresholdKmh) {
            audioSettings.soundFor(it.type) != AlertSound.SILENT
        }
        for (pending in update.pendingEntries) {
            val sound = audioSettings.soundFor(pending.`object`.type)
            alertTracker.markEntryHandled(pending.`object`.id)
            if (sound == AlertSound.SILENT) continue
            soundPlayer.announce(
                pending.`object`,
                pending.distanceMeters,
                update.activeCount > 1,
                sound,
                overspeed?.distanceMeters,
            )
            return "Вход подтверждён: ${sound.title.lowercase()} · ${pending.distanceMeters} м"
        }
        val closest = update.closestActive
        if (overspeed != null) {
            val signaled = scanPerformed && soundPlayer.beepIfIdle(overspeed.distanceMeters)
            return "В зоне: ${overspeed.distanceMeters} м · превышение +" +
                "$overspeedThresholdKmh · ${if (signaled) "сигнал" else "ожидание сигнала"}"
        }
        if (closest != null && closest.entryHandled) {
            if (update.overspeedCandidate(speedKmh, overspeedThresholdKmh) != null) {
                return "В зоне: превышение +$overspeedThresholdKmh · тихо"
            }
            return "В зоне: ${closest.distanceMeters} м · без превышения"
        }
        val tracking = update.closestTracking
        if (tracking != null) {
            val required = (tracking.distanceMeters * 0.1f).roundToInt()
            return "Подтверждение подхода: ${tracking.confidence.roundToInt()} / $required"
        }
        if (nearest != null) {
            return "До зоны: ${nearestDistance.roundToInt()} м / $nearestAlertDistance м"
        }
        return "Поиск впереди: ${StrelkaAlertAlgorithm.SEARCH_RADIUS_METERS} м"
    }

    private fun hasRecentGpsFix(): Boolean {
        val previous = previousGps ?: return false
        val ageNanos = SystemClock.elapsedRealtimeNanos() - previous.elapsedRealtimeNanos
        return ageNanos >= 0 && ageNanos < 10_000_000_000L
    }

    private fun formatDistance(meters: Double): String = if (meters >= 1000) {
        String.format(Locale.US, "%.1f км", meters / 1000.0)
    } else {
        "${meters.roundToInt()} м"
    }

    private fun sendUpdate(
        location: Location,
        speedKmh: Float,
        heading: Float,
        nearest: CameraPoint?,
        nearestDistance: Double,
        alertDistance: Int,
        alertState: String,
        activeCameraIds: LongArray,
    ) {
        val update = Intent(ACTION_UPDATE).setPackage(packageName)
        update.putExtra(EXTRA_SPEED, speedKmh)
        update.putExtra(EXTRA_ACCURACY, location.accuracy)
        update.putExtra(EXTRA_LATITUDE, location.latitude)
        update.putExtra(EXTRA_LONGITUDE, location.longitude)
        update.putExtra(EXTRA_HEADING, heading)
        update.putExtra(EXTRA_DISTANCE, if (nearest == null) -1 else nearestDistance.roundToInt())
        update.putExtra(EXTRA_CAMERA, nearest?.typeName() ?: "")
        update.putExtra(EXTRA_CAMERA_ID, nearest?.id ?: -1L)
        update.putExtra(
            EXTRA_LIMIT,
            if (nearest == null || nearest.isRoadObject()) 0 else nearest.currentSpeedLimit(),
        )
        update.putExtra(EXTRA_ALERT_DISTANCE, if (nearest == null) 0 else alertDistance)
        update.putExtra(EXTRA_ALERT_STATE, alertState)
        update.putExtra(EXTRA_ACTIVE_CAMERA_IDS, activeCameraIds)
        val overspeedThresholdKmh = AppSettings.clampOverspeedThreshold(
            getSharedPreferences(AppSettings.PREFERENCES, MODE_PRIVATE).getInt(
                AppSettings.OVERSPEED_THRESHOLD,
                AppSettings.DEFAULT_OVERSPEED_THRESHOLD_KMH,
            ),
        )
        update.putExtra(
            EXTRA_ALERT_ALGORITHM,
            StrelkaAlertAlgorithm.screenSummary(overspeedThresholdKmh),
        )
        sendBroadcast(update)
    }

    private fun notification(text: String): Notification {
        val open = Intent(this, MainActivity::class.java)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val content = PendingIntent.getActivity(this, 0, open, pendingFlags)
        val builder = Notification.Builder(this, CHANNEL)
        return builder.setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("GPS AntiRadar работает")
            .setContentText(text)
            .setContentIntent(content)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL,
            "GPS-предупреждения",
            NotificationManager.IMPORTANCE_LOW,
        )
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    private fun stopTracking() {
        try {
            locationManager.removeUpdates(this)
        } catch (_: RuntimeException) {
        }
        sendBroadcast(Intent(ACTION_STOPPED).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    @Deprecated("Deprecated in Android")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            locationManager.removeUpdates(this)
        } catch (_: RuntimeException) {
        }
        alertTracker.clear()
        gpsSignalFilter.reset()
        displayedCameraId = -1L
        preferences.unregisterOnSharedPreferenceChangeListener(audioSettingsListener)
        soundPlayer.release()
        database.close()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "ru.gpsantiradar.app.START"
        const val ACTION_STOP = "ru.gpsantiradar.app.STOP"
        const val ACTION_UPDATE = "ru.gpsantiradar.app.UPDATE"
        const val ACTION_STOPPED = "ru.gpsantiradar.app.STOPPED"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_DISTANCE = "distance"
        const val EXTRA_CAMERA = "camera"
        const val EXTRA_CAMERA_ID = "camera_id"
        const val EXTRA_ACTIVE_CAMERA_IDS = "active_camera_ids"
        const val EXTRA_LIMIT = "limit"
        const val EXTRA_ALERT_DISTANCE = "alert_distance"
        const val EXTRA_ACCURACY = "accuracy"
        const val EXTRA_LATITUDE = "latitude"
        const val EXTRA_LONGITUDE = "longitude"
        const val EXTRA_HEADING = "heading"
        const val EXTRA_ALERT_STATE = "alert_state"
        const val EXTRA_ALERT_ALGORITHM = "alert_algorithm"

        private const val CHANNEL = "tracking"
        private const val NOTIFICATION_ID = 41
        private const val OBJECT_SWITCH_MIN_MARGIN_METERS = 25.0
        private const val OBJECT_SWITCH_ACCURACY_FACTOR = 1.5f

        fun requestStop(context: Context?) {
            context ?: return
            val application = context.applicationContext
            application.sendBroadcast(Intent(ACTION_STOPPED).setPackage(application.packageName))
            application.stopService(Intent(application, TrackingService::class.java))
        }

        private fun averageHeading(first: Float, second: Float): Float {
            val x = cos(Math.toRadians(first.toDouble())) + cos(Math.toRadians(second.toDouble()))
            val y = sin(Math.toRadians(first.toDouble())) + sin(Math.toRadians(second.toDouble()))
            return Geo.normalize(Math.toDegrees(atan2(y, x)).toFloat())
        }
    }
}
