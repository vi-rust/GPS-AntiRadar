package ru.gpsantiradar.app

import android.os.Looper
import com.yandex.mapkit.LocalizedValue
import com.yandex.mapkit.directions.driving.DrivingRoute
import com.yandex.mapkit.directions.driving.DrivingRouteMetadata
import com.yandex.mapkit.directions.driving.Weight
import com.yandex.mapkit.geometry.Point
import com.yandex.mapkit.geometry.Polyline
import com.yandex.mapkit.geometry.PolylinePosition
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [RouteArrivalTest.TestPolyline::class], instrumentedPackages = ["com.yandex.mapkit.geometry"])
class RouteArrivalTest {
    // MapKit's Polyline constructor normally allocates a native geometry handle.
    @Implements(Polyline::class, isInAndroidSdk = false)
    class TestPolyline {
        private lateinit var vertices: List<Point>

        @Implementation
        fun __constructor__(points: List<Point>) { vertices = points }

        @Implementation
        fun getPoints(): List<Point> = vertices
    }

    private val finish = Point(0.0, 0.001)
    private val points = listOf(Point(0.0, 0.0), finish)

    @Test
    fun movementAndArrivalEmitOncePerTrip() {
        val manager = RouteManager()
        val events = mutableListOf<TripEvent>()
        fun fix(longitude: Double) = manager.updateLocation(0.0, longitude, 90f, 4f) { events.add(it) }
        fun begin() {
            manager.buildRoute(points.first(), finish)
            activate(manager, points)
        }

        begin()
        fix(0.0)
        fix(0.00002)
        assertTrue(events.isEmpty())
        fix(0.0002)
        assertEquals(listOf(TripEvent.START), events)
        // A recalculation replaces the geometry within the same trip.
        activate(manager, listOf(Point(0.0, 0.0002), finish))
        fix(0.0004)
        fix(finish.longitude)
        fix(finish.longitude)
        assertEquals(listOf(TripEvent.START, TripEvent.FINISH), events)

        begin()
        fix(0.0003)
        manager.clearRoute()
        fix(finish.longitude)
        assertEquals(listOf(TripEvent.START, TripEvent.FINISH, TripEvent.START), events)
    }

    @Test
    fun onlyVoiceProfilePlaysTripAnnouncements() {
        assertEquals("trip_start.mp3", TripEvent.START.clipFor(AlertProfile.VOICE))
        assertEquals("trip_finish.mp3", TripEvent.FINISH.clipFor(AlertProfile.VOICE))
        for (profile in listOf(AlertProfile.SOUND, AlertProfile.SILENT, AlertProfile.CUSTOM)) {
            assertNull(TripEvent.START.clipFor(profile))
            assertNull(TripEvent.FINISH.clipFor(profile))
        }
    }

    @Test
    fun arrivalAtRoadEndpointClearsRouteOnceAndDismissesMessage() {
        val manager = RouteManager()
        activate(manager, points)
        val changes = mutableListOf<RouteStatus>()
        manager.addListener({ changes.add(it.status) }, notifyNow = false)
        repeat(2) { manager.updateLocation(0.0, 0.0008, 90f, 4f) }
        assertEquals(listOf(RouteStatus.ARRIVED), changes)
        assertTrue(manager.snapshot.points.isEmpty())
        assertNull(manager.snapshot.destination)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertEquals(listOf(RouteStatus.ARRIVED, RouteStatus.IDLE), changes)
    }

    @Test
    fun arrivalTimerDoesNotDismissAnotherRoute() {
        val manager = RouteManager()
        activate(manager, points)
        manager.updateLocation(finish.latitude, finish.longitude, 90f, 5f)
        assertEquals(RouteStatus.ARRIVED, manager.snapshot.status)
        activate(manager, points)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertEquals(RouteStatus.READY, manager.snapshot.status)
    }

    @Test
    fun accurateFixCanConfirmArrivalAfterImpreciseFixAtSamePosition() {
        val manager = RouteManager()
        activate(manager, points)
        for (accuracy in listOf(70f, Float.NaN)) {
            manager.updateLocation(finish.latitude, finish.longitude, 90f, accuracy)
            assertEquals(RouteStatus.READY, manager.snapshot.status)
            assertEquals(points, manager.snapshot.points)
        }
        manager.updateLocation(0.0004, finish.longitude, 90f, 5f)
        assertEquals(RouteStatus.READY, manager.snapshot.status)
        assertEquals(points, manager.snapshot.points)
        manager.updateLocation(finish.latitude, finish.longitude, 90f, 5f)
        assertEquals(RouteStatus.ARRIVED, manager.snapshot.status)
    }

    @Test
    fun passingFinishOnEarlierLegOfLoopDoesNotCompleteRoute() {
        val loop = listOf(Point(0.0, 0.0), Point(0.0, 0.002), Point(0.002, 0.002),
            Point(0.002, 0.001), Point(0.00004, 0.001))
        val manager = RouteManager()
        activate(manager, loop, PolylinePosition(0, 0.5))
        val location = loop.last()
        manager.updateLocation(location.latitude, location.longitude, 90f, 6f)
        assertEquals(RouteStatus.READY, manager.snapshot.status)
        activate(manager, loop, PolylinePosition(3, 0.9))
        manager.updateLocation(location.latitude, location.longitude, 180f, 6f)
        assertEquals(RouteStatus.ARRIVED, manager.snapshot.status)
    }

    private fun activate(manager: RouteManager, points: List<Point>, position: PolylinePosition = PolylinePosition(0, 0.0)) {
        val geometry = Polyline(points)
        val metadata = object : DrivingRouteMetadata() {
            override fun getWeight(): Weight {
                val value = LocalizedValue(0.0, "")
                return Weight(value, value, value)
            }
        }
        val route = Proxy.newProxyInstance(DrivingRoute::class.java.classLoader, arrayOf(DrivingRoute::class.java)) {
            _, method, _ -> when (method.name) {
                "getGeometry" -> geometry
                "setPosition" -> null
                "metadataAt" -> metadata
                "getJamSegments" -> emptyList<Any>()
                "removeConditionsListener" -> null
                else -> throw AssertionError("Unexpected MapKit call: ${method.name}")
            }
        }
        fun set(field: String, value: Any) {
            RouteManager::class.java.getDeclaredField(field).apply { isAccessible = true }.set(manager, value)
        }
        set("activeRoute", route)
        set("activeRoutePosition", position)
        set("snapshot", RouteSnapshot(status = RouteStatus.READY, points = points, destination = Point(0.001, 0.001)))
    }
}
