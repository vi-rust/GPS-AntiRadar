package ru.gpsantiradar.app

import java.util.Locale
import kotlin.math.roundToInt

internal object DistanceFormatter {
    fun format(meters: Double): String {
        if (!meters.isFinite() || meters < 0) return ""
        val roundedMeters = meters.roundToInt()
        return if (roundedMeters < 1_000) {
            "$roundedMeters м"
        } else {
            String.format(Locale.ROOT, "%.1f км", roundedMeters / 1_000.0)
        }
    }
}
