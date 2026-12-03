package ru.gpsantiradar.app

/** Stateful approach confirmation and re-alert behavior reconstructed from Strelka HUD. */
class StrelkaAlertTracker {
    private val states = HashMap<Long, State>()

    fun update(observations: List<Observation>, speedKmh: Float, gpsRecovered: Boolean): Update {
        states.values.forEach { it.observed = false }
        for (observation in observations) {
            var state = states[observation.`object`.id]
            var created = false
            if (state == null && observation.matchesZone) {
                state = State(observation.`object`)
                states[observation.`object`.id] = state
                created = true
            }
            if (state == null) continue
            state.observed = true
            state.distanceMeters = observation.distanceMeters
            state.activationDistance = observation.activationDistance
            state.confidence = if (observation.dropImmediately) 0f else StrelkaAlertAlgorithm.updateConfidence(
                state.confidence, speedKmh, observation.matchesZone, gpsRecovered && created
            )
            if (!state.active && StrelkaAlertAlgorithm.shouldActivate(state.confidence, state.distanceMeters)) state.active = true
        }
        val exited = ArrayList<State>()
        val iterator = states.values.iterator()
        while (iterator.hasNext()) {
            val state = iterator.next()
            if (!state.observed || state.confidence <= 0f) {
                if (state.active) exited += state
                iterator.remove()
            }
        }
        return summarize(exited)
    }

    fun snapshot() = summarize(ArrayList())
    private fun summarize(exited: MutableList<State>): Update {
        val ordered = states.values.sortedWith(nearestFirst)
        exited.sortWith(nearestFirst)
        return Update(exited, ordered.firstOrNull(), ordered.filter { it.active })
    }

    fun markEntryHandled(objectId: Long) { states[objectId]?.entryHandled = true }
    fun clear() = states.clear()

    class Observation(
        val `object`: CameraPoint,
        val distanceMeters: Int,
        val activationDistance: Int,
        val matchesZone: Boolean,
        val dropImmediately: Boolean
    )

    class State internal constructor(val `object`: CameraPoint) {
        var confidence = 0f
        var active = false
        var entryHandled = false
        var observed = false
        var distanceMeters = 0
        var activationDistance = 0
    }

    class Update internal constructor(
        exited: List<State>,
        val closestTracking: State?,
        private val active: List<State>
    ) {
        val exited = exited.toList()
        val closestActive = active.firstOrNull()
        val pendingEntries = active.filterNot { it.entryHandled }
        val activeCount = active.size
        val activeCameraIds: LongArray = active.map { it.`object`.id }.toLongArray()
        fun displayCandidate(speedKmh: Float, thresholdKmh: Int): State? =
            active.firstOrNull {
                StrelkaAlertAlgorithm.isOverspeeding(it.`object`, speedKmh, thresholdKmh)
            } ?: closestActive
        fun overspeedCandidate(speedKmh: Float) = overspeedCandidate(speedKmh, AppSettings.DEFAULT_OVERSPEED_THRESHOLD_KMH)
        fun overspeedCandidate(
            speedKmh: Float,
            thresholdKmh: Int,
            include: (CameraPoint) -> Boolean = { true },
        ): State? = active.firstOrNull {
            it.entryHandled && StrelkaAlertAlgorithm.isOverspeeding(it.`object`, speedKmh, thresholdKmh) &&
                include(it.`object`)
        }
    }

    companion object {
        private val nearestFirst = compareBy<State> { it.distanceMeters }.thenBy { it.`object`.id }
    }
}
