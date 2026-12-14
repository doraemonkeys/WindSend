package com.doraemon.windsend.protocol.discovery

import com.doraemon.windsend.protocol.transport.RoutePlan

internal data class ProbeCandidate(
    val ip: String,
    val wave: String,
    val retryOf: RoutePlan? = null,
)

/** One scan owns all queues. A retry competes for the same socket slots and scan budget. */
internal class LanProbeSchedule(
    plan: LanProbePlan,
    private val releaseAtNanos: Long,
) {
    private val priority = plan.priorityIps.iterator()
    private val remaining = plan.remainingIps.iterator()
    private val ready = ArrayDeque<ProbeCandidate>()
    private val deferred = ArrayDeque<ProbeCandidate>()
    private var released = !priority.hasNext()

    val hasPending: Boolean
        get() = priority.hasNext() || remaining.hasNext() || ready.isNotEmpty() || deferred.isNotEmpty()

    val nextReleaseNanos: Long?
        get() = releaseAtNanos.takeIf { !released && remaining.hasNext() }

    fun next(nowNanos: Long, hasInFlight: Boolean): ProbeCandidate? {
        if (nowNanos >= releaseAtNanos) released = true
        ready.removeFirstOrNull()?.let { return it }
        if (priority.hasNext()) return ProbeCandidate(priority.next(), LanTcpProber.WAVE_PRIORITY)
        // If every likely peer already answered, there is no reason to keep the other slots idle.
        if (!hasInFlight) released = true
        if (!released) return null
        if (remaining.hasNext()) return ProbeCandidate(remaining.next(), LanTcpProber.WAVE_REMAINING)
        return deferred.removeFirstOrNull()
    }

    fun retryAfterDrain(candidate: ProbeCandidate) {
        // A descriptor shortage did not actually start the probe or consume its fallback.
        ready.addFirst(candidate)
    }

    fun failed(candidate: ProbeCandidate, plan: RoutePlan?, timedOut: Boolean) {
        if (candidate.retryOf != null || plan == null) return
        // A silent subnet must not spend the next subnet's first-pass budget on empty addresses.
        val queue = if (timedOut && candidate.wave == LanTcpProber.WAVE_REMAINING) deferred else ready
        queue.addLast(candidate.copy(retryOf = plan))
    }
}
