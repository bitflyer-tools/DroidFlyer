package com.unhappychoice.droidflyer.domain.service

import io.reactivex.rxjava3.subjects.BehaviorSubject

internal enum class StopSubmissionState { IDLE, IN_FLIGHT, RECOVERY_REQUIRED }

internal class StopSubmissionGuard(
    private val reservation: Reservation,
    private val persist: (String?) -> Boolean
) {
    val states = reservation.changes.hide()

    val state get() = reservation.current.state

    fun pending(): String? = reservation.current.id

    fun pendingRecovery(): String? =
        reservation.current.takeIf { it.state == StopSubmissionState.RECOVERY_REQUIRED }?.id

    fun reserve(id: String): Boolean = synchronized(reservation) {
        if (pending() != null) return@synchronized false
        reservation.update(id, StopSubmissionState.IN_FLIGHT)
        if (persist(id)) return@synchronized true
        reservation.update(id, StopSubmissionState.RECOVERY_REQUIRED)
        false
    }

    fun finish(id: String, definitive: Boolean = false) = synchronized(reservation) {
        if (pending() != id || state != StopSubmissionState.IN_FLIGHT) return@synchronized
        if (definitive && persist(null)) {
            reservation.update(null, StopSubmissionState.IDLE)
        } else {
            reservation.update(id, StopSubmissionState.RECOVERY_REQUIRED)
        }
    }

    fun recover(id: String): Boolean = synchronized(reservation) {
        if (pendingRecovery() != id || !persist(null)) return@synchronized false
        reservation.update(null, StopSubmissionState.IDLE)
        true
    }

    class Reservation(id: String?) {
        @Volatile
        internal var current = Snapshot(
            id, if (id == null) StopSubmissionState.IDLE else StopSubmissionState.RECOVERY_REQUIRED
        )
            private set
        internal val changes = BehaviorSubject.createDefault(current.state).toSerialized()

        internal fun update(id: String?, state: StopSubmissionState) {
            current = Snapshot(id, state)
            changes.onNext(state)
        }

        internal data class Snapshot(val id: String?, val state: StopSubmissionState)
    }

    companion object {
        fun inMemory() = StopSubmissionGuard(Reservation(null)) { true }
    }
}
