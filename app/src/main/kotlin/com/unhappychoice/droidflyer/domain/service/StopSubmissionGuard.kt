package com.unhappychoice.droidflyer.domain.service

import io.reactivex.rxjava3.subjects.BehaviorSubject

internal enum class StopSubmissionState { IDLE, IN_FLIGHT, RECOVERY_REQUIRED }

internal class StopSubmissionGuard(
    private val reservation: Reservation,
    private val persist: (String?) -> Boolean
) {
    val states = reservation.changes.hide()

    fun pending(): String? = synchronized(reservation) { reservation.id }

    fun pendingRecovery(): String? = synchronized(reservation) {
        reservation.id.takeIf { reservation.state == StopSubmissionState.RECOVERY_REQUIRED }
    }

    fun reserve(id: String): Boolean = synchronized(reservation) {
        if (reservation.id != null) return@synchronized false
        val saved = persist(id)
        reservation.update(id, if (saved) StopSubmissionState.IN_FLIGHT else StopSubmissionState.RECOVERY_REQUIRED)
        saved
    }

    fun finish(id: String, definitive: Boolean = false) = synchronized(reservation) {
        if (reservation.id != id || reservation.state != StopSubmissionState.IN_FLIGHT) return@synchronized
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

    class Reservation(internal var id: String?) {
        internal var state = if (id == null) StopSubmissionState.IDLE else StopSubmissionState.RECOVERY_REQUIRED
        internal val changes = BehaviorSubject.createDefault(state).toSerialized()

        internal fun update(id: String?, state: StopSubmissionState) {
            this.id = id
            this.state = state
            changes.onNext(state)
        }
    }

    companion object {
        fun inMemory() = StopSubmissionGuard(Reservation(null)) { true }
    }
}
