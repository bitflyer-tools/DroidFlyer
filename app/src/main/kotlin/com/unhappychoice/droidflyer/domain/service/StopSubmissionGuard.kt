package com.unhappychoice.droidflyer.domain.service

import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.subjects.BehaviorSubject

internal interface StopSubmissionGuard {
    val hasPendingSubmission: Observable<Boolean>

    fun pending(): String?
    fun reserve(id: String): Boolean
    fun release(id: String): Boolean

    companion object {
        fun inMemory(): StopSubmissionGuard = object : StopSubmissionGuard {
            private var pending: String? = null
            private val changes = BehaviorSubject.createDefault(false).toSerialized()

            override val hasPendingSubmission = changes.hide()

            @Synchronized
            override fun pending() = pending

            @Synchronized
            override fun reserve(id: String): Boolean {
                if (pending != null) return false
                pending = id
                changes.onNext(true)
                return true
            }

            @Synchronized
            override fun release(id: String): Boolean {
                if (pending != id) return false
                pending = null
                changes.onNext(false)
                return true
            }
        }
    }
}
