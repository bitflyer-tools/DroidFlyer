package com.unhappychoice.droidflyer.infrastructure.service

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.unhappychoice.droidflyer.domain.service.PriceAlert
import com.unhappychoice.droidflyer.domain.service.PriceAlertDirection
import com.unhappychoice.droidflyer.infrastructure.bitflyer.CryptoCfdExecutionFeed.Event
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Execution
import com.unhappychoice.droidflyer.infrastructure.preference.PriceAlertPreference
import io.reactivex.rxjava3.subjects.PublishSubject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PriceAlertMonitorTest {
    private var storageReads = 0
    private val context = RuntimeEnvironment.getApplication()
    private val storage = context.getSharedPreferences("price_alerts", Context.MODE_PRIVATE)
    private val preference by lazy {
        PriceAlertPreference(object : ContextWrapper(context) {
            private val countedStorage = object : SharedPreferences by storage {
                override fun getString(key: String?, defValue: String?): String? {
                    storageReads++
                    return storage.getString(key, defValue)
                }
            }

            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = countedStorage
        })
    }
    private val events = PublishSubject.create<Event>()
    private val triggered = mutableListOf<PriceAlert>()
    private var notificationsEnabled = true
    private val monitor by lazy {
        PriceAlertMonitor(preference, events) { notificationsEnabled && triggered.add(it) }
    }

    @Test
    fun firesOnlyWhenThePriceCrossesTheTargetAndThenClearsTheAlert() {
        val alert = requireNotNull(preference.add(100, PriceAlertDirection.ABOVE))

        publishExecutions(listOf(execution(1, 90.0)))
        assertEquals(emptyList<PriceAlert>(), triggered)

        publishExecutions(listOf(execution(1, 110.0)))
        assertEquals(listOf(alert), triggered)
        assertEquals(emptyList<PriceAlert>(), preference.read())

        triggered.clear()
        publishExecutions(listOf(execution(1, 90.0)))
        publishExecutions(listOf(execution(1, 110.0)))
        assertEquals(emptyList<PriceAlert>(), triggered)
    }

    @Test
    fun keepsAnUndeliveredAlertArmedForTheNextCrossing() {
        val alert = requireNotNull(preference.add(100, PriceAlertDirection.ABOVE))
        notificationsEnabled = false

        publishExecutions(listOf(execution(1, 90.0), execution(2, 110.0)))
        assertEquals(listOf(alert), preference.read())
        assertEquals(emptyList<PriceAlert>(), triggered)

        notificationsEnabled = true
        publishExecutions(listOf(execution(3, 120.0)))
        assertEquals(emptyList<PriceAlert>(), triggered)
        publishExecutions(listOf(execution(4, 90.0), execution(5, 110.0)))
        assertEquals(listOf(alert), triggered)
        assertEquals(emptyList<PriceAlert>(), preference.read())
    }

    @Test
    fun firesForCrossingsWithinABatchInExecutionOrder() {
        val above = requireNotNull(preference.add(100, PriceAlertDirection.ABOVE))
        val below = requireNotNull(preference.add(100, PriceAlertDirection.BELOW))
        val changes = preference.alerts.test()

        publishExecutions(listOf(execution(1, 90.0)))
        publishExecutions(
            listOf(
                execution(5, 95.0),
                execution(4, 90.0),
                execution(3, Double.NaN),
                execution(2, 110.0)
            )
        )

        assertEquals(listOf(above, below), triggered)
        changes.assertValues(listOf(above, below), listOf(below), emptyList())
    }

    @Test
    fun doesNotFireForTheFirstPriceReceivedAfterStartingToMonitor() {
        preference.add(100, PriceAlertDirection.BELOW)

        publishExecutions(listOf(execution(1, 90.0)))

        assertEquals(emptyList<PriceAlert>(), triggered)
    }

    @Test
    fun usesTheFirstPriceAfterDisconnectAsTheNewBaseline() {
        val above = requireNotNull(preference.add(100, PriceAlertDirection.ABOVE))
        val below = requireNotNull(preference.add(100, PriceAlertDirection.BELOW))
        publishExecutions(listOf(execution(1, 90.0)))

        events.onNext(Event.Disconnected)
        publishExecutions(listOf(execution(2, 110.0)))

        assertEquals(emptyList<PriceAlert>(), triggered)
        assertEquals(setOf(above, below), preference.read().toSet())

        publishExecutions(listOf(execution(3, 90.0), execution(4, 110.0)))

        assertEquals(listOf(below, above), triggered)
        assertEquals(emptyList<PriceAlert>(), preference.read())
    }

    @Test
    fun disposeStopsFurtherEvaluation() {
        preference.add(100, PriceAlertDirection.ABOVE)
        publishExecutions(listOf(execution(1, 90.0)))

        monitor.dispose()
        publishExecutions(listOf(execution(1, 110.0)))

        assertEquals(emptyList<PriceAlert>(), triggered)
    }

    @Test
    fun unchangedBatchUsesOnePersistedSnapshotAndPicksUpLiveEdits() {
        persistAlert()

        publishExecutions((1L..100L).map { execution(it, 90.0) })
        assertEquals(1, storageReads)
        assertEquals(emptyList<PriceAlert>(), triggered)

        preference.remove(1)
        val added = requireNotNull(preference.add(105, PriceAlertDirection.ABOVE))
        publishExecutions(listOf(execution(101, 102.0), execution(102, 110.0), execution(103, 90.0)))

        assertEquals(listOf(added), triggered)
        assertEquals(emptyList<PriceAlert>(), preference.read())
        assertEquals(1, storageReads)
    }

    @Test
    fun triggersPersistedAlertOnlyOnceAcrossReversalsInOneBatch() {
        persistAlert()

        publishExecutions(
            listOf(execution(1, 90.0), execution(2, 110.0), execution(3, 90.0), execution(4, 110.0))
        )

        assertEquals(listOf(PriceAlert(1, 100, PriceAlertDirection.ABOVE)), triggered)
        assertEquals(emptyList<PriceAlert>(), preference.read())
    }

    private fun persistAlert() {
        storage.edit()
            .putString("alerts", """[{"id":1,"targetPrice":100,"direction":"ABOVE"}]""")
            .apply()
    }

    private fun publishExecutions(batch: List<Execution>) {
        monitor
        events.onNext(Event.Executions(batch))
    }

    private fun execution(id: Long, price: Double) =
        Execution(id, "BUY", price, 0.01, Date(id), "", "")
}
