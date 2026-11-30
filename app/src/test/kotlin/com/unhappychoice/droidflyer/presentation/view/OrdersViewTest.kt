package com.unhappychoice.droidflyer.presentation.view

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unhappychoice.droidflyer.R
import com.unhappychoice.droidflyer.databinding.OrdersViewBinding
import com.unhappychoice.droidflyer.domain.service.PrivateTradingState
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClientV1
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.request.CancelChildOrderRequest
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.ChildOrder
import com.unhappychoice.droidflyer.presentation.presenter.OrdersPresenter
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.TestScheduler
import mortar.MortarScope
import mortar.bundler.BundleServiceRunner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.kodein.di.DI
import org.kodein.di.bindInstance
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OrdersViewTest {
    private val ioScheduler = TestScheduler()

    @Before
    fun setUp() {
        RxJavaPlugins.setIoSchedulerHandler { ioScheduler }
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
    }

    @Test
    fun failedCancellationShowsTheOrderAcceptanceIdAndKeepsTheOrderListed() {
        val request = CancelChildOrderRequest("FX_BTC_JPY", "JRF-active")
        val api = mock<APIClientV1>()
        whenever(api.cancelChildOrder(request)).thenReturn(Completable.error(IOException("Connection lost")))
        val state = PrivateTradingState(api).apply { orders.value = listOf(activeOrder()) }
        val presenter = OrdersPresenter(state) { error("Unexpected refresh after failed cancellation") }

        withOrdersView(presenter) { host, binding ->
            val row = binding.orderList.bindFirstRow()
            row.findViewById<View>(R.id.cancel).performClick()
            ioScheduler.triggerActions()
            shadowOf(Looper.getMainLooper()).idle()

            verify(api).cancelChildOrder(request)
            val message = host.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
            assertEquals(host.getString(R.string.order_cancellation_failed, "JRF-active"), message?.text?.toString())
            assertEquals(1, binding.orderList.adapter?.itemCount)
        }
    }

    @Test
    fun activeOrdersDistinguishesAnInitialFailureFromStaleOrders() {
        val api = mock<APIClientV1>()
        val failure = Observable.error<List<ChildOrder>>(IOException("Connection lost"))
        whenever(api.getChildOrders("FX_BTC_JPY", count = 500))
            .thenReturn(failure, Observable.just(listOf(activeOrder())), failure)
        val state = PrivateTradingState(api, ioScheduler, ioScheduler)
        val presenter = OrdersPresenter(state) {}

        withOrdersView(presenter) { host, binding ->
            state.refreshActiveOrders().test()
            ioScheduler.triggerActions()
            assertEquals(View.VISIBLE, binding.activeOrdersStatus.visibility)
            assertEquals(host.getString(R.string.active_orders_unavailable), binding.activeOrdersStatus.text.toString())
            assertEquals(0, binding.orderList.adapter?.itemCount)

            state.refreshActiveOrders().test()
            ioScheduler.triggerActions()
            assertEquals(View.GONE, binding.activeOrdersStatus.visibility)
            assertEquals(1, binding.orderList.adapter?.itemCount)

            state.refreshActiveOrders().test()
            ioScheduler.triggerActions()
            assertEquals(View.VISIBLE, binding.activeOrdersStatus.visibility)
            assertEquals(host.getString(R.string.active_orders_stale), binding.activeOrdersStatus.text.toString())
            assertEquals(1, binding.orderList.adapter?.itemCount)
        }
    }

    @Test
    fun fillsTabShowsLoadFailureAndRefreshRecoversToEmptyHistory() {
        val api = mock<APIClientV1>()
        whenever(api.getParentOrders(eq("FX_BTC_JPY"), anyOrNull(), anyOrNull(), anyOrNull()))
            .thenReturn(Observable.just(emptyList()))
        whenever(api.getMyExecutions(50, null, "FX_BTC_JPY"))
            .thenReturn(Observable.error(IOException("Connection lost")), Observable.just(emptyList()))
        val presenter = OrdersPresenter(PrivateTradingState(api)) {}

        withOrdersView(presenter) { host, binding ->
            requireNotNull(binding.ordersTabs.getTabAt(1)).select()
            assertEquals(View.VISIBLE, binding.fillsPanel.visibility)
            assertEquals(host.getString(R.string.loading_fills), binding.fillStatus.text.toString())
            assertFalse(binding.refreshFills.isEnabled)

            ioScheduler.triggerActions()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, binding.fillStatus.visibility)
            assertEquals(host.getString(R.string.fill_request_failed), binding.fillStatus.text.toString())
            assertTrue(binding.refreshFills.isEnabled)

            binding.refreshFills.performClick()
            ioScheduler.triggerActions()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, binding.fillStatus.visibility)
            assertEquals(host.getString(R.string.no_fills), binding.fillStatus.text.toString())
        }
    }

    private fun withOrdersView(presenter: OrdersPresenter, check: (OrdersHost, OrdersViewBinding) -> Unit) {
        Robolectric.buildActivity(OrdersHost::class.java).setup().use { controller ->
            val host = controller.get()
            host.setTheme(R.style.AppTheme)
            val binding = OrdersViewBinding.inflate(host.layoutInflater)
            binding.root.inject(DI { bindInstance { presenter } })
            host.setContentView(binding.root)
            check(host, binding)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun RecyclerView.bindFirstRow(): View {
        val orders = requireNotNull(adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
        return orders.createViewHolder(this, orders.getItemViewType(0)).also {
            orders.bindViewHolder(it, 0)
        }.itemView
    }

    private fun activeOrder() = ChildOrder(
        id = 1,
        childOrderId = "order-1",
        productCode = "FX_BTC_JPY",
        side = "BUY",
        childOrderType = "LIMIT",
        price = 100,
        average_price = 0,
        size = 0.1,
        childOrderState = "ACTIVE",
        childOrderAcceptanceId = "JRF-active",
        outstandingSize = 0.1,
        cancelSize = 0.0,
        executedSize = 0.0,
        totalCommission = 0.0
    )

    class OrdersHost : Activity() {
        private val scope by lazy {
            MortarScope.buildRootScope()
                .withService(BundleServiceRunner.SERVICE_NAME, BundleServiceRunner())
                .build("orders_view_test")
        }

        override fun getSystemService(name: String): Any? =
            if (scope.hasService(name)) scope.getService(name) else super.getSystemService(name)

        override fun onDestroy() {
            super.onDestroy()
            scope.destroy()
        }
    }
}
