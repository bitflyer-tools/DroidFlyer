package com.unhappychoice.droidflyer

import android.app.Application
import com.unhappychoice.droidflyer.di.applicationModule
import com.unhappychoice.droidflyer.di.createGson
import com.unhappychoice.droidflyer.infrastructure.bitflyer.CryptoCfdExecutionFeed
import com.unhappychoice.droidflyer.infrastructure.notification.createPriceAlertNotificationChannel
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference
import com.unhappychoice.droidflyer.infrastructure.preference.PriceAlertPreference
import mortar.MortarScope
import org.kodein.di.DI

class DroidFlyerApplication : Application() {
    internal val tokenPreference by lazy { APITokenPreference(this) }

    internal val module by lazy { DI { import(applicationModule(this@DroidFlyerApplication)) } }

    internal val orderFillNotifications by lazy {
        OrderFillNotificationController(tokenPreference, { OrderFillNotificationService.notificationsAllowed(this) }) { running ->
            if (running) OrderFillNotificationService.start(this) else OrderFillNotificationService.stop(this)
        }
    }

    internal val executionFeed by lazy { CryptoCfdExecutionFeed(createGson()) }

    internal val priceAlertPreference by lazy { PriceAlertPreference(this) }

    private val scope by lazy {
        MortarScope.buildRootScope().build("root_scope")
    }

    override fun onCreate() {
        super.onCreate()
        orderFillNotifications.observeUnlink()
        createPriceAlertNotificationChannel()
    }

    override fun getSystemService(name: String): Any? {
        return when (scope.hasService(name)) {
            true -> scope.getService(name)
            false -> super.getSystemService(name)
        }
    }
}
