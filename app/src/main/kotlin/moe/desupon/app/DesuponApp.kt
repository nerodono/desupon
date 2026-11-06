package moe.desupon.app

import android.app.Application
import androidx.lifecycle.ProcessLifecycleOwner
import moe.desupon.data.di.dataModule
import moe.desupon.feature.home.homeModule
import moe.desupon.feature.settings.settingsModule
import moe.desupon.feature.subscriptions.subscriptionsModule
import moe.desupon.platform.di.platformModule
import moe.desupon.platform.log.CoreLogBuffer
import moe.desupon.vpn.di.serviceModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

open class DesuponApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val koin = startKoin {
            androidContext(this@DesuponApp)
            modules(dataModule, platformModule, serviceModule, homeModule, subscriptionsModule, settingsModule, appModule)
        }.koin
        // Starts recording now, so the viewer has the whole run.
        koin.get<CoreLogBuffer>()
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(koin.get<SubscriptionAutoUpdate>())
        lifecycle.addObserver(koin.get<GeoDataAutoUpdate>().also { it.start() })
    }
}
