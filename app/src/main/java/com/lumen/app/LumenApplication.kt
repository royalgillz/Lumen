package com.lumen.app

import android.app.Application
import android.content.Intent
import android.content.ServiceConnection
import androidx.annotation.RequiresApi
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import dagger.hilt.android.HiltAndroidApp
import java.util.concurrent.Executor
import javax.inject.Inject

@HiltAndroidApp
class LumenApplication : Application(), Configuration.Provider {

    @Inject lateinit var workerFactory: HiltWorkerFactory

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(applicationContext)
    }

    // ML Kit reports its usage to Google Play services, which can go online. Nothing in Lumen
    // needs Play services: the text recognition is bundled.
    // @spec SET-PRIV-003
    override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean =
        !service.isForPlayServices() && super.bindService(service, conn, flags)

    @RequiresApi(29)
    override fun bindService(service: Intent, flags: Int, executor: Executor, conn: ServiceConnection): Boolean =
        !service.isForPlayServices() && super.bindService(service, flags, executor, conn)

    private fun Intent.isForPlayServices() = "com.google.android.gms" in listOf(`package`, component?.packageName)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            // The default, spelled out: HeldReadJob uses the negative ids.
            .setJobSchedulerJobIdRange(0, Int.MAX_VALUE)
            .build()
}
