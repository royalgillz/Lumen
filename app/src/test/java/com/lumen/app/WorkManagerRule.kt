package com.lumen.app

import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.close
import org.junit.rules.ExternalResource
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A WorkManager for one test. `WorkManager.getInstance` lives as long as the process, so it
 * would keep the closed database of the test before. Its threads are finished with the test:
 * a failure there would be reported in the next one. Workers never start, because the default
 * factory cannot build them.
 */
class WorkManagerRule : ExternalResource() {

    private lateinit var threads: ExecutorService
    private lateinit var impl: WorkManagerImpl
    val workManager: WorkManager get() = impl

    override fun before() {
        threads = Executors.newFixedThreadPool(2)
        impl = WorkManagerImpl(
            ApplicationProvider.getApplicationContext(),
            Configuration.Builder().setExecutor(threads).setTaskExecutor(threads).build(),
        )
    }

    override fun after() {
        impl.close()
        threads.shutdown()
        threads.awaitTermination(10, TimeUnit.SECONDS)
    }
}
