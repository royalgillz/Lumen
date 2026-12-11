package com.lumen.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Lumen promises that nothing leaves the phone. Its libraries must not break that. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoTelemetryTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
        override fun onServiceDisconnected(name: ComponentName?) = Unit
    }

    // @spec SET-PRIV-003
    @Test
    fun `no library can connect to Google Play services`() {
        val app = LumenApplication()
        ReflectionHelpers.callInstanceMethod<Unit>(
            app, "attachBaseContext", ClassParameter.from(Context::class.java, context),
        )
        val telemetry = Intent("com.google.android.gms.common.telemetry.service.START")
            .setPackage("com.google.android.gms")
        val byName = Intent().setClassName("com.google.android.gms", "com.google.android.gms.Any")
        val own = Intent().setClassName(context, "com.lumen.app.Any")

        for (intent in listOf(telemetry, byName)) {
            assertFalse(app.bindService(intent, connection, Context.BIND_AUTO_CREATE))
            assertFalse(app.bindService(intent, Context.BIND_AUTO_CREATE, context.mainExecutor, connection))
        }
        assertTrue(app.bindService(own, connection, Context.BIND_AUTO_CREATE))
        assertTrue(app.bindService(own, Context.BIND_AUTO_CREATE, context.mainExecutor, connection))
    }

    /** The merged manifest: libraries add entries of their own to it. */
    // @spec SET-PRIV-003
    @Test
    fun `no network permission and no telemetry backend`() {
        val info = context.packageManager.getPackageInfo(
            context.packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES,
        )
        val permissions = info.requestedPermissions.orEmpty().toList()
        assertTrue(permissions.isNotEmpty())
        assertFalse("android.permission.INTERNET" in permissions)
        assertFalse("android.permission.ACCESS_NETWORK_STATE" in permissions)
        assertFalse(info.services.orEmpty().any { it.name.endsWith("TransportBackendDiscovery") })
        val startup = context.packageManager.getProviderInfo(
            ComponentName(context, "androidx.startup.InitializationProvider"), PackageManager.GET_META_DATA,
        )
        assertFalse(startup.metaData.keySet().any { "EmojiCompat" in it })
    }
}
