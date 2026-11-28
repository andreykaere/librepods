package me.kavishdevar.librepods.services

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import dev.oai.microuter.IMicRouter
import dev.oai.microuter.IMicRouterListener
import rikka.shizuku.Shizuku

/**
 * Client for the separate Shizuku Mic Router app. The Router's UserService runs as
 * shell UID 2000, owns AudioPolicy/AudioTrack, and reports when an app is routed to
 * its Remote Submix input. LibrePods owns Bluetooth/AACP and sends decoded PCM back.
 */
class ShizukuMicRouterClient(
    context: Context,
    private val includeTelephonySources: Boolean,
    private val onRouterCaptureStateChanged: (Boolean, Int, Int, String) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val appContext = context.applicationContext
    @Volatile private var router: IMicRouter? = null
    @Volatile private var stopped = false
    @Volatile private var bound = false
    private val firstPcmWriteLogged = AtomicBoolean(false)
    private var serviceArgs: Shizuku.UserServiceArgs? = null
    private var binderListenerRegistered = false

    val isBindingOrConnected: Boolean
        get() = !stopped && (bound || serviceArgs != null)

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        binderListenerRegistered = false
        connect()
    }

    private val listener = object : IMicRouterListener.Stub() {
        override fun onCaptureStateChanged(
            routedCaptureActive: Boolean,
            activeSessions: Int,
            routedSessions: Int,
            details: String?
        ) {
            this@ShizukuMicRouterClient.onRouterCaptureStateChanged(
                routedCaptureActive && routedSessions > 0,
                activeSessions,
                routedSessions,
                details.orEmpty()
            )
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (stopped || service == null) return
            val remote = IMicRouter.Stub.asInterface(service)
            router = remote
            bound = true
            try {
                // Register the PCM/state client before enabling global capture routing.
                // Router refuses to route any apps to silence if no LibrePods data source exists.
                remote.registerListener(listener)
                val result = remote.startAutoRouting(includeTelephonySources)
                onStatus("Router connected: $result")
                Log.i(TAG, "Connected to Shizuku Mic Router; $result")
            } catch (error: Throwable) {
                onStatus("Router start failed: ${error.message}")
                Log.e(TAG, "Could not start automatic routing", error)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            router = null
            bound = false
            serviceArgs = null
            onRouterCaptureStateChanged(false, 0, 0, "Shizuku Router service disconnected")
            onStatus("Shizuku Router service disconnected; attempting to reconnect")
            if (!stopped) Handler(Looper.getMainLooper()).postDelayed({ connect() }, 1_000)
        }
    }

    fun connect() {
        if (stopped || bound || serviceArgs != null) return
        try {
            if (!Shizuku.pingBinder()) {
                if (!binderListenerRegistered) {
                    Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                    binderListenerRegistered = true
                }
                onStatus("Shizuku is not running. Start Shizuku with Wireless debugging / ADB.")
                return
            }
            if (binderListenerRegistered) {
                Shizuku.removeBinderReceivedListener(binderReceivedListener)
                binderListenerRegistered = false
            }
            val serverUid = Shizuku.getUid()
            if (serverUid != 2000) {
                onStatus("Shizuku UID is $serverUid; this setup requires ADB shell UID 2000, not root.")
                return
            }
            if (Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                onStatus("Grant Shizuku permission to LibrePods, then toggle system-wide microphone routing again.")
                return
            }

            val args = Shizuku.UserServiceArgs(
                // Shizuku loads UserService code from the calling app's package and
                // rejects components owned by a different application UID.
                ComponentName(appContext.packageName, ROUTER_SERVICE)
            )
                .daemon(true)
                .processNameSuffix("microuter")
                .debuggable(true)
                // Bump whenever the UserService implementation changes. Shizuku
                // keeps daemon services alive across APK updates unless this changes.
                .version(15)
            serviceArgs = args
            Shizuku.bindUserService(args, connection)
            onStatus("Binding to Shizuku Mic Router…")
        } catch (error: Throwable) {
            serviceArgs = null
            onStatus("Could not bind Shizuku Mic Router: ${error.message}")
            Log.e(TAG, "bindUserService failed", error)
        }
    }

    /** Called from the AAC-ELD decoder callback. AIDL is one-way; no audio write blocks this thread. */
    fun writePcm(pcm16Mono: ByteArray, sampleRate: Int) {
        if (stopped || pcm16Mono.isEmpty()) return
        if (firstPcmWriteLogged.compareAndSet(false, true)) {
            Log.i(TAG, "Forwarding first decoded AirPods PCM buffer (${pcm16Mono.size} bytes at ${sampleRate}Hz); routerBound=$bound")
        }
        try {
            val remote = router
            if (remote == null) {
                Log.w(TAG, "Dropping AirPods PCM: Router binder is disconnected")
                return
            }
            remote.writePcm(pcm16Mono, sampleRate, 1)
        } catch (error: Throwable) {
            Log.w(TAG, "PCM bridge write failed", error)
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        if (binderListenerRegistered) {
            try { Shizuku.removeBinderReceivedListener(binderReceivedListener) } catch (_: Throwable) { }
            binderListenerRegistered = false
        }
        val remote = router
        router = null
        if (remote != null) {
            try { remote.stopAutoRouting() } catch (error: Throwable) {
                Log.w(TAG, "Could not stop Router", error)
            }
            try { remote.unregisterListener(listener) } catch (_: Throwable) { }
        }
        val args = serviceArgs
        serviceArgs = null
        if (args != null) {
            try { Shizuku.unbindUserService(args, connection, false) }
            catch (error: Throwable) { Log.w(TAG, "Could not unbind Router", error) }
        }
        bound = false
        onRouterCaptureStateChanged(false, 0, 0, "system-wide routing stopped")
        onStatus("System-wide microphone routing stopped")
    }

    companion object {
        private const val TAG = "ShizukuMicRouterClient"
        private const val ROUTER_SERVICE = "dev.oai.microuter.MicRouterUserService"
    }
}
