package com.kieronquinn.app.ambientmusicmod.repositories

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import com.kieronquinn.app.ambientmusicmod.PACKAGE_NAME_PAM
import com.kieronquinn.app.ambientmusicmod.utils.extensions.suspendCancellableCoroutineWithTimeout
import com.kieronquinn.app.pixelambientmusic.IRecognitionService
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

interface AmbientServiceRepository {

    suspend fun getService(): IRecognitionService?

}

class AmbientServiceRepositoryImpl(
    private val context: Context
): AmbientServiceRepository {

    companion object {
        private const val BIND_TIMEOUT_MS = 5_000L
    }

    @Volatile private var service: IRecognitionService? = null
    @Volatile private var serviceConnection: ServiceConnection? = null
    private val serviceLock = Mutex()

    private val serviceIntent by lazy {
        Intent("com.kieronquinn.app.pixelambientmusic.RECOGNITION_SERVICE").apply {
            `package` = PACKAGE_NAME_PAM
        }
    }

    override suspend fun getService(): IRecognitionService? = serviceLock.withLock {
        if (!ApiRepository.assertCompatibility()) return@withLock null
        service?.let {
            if (it.safePing()) return@withLock it
            service = null
        }
        serviceConnection?.let { oldConn ->
            try {
                context.unbindService(oldConn)
            } catch (_: Exception) {
            }
            serviceConnection = null
        }
        suspendCancellableCoroutineWithTimeout<IRecognitionService?>(BIND_TIMEOUT_MS) { cont ->
            val resumed = AtomicBoolean(false)
            val newConnection = object : ServiceConnection {
                override fun onServiceConnected(component: ComponentName, binder: IBinder) {
                    serviceConnection = this
                    val bound = IRecognitionService.Stub.asInterface(binder)
                    service = bound
                    if (resumed.compareAndSet(false, true)) {
                        cont.resume(bound)
                    }
                }

                override fun onServiceDisconnected(component: ComponentName) {
                    serviceConnection = null
                    service = null
                }

                override fun onBindingDied(name: ComponentName?) {
                    serviceConnection = null
                    service = null
                    if (resumed.compareAndSet(false, true)) {
                        cont.resume(null)
                    }
                }

                override fun onNullBinding(name: ComponentName?) {
                    serviceConnection = null
                    service = null
                    if (resumed.compareAndSet(false, true)) {
                        cont.resume(null)
                    }
                }
            }
            val bound = try {
                context.bindService(serviceIntent, newConnection, Context.BIND_AUTO_CREATE)
            } catch (_: Exception) {
                false
            }
            if (!bound) {
                try {
                    context.unbindService(newConnection)
                } catch (_: Exception) {
                }
                if (resumed.compareAndSet(false, true)) {
                    cont.resume(null)
                }
            }
        }
    }

    private fun IRecognitionService.safePing(): Boolean {
        return try {
            ping()
        } catch (e: RemoteException) {
            false
        }
    }

}