package com.kieronquinn.app.ambientmusicmod.repositories

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import com.kieronquinn.app.ambientmusicmod.BuildConfig
import com.kieronquinn.app.ambientmusicmod.IShellProxy
import com.kieronquinn.app.ambientmusicmod.repositories.ShizukuServiceRepository.ShizukuServiceResponse
import com.kieronquinn.app.ambientmusicmod.repositories.ShizukuServiceRepository.ShizukuServiceResponse.FailureReason
import com.kieronquinn.app.ambientmusicmod.service.ShizukuService
import com.kieronquinn.app.ambientmusicmod.utils.extensions.suspendCancellableCoroutineWithTimeout
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

interface ShizukuServiceRepository {

    sealed class ShizukuServiceResponse<T> {
        data class Success<T>(val result: T): ShizukuServiceResponse<T>()
        data class Failed<T>(val reason: FailureReason): ShizukuServiceResponse<T>()

        enum class FailureReason {
            /**
             *  Shizuku is not bound, likely the user has not started it since rebooting
             */
            NO_BINDER,

            /**
             *  Permission to access Shizuku has not been granted
             */
            PERMISSION_DENIED,

            /**
             *  The service is not immediately available (only used in [runWithServiceIfAvailable])
             */
            NOT_AVAILABLE
        }

        /**
         *  Unwraps a result into either its value or null if it failed
         */
        fun unwrap(): T? {
            return (this as? Success)?.result
        }
    }

    val isReady: Flow<Boolean>
    suspend fun assertReady(): Boolean
    suspend fun <T> runWithService(block: (IShellProxy) -> T): ShizukuServiceResponse<T>
    fun <T> runWithServiceIfAvailable(block: (IShellProxy) -> T): ShizukuServiceResponse<T>
    fun disconnect()

}

class ShizukuServiceRepositoryImpl(
    private val settingsRepository: SettingsRepository,
    context: Context
): ShizukuServiceRepository {

    companion object {
        private const val TAG = "ShizukuServiceRepo"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
        private const val SHIZUKU_TIMEOUT = 4_000L
        private const val SHIZUKU_PERMISSION_TIMEOUT = 15_000L
        private const val SHIZUKU_BIND_TIMEOUT = 10_000L
        private val RETRY_DELAYS_MS = longArrayOf(1_500L, 3_000L, 6_000L)
    }

    private val shizukuComponent by lazy {
        ComponentName(context, ShizukuService::class.java)
    }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(shizukuComponent).apply {
            daemon(false)
            debuggable(BuildConfig.DEBUG)
            version(BuildConfig.VERSION_CODE)
            processNameSuffix("shizuku")
        }
    }

    @Volatile private var serviceConnection: ServiceConnection? = null
    @Volatile private var service: IShellProxy? = null
    @Volatile private var retryJob: Job? = null
    private val onCreateCalledForConnection = AtomicBoolean(false)
    private val connectionVersion = AtomicLong(0L)
    private val retryAttempt = AtomicInteger(0)
    private val serviceLock = Mutex()
    private val runLock = Mutex()
    private val scope = MainScope()

    private val onConnectionChange = MutableStateFlow(0L)

    private fun notifyConnectionChanged() {
        onConnectionChange.value = connectionVersion.incrementAndGet()
    }

    private fun cancelRetry() {
        retryJob?.cancel()
        retryJob = null
        retryAttempt.set(0)
    }

    private fun scheduleRetryIfBinderAlive() {
        if (!safePingBinder()) return
        val hasPermission = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            return
        }
        if (!hasPermission) return
        val attempt = retryAttempt.getAndIncrement()
        if (attempt >= RETRY_DELAYS_MS.size) return
        val delayMs = RETRY_DELAYS_MS[attempt]
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMs)
            if (service == null && safePingBinder()) {
                Log.i(TAG, "Retrying Shizuku connection (attempt ${attempt + 1}/${RETRY_DELAYS_MS.size})")
                notifyConnectionChanged()
            }
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        service = null
        serviceConnection = null
        onCreateCalledForConnection.set(false)
        cancelRetry()
        notifyConnectionChanged()
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        cancelRetry()
        notifyConnectionChanged()
    }

    init {
        try {
            Shizuku.addBinderDeadListener(binderDeadListener)
        } catch (_: Throwable) {
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        } catch (_: Throwable) {
        }
    }

    override val isReady: Flow<Boolean> = onConnectionChange.map {
        assertReadyInternal(allowPermissionPrompt = false)
    }.onEach { ready ->
        if (ready) {
            cancelRetry()
        } else {
            scheduleRetryIfBinderAlive()
        }
    }.distinctUntilChanged().onEach { ready ->
        if (ready && onCreateCalledForConnection.compareAndSet(false, true)) {
            callServiceOnCreate()
        }
    }.shareIn(scope, SharingStarted.Lazily, replay = 1)

    override suspend fun assertReady(): Boolean {
        val result = runWithServiceInternal(allowPermissionPrompt = true) {
            it.ping()
        }
        return result is ShizukuServiceResponse.Success
    }

    private suspend fun assertReadyInternal(allowPermissionPrompt: Boolean): Boolean {
        val result = runWithServiceInternal(allowPermissionPrompt = allowPermissionPrompt) {
            it.ping()
        }
        return result is ShizukuServiceResponse.Success
    }

    override suspend fun <T> runWithService(
        block: (IShellProxy) -> T
    ): ShizukuServiceResponse<T> = runWithServiceInternal(allowPermissionPrompt = true, block = block)

    private suspend fun <T> runWithServiceInternal(
        allowPermissionPrompt: Boolean,
        block: (IShellProxy) -> T
    ): ShizukuServiceResponse<T> = runLock.withLock {
        service?.let { existing ->
            if (!existing.safePing()) {
                service = null
                serviceConnection = null
                onCreateCalledForConnection.set(false)
                return@let
            }
            return@withLock invokeSafe(existing, block)
        }
        if (awaitShizuku() != true) {
            return@withLock ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
        }
        when (checkOrRequestPermission(allowPermissionPrompt)) {
            PermissionOutcome.GRANTED -> {}
            PermissionOutcome.DENIED -> {
                return@withLock ShizukuServiceResponse.Failed(FailureReason.PERMISSION_DENIED)
            }
            PermissionOutcome.NOT_ATTACHED -> {
                return@withLock ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
            }
        }
        val bound = getService() ?: return@withLock ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
        return@withLock invokeSafe(bound, block)
    }

    private fun <T> invokeSafe(
        proxy: IShellProxy,
        block: (IShellProxy) -> T
    ): ShizukuServiceResponse<T> {
        return try {
            ShizukuServiceResponse.Success(block(proxy))
        } catch (e: RemoteException) {
            service = null
            serviceConnection = null
            onCreateCalledForConnection.set(false)
            ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
        } catch (e: IllegalStateException) {
            service = null
            serviceConnection = null
            onCreateCalledForConnection.set(false)
            ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
        }
    }

    override fun <T> runWithServiceIfAvailable(
        block: (IShellProxy) -> T
    ): ShizukuServiceResponse<T> {
        val current = service ?: return ShizukuServiceResponse.Failed(FailureReason.NOT_AVAILABLE)
        if (!current.safePing()) {
            service = null
            serviceConnection = null
            onCreateCalledForConnection.set(false)
            return ShizukuServiceResponse.Failed(FailureReason.NOT_AVAILABLE)
        }
        return invokeSafe(current, block)
    }

    override fun disconnect() {
        val conn = serviceConnection
        serviceConnection = null
        service = null
        onCreateCalledForConnection.set(false)
        if (conn != null) {
            try {
                if (safePingBinder()) {
                    Shizuku.unbindUserService(userServiceArgs, conn, true)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun safePingBinder(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun awaitShizuku() = suspendCancellableCoroutineWithTimeout<Boolean>(SHIZUKU_TIMEOUT) { cont ->
        val resumed = AtomicBoolean(false)
        if (safePingBinder()) {
            if (resumed.compareAndSet(false, true)) {
                cont.resume(true)
            }
            return@suspendCancellableCoroutineWithTimeout
        }
        val listener = object : Shizuku.OnBinderReceivedListener {
            override fun onBinderReceived() {
                try {
                    Shizuku.removeBinderReceivedListener(this)
                } catch (_: Throwable) {
                }
                if (resumed.compareAndSet(false, true)) {
                    cont.resume(true)
                }
            }
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(listener)
        } catch (_: Throwable) {
            if (resumed.compareAndSet(false, true)) {
                cont.resume(false)
            }
            return@suspendCancellableCoroutineWithTimeout
        }
        cont.invokeOnCancellation {
            try {
                Shizuku.removeBinderReceivedListener(listener)
            } catch (_: Throwable) {
            }
        }
    }

    private enum class PermissionOutcome {
        GRANTED, DENIED, NOT_ATTACHED
    }

    private suspend fun checkOrRequestPermission(allowPrompt: Boolean): PermissionOutcome {
        val checkResult = try {
            if (!safePingBinder()) return PermissionOutcome.NOT_ATTACHED
            Shizuku.checkSelfPermission()
        } catch (e: Throwable) {
            Log.w(TAG, "Shizuku checkSelfPermission failed (client may not be attached yet)", e)
            return PermissionOutcome.NOT_ATTACHED
        }
        if (checkResult == PackageManager.PERMISSION_GRANTED) {
            return PermissionOutcome.GRANTED
        }
        if (!allowPrompt) {
            return PermissionOutcome.DENIED
        }
        return suspendCancellableCoroutineWithTimeout<PermissionOutcome>(SHIZUKU_PERMISSION_TIMEOUT) { cont ->
            val resumed = AtomicBoolean(false)
            val listener = object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    if (requestCode != SHIZUKU_PERMISSION_REQUEST_CODE) return
                    try {
                        Shizuku.removeRequestPermissionResultListener(this)
                    } catch (_: Throwable) {
                    }
                    if (resumed.compareAndSet(false, true)) {
                        cont.resume(
                            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                                PermissionOutcome.GRANTED
                            } else {
                                PermissionOutcome.DENIED
                            }
                        )
                    }
                }
            }
            try {
                Shizuku.addRequestPermissionResultListener(listener)
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            } catch (e: Throwable) {
                Log.w(TAG, "Shizuku requestPermission failed", e)
                try {
                    Shizuku.removeRequestPermissionResultListener(listener)
                } catch (_: Throwable) {
                }
                if (resumed.compareAndSet(false, true)) {
                    cont.resume(PermissionOutcome.NOT_ATTACHED)
                }
                return@suspendCancellableCoroutineWithTimeout
            }
            cont.invokeOnCancellation {
                try {
                    Shizuku.removeRequestPermissionResultListener(listener)
                } catch (_: Throwable) {
                }
            }
        } ?: PermissionOutcome.DENIED
    }

    private suspend fun getService(): IShellProxy? = serviceLock.withLock {
        service?.let {
            if (it.safePing()) return@withLock it
            service = null
            serviceConnection = null
        }
        suspendCancellableCoroutineWithTimeout<IShellProxy?>(SHIZUKU_BIND_TIMEOUT) { cont ->
            val resumed = AtomicBoolean(false)
            val newConnection = object : ServiceConnection {
                override fun onServiceConnected(component: ComponentName, binder: IBinder) {
                    serviceConnection = this
                    val boundService = IShellProxy.Stub.asInterface(binder)
                    this@ShizukuServiceRepositoryImpl.service = boundService
                    onCreateCalledForConnection.set(false)
                    cancelRetry()
                    if (resumed.compareAndSet(false, true)) {
                        cont.resume(boundService)
                    } else {
                        // Bound after SHIZUKU_BIND_TIMEOUT; trigger re-check so isReady flips true.
                        notifyConnectionChanged()
                    }
                }

                override fun onServiceDisconnected(component: ComponentName) {
                    if (serviceConnection != null && serviceConnection !== this) return
                    serviceConnection = null
                    service = null
                    onCreateCalledForConnection.set(false)
                    notifyConnectionChanged()
                }

                override fun onBindingDied(name: ComponentName?) {
                    if (serviceConnection != null && serviceConnection !== this) return
                    serviceConnection = null
                    service = null
                    onCreateCalledForConnection.set(false)
                    if (resumed.compareAndSet(false, true)) {
                        cont.resume(null)
                    }
                    notifyConnectionChanged()
                }

                override fun onNullBinding(name: ComponentName?) {
                    if (serviceConnection != null && serviceConnection !== this) return
                    serviceConnection = null
                    service = null
                    onCreateCalledForConnection.set(false)
                    if (resumed.compareAndSet(false, true)) {
                        cont.resume(null)
                    }
                }
            }
            try {
                Shizuku.bindUserService(userServiceArgs, newConnection)
            } catch (e: Throwable) {
                Log.w(TAG, "Shizuku bindUserService failed", e)
                if (resumed.compareAndSet(false, true)) {
                    cont.resume(null)
                }
            }
        }
    }

    private fun IShellProxy.safePing(): Boolean {
        return try {
            ping()
        } catch (e: RemoteException) {
            false
        } catch (e: IllegalStateException) {
            false
        }
    }

    private suspend fun callServiceOnCreate() {
        //Notifications + Accessibility only became an issue on 13+
        val shouldSetPermissions = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val config = if (shouldSetPermissions) {
            ShizukuService.createConfigBundle(
                !settingsRepository.hasSetNotificationPermission.get(),
                !settingsRepository.hasSetAccessibilityPermission.get()
            )
        } else Bundle.EMPTY
        val result = runWithServiceInternal(allowPermissionPrompt = false) {
            it.onCreate(config)
        }
        if (result is ShizukuServiceResponse.Success && shouldSetPermissions) {
            settingsRepository.hasSetAccessibilityPermission.set(true)
            settingsRepository.hasSetNotificationPermission.set(true)
        }
    }

}