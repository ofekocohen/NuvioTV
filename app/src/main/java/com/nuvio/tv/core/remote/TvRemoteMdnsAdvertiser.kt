package com.nuvio.tv.core.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TvRemoteMdnsAdvertiser"
private const val UNREGISTER_TIMEOUT_MS = 1_500L

@Singleton
class TvRemoteMdnsAdvertiser @Inject constructor(
    @param:ApplicationContext private val context: Context
) : TvRemoteAdvertiser {
    private val mutex = Mutex()
    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var activeListener: NsdManager.RegistrationListener? = null
    private var activeUnregisteredDeferred: CompletableDeferred<Unit>? = null
    private var currentAdvertisement: TvRemoteAdvertisement? = null

    override suspend fun advertise(advertisement: TvRemoteAdvertisement) {
        mutex.withLock {
            if (currentAdvertisement == advertisement && activeListener != null) {
                return
            }
            unregisterLocked()
            val manager = nsdManager ?: run {
                Log.w(TAG, "NsdManager unavailable on this device")
                return
            }
            if (advertisement.port <= 0) {
                Log.w(TAG, "Refusing to advertise invalid port ${advertisement.port}")
                return
            }

            acquireMulticastLockLocked()

            val serviceInfo = NsdServiceInfo().apply {
                serviceName = TvRemoteProtocol.buildServiceName(advertisement.deviceId)
                serviceType = TvRemoteProtocol.MDNS_SERVICE_TYPE
                port = advertisement.port
                setAttribute(TvRemoteProtocol.TXT_VERSION, TvRemoteProtocol.PROTOCOL_VERSION.toString())
                setAttribute(
                    TvRemoteProtocol.TXT_DEVICE_ID,
                    TvRemoteProtocol.sanitizeTxtValue(advertisement.deviceId, 64)
                )
                setAttribute(
                    TvRemoteProtocol.TXT_DEVICE_NAME,
                    TvRemoteProtocol.sanitizeTxtValue(advertisement.deviceName, 40)
                )
                if (advertisement.accountHash.isNotBlank()) {
                    setAttribute(
                        TvRemoteProtocol.TXT_USER_HASH,
                        TvRemoteProtocol.sanitizeTxtValue(advertisement.accountHash, 32)
                    )
                }
                setAttribute(TvRemoteProtocol.TXT_PROFILE_ID, advertisement.profileId.toString())
                setAttribute(
                    TvRemoteProtocol.TXT_PROFILE_NAME,
                    TvRemoteProtocol.sanitizeTxtValue(advertisement.profileName, 24)
                )
                setAttribute(
                    TvRemoteProtocol.TXT_APP_VERSION,
                    TvRemoteProtocol.sanitizeTxtValue(advertisement.appVersion, 24)
                )
                setAttribute(
                    TvRemoteProtocol.TXT_LAN_PAIRING,
                    if (advertisement.lanPairingAllowed) "1" else "0"
                )
            }

            val unregisteredDeferred = CompletableDeferred<Unit>()
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    Log.i(
                        TAG,
                        "mDNS registered name=${info.serviceName} type=${info.serviceType} " +
                            "port=${advertisement.port} profile=${advertisement.profileId}"
                    )
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS registration failed errorCode=$errorCode")
                    unregisteredDeferred.complete(Unit)
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) {
                    Log.i(TAG, "mDNS unregistered name=${info.serviceName}")
                    unregisteredDeferred.complete(Unit)
                }

                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS unregistration failed errorCode=$errorCode")
                    unregisteredDeferred.complete(Unit)
                }
            }

            val registered = runCatching {
                manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
                true
            }.getOrElse { error ->
                Log.w(TAG, "registerService threw exception", error)
                false
            }

            if (registered) {
                activeListener = listener
                activeUnregisteredDeferred = unregisteredDeferred
                currentAdvertisement = advertisement
            } else {
                releaseMulticastLockLocked()
            }
        }
    }

    override suspend fun stop() {
        mutex.withLock {
            unregisterLocked()
            releaseMulticastLockLocked()
        }
    }

    private suspend fun unregisterLocked() {
        val listener = activeListener ?: return
        val deferred = activeUnregisteredDeferred
        activeListener = null
        activeUnregisteredDeferred = null
        currentAdvertisement = null

        val manager = nsdManager ?: return
        val requested = runCatching {
            manager.unregisterService(listener)
            true
        }.getOrElse { error ->
            Log.d(TAG, "unregisterService ignored: ${error.message}")
            false
        }
        if (requested && deferred != null) {
            withTimeoutOrNull(UNREGISTER_TIMEOUT_MS) {
                deferred.await()
            }
        }
    }

    private fun acquireMulticastLockLocked() {
        if (multicastLock?.isHeld == true) return
        runCatching {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            val lock = wifiManager.createMulticastLock("NuvioTvRemoteMdns").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }.onFailure { error ->
            Log.d(TAG, "Could not acquire multicast lock: ${error.message}")
        }
    }

    private fun releaseMulticastLockLocked() {
        val lock = multicastLock ?: return
        multicastLock = null
        runCatching {
            if (lock.isHeld) {
                lock.release()
            }
        }
    }
}
