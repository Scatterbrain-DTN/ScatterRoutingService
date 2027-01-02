package net.ballmerlabs.uscatterbrain

import android.net.Uri
import io.reactivex.Completable
import io.reactivex.Single
import net.ballmerlabs.scatterbrainsdk.ConnectedDevice
import net.ballmerlabs.scatterbrainsdk.Identity
import net.ballmerlabs.scatterbrainsdk.MeshtasticConnectionConfig
import net.ballmerlabs.scatterbrainsdk.ScatterMessage
import net.ballmerlabs.uscatterbrain.db.ScatterbrainDatastore
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.Advertiser
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.LeState
import net.ballmerlabs.uscatterbrain.scheduler.ScatterbrainScheduler
import java.util.UUID

/**
 * Dagger2 interface for RoutingServiceBackend
 */
interface RoutingServiceBackend {
    object Applications {
        const val APPLICATION_FILESHARING = "fileshare"
    }
    val datastore: ScatterbrainDatastore
    val scheduler: ScatterbrainScheduler
    val prefs: RouterPreferences
    val leState: LeState
    val advertiser: Advertiser

    companion object {
        const val DEFAULT_TRANSACTIONTIMEOUT: Long = 120
    }

    /**
     * Apps sharing a uid can't be told apart, so access to an identity is granted if any of
     * [callingPackages] (every package with the caller's uid) is authorized for it.
     * [callingPackageName] is only used to record who sent the message.
     */
    fun sendAndSignMessage(message: ScatterMessage, identity: UUID, callingPackageName: String, callingPackages: List<String>): Completable
    fun sendAndSignMessages(messages: List<ScatterMessage>, identity: UUID, callingPackageName: String, callingPackages: List<String>): Completable
    fun generateIdentity(name: String, callingPackageName: String, desktop: Boolean): Single<Identity>
    fun authorizeApp(fingerprint: UUID, packageName: String, desktop: Boolean): Completable
    fun deauthorizeApp(fingerprint: UUID, packageName: String): Completable
    fun removeIdentity(name: UUID, callingPackageName: String): Completable
    fun sendMessage(message: ScatterMessage, callingPackageName: String): Completable
    fun sendMessages(messages: List<ScatterMessage>, callingPackageName: String): Completable
    fun signDataDetached(data: ByteArray, identity: UUID, callingPackages: List<String>): Single<ByteArray>
    fun verifyData(data: ByteArray, sig: ByteArray, identity: UUID): Single<Boolean>
    fun getIdentity(fingerprint: UUID): Single<Identity>
    fun refreshPeers(): Completable
    fun dumpDatastore(uri: Uri): Completable
    fun deleteDesktopApp(pubkey: ByteArray): Completable
    fun connectMeshtastic(config: MeshtasticConnectionConfig): Single<Boolean>
    fun syncMeshtastic(): Completable
    fun getConnectedDevices(): Single<List<ConnectedDevice>>
    fun disconnectMeshtastic(): Completable
}