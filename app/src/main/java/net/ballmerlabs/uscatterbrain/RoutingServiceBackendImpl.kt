package net.ballmerlabs.uscatterbrain

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.RemoteException
import com.akaita.java.rxjava2debug.extensions.RxJavaAssemblyException
import com.goterl.lazysodium.interfaces.Sign
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import io.reactivex.BackpressureStrategy
import io.reactivex.Completable
import io.reactivex.Observable
import io.reactivex.Scheduler
import io.reactivex.Single
import io.reactivex.disposables.Disposable
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.subjects.PublishSubject
import kotlinx.coroutines.rx2.rxCompletable
import net.ballmerlabs.scatterbrainsdk.ConnectedDevice
import net.ballmerlabs.scatterbrainsdk.HandshakeResult
import net.ballmerlabs.scatterbrainsdk.Identity
import net.ballmerlabs.scatterbrainsdk.MeshtasticConnectionConfig
import net.ballmerlabs.scatterbrainsdk.ScatterMessage
import net.ballmerlabs.scatterproto.DEFAULT_BLOCKSIZE
import net.ballmerlabs.uscatterbrain.db.ACL
import net.ballmerlabs.uscatterbrain.db.ScatterbrainDatastore
import net.ballmerlabs.uscatterbrain.db.entities.ApiIdentity
import net.ballmerlabs.uscatterbrain.network.LibsodiumInterface
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.Advertiser
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.BroadcastReceiverState
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.LeState
import net.ballmerlabs.uscatterbrain.network.desktop.Broadcaster
import net.ballmerlabs.uscatterbrain.network.meshtastic.MeshtasticConnectionProvider
import net.ballmerlabs.uscatterbrain.network.wifidirect.ServerSocketManager
import net.ballmerlabs.uscatterbrain.scheduler.ScatterbrainScheduler
import net.ballmerlabs.uscatterbrain.util.FirebaseWrapper
import net.ballmerlabs.uscatterbrain.util.scatterLog
import org.meshtastic.sdk.ConnectionState
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Parent class for the entire scatterbrain backend. This is what is
 * created by dagger2 builder in ScatterRoutingService
 */
@Singleton
class RoutingServiceBackendImpl @Inject constructor(
    override val datastore: ScatterbrainDatastore,
    override val scheduler: ScatterbrainScheduler,
    override val prefs: RouterPreferences,
    override val leState: LeState,
    override val advertiser: Advertiser,
    val datastoreFile: File,
    val context: Context,
    val serverSocketManager: ServerSocketManager,
    val firebaseWrapper: FirebaseWrapper,
    private val broadcaster: Broadcaster,
    private val broadcastReceiverState: BroadcastReceiverState,
    private val meshtasticBinderProvider: MeshtasticConnectionProvider,
    @Named(RoutingServiceComponent.NamedSchedulers.DATABASE) val ioScheduler: Scheduler,
    @Named(RoutingServiceComponent.NamedSchedulers.TIMEOUT) val timeoutScheduler: Scheduler,
) : RoutingServiceBackend {
    private val LOG by scatterLog()
    private val protocolDisposableSet =
        Collections.newSetFromMap(ConcurrentHashMap<Disposable, Boolean>())
    private val advertiseRequests = PublishSubject.create<Unit>().toSerialized()

    init {
        LOG.e("initializing backend")
        RxJavaPlugins.setErrorHandler { e ->
            LOG.e("received an unhandled exception: $e")
            try {
                e.printStackTrace()
                firebaseWrapper.recordException(e)
                broadcastReceiverState.killall()
                if (e is RxJavaAssemblyException) {
                    LOG.e(e.stacktrace())
                }
            } catch (exc: Exception) {
                LOG.cry("triple fault $exc")
            }
        }

        // One update at a time. Requests arriving mid-update are coalesced but never lost, so
        // the last update always reads the merkle root after the last request.
        val d = advertiseRequests.toFlowable(BackpressureStrategy.LATEST)
            .concatMapCompletable({
                Completable.defer { advertiser.setAdvertisingLuid() }
                    .doOnError { err -> LOG.w("failed to update advertising data: $err") }
                    .onErrorComplete()
            }, 1)
            .subscribe(
                { LOG.v("advertising updates completed") },
                { err -> LOG.e("advertising updates stopped: $err") }
            )
        protocolDisposableSet.add(d)
        //  RxBleLog.setLogLevel(RxBleLog.DEBUG)
        //RxDogTag.install()
        //RxJava2Debug.enableRxJava2AssemblyTracking(arrayOf("net.ballmerlabs.uscatterbrain"))
    }


    override fun dumpDatastore(uri: Uri): Completable {
        return Completable.fromAction {
            val f = datastoreFile.inputStream()
            val out = context.contentResolver.openOutputStream(uri)
            if (out != null) {
                f.copyTo(out)
                out.close()
            }
        }.subscribeOn(ioScheduler)
    }

    /**
     * verify the signature of the calling package to determine if it can
     * access the current api call.
     *'
     * TODO: on devices lower than api28 we do NOT support multiple signatures
     * This is a workaround for
     * https://android.googlesource.com/platform/tools/base/+/master/lint/libs/lint-checks/src/main/java/com/android/tools/lint/checks/GetSignaturesDetector.java#62
     *
     */
    @SuppressLint("PackageManagerGetSignatures")
    @Throws(RemoteException::class)
    private fun verifyCallingSig(acl: ACL, callingPackages: List<String>): Completable {
        return Completable.fromAction {
            try {
                if (acl.packageName !in callingPackages) {
                    throw RemoteException("invalid packagename, access denied")
                }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    val info = context.packageManager.getPackageInfo(
                        acl.packageName,
                        PackageManager.GET_SIGNING_CERTIFICATES
                    )
                    var failed = true
                    for (signature in info.signingInfo!!.signingCertificateHistory) {
                        val sigtoverify = signature.toCharsString()
                        if (sigtoverify == acl.appsig) {
                            failed = false
                        }
                    }
                    if (failed) {
                        throw RemoteException("invalid signature, access denied")
                    }
                } else {
                    val info = context.packageManager.getPackageInfo(
                        acl.packageName,
                        PackageManager.GET_SIGNATURES
                    )
                    for (sig in info.signatures!!) {
                        if (sig.toCharsString() != acl.appsig) {
                            throw RemoteException("invalid signature, access denied")
                        }
                    }

                }

            } catch (e: PackageManager.NameNotFoundException) {
                throw RemoteException("invalid package name")
            }
        }
    }

    override fun verifyData(data: ByteArray, sig: ByteArray, identity: UUID): Single<Boolean> {
        return datastore.getIdentityKey(identity)
            .map { keypair ->
                val status = LibsodiumInterface.sodium.crypto_sign_verify_detached(
                    sig,
                    data,
                    data.size.toLong(),
                    keypair.publickey
                )
                status == 0
            }
    }

    override fun deleteDesktopApp(pubkey: ByteArray): Completable {
        return datastore.deleteDesktopApp(pubkey)
            .doOnComplete { broadcaster.broadcastState(clientApps = true) }
    }

    override fun signDataDetached(
        data: ByteArray,
        identity: UUID,
        callingPackages: List<String>,
    ): Single<ByteArray> {
        return datastore.getACLs(identity)
            .flatMapObservable { v ->
                if (v.isEmpty()) {
                    Observable.error(SecurityException("no acls"))
                } else {
                    Observable.fromIterable(v)
                }
            }
            .flatMapSingle { acl ->
                verifyCallingSig(acl, callingPackages)
                    .toSingleDefault(true)
                    .onErrorReturnItem(false)
            }
            .any { v -> v }
            .flatMapCompletable { v ->
                if (v) {
                    Completable.complete()
                } else {
                    Completable.error(SecurityException("acl failed"))
                }
            }
            .andThen(
                datastore.getIdentityKey(identity)
                    .map { keypair ->
                        val res = ByteArray(Sign.ED25519_BYTES)
                        val p = PointerByReference(Pointer.NULL).pointer
                        val status = LibsodiumInterface.sodium.crypto_sign_detached(
                            res,
                            p,
                            data,
                            data.size.toLong(),
                            keypair.secretkey
                        )
                        if (status != 0) {
                            throw IllegalStateException("failed to sign: $status")
                        }
                        res
                    })

    }

    override fun connectMeshtastic(config: MeshtasticConnectionConfig): Single<Boolean> {
        meshtasticBinderProvider.connectBinderAsync(config)
        return scheduler.setMeshtasticConfig(config)
            .andThen(meshtasticBinderProvider.awaitConnection())
            .map {
                LOG.v("meshtastic binder CONNECTED!")
                true
            }
    }

    override fun disconnectMeshtastic(): Completable {
        return scheduler.deleteMeshtasticConfig()
            .andThen(meshtasticBinderProvider.disconnect())
    }

    override fun sendAndSignMessage(
        message: ScatterMessage,
        identity: UUID,
        callingPackageName: String,
        callingPackages: List<String>,
    ): Completable {
        return datastore.getACLs(identity)
            .flatMapObservable { v ->
                if (v.isEmpty()) {
                    Observable.error(SecurityException("no acls"))
                } else {
                    Observable.fromIterable(v)
                }
            }
            .flatMapSingle { acl ->
                verifyCallingSig(acl, callingPackages)
                    .toSingleDefault(true)
                    .onErrorReturnItem(false)
            }
            .any { v -> v }
            .flatMapCompletable { v ->
                if (v) {
                    Completable.complete()
                } else {
                    Completable.error(SecurityException("acl failed"))
                }
            }
            .andThen(
                datastore.insertAndHashFileFromApi(
                    message,
                    DEFAULT_BLOCKSIZE,
                    callingPackageName,
                    identity
                )
                    .doOnComplete { asyncRefreshPeers() }
            )
            .doOnComplete { asyncUpdateAdvertising() }

    }

    override fun sendAndSignMessages(
        messages: List<ScatterMessage>,
        identity: UUID,
        callingPackageName: String,
        callingPackages: List<String>,
    ): Completable {
        return datastore.getACLs(identity)
            .flatMapObservable { v ->
                if (v.isEmpty()) {
                    Observable.error(SecurityException("no acls"))
                } else {
                    Observable.fromIterable(v)
                }
            }
            .flatMapSingle { acl ->
                verifyCallingSig(acl, callingPackages)
                    .toSingleDefault(true)
                    .onErrorReturnItem(false)
            }
            .any { v -> v }
            .flatMapCompletable { v ->
                if (v) {
                    Completable.complete()
                } else {
                    Completable.error(SecurityException("acl failed"))
                }
            }
            .andThen(
                Observable.fromIterable(messages)
                    .flatMapCompletable { message ->
                        datastore.insertAndHashFileFromApi(
                            message,
                            DEFAULT_BLOCKSIZE,
                            callingPackageName,
                            identity
                        )
                    }
                    .doOnComplete { asyncRefreshPeers() }
            )
            .doOnComplete { asyncUpdateAdvertising() }
            .doOnError { err ->
                LOG.e("failed sendAndSignMessages: $err")
                err.printStackTrace()
            }
    }

    override fun generateIdentity(
        name: String,
        callingPackageName: String,
        desktop: Boolean,
    ): Single<Identity> {
        return Single.defer {
            val apiidentity = ApiIdentity.newBuilder()
                .setName(name)
                .sign(ApiIdentity.newPrivateKey())
                .build()
            val identity = apiidentity.identity
            datastore.insertApiIdentity(apiidentity)
                .andThen(authorizeApp(identity.fingerprint, callingPackageName, desktop))
                .toSingleDefault(identity)
                .doOnSuccess {
                    scheduler.broadcastTransactionResult(
                        HandshakeResult(
                            1,
                            0,
                            HandshakeResult.TransactionStatus.STATUS_SUCCESS
                        )
                    )
                    asyncRefreshPeers()
                }
        }
    }

    override fun getIdentity(fingerprint: UUID): Single<Identity> {
        return datastore.getApiIdentityByFingerprint(fingerprint)
            .map { id -> id.identity }
    }

    override fun removeIdentity(name: UUID, callingPackageName: String): Completable {
        return datastore.deleteIdentities(name)
            .doOnError { e ->
                LOG.e("failed to remove identity: $e")
                e.printStackTrace()
            }
    }

    override fun sendMessage(message: ScatterMessage, callingPackageName: String): Completable {
        return datastore.insertAndHashFileFromApi(message, DEFAULT_BLOCKSIZE, callingPackageName)
            .doOnComplete { asyncUpdateAdvertising() }
            .doOnComplete { asyncRefreshPeers() }
    }

    override fun sendMessages(
        messages: List<ScatterMessage>,
        callingPackageName: String,
    ): Completable {
        return Observable.fromIterable(messages)
            .flatMapCompletable { m ->
                datastore.insertAndHashFileFromApi(
                    m,
                    DEFAULT_BLOCKSIZE,
                    callingPackageName
                )
            }
            .doOnComplete { asyncUpdateAdvertising() }
    }

    @SuppressLint("PackageManagerGetSignatures")
    private fun getSigs(name: String): Observable<Signature> {
        return Observable.defer {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                val info = context.packageManager.getPackageInfo(
                    name,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                Observable.fromIterable(info.signingInfo!!.signingCertificateHistory.asIterable())
            } else {
                val info =
                    context.packageManager.getPackageInfo(name, PackageManager.GET_SIGNATURES)
                Observable.fromIterable(info.signatures!!.toMutableList())
            }
        }
    }

    override fun deauthorizeApp(fingerprint: UUID, packageName: String): Completable {
        return Observable.just(packageName).flatMap { name -> getSigs(name) }
            .flatMapCompletable { signature ->
                val sig = signature.toCharsString()
                datastore.deleteACLs(fingerprint, packageName, sig)
            }
    }

    override fun authorizeApp(
        fingerprint: UUID,
        packageName: String,
        desktop: Boolean,
    ): Completable {
        return Observable.just(packageName).flatMap { name -> getSigs(name) }
            .flatMapCompletable { signature ->
                val sig = signature.toCharsString()
                LOG.v("authorizeApp got sigs $sig")
                datastore.addACLs(fingerprint, packageName, sig, desktop)
            }

    }

    override fun refreshPeers(): Completable {
        return prefs.getLong(
            context.getString(R.string.pref_transactiontimeout),
            RoutingServiceBackend.DEFAULT_TRANSACTIONTIMEOUT
        ).flatMapCompletable { l ->
            LOG.v("refreshPeers with timeout $l")
            leState.refreshPeers()
                .doOnComplete { LOG.v("leState refreshPeers complete") }
                .andThen(
                    // best effort: a slow or unreachable meshtastic node must not fail a refresh
                    // whose BLE part already succeeded
                    meshtasticBinderProvider.getConnection()
                        .doOnComplete { LOG.v("no meshtastic connection, skipping meshtastic refresh") }
                        .flatMapCompletable { c ->
                            //TODO: maybe not?
                            rxCompletable {
                                c.module().handshake()
                            }
                        }
                        .timeout(15, TimeUnit.SECONDS, timeoutScheduler)
                        .doOnError { e -> LOG.w("meshtastic refresh skipped: $e") }
                        .onErrorComplete()
                )
                .timeout(
                    l,
                    TimeUnit.SECONDS,
                    timeoutScheduler
                )
        }
    }

    override fun syncMeshtastic(): Completable {
        LOG.v("sync start meshtastic")
        return meshtasticBinderProvider.getConnection()
            .flatMapCompletable { c ->
                LOG.v("got connection")
                c.module()
                    .getConnection()
                    .takeUntil { state -> state == ConnectionState.Connected || state == ConnectionState.Disconnected }
                    .flatMapCompletable { state ->
                        LOG.v("sync got meshtastic $state")

                        when (state) {
                            ConnectionState.Connected -> c.module().handshake()
                            else -> Completable.complete()
                        }
                    }
            }.doOnError { err ->
                err.printStackTrace()
                LOG.e("failed syncMeshtastic: $err")
            }
    }

    /**
     * Advertise the current merkle root in the background. Updating waits for bluetooth
     * advertising to be running and times out if it isn't, so callers must not wait on it
     * or fail because of it.
     */
    private fun asyncUpdateAdvertising() {
        advertiseRequests.onNext(Unit)
    }

    private fun asyncRefreshPeers() {
        LOG.v("asyncRefreshPeers")
        val disp = AtomicReference<Disposable>()
        val d = prefs.getLong(
            context.getString(R.string.pref_transactiontimeout),
            RoutingServiceBackend.DEFAULT_TRANSACTIONTIMEOUT
        ).flatMapCompletable { l ->
            refreshPeers()
                .doOnError { e -> LOG.e("refreshPeers error $e") }
                .doOnComplete { LOG.v("refreshPeers complete") }
                .timeout(
                    l,
                    TimeUnit.SECONDS,
                    timeoutScheduler
                )
        }
            .doFinally {
                val d = disp.get()
                if (d != null) {
                    protocolDisposableSet.remove(d)
                }
            }
            .subscribe(
                { LOG.v("async refresh peers successful") },
                { err -> LOG.e("error in async refresh peers: $err") }
            )
        protocolDisposableSet.add(d)
        disp.set(d)
    }

    override fun getConnectedDevices(): Single<List<ConnectedDevice>> {
        return meshtasticBinderProvider.getConnectedDevices()
    }
}