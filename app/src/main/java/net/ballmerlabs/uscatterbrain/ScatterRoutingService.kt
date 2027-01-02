package net.ballmerlabs.uscatterbrain

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelUuid
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.akaita.java.rxjava2debug.extensions.RxJavaAssemblyException
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.jakewharton.rxrelay2.BehaviorRelay
import io.reactivex.Completable
import io.reactivex.Observable
import io.reactivex.Single
import io.reactivex.disposables.Disposable
import io.reactivex.disposables.SerialDisposable
import net.ballmerlabs.scatterbrainsdk.BoolCallback
import net.ballmerlabs.scatterbrainsdk.ByteArrayCallback
import net.ballmerlabs.scatterbrainsdk.ConnectedDeviceCallback
import net.ballmerlabs.scatterbrainsdk.HandshakeCallback
import net.ballmerlabs.scatterbrainsdk.HandshakeResult
import net.ballmerlabs.scatterbrainsdk.Identity
import net.ballmerlabs.scatterbrainsdk.IdentityCallback
import net.ballmerlabs.scatterbrainsdk.MeshtasticConnectionConfig
import net.ballmerlabs.scatterbrainsdk.PermissionCallback
import net.ballmerlabs.scatterbrainsdk.PermissionStatus
import net.ballmerlabs.scatterbrainsdk.SbAppCallback
import net.ballmerlabs.scatterbrainsdk.ScatterMessage
import net.ballmerlabs.scatterbrainsdk.ScatterMessageCallback
import net.ballmerlabs.scatterbrainsdk.ScatterbrainApi
import net.ballmerlabs.scatterbrainsdk.ScatterbrainBinderApi
import net.ballmerlabs.scatterbrainsdk.StringCallback
import net.ballmerlabs.scatterbrainsdk.UnitCallback
import net.ballmerlabs.uscatterbrain.util.initDiskLogging
import net.ballmerlabs.uscatterbrain.util.scatterLog
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Main foreground service class for Scatterbrain.
 */
class ScatterRoutingService : LifecycleService() {
    private val LOG by scatterLog()
    private lateinit var mBackend: RoutingServiceBackend

    data class Callback(
        val packageName: String,
        val disposable: Disposable,
        val deathRecipient: IBinder.DeathRecipient? = null,
        val binder: IBinder? = null,
    )

    private val callbackHandles = ConcurrentHashMap<Int, Callback>()
    private val callbackNum = AtomicReference(0)

    // uids whose package row has already been written this service lifetime
    private val updatedUids: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    // in-flight package row writes by uid, cancelled if that uid's client dies
    private val pendingPackageUpdates = ConcurrentHashMap<Int, Disposable>()

    private inline fun safeCallback(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            LOG.w("client callback failed: ${e.message}")
        }
    }

    /**
     * Links to the callback's death recipient.
     * If the client is already dead, returns null (caller should return early).
     */
    private fun setupDeathRecipient(
        handle: Int,
        callback: IBinder,
    ): Pair<IBinder.DeathRecipient, () -> Unit>? {
        // called on the binder thread, so this is the client's uid
        val uid = Binder.getCallingUid()
        val deathRecipient = IBinder.DeathRecipient {
            LOG.w("client died, disposing handle $handle")
            callbackHandles[handle]?.disposable?.dispose()
            callbackHandles.remove(handle)
            pendingPackageUpdates.remove(uid)?.let { pending ->
                pending.dispose()
                updatedUids.remove(uid) // write was cancelled, retry on the next call
            }
        }
        return try {
            callback.linkToDeath(deathRecipient, 0)
            val cleanup: () -> Unit = {
                try {
                    callback.unlinkToDeath(deathRecipient, 0)
                } catch (e: Exception) {
                    // already dead or unlinked
                }
            }
            Pair(deathRecipient, cleanup)
        } catch (e: DeadObjectException) {
            LOG.w("client already dead for handle $handle")
            null
        } catch (e: Exception) {
            LOG.w("failed to linkToDeath for handle $handle: ${e.message}")
            null
        }
    }

    /**
     * Avoid handle leaks caused by synchronous callbacks by registering before subscribing
     */
    private inline fun track(
        handle: Int,
        packageName: String,
        binder: IBinder,
        deathSetup: Pair<IBinder.DeathRecipient, () -> Unit>,
        subscribe: () -> Disposable,
    ) {
        val sd = SerialDisposable()
        callbackHandles[handle] = Callback(packageName, sd, deathSetup.first, binder)
        try {
            sd.replace(subscribe())
        } catch (e: Exception) {
            // chain construction threw before any doFinally could run
            callbackHandles.remove(handle)
            deathSetup.second()
            throw e
        }
    }

    private val binder: ScatterbrainBinderApi.Stub = object : ScatterbrainBinderApi.Stub() {
        private fun checkPermission(permName: String): Boolean {
            val pm = applicationContext.packageManager
            // read on the binder thread; the getter also ensures the package row exists
            val packageName = callingPackageName
            return PackageManager.PERMISSION_GRANTED == pm.checkPermission(
                permName,
                packageName
            )
        }

        // note: we have to get the package names from the Stub class because
        // the binder is called via a proxy that may run as a different process
        // must be read on the binder thread (Binder.getCallingUid is per-call), before any async hop.
        // The package rows are written at most once per uid per service lifetime, in the background.
        private val callingPackageNames: List<String>
            get() {
                val uid = getCallingUid()

                val pkgs = packageManager?.getPackagesForUid(uid)
                    ?.filter { it.isNotEmpty() }?.sorted() ?: emptyList()
                if (pkgs.isNotEmpty() && updatedUids.add(uid)) {
                    val pending = SerialDisposable()
                    pendingPackageUpdates[uid] = pending
                    pending.replace(
                        Completable.mergeDelayError(pkgs.map { mBackend.datastore.updatePackage(it) })
                            .doFinally { pendingPackageUpdates.remove(uid, pending) }
                            .subscribe({ }, { err ->
                                updatedUids.remove(uid) // retry on the next call
                                LOG.e("failed to update packages $pkgs: $err")
                            })
                    )
                }
                return pkgs
            }

        // One stable name for the caller, for storage only. With a shared uid this may not be the
        // app that actually called, so access checks must use callingPackageNames.
        private val callingPackageName: String
            get() = callingPackageNames.firstOrNull() ?: ""

        // fail if access permission is not granted
        @Throws(SecurityException::class)
        private fun checkAccessPermission() {
            if (checkPermission(ScatterbrainApi.PERMISSION_SUPERUSER)) {
                return
            }
            if (!checkPermission(ScatterbrainApi.PERMISSION_ACCESS)) {
                throw SecurityException()
            }
        }

        // fail if admin permission is not granted
        @Throws(SecurityException::class)
        private fun checkAdminPermission() {
            if (checkPermission(ScatterbrainApi.PERMISSION_SUPERUSER)) {
                return
            }
            if (!checkPermission(ScatterbrainApi.PERMISSION_ADMIN)) {
                throw SecurityException()
            }
        }

        //fail if superuser permission is not granted
        @Throws(SecurityException::class)
        private fun checkSuperuserPermission() {
            if (!checkPermission(ScatterbrainApi.PERMISSION_SUPERUSER)) {
                throw SecurityException()
            }
        }

        /**
         * Get scattermessage by database id.
         * @param id id unique to sqlite table
         * @return message matching id
         * @throws SecurityException if message not found
         */
        @Throws(SecurityException::class)
        override fun getById(id: Long): ScatterMessage {
            checkAccessPermission()
            return mBackend.datastore.getApiMessages(id)
        }


        /**
         * get all messages belonging to an application
         * @param application identifier
         * @return list of messages, may be zero
         */
        @Throws(SecurityException::class)
        override fun getByApplication(application: String): List<ScatterMessage> {
            checkAccessPermission()
            return mBackend.datastore.getApiMessages(application).blockingGet()
        }

        /**
         * get all identities stored in datastore. NOTE: this may be expensive to call
         * use with caution
         *
         * @return list of identities
         */
        @Throws(SecurityException::class)
        override fun getIdentities(): List<Identity> {
            checkAccessPermission()
            val ids = mBackend.datastore.allIdentities
            return ids
        }

        /**
         * get identity matching a specific fingerprint
         * @param fingerprint
         * @return identity
         */
        @Throws(SecurityException::class)
        override fun getIdentityByFingerprint(fingerprint: ParcelUuid): Identity {
            checkAccessPermission()
            return mBackend.datastore.getApiIdentityByFingerprint(fingerprint.uuid)
                .blockingGet().identity
        }

        /**
         * enqueues a message onto the datastore.
         * @param message
         */
        @Throws(SecurityException::class)
        override fun sendMessage(message: ScatterMessage) {
            checkAccessPermission()
            mBackend.sendMessage(message, callingPackageName).blockingAwait()
        }

        /**
         * enqueues a list of messages onto the datastore
         * @param messages list of messages
         */
        @Throws(SecurityException::class)
        override fun sendMessages(messages: List<ScatterMessage>) {
            checkAccessPermission()
            mBackend.sendMessages(messages, callingPackageName).blockingAwait()
        }

        /**
         * signs arbitrary data with a scatterbrain identity.
         * @param data data to sign
         * @param identity fingerprint of identiy to sign with
         * @throws SecurityException if application is not authorized to use identity or if
         * identity does not exist
         */
        override fun signDataDetached(data: ByteArray, identity: ParcelUuid): ByteArray {
            checkAccessPermission()
            return mBackend.signDataDetached(data, identity.uuid, callingPackageNames).blockingGet()
        }

        /**
         * sends a message and signs with specified identity fingerprint
         * @param message scattermessage to send
         * @param identity fingerprint of identity to sign with
         * @throws SecurityException if application is not authorized to use identity or if identity
         * does not exist
         */
        @RequiresApi(api = Build.VERSION_CODES.P)
        @Throws(SecurityException::class)
        override fun sendAndSignMessage(message: ScatterMessage, identity: ParcelUuid) {
            checkAccessPermission()
            mBackend.sendAndSignMessage(message, identity.uuid, callingPackageName, callingPackageNames).blockingAwait()
        }

        /**
         * starts active discovery with one or more transport layers
         */
        @Throws(SecurityException::class)
        override fun startDiscovery() {
            checkAdminPermission()
            mBackend.scheduler.start()
        }

        /**
         * stops active discovery with all transport layers
         */
        @Throws(SecurityException::class)
        override fun stopDiscovery() {
            checkAdminPermission()
            mBackend.scheduler.stop()
        }

        /**
         * starts passive listening for connections on all transports
         */
        @Throws(SecurityException::class)
        override fun startPassive() {
            checkAdminPermission()
            mBackend.scheduler.start()
        }

        /**
         * stops passive listening for connections on all transports
         */
        @Throws(SecurityException::class)
        override fun stopPassive() {
            checkAdminPermission()
            mBackend.scheduler.stop()
        }

        /**
         * generates and stores a new identity
         * @param name name for this identity
         * @return identity object generated
         */
        @Throws(SecurityException::class)
        override fun generateIdentity(name: String, callback: IdentityCallback) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.generateIdentity(name, callingPackageName, false)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally { safeCallback { callback.onComplete() } }
                    .subscribe(
                        { res -> safeCallback { callback.onIdentity(res) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }


        @Throws(SecurityException::class)
        override fun getIdentity(fingerprint: ParcelUuid, callback: IdentityCallback) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return

            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.getIdentity(fingerprint.uuid)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally { safeCallback { callback.onComplete() } }
                    .subscribe(
                        { res -> safeCallback { callback.onIdentity(res) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * removes an identity by fingerprint.
         * @param identity fingerprint of identity to remove
         * @return true if identity removed, false otherwise
         */
        @Throws(SecurityException::class)
        override fun removeIdentity(identity: ParcelUuid, callback: BoolCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.removeIdentity(identity.uuid, callingPackageName)
                    .toSingleDefault(true)
                    .onErrorReturnItem(false)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { res -> safeCallback { callback.onResult(res) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * authorizes an app by package name to use a specific identity
         * @param identity fingerprint of identity to authorize
         * @param packagename package name of app
         * @throws SecurityException if package name not found or if permission denied
         */
        @RequiresApi(api = Build.VERSION_CODES.P)
        @Throws(SecurityException::class)
        override fun authorizeApp(
            identity: ParcelUuid,
            packagename: String,
            callback: UnitCallback,
        ) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.authorizeApp(identity.uuid, packagename, false)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }


        override fun rebuildMerkle(callback: UnitCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.rebuildMerkle()
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }


        override fun disconnectMeshtastic(callback: UnitCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.disconnectMeshtastic()
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        override fun respondPairing(
            fingerprint: ByteArray,
            authorized: Boolean,
            callback: UnitCallback,
        ) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.scheduler.authorizeDesktop(fingerprint, authorized)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        override fun purge(startDate: Long, endDate: Long, callback: UnitCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return

            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.purge(Date(startDate), Date(endDate))
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        {
                            mBackend.scheduler.broadcastTransactionResult(
                                HandshakeResult(
                                    0,
                                    0,
                                    HandshakeResult.TransactionStatus.STATUS_SUCCESS
                                )
                            )
                            safeCallback { callback.onComplete() }
                        },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }

        }


        override fun purgeIdentities(purge: Boolean, callback: UnitCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return

            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.purgeIdentities(purge)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        {
                            mBackend.scheduler.broadcastTransactionResult(
                                HandshakeResult(
                                    1,
                                    0,
                                    HandshakeResult.TransactionStatus.STATUS_SUCCESS
                                )
                            )
                            safeCallback { callback.onComplete() }
                        },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        override fun purgeIdentity(identity: ParcelUuid, purge: Boolean, callback: UnitCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return

            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.purgeIdentities(identity.uuid, purge)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        {
                            mBackend.scheduler.broadcastTransactionResult(
                                HandshakeResult(
                                    1,
                                    0,
                                    HandshakeResult.TransactionStatus.STATUS_SUCCESS
                                )
                            )
                            safeCallback { callback.onComplete() }
                        },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        override fun onAppCallback(callback: SbAppCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.getDesktopApps()
                    .map { v ->
                        //LOG.v("got desktop app ${v.name} ${v.remoteFingerprint.b64()}")
                        safeCallback { callback.onDesktopApp(v) }
                    }.ignoreElements()
                    .andThen(mBackend.datastore.getApps())
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doOnComplete {
                        // LOG.v("desktop get complete")
                        safeCallback { callback.onApp(null) }
                    }
                    .subscribe(
                        { v ->
                            safeCallback { callback.onApp(v) }
                        },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        override fun removeApp(id: String, callback: UnitCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.deleteApp(id)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        override fun removeDesktopApp(pubkey: ByteArray, callback: UnitCallback) {
            checkSuperuserPermission()
            LOG.v("removeDesktopApp ${pubkey.size}")
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.deleteDesktopApp(pubkey)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err ->
                            if (err is RxJavaAssemblyException) {
                                err.fillInStackTrace()
                                LOG.e(err.stacktrace())
                            }
                            safeCallback { callback.onError(err.message ?: "") }
                        }
                    )
            }
        }

        override fun confirmIdentityImport(
            handle: ParcelUuid,
            identity: ParcelUuid,
            authorized: Boolean,
            callback: UnitCallback,
        ) {
            checkSuperuserPermission()
            val h = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(h, binderCallback)
                ?: return
            track(h, callingPackageName, binderCallback, deathSetup) {
                mBackend.scheduler.confirmIdentityImport(handle.uuid, identity.uuid)
                    .doOnDispose {
                        callbackHandles.remove(h)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(h)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * deauthorizes an app by package name to use a specific identity
         * @param identity fingerprint of identity to deauthorize
         * @param packagename package name of app
         * @throws SecurityException if package name not found or if permission denied
         */
        @RequiresApi(api = Build.VERSION_CODES.P)
        @Throws(SecurityException::class)
        override fun deauthorizeApp(identity: ParcelUuid, packagename: String) {
            checkSuperuserPermission()
            mBackend.deauthorizeApp(identity.uuid, packagename).blockingAwait()
        }

        /**
         * returns a list of packages by package name that are authorized to use an identity
         * @param identity identity by fingerprint
         * @return list of package names if any
         */
        override fun getAppPermissions(identity: ParcelUuid, callback: StringCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.getACLs(identity.uuid)
                    .flatMapObservable { acl -> Observable.fromIterable(acl) }
                    .map { acl -> acl.packageName }
                    .reduce(ArrayList<String>()) { list, acl ->
                        list.add(acl)
                        return@reduce list
                    }
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { s -> safeCallback { callback.onString(s) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        override fun stopDesktopApi(callback: UnitCallback) {
            checkSuperuserPermission()
            mBackend.scheduler.stopDesktopServer()
            safeCallback { callback.onComplete() }
        }

        override fun startDesktopApi(name: String, callback: UnitCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.scheduler.startDesktopServer(name)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * gets a list of package names that the Scatterbrain service has interacted
         * with recently
         * @return MutableList of package names
         */
        override fun getKnownPackages(): MutableList<String> {
            checkSuperuserPermission()
            return mBackend.datastore.getPackages().blockingGet().toMutableList()
        }

        /**
         * returns true if active discovery is running
         * @return is discovering
         */
        @Throws(SecurityException::class)
        override fun isDiscovering(): Boolean {
            checkAccessPermission()
            return mBackend.scheduler.isDiscovering
        }

        /**
         * returns true if passive listening
         * @return is passive
         */
        @Throws(SecurityException::class)
        override fun isPassive(): Boolean {
            checkAccessPermission()
            return mBackend.scheduler.isPassive
        }

        /**
         * clears the entire datastore. This is a horrible idea and nothing should
         * ever call this.
         */
        override fun clearDatastore() {
            checkSuperuserPermission()
            mBackend.datastore.clear()
        }

        /**
         * Immediately fires callback, used to verify the router is running
         * @param callback callback that immediately calls onComplete()
         */
        override fun ping(callback: UnitCallback) {
            safeCallback { callback.onComplete() }
        }

        /**
         * returns a list of all stored messages for a given application between two dates.
         * @param application application identifier
         * @param startDate start date
         * @param endDate end data
         * @return list of message objects
         */
        override fun getByApplicationDate(
            application: String,
            startDate: Long,
            endDate: Long,
        ): MutableList<ScatterMessage> {
            checkAccessPermission()
            return mBackend.datastore.getApiMessagesReceiveDate(
                application,
                Date(startDate),
                Date(endDate)
            ).blockingGet()
        }

        /**
         * returns a list of all stored message objects for a given application
         * @param application application identifier
         * @param callback binder callback returning list of message objects for application
         */
        override fun getByApplicationAsync(
            application: String,
            limit: Int,
            callback: ScatterMessageCallback,
        ) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.getApiMessages(application, limit = limit)
                    .flatMapObservable { m -> Observable.fromIterable(m) }
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally { safeCallback { callback.onComplete() } }
                    .subscribe(
                        { res -> safeCallback { callback.onScatterMessage(res) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * returns a list of all stored messages for a given application between two dates.
         * @param application application identifier
         * @param startDate start date
         * @param endDate end data
         * @param callback binder callback returning list of message objects
         */
        override fun getByApplicationDateAsync(
            application: String,
            limit: Int,
            startDate: Long,
            endDate: Long,
            callback: ScatterMessageCallback,
        ) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.getApiMessagesReceiveDate(
                    application,
                    Date(startDate),
                    Date(endDate),
                    limit = limit
                )
                    .flatMapObservable { m -> Observable.fromIterable(m) }
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally { safeCallback { callback.onComplete() } }
                    .subscribe(
                        { res -> safeCallback { callback.onScatterMessage(res) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        override fun manualRefreshPeers(callback: UnitCallback) {
            checkAdminPermission()
            LOG.v("manualRefreshPeers")
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.refreshPeers()
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * Cryptographically signs data using a stored identity.
         * @param identity identity object
         * @param data bytes to sign
         * @param callback binder callback returning detached ed25519 signature
         */
        override fun signDataDetachedAsync(
            data: ByteArray,
            identity: ParcelUuid,
            callback: ByteArrayCallback,
        ) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.signDataDetached(data, identity.uuid, callingPackageNames)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { res -> safeCallback { callback.onData(res) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * Cryptographically verifies a detached signature using a stored identity
         * @param identity identity object to verify with
         * @param data data to verify
         * @param sig detached signature generated by sign()
         * @param callback binder callback returning true if valid, false if invalid
         */
        override fun verifyDataAsync(
            data: ByteArray,
            sig: ByteArray,
            identity: ParcelUuid,
            callback: BoolCallback,
        ) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.verifyData(data, sig, identity.uuid)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { res -> safeCallback { callback.onResult(res) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * Attempts to connect to the meshtastic app's binder interface
         */
        override fun connectMeshtastic(
            config: MeshtasticConnectionConfig,
            callback: BoolCallback,
        ) {
            checkAdminPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.connectMeshtastic(config)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { res -> safeCallback { callback.onResult(res) } },
                        { err ->
                            safeCallback {
                                callback.onError(
                                    err.message ?: "" ?: err.toString()
                                )
                            }
                        }
                    )
            }
        }


        /**
         * Manually initiates a meshtastic handshake
         */
        override fun meshtasticSync(callback: UnitCallback) {
            checkAdminPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return

            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.syncMeshtastic()
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "" ?: "") } }
                    )
            }
        }

        /**
         * Enqueues a Scatterbrain message to the datastore. The messages will be sent as soon
         * as a peer is available
         * @param messages message to send
         * @param callback unit callback returning when complete
         */
        override fun sendMessagesAsync(
            messages: MutableList<ScatterMessage>,
            callback: UnitCallback,
        ) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.sendMessages(messages, callingPackageName)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * Enqueues a Scatterbrain message to the datastore. The messages will be sent as soon
         * as a peer is available
         * @param message message to send
         * @param callback unit callback returning when complete
         */
        override fun sendMessageAsync(message: ScatterMessage, callback: UnitCallback) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.sendMessage(message, callingPackageName)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * Enqueues a Scatterbrain message to the datastore. The messages will be sent as soon
         * as a peer is available and will be signed by the given identity key
         * @param message message to send
         * @param identity identity fingerprint to sign with
         * @param callback unit callback returning when complete
         */
        override fun sendAndSignMessageAsync(
            message: ScatterMessage,
            identity: ParcelUuid,
            callback: UnitCallback,
        ) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.sendAndSignMessage(message, identity.uuid, callingPackageName, callingPackageNames)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }

        /**
         * Enqueues a Scatterbrain message to the datastore. The messages will be sent as soon
         * as a peer is available and will be signed by the given identity key
         * @param message message to send
         * @param identity identity fingerprint to sign with
         * @param callback unit callback returning when complete
         */
        override fun sendAndSignMessagesAsync(
            message: MutableList<ScatterMessage>,
            identity: ParcelUuid,
            callback: UnitCallback,
        ) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.sendAndSignMessages(message, identity.uuid, callingPackageName, callingPackageNames)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }


        override fun getPermissionsGranted(callback: PermissionCallback) {
            checkAccessPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                Single.fromCallable {
                    val map = HashMap<String, Boolean>()
                    val advertise = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                        ActivityCompat.checkSelfPermission(
                            applicationContext, Manifest.permission.BLUETOOTH_ADVERTISE
                        ) == PackageManager.PERMISSION_GRANTED
                    else
                        true
                    map[PermissionStatus.PERMISSION_BLUETOOTH_ADVERTISE] = advertise

                    val connect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                        ActivityCompat.checkSelfPermission(
                            applicationContext, Manifest.permission.BLUETOOTH_CONNECT
                        ) == PackageManager.PERMISSION_GRANTED
                    else
                        true
                    map[PermissionStatus.PERMISSION_BLUETOOTH_CONNECT] = connect

                    val location = ActivityCompat.checkSelfPermission(
                        applicationContext, Manifest.permission.ACCESS_FINE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED
                            || ActivityCompat.checkSelfPermission(
                        applicationContext, Manifest.permission.ACCESS_COARSE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED

                    map[PermissionStatus.PERMISSION_LOCATION] = location
                    PermissionStatus(map)
                }
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { r -> safeCallback { callback.onPermission(r) } },
                        { e -> safeCallback { callback.onError(e.toString()) } }
                    )
            }
        }

        override fun exportDatabase(uri: Uri, callback: UnitCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.dumpDatastore(uri)
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { safeCallback { callback.onComplete() } },
                        { e -> safeCallback { callback.onError(e.toString()) } }
                    )
            }
        }


        override fun getConnectedDevices(callback: ConnectedDeviceCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.getConnectedDevices()
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { v -> safeCallback { callback.onResult(v.toTypedArray()) } },
                        { e -> safeCallback { callback.onError(e.toString()) } }
                    )
            }
        }

        override fun randomizeLuid(callback: UnitCallback) {
            checkSuperuserPermission()
            mBackend.advertiser.randomizeLuidAndRemove()
            safeCallback { callback.onComplete() }
        }

        /**
         * Gets a list of packages this service has interacted with
         */
        override fun getKnownPackagesAsync(callback: StringCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.getPackages()
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { r -> safeCallback { callback.onString(r) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }


        override fun getMetrics(callback: HandshakeCallback) {
            checkSuperuserPermission()
            val handle = generateNewHandle()
            val binderCallback = callback.asBinder()
            val deathSetup = setupDeathRecipient(handle, binderCallback)
                ?: return
            track(handle, callingPackageName, binderCallback, deathSetup) {
                mBackend.datastore.getStats()
                    .doOnDispose {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .doFinally {
                        callbackHandles.remove(handle)
                        deathSetup.second()
                    }
                    .subscribe(
                        { r -> safeCallback { callback.onResult(r) } },
                        { err -> safeCallback { callback.onError(err.message ?: "") } }
                    )
            }
        }
    }

    override fun onBind(i: Intent): IBinder {
        super.onBind(i)
        return binder
    }

    override fun onUnbind(i: Intent): Boolean {
        super.onUnbind(i)
        return true
    }

    @Synchronized
    private fun generateNewHandle(): Int {
        val old = callbackNum.get()
        var n = old + 1
        if (n > Int.MAX_VALUE)
            n = 0
        callbackNum.set(n)
        return n
    }

    /*
     * create dagger components when we have access to context
     */
    override fun onCreate() {
        super.onCreate()
        LOG.e("ScatterRoutingService onCreate called (should only call this once)")
        if (!this::mBackend.isInitialized) {
            initDiskLogging()
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_FOREGROUND,
                "fmef",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            LOG.e("init!!")
            val c = this.getComponent()!!
            component.accept(c)
            mBackend = c.scatterRoutingService()
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    /*
     * we initialize the service on start instead of on bind since multiple clients
     * may be bound at once
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        try {
            val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_FOREGROUND)
                .setContentTitle("ScatterRoutingService")
                .setContentText("discovering peers...\n(this uses location permission, but not actual geolocation)")
                .setSmallIcon(R.drawable.ic_launcher_background)
                .setTicker("fmef am tire")
                .build()

            if (ActivityCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
                && ActivityCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        1,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    )
                } else {
                    startForeground(1, notification)
                }
            } else {
                throw SecurityException("failed to start due to missing permission")
            }

            if (isActive(applicationContext)) {
                mBackend.scheduler.start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            FirebaseCrashlytics.getInstance().recordException(e)
            LOG.e("exception when registering receiver $e")
            stopSelf()
            return START_NOT_STICKY
        }

        return START_STICKY
    }

    /* make sure to trigger disposal of any rxjava chains before shutting down */
    override fun onDestroy() {
        super.onDestroy()
        LOG.e("onDestroy called")
        for (pending in pendingPackageUpdates.values) pending.dispose()
        pendingPackageUpdates.clear()
        mBackend.scheduler.stop()
        // mBackend.radioModule.clearPeers()
        //mBackend.wifiDirect.unregisterReceiver()
    }

    companion object {
        private val component = BehaviorRelay.create<RoutingServiceComponent>()
        private const val NOTIFICATION_CHANNEL_FOREGROUND = "foreground"
        fun getComponent(): Single<RoutingServiceComponent> {
            return component.firstOrError()
        }
    }
}

val component = AtomicReference<RoutingServiceComponent?>(null)


fun Context.getComponent(): RoutingServiceComponent? {
    return component.updateAndGet { c ->
        c ?: DaggerRoutingServiceComponent
            .builder()
            .applicationContext(this)?.build()
    }!!

}
