package net.ballmerlabs.uscatterbrain.network.bluetoothLE

import com.google.protobuf.Message
import com.polidea.rxandroidble2.NotificationSetupMode
import com.polidea.rxandroidble2.RxBleConnection
import com.polidea.rxandroidble2.RxBleDevice
import io.reactivex.Completable
import io.reactivex.Maybe
import io.reactivex.Observable
import io.reactivex.Scheduler
import io.reactivex.Single
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.disposables.Disposable
import io.reactivex.subjects.BehaviorSubject
import net.ballmerlabs.scatterproto.InputStreamObserver
import net.ballmerlabs.scatterproto.Optional
import net.ballmerlabs.scatterproto.ScatterSerializable
import net.ballmerlabs.scatterproto.bytes2uuid
import net.ballmerlabs.scatterproto.uuid2bytes
import net.ballmerlabs.uscatterbrain.ScatterbrainTransactionScope
import net.ballmerlabs.uscatterbrain.ScatterbrainTransactionSubcomponent
import net.ballmerlabs.uscatterbrain.network.proto.AckPacket
import net.ballmerlabs.uscatterbrain.network.proto.AckPacketParser
import net.ballmerlabs.uscatterbrain.network.proto.AdvertisePacket
import net.ballmerlabs.uscatterbrain.network.proto.AdvertisePacketParser
import net.ballmerlabs.uscatterbrain.network.proto.BlockHeaderPacket
import net.ballmerlabs.uscatterbrain.network.proto.BlockHeaderPacketParser
import net.ballmerlabs.uscatterbrain.network.proto.BlockSequencePacket
import net.ballmerlabs.uscatterbrain.network.proto.BlockSequencePacketParser
import net.ballmerlabs.uscatterbrain.network.proto.DeclareHashesPacket
import net.ballmerlabs.uscatterbrain.network.proto.DeclareHashesPacketParser
import net.ballmerlabs.uscatterbrain.network.proto.ElectLeaderPacket
import net.ballmerlabs.uscatterbrain.network.proto.ElectLeaderPacketParser
import net.ballmerlabs.uscatterbrain.network.proto.IdentityPacket
import net.ballmerlabs.uscatterbrain.network.proto.IdentityPacketParser
import net.ballmerlabs.uscatterbrain.network.proto.LuidPacket
import net.ballmerlabs.uscatterbrain.network.proto.LuidPacketParser
import net.ballmerlabs.uscatterbrain.network.proto.UpgradePacket
import net.ballmerlabs.uscatterbrain.network.proto.UpgradePacketParser
import net.ballmerlabs.uscatterbrain.util.scatterLog
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Named

/**
 * Convenience class wrapping an RxBleConnection
 *
 * This class manages channel selection and protobuf stream parsing
 * for a BLE client connection
 *
 * @property connection raw connection object being wrapped by this class
 */
@ScatterbrainTransactionScope
open class CachedLEConnectionImpl @Inject constructor(
    @Named(ScatterbrainTransactionSubcomponent.NamedSchedulers.TRANS_IO) private val ioScheduler: Scheduler,
    @Named(ScatterbrainTransactionSubcomponent.NamedSchedulers.BLE_PARSE) private val parseScheduler: Scheduler,
    val device: RxBleDevice,
    val advertiser: Advertiser,
    val leState: LeState,
    val luid: UUID
) : CachedLeConnection {
    private val LOG by scatterLog()
    private val disposable = CompositeDisposable()
    override val connection = BehaviorSubject.create<RxBleConnection>()
    private val disconnectCallbacks = ConcurrentHashMap<() -> Completable, Boolean>()
    protected open val channelNotif = InputStreamObserver(1024*2)
    private val notificationsSetup = BehaviorSubject.create<Optional<UUID>>()
    private var subscribed = AtomicBoolean(false)
    private val notifs = AtomicReference<Disposable?>(null)
    private val errorSubject = BehaviorSubject.create<Throwable>()
    override fun subscribeNotifs(): Completable {
        return Completable.defer {
            LOG.v("subscribeNotifs")
            val n = notifs.get()
            if (n == null) {
                // only reset when starting a new channel: resetting while one is set up would
                // erase a claim that was already written
                notificationsSetup.onNext(Optional.empty())
                // channelNotif.clear()
                LOG.v("try select channeld")
                selectChannel()
                    .doOnSubscribe { disp -> disposable.add(disp) }
                    // .takeWhile { (channel === null || channel == currentChannel.get()) || currentChannel.get() == null }
                    .doOnNext { b -> LOG.e("client notif bytes ${b.size}") }
                    .doOnError { err ->
                        LOG.e("error in channel notifications $err")
                        errorSubject.onNext(err)
                    }
                    .doFinally {
                        LOG.e("channel notifications for ${device.macAddress} completed")
                        subscribed.set(false)
                        notifs.set(null) // allow the next subscribeNotifs to select a new channel
                        notificationsSetup.onNext(Optional.empty())
                    }
                    .doOnDispose { LOG.w("channel notifs disposed") }
                    .doOnSubscribe { v -> notifs.set(v) }
                    .subscribe(channelNotif)
            } else {
                // another session already set up this connection's channel: wait for (or reuse)
                // its claim instead of skipping it
                LOG.v("channel notifications already running, awaiting claim")
            }
            awaitNotificationsSetup()
        }
    }

    override fun sendForget(luid: UUID): Completable {
        return connection.firstOrError().flatMapCompletable { c ->
            LOG.v("sending forget $luid")
            c.writeCharacteristic(
                BluetoothLERadioModuleImpl.UUID_FORGET,
                uuid2bytes(luid)!!
            ).ignoreElement()
        }
    }

    override fun awaitNotificationsSetup(): Completable {
        // the claim itself is written by selectChannel, once per channel; this only waits for it
        return notificationsSetup.filter { v -> v.isPresent }
            .firstOrError()
            .ignoreElement()
            .timeout(30, TimeUnit.SECONDS, ioScheduler)
    }


    override fun subscribeConnection(rawConnection: Observable<RxBleConnection>) {
        disposable.add(channelNotif)

        val disp = connection.subscribe(
            {},
            {}
        )

        disposable.add(disp)

        rawConnection.doOnSubscribe { disp ->
            disposable.add(disp)
            LOG.v("subscribed to connection subject")
        }
            .doOnComplete { LOG.e("raw connection completed") }
            .doOnNext { LOG.w("got connection") }
            .onErrorResumeNext{ err: Throwable -> onDisconnect().andThen(Observable.error(err)) }
            .concatWith(onDisconnect())
            .subscribe(connection)
    }

    private fun onDisconnect(): Completable {
        return Observable.fromIterable(disconnectCallbacks.keys)
            .flatMapCompletable { k -> k() }
    }

    override fun setOnDisconnect(callback: () -> Completable) {
        disconnectCallbacks[callback] = true
    }


    /**
     * read from the semaphore characteristic to determine what channel
     * we are allowedA to use
     * @return Single emitting uuid of channel selected
     */
    private fun selectChannel(): Observable<ByteArray> {
        return connection
            .flatMap { c ->
                LOG.v("selectChannel")
                c.readCharacteristic(BluetoothLERadioModuleImpl.UUID_SEMAPHOR)
                    .flatMapObservable { bytes ->
                        val uuid = bytes2uuid(bytes)
                        LOG.e("client selected channel $uuid for $luid")
                        c.setupIndication(uuid!!, NotificationSetupMode.QUICK_SETUP)
                            .flatMap { obs ->
                                LOG.e("client notifications setup")
                                // claim the channel here, tied to the channel rather than to
                                // whichever session is waiting, so a disposed session can't drop it
                                c.writeCharacteristic(uuid, uuid2bytes(advertiser.getHashLuid())!!)
                                    .doOnSuccess {
                                        LOG.v("claimed channel $uuid")
                                        notificationsSetup.onNext(Optional.of(uuid))
                                    }
                                    .flatMapObservable { obs }
                            }
                    }
            }
    }

    private fun <T> connectionError(): Maybe<T> {
        return errorSubject.firstOrError().flatMapMaybe { v -> Maybe.error(v) }
    }

    /**
     * select a free channel and read protobuf data from it.
     * use characteristic reads for timing to tell the server we are ready
     * to receive data
     * @return observable emitting bytes received
     */
    private inline fun <reified T : ScatterSerializable<R>, reified R : Message> cachedNotification(
        parser: ScatterSerializable.Companion.Parser<R, T>
    ): Single<T> {
        return ScatterSerializable.parseWrapperFromCRC(
            parser,
            channelNotif,
            ioScheduler
        ).toObservable()
            .mergeWith(errorSubject.flatMap { v -> Observable.error(v) })
            .firstOrError()
            .timeout(60, TimeUnit.SECONDS, ioScheduler)
            .doOnError { err -> LOG.w("failed to receive packet ${parser.type} for $luid $err") }
            .doOnSuccess { p -> LOG.e("parsed packet len ${p.bytes.size}") }
    }

    /**
     * reads a single advertise packet
     * @return single emitting advertise packet
     */
    override fun readAdvertise(): Single<AdvertisePacket> {
        return cachedNotification(AdvertisePacketParser.parser)
    }

    /**
     * reads a single upgrade packet
     * @return single emitting upgrade packet
     */
    override fun readUpgrade(): Single<UpgradePacket> {
        return cachedNotification(UpgradePacketParser.parser)
    }

    /**
     * reads a single blockheader packet
     * @return single emitting blockheader packet
     */
    override fun readBlockHeader(): Single<BlockHeaderPacket> {
        return cachedNotification(BlockHeaderPacketParser.parser)
    }

    /**
     * reads a single blocksequence packet
     * @return single emitting blocksequence packet
     */
    override fun readBlockSequence(): Single<BlockSequencePacket> {
        return cachedNotification(BlockSequencePacketParser.parser)
    }

    /**
     * reads a single declarehashes packet
     * @return single emitting delcarehashes packet
     */
    override fun readDeclareHashes(): Single<DeclareHashesPacket> {
        return cachedNotification(DeclareHashesPacketParser.parser)
    }

    /**
     * reads a single electleader packet
     * @return single emitting electleader packet
     */
    override fun readElectLeader(): Single<ElectLeaderPacket> {
        return cachedNotification(ElectLeaderPacketParser.parser)
    }

    /**
     * reads a single identity packet
     * @return single emitting identity packet
     */
    override fun readIdentityPacket(): Single<IdentityPacket> {
        return cachedNotification(IdentityPacketParser.parser)
    }

    /**
     * reads a single luid packet
     * @return single emitting luid packet
     */
    override fun readLuid(): Single<LuidPacket> {
        return cachedNotification(LuidPacketParser.parser)
    }

    /**
     * reads a single ack packet
     * @return single emititng ack packet
     */
    override fun readAck(): Single<AckPacket> {
        return cachedNotification(AckPacketParser.parser)
    }

    /**
     * dispose this connection
     */
    override fun disconnect() {
        LOG.e("CachedLEConnection disposed")
        disposable.dispose()
    }

    /**
     * returns true if this connection is disposed
     */
    fun isDisposed(): Boolean {
        return disposable.isDisposed
    }
}