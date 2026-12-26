package net.ballmerlabs.uscatterbrain.network.desktop


import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.LinkProperties
import android.net.Network
import com.goterl.lazysodium.interfaces.Sign
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import io.reactivex.Completable
import io.reactivex.Scheduler
import io.reactivex.Single
import io.reactivex.disposables.Disposable
import io.reactivex.subjects.PublishSubject
import kotlinx.collections.immutable.toImmutableList
import net.ballmerlabs.scatterbrainsdk.PairingStage
import net.ballmerlabs.scatterbrainsdk.PairingState
import net.ballmerlabs.scatterbrainsdk.ScatterbrainApi
import net.ballmerlabs.scatterbrainsdk.ScatterbrainBroadcastReceiver
import net.ballmerlabs.scatterproto.MessageValidationException
import net.ballmerlabs.scatterproto.ScatterSerializable
import net.ballmerlabs.uscatterbrain.RoutingServiceComponent
import net.ballmerlabs.uscatterbrain.db.Datastore
import net.ballmerlabs.uscatterbrain.db.ScatterbrainDatastore
import net.ballmerlabs.uscatterbrain.db.entities.DbMessage
import net.ballmerlabs.uscatterbrain.network.LibsodiumInterface
import net.ballmerlabs.uscatterbrain.network.b64
import net.ballmerlabs.uscatterbrain.network.desktop.entity.DesktopClient
import net.ballmerlabs.uscatterbrain.network.proto.AckPacket
import net.ballmerlabs.uscatterbrain.network.proto.DesktopEvent
import net.ballmerlabs.uscatterbrain.network.proto.FinalResult
import net.ballmerlabs.uscatterbrain.network.proto.IdentityPacket
import net.ballmerlabs.uscatterbrain.network.proto.ImportIdentityResponse
import net.ballmerlabs.uscatterbrain.network.proto.PairingAck
import net.ballmerlabs.uscatterbrain.network.proto.PairingInitiateParser
import net.ballmerlabs.uscatterbrain.network.proto.PairingRequest
import net.ballmerlabs.uscatterbrain.network.proto.PairingSynAck
import net.ballmerlabs.uscatterbrain.network.wifidirect.PortSocket
import net.ballmerlabs.uscatterbrain.scheduler.DesktopSession
import net.ballmerlabs.uscatterbrain.util.scatterLog
import scatterbrain.Scatterbrain
import java.net.Inet6Address
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Named

@DesktopApiScope
class DesktopApiServerImpl @Inject constructor(
    val state: DesktopKeyManager,
    val datastore: Datastore,
    val sbDatatore: ScatterbrainDatastore,
    val serverSocket: PortSocket,
    private val finalizer: DesktopFinalizer,
    val advertiser: NsdAdvertiser,
    val context: Context,
    private val sessionState: DesktopApiSessionState,
    private val sessionBuilder: DesktopSessionSubcomponent.Builder,
    private val broadcaster: Broadcaster,
    private val connectivityManager: ConnectivityManager,
    @Named(DesktopApiSubcomponent.NamedSchedulers.API_SERVER_SCHEDULER) val scheduler: Scheduler,
    @Named(DesktopApiSubcomponent.NamedSchedulers.API_WRITE_SCHEDULER) val writeScheduler: Scheduler,
    @Named(RoutingServiceComponent.NamedSchedulers.TIMEOUT) val timeoutScheduler: Scheduler,
) : DesktopApiServer {

    private val LOG by scatterLog()
    private val serveDisposable = AtomicReference<Disposable?>(null)
    private val ackSubject = PublishSubject.create<Pair<ByteArray, Boolean>>()
    private val sessions = ConcurrentHashMap<String, DesktopSession>()
    private val networkCallback = object : NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            broadcaster.broadcastState(
                addr = DesktopAddrs(linkProperties.linkAddresses.map { v ->
                    DesktopAddr(
                        addr = v.address.address,
                        ipv6 = v.address is Inet6Address,
                        port = serverSocket.socket.localPort
                    )
                }.toImmutableList())
            )
        }
    }

    init {
        LOG.e("desktop api init")
        connectivityManager.registerDefaultNetworkCallback(networkCallback)
    }

    override fun confirm(handle: UUID, identity: UUID): Completable {
        return Completable.fromAction {
            sessionState.importState[handle] = ImportIdentityResponse(
                FinalResult(
                    handle = handle,
                    identity = identity
                )
            )
        }.doOnComplete { broadcaster.broadcastState(null) }
    }


    override fun broadcastIdentities(identities: List<IdentityPacket>): Completable {
        return Completable.fromAction {
            sessionState.eventState.forEach { (k, v) ->
                v.onEvent(
                    DesktopEvent.fromIdentities(
                        identities
                        .filter { n -> !n.isEnd }
                        .map { n ->
                            DesktopApiIdentity(
                                fingerprint = n.uuid!!,
                                isOwned = false,
                                name = n.name,
                                sig = n.getSig(),
                                extraKeys = n.keymap.mapValues { m -> m.value.toByteArray() },
                                publicKey = n.pubkey!!
                            )
                        }
                ))
            }
        }.subscribeOn(scheduler)
    }


    override fun broadcastMessages(messages: List<DbMessage>): Completable {
        return Completable.fromAction {
            LOG.v("broadcastMessages ${messages.size} ${sessionState.eventState.size}")
            sessionState.eventState.forEach { (k, v) ->
                v.onEvent(DesktopEvent.fromDbMessages(messages))
            }
        }
    }


    private fun broadcastPairingState(state: PairingState) {
        LOG.v("broadcastPairingState ${state.appName}")
        context.sendBroadcast(Intent(ScatterbrainApi.PAIRING_EVENT).apply {
            putExtra(ScatterbrainBroadcastReceiver.EXTRA_PAIRING_STATE, state)
        }, ScatterbrainApi.PERMISSION_SUPERUSER)
    }

    private fun handleKeyExchange(
        socket: Socket,
        kp: PublicKeyPair,
    ): Single<DesktopSessionSubcomponent> {
        return ScatterSerializable.parseWrapperFromCRC(
            PairingInitiateParser.parser,
            socket.getInputStream(),
            scheduler
        )
            .flatMap { v ->
                datastore.desktopClientDao().getClientByPubkey(v.pubkey).defaultIfEmpty(
                    DesktopClient(
                        session = UUID.randomUUID(),
                        key = kp.privkey,
                        name = "",
                        pubkey = kp.pubkey,
                        remotekey = v.pubkey,
                        paired = false
                    )
                ).flatMapSingle { client ->
                    LOG.v("got client from db ${client.paired}")
                    val sessionConfig = kp.session(v.pubkey, v.remoteEphemeral, client)
                    val stateEntry = sessionState.eventState.compute(v.pubkey.b64()) { k, v ->
                        when (v) {
                            null -> StateEntry()
                            else -> v
                        }
                    }!!
                    val session = sessionBuilder.config(sessionConfig)
                        .socket(socket)
                        .stateEntry(stateEntry)
                        .build()
                    sessions[sessionConfig.fingerprint.b64()] = session.session()

                    val incomingBytes = v.pubkey + v.remoteEphemeral
                    val incomingResp = LibsodiumInterface.sodium.crypto_sign_verify_detached(
                        v.sig,
                        incomingBytes,
                        incomingBytes.size.toLong(),
                        sessionConfig.db.remotekey
                    ) == 0

                    if (!incomingResp) throw SecurityException("failed to validate incoming")

                    val sig = ByteArray(Sign.ED25519_BYTES)
                    val message = kp.pubkey + client.ephemeral.pubkey
                    val resp = LibsodiumInterface.sodium.crypto_sign_detached(
                        sig,
                        PointerByReference(Pointer.NULL).pointer,
                        message,
                        message.size.toLong(),
                        kp.privkey
                    ) == 0
                    if (!resp) throw IllegalStateException("failed to sign")

                    PairingAck(
                        pubkey = kp.pubkey,
                        session = client.getHeader(0),
                        ephemeralKey = client.ephemeral.pubkey,
                        sig = sig
                    ).writeToStream(socket.getOutputStream(), writeScheduler)
                        .flatMapCompletable { s -> s }
                        .toSingleDefault(session)
                }
            }

    }

    private fun handlePairingSynAck(
        message: PairingSynAck,
        session: DesktopSession,
    ): Completable {
        return ackSubject.filter { v -> v.first.contentEquals(session.fingerprint) }.firstOrError()
            .flatMap { v ->
                LOG.v("updating paired: ${v.second} ${session.db.name}")
                session.db.paired = v.second
                val c = if (v.second) {
                    // first database write for this client: only after the user accepted the
                    // pairing dialog on this device, so unconfirmed clients never create rows
                    datastore.desktopClientDao().upsertClient(session.db)
                        .andThen(
                            sbDatatore.addACLs(
                                session.db.name,
                                session.db.remotekey.b64(),
                                desktop = true
                            )
                        )
                } else {
                    Completable.complete()
                }
                c.toSingleDefault(v)
            }
            .flatMapCompletable { v ->
                if (session.db.paired && !message.success) {
                    LOG.v("pairing failed not message success")
                    session.db.paired = false
                    broadcastPairingState(
                        PairingState(
                            appName = session.db.name,
                            stage = PairingStage.FAILED,
                            identity = session.fingerprint
                        )
                    )
                    datastore.desktopClientDao().updateClient(session.db)
                } else if (session.db.paired && v.second) {
                    LOG.v("pairing succeeded!")
                    broadcastPairingState(
                        PairingState(
                            appName = session.db.name,
                            stage = PairingStage.ACK,
                            identity = session.fingerprint
                        )
                    )
                    broadcaster.broadcastState(clientApps = true)
                    Completable.complete()
                } else {
                    LOG.v("pairing failed other")
                    broadcastPairingState(
                        PairingState(
                            appName = session.db.name,
                            stage = PairingStage.FAILED,
                            identity = session.fingerprint
                        )
                    )
                    Completable.complete()
                }

            }
    }

    private fun handlePairingRequest(
        message: PairingRequest,
        session: DesktopSession,
    ): Completable {
        LOG.w("pairing request from ${message.packet.name}")
        session.db.name = message.packet.name
        broadcastPairingState(
            PairingState(
                appName = message.packet.name,
                stage = PairingStage.INITIATE,
                identity = session.fingerprint
            )
        )
        return datastore.desktopClientDao().updateClient(session.db).andThen(
            session.encrypt(AckPacket.newBuilder(true).build())
        )

    }

    override fun serve() {
        LOG.e("serve called")
        val disp = advertiser.startAdvertise().andThen(serverSocket.accept(scheduler))
            .doOnError { err ->
                LOG.e("serverSocket error $err")
                err.printStackTrace()
            }
            .doOnComplete { LOG.e("desktop server socket completed") }
            .doOnSubscribe {
                broadcaster.broadcastState(
                    power = DesktopPower.ENABLED
                )
            }
            .flatMapCompletable { s ->
                LOG.v("got desktop connection ${s.socket.remoteSocketAddress}")
                state.getKeypair().flatMapCompletable { kp ->
                    handleKeyExchange(s.socket, kp)
                        .timeout(60, TimeUnit.SECONDS, timeoutScheduler)
                        .flatMapCompletable { session ->
                            session.session().parseTypePrefix(s.socket.getInputStream(), scheduler)
                                .repeat()
                                .retry { p ->
                                    when (p) {
                                        is SecurityException -> true
                                        is MessageValidationException -> true
                                        else -> false
                                    }
                                }
                                .flatMapCompletable { v ->
                                    LOG.v("got packet type ${v.type}")
                                    when (v.type) {
                                        Scatterbrain.MessageType.PAIRING_REQUEST -> handlePairingRequest(
                                            v.get(),
                                            session.session()
                                        )

                                        Scatterbrain.MessageType.PAIRING_SYNACK -> handlePairingSynAck(
                                            v.get(),
                                            session.session()
                                        )

                                        else -> if (session.session().db.paired)
                                            session.session().handleMessage(v)
                                        else
                                            session.session()
                                                .encrypt(
                                                    AckPacket.newBuilder(false)
                                                        .setMessage("not authorized")
                                                        .build()
                                                )
                                    }
                                }
                        }.doOnError { err ->
                            LOG.e("error in desktop client stream: $err")
                            err.printStackTrace()
                        }
                        .onErrorComplete()
                }
            }
            .subscribe(
                { LOG.w("desktop server completed") },
                { err -> LOG.e("desktop server error $err") }
            )

        serveDisposable.getAndSet(disp)?.dispose()
    }

    override fun shutdown() {
        try {
            advertiser.stopAdvertise()
            broadcaster.broadcastState(power = DesktopPower.DISABLED)
            serveDisposable.getAndSet(null)?.dispose()
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (exc: Exception) {
            LOG.w("exception in desktop api server shutdown $exc")
        }
    }

    protected fun finalize() {
        finalizer.onFinalize()
    }

    override fun authorize(fingerprint: ByteArray, authorize: Boolean): Completable {
        return Completable.fromAction {
            val id = LibsodiumInterface.base64encUrl(fingerprint)
            LOG.w("authorize $id $authorize")
            ackSubject.onNext(Pair(fingerprint, authorize))
        }
    }
}