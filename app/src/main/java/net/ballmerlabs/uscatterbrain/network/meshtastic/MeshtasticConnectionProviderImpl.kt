package net.ballmerlabs.uscatterbrain.network.meshtastic


import com.jakewharton.rxrelay2.BehaviorRelay
import io.ktor.http.Url
import io.reactivex.Completable
import io.reactivex.Maybe
import io.reactivex.Observable
import io.reactivex.Single
import io.reactivex.subjects.BehaviorSubject
import net.ballmerlabs.scatterbrainsdk.ConnectedDevice
import net.ballmerlabs.scatterbrainsdk.ConnectedDeviceState
import net.ballmerlabs.scatterbrainsdk.ConnectedDeviceType
import net.ballmerlabs.scatterbrainsdk.MeshtasticConnectionConfig
import net.ballmerlabs.scatterbrainsdk.MeshtasticMode
import net.ballmerlabs.scatterbrainsdk.internal.RouterData
import net.ballmerlabs.uscatterbrain.scheduler.ScatterbrainScheduler
import net.ballmerlabs.uscatterbrain.util.FirebaseWrapper
import net.ballmerlabs.uscatterbrain.util.retryDelay
import net.ballmerlabs.uscatterbrain.util.scatterLog
import org.meshtastic.sdk.ConnectionState
import org.meshtastic.sdk.TransportIdentity
import org.meshtastic.sdk.transport.ble.BleTransport
import org.meshtastic.sdk.transport.tcp.TcpTransport
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.collections.remove

@Singleton
class MeshtasticConnectionProviderImpl @Inject constructor(
    val firebaseCrashlytics: FirebaseWrapper,
    val scheduler: Provider<ScatterbrainScheduler>,
    val builder: MeshtasticConnectionSubcomponent.Builder
) : MeshtasticConnectionProvider {

    val connected = mutableMapOf<String, ConnectedDevice>()
    val connectedObs = BehaviorRelay.create<List<ConnectedDevice>>()

    private val log by scatterLog()
    // a BehaviorSubject so getConnection can read the current connection without waiting for one
    private val connection = AtomicReference<BehaviorSubject<MeshtasticConnectionSubcomponent>?>(null)
    private val connectionUpdate = BehaviorRelay.create<AtomicReference<BehaviorSubject<MeshtasticConnectionSubcomponent>?>>()

    private fun connectBinder(config: MeshtasticConnectionConfig): Observable<MeshtasticConnectionSubcomponent> {
        return Observable.defer {
            val builder = when (config.mode) {
                MeshtasticMode.BLUETOOTH -> {
                    log.v("building BLUETOOTH meshtastic client")
                    builder.name("main")
                        .client(BleTransport(config.connection))
                }

                MeshtasticMode.TCP -> {
                    val raw = config.connection.trim()
                    if (raw.isNotEmpty()) {
                        val uri = URI(if ("://" in raw) raw else "tcp://$raw")
                        val host = uri.host
                            ?: throw IllegalArgumentException("invalid meshtastic host: $raw")
                        val port = if (uri.port == -1) 4403 else uri.port
                        log.v("building TCP meshtastic client host=$host port=$port")
                        builder.name("main")
                            .client(TcpTransport(host = host, port = port))
                    } else {
                        null
                    }
                }
            }
            val module = builder?.build()
            if (module != null) {

                Observable.just(module)
                    .flatMapSingle { v ->
                        v.module().connect()
//                    .doOnComplete {
//                        updateConnected(config)
//                    }
                            .retryDelay(5, 5)
                            .andThen(
                                Single.just(v)

                            )
                    }
                    .mergeWith(module.module().handlePackets())
                    .mergeWith(
                        module.module().getConnection()
                            .doOnNext { v ->
                                log.w("connection event: $v")
                                when (v) {
                                    ConnectionState.Disconnected -> updateDisconnected(config)
                                    ConnectionState.Connected -> updateConnected(
                                        config,
                                        ConnectedDeviceState.CONNECTED
                                    )

                                    ConnectionState.Disconnecting -> updateConnected(
                                        config,
                                        ConnectedDeviceState.DISCONNECTING
                                    )

                                    is ConnectionState.Reconnecting -> updateConnected(
                                        config,
                                        ConnectedDeviceState.RECONNECTING
                                    )

                                    is ConnectionState.Connecting -> updateConnected(
                                        config,
                                        ConnectedDeviceState.CONNECTING
                                    )

                                    else -> updateConnected(
                                        config,
                                        ConnectedDeviceState.DISCONNECTED
                                    )
                                }
                            }.doFinally {
                                log.e("getConnection() complete")
                            }.ignoreElements()
                    )
                    .doFinally {
                        updateDisconnected(config)
                    }
            } else {
                Observable.empty()
            }
        }
    }

    override fun awaitConnection(): Single<MeshtasticConnectionSubcomponent> {
        return connectionUpdate
            .flatMapMaybe { v ->
                when(val get = v.get()) {
                    null -> Maybe.empty()
                    else -> get.firstOrError()
                        .toMaybe()
                }
            }
            .firstOrError()
    }

    override fun connectBinderAsync(config: MeshtasticConnectionConfig) {
        connection.updateAndGet { v ->
            when(v) {
                null -> {
                    val obs = BehaviorSubject.create<MeshtasticConnectionSubcomponent>()
                    connectBinder(config).subscribe(obs)
                    obs
                }
                else -> v
            }
        }
    }

    /**
     * The current connection if one has been established, otherwise empty. Does not wait for a
     * pending connection (a node that is unreachable may never connect); use awaitConnection for that.
     */
    override fun getConnection(): Maybe<MeshtasticConnectionSubcomponent> {
        return Maybe.defer {
            when (val current = connection.get()?.value) {
                null -> Maybe.empty()
                else -> Maybe.just(current)
            }
        }
    }

    @Synchronized
    private fun updateConnected(conn: MeshtasticConnectionConfig, state: ConnectedDeviceState) {
        connected[conn.key()] = conn.connectedDevice(state)
        connectedObs.accept(connected.values.toList())
        scheduler.get().broadcastRouterData(RouterData(
            connectedDevices = true
        ))
    }

    @Synchronized
    private fun updateDisconnected(conn: MeshtasticConnectionConfig) {
        connected.remove(conn.key())
        connectedObs.accept(connected.values.toList())
        scheduler.get().broadcastRouterData(RouterData(
            connectedDevices = true
        ))
    }

    override fun getConnectedDevices(): Single<List<ConnectedDevice>> {
        return connectedObs.map { v -> v.toList() }.firstOrError()
    }


    override fun disconnect(): Completable {
        return connection.getAndSet(null)?.flatMapCompletable { c ->
            c.module().disconnect()
        }?: Completable.complete()

    }

    init {
        connectionUpdate.accept(connection)
        connectedObs.accept(listOf())
    }
}