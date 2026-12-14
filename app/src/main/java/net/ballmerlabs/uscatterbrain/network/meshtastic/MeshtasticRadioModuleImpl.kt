package net.ballmerlabs.uscatterbrain.network.meshtastic

import com.jakewharton.rxrelay2.BehaviorRelay
import io.reactivex.Completable
import io.reactivex.Flowable
import io.reactivex.Scheduler
import io.reactivex.Single
import kotlinx.coroutines.rx2.asFlowable
import kotlinx.coroutines.rx2.rxCompletable
import net.ballmerlabs.scatterbrainsdk.ConnectedDevice
import net.ballmerlabs.scatterbrainsdk.ConnectedDeviceType
import net.ballmerlabs.uscatterbrain.RoutingServiceComponent
import net.ballmerlabs.uscatterbrain.db.Datastore
import net.ballmerlabs.uscatterbrain.db.ScatterbrainDatastore
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.Advertiser
import net.ballmerlabs.uscatterbrain.network.meshtastic.proto.MeshtasticAnnouncePacket
import net.ballmerlabs.uscatterbrain.network.meshtastic.utils.toBroadcast
import net.ballmerlabs.uscatterbrain.network.meshtastic.utils.toPacket
import net.ballmerlabs.uscatterbrain.util.scatterLog
import org.meshtastic.proto.PortNum
import org.meshtastic.sdk.ConnectionState
import org.meshtastic.sdk.RadioClient
import org.meshtastic.sdk.TransportIdentity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named

@MeshtasticConnectionScope
class MeshtasticRadioModuleImpl @Inject constructor(
    val datastore: ScatterbrainDatastore,
    val sessionBuilder: MeshtasticSessionSubcomponent.Builder,
    val advertiser: Advertiser,
    val database: Datastore,
    val radioClient: RadioClient,
    @Named(RoutingServiceComponent.NamedSchedulers.TIMEOUT) val timeoutScheduler: Scheduler,
) : MeshtasticRadioModule {



    private val log by scatterLog()


    private val currentTransactions = ConcurrentHashMap<Int, MeshtasticSessionSubcomponent>()
    private val backlog = ConcurrentLinkedQueue<MeshtasticSessionSubcomponent>()

    override fun popBacklog(): MeshtasticSessionSubcomponent? {
        return backlog.poll()
    }

    override fun startBacklog(from: Int) {
        val session = currentTransactions.compute(from) { k, v ->
            when (v) {
                null -> sessionBuilder.id(k).build()
                else -> v
            }
        }!!

        backlog.add(session)
    }

    override fun startSession(from: Int): MeshtasticSessionSubcomponent {
        val session = currentTransactions.compute(from) { k, v ->
            when (v) {
                null -> sessionBuilder.id(k).build()
                else -> v
            }
        }!!

        log.v("startSession size=${currentTransactions.size} from=$from")

        return if (currentTransactions.size > MAX_SESSIONS) {
            backlog.add(session)
            session
        } else {
            session
        }
    }

    override fun stopSession(from: Int) {
        currentTransactions.remove(from)
    }

    override fun getSessionCount(): Int {
        return currentTransactions.size
    }

    override fun getConnection(): Flowable<ConnectionState> {
        return radioClient.connection.asFlowable()
    }


    override fun connect(): Completable {
        return rxCompletable {
            radioClient.connect()
        }
    }


    override fun disconnect(): Completable {
        return rxCompletable {
            radioClient.disconnect()
        }
    }


    override fun handlePackets(): Completable {
        return radioClient.packets.asFlowable()
            .filter { p -> p.decoded?.portnum == PortNum.PRIVATE_APP }
            .flatMapCompletable { packet ->
                startSession(packet.from).state().handlePacket(packet)
                    .concatMapCompletable { reply ->
                        val from = radioClient.ownNode.value?.num
                        rxCompletable {
                            radioClient.send(reply.toPacket(packet.from, from = from)).await()
                        }.timeout(45, TimeUnit.SECONDS, timeoutScheduler)

                    }.doOnError { err-> log.e("failed to handle packet: $err") }
                    .onErrorComplete()
            }.doFinally { log.e("handlePackets completed") }
            .retry()
            .repeat()
    }

    override fun handshake(): Completable {
        return datastore.rehashMerkle().andThen(datastore.getDefaultMerkleRoot())
            .flatMapCompletable { root ->
                log.v("default root ${root.size}")
                val routerId = radioClient.ownNode.value?.num

                log.v("initiate handshake with root me=$routerId")
                rxCompletable {
                    radioClient.send(
                        MeshtasticAnnouncePacket(
                            advertiser.getHashLuid(),
                            root
                        )
                            .toBroadcast(from = routerId)
                    ).await()
                }
                    .doFinally { log.v("sendPacket complete") }
            }
    }



}