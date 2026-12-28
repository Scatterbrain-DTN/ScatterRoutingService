package net.ballmerlabs.uscatterbrain.network.meshtastic

import io.reactivex.Flowable
import net.ballmerlabs.scatterproto.ScatterSerializable
import org.meshtastic.proto.MeshPacket

enum class Stage {
    LOCKED,
    FAIL,
    WAIT,
    ANNOUNCE,
    ACK,
    SYNACK,
    MERKLE,
    STREAM
}

class ErrorStage(val stage: Stage): Throwable()

interface MeshtasticSessionState {

    fun <R> mapStagePublisher(onSuccess: Stage, func: (Stage) -> Flowable<R>): Flowable<R>

    fun handlePacket(packet: MeshPacket): Flowable<ScatterSerializable<*>>
}