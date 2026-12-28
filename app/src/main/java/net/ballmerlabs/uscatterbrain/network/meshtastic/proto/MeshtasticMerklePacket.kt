package net.ballmerlabs.uscatterbrain.network.meshtastic.proto

import com.google.protobuf.kotlin.toByteString
import net.ballmerlabs.sbproto.SbPacket
import net.ballmerlabs.uscatterbrain.network.LibsodiumInterface
import net.ballmerlabs.uscatterbrain.network.meshtastic.MESHTASTIC_MAX_LEN
import net.ballmerlabs.uscatterbrain.network.meshtastic.utils.SeqLike
import scatterbrain.Meshtastic.MeshtasticMerkle
import scatterbrain.Scatterbrain.MessageType
import kotlin.math.floor

@SbPacket(messageType = MessageType.MESHTASTIC_MERKLE)
class MeshtasticMerklePacket(
    packet: MeshtasticMerkle
): SeqLike<MeshtasticMerkle>(packet, MessageType.MESHTASTIC_MERKLE) {
    override fun validate(): Boolean {
        return packet.serializedSize <= MESHTASTIC_MAX_LEN && packet.hashesCount <= MESHTASTIC_MAX_HASHES
    }

    constructor(seq: Int, hashes: List<ByteArray>, end: Boolean = false): this(
        MeshtasticMerkle.newBuilder()
            .addAllHashes(hashes.map { v -> v.toByteString() })
            .setSeq(seq)
            .setEnd(end)
            .build()
    )

    override val end: Boolean
        get() = packet.end


    val hashes: List<ByteArray>
        get() = packet.hashesList.map { v -> v.toByteArray() }

    override val seq: Int
        get() = packet.seq

    companion object {
        val MESHTASTIC_MAX_HASHES: Long = floor((MESHTASTIC_MAX_LEN - Int.SIZE_BYTES) / LibsodiumInterface.MERKLE_HASH_SIZE.toDouble()).toLong() - 1
    }
}