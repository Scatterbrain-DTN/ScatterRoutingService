package net.ballmerlabs.uscatterbrain.network.proto

import com.google.protobuf.ByteString
import com.goterl.lazysodium.interfaces.Box
import net.ballmerlabs.sbproto.SbPacket
import net.ballmerlabs.scatterproto.ScatterSerializable
import scatterbrain.Desktop
import scatterbrain.Scatterbrain.MessageType

@SbPacket(messageType = MessageType.PAIRING_ACK)
class PairingAck(
    packet: Desktop.PairingAck,
) : ScatterSerializable<Desktop.PairingAck>(packet, MessageType.PAIRING_ACK) {

    constructor(
        session: ApiHeader,
        pubkey: ByteArray,
        ephemeralKey: ByteArray,
        sig: ByteArray,
    ) : this(
        Desktop.PairingAck.newBuilder()
            .setPubkey(ByteString.copyFrom(pubkey))
            .setSession(session.packet)
            .setEphemeralKey(ByteString.copyFrom(ephemeralKey))
            .setSig(ByteString.copyFrom(sig))
            .build()
    )

    override fun validate(): Boolean {
        return packet.pubkey.size() == Box.PUBLICKEYBYTES
    }
}