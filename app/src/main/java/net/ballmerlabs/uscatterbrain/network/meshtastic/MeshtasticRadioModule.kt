package net.ballmerlabs.uscatterbrain.network.meshtastic

import io.reactivex.Completable
import io.reactivex.Flowable
import io.reactivex.Single
import net.ballmerlabs.scatterbrainsdk.ConnectedDevice
import org.meshtastic.sdk.ConnectionState

interface MeshtasticRadioModule {
    fun getSessionCount(): Int
    fun startSession(from: Int): MeshtasticSessionSubcomponent
    fun startBacklog(from: Int)
    fun popBacklog(): MeshtasticSessionSubcomponent?
    fun stopSession(from: Int)
    fun handlePackets(): Completable
    fun handshake(): Completable
    fun connect(): Completable
    fun disconnect(): Completable
    fun getConnection(): Flowable<ConnectionState>
}