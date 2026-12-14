package net.ballmerlabs.uscatterbrain.network.meshtastic

import io.reactivex.Completable
import io.reactivex.Maybe
import io.reactivex.Single
import net.ballmerlabs.scatterbrainsdk.ConnectedDevice
import net.ballmerlabs.scatterbrainsdk.MeshtasticConnectionConfig

interface MeshtasticConnectionProvider {
    fun connectBinderAsync(config: MeshtasticConnectionConfig)
    fun getConnection(): Maybe<MeshtasticConnectionSubcomponent>
    fun awaitConnection(): Single<MeshtasticConnectionSubcomponent>
    fun getConnectedDevices(): Single<List<ConnectedDevice>>
    fun disconnect(): Completable
}