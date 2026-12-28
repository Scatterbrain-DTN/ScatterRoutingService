package net.ballmerlabs.uscatterbrain.mock.network.wifidirect

import android.content.BroadcastReceiver
import android.net.wifi.p2p.WifiP2pGroup
import com.jakewharton.rxrelay2.BehaviorRelay
import io.reactivex.Completable
import io.reactivex.Maybe
import io.reactivex.Observable
import io.reactivex.Single
import net.ballmerlabs.uscatterbrain.WifiGroupSubcomponent
import net.ballmerlabs.uscatterbrain.network.wifidirect.WifiDirectBootstrapRequest
import net.ballmerlabs.uscatterbrain.network.wifidirect.WifiDirectBroadcastReceiver

import net.ballmerlabs.uscatterbrain.network.wifidirect.WifiDirectInfo
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class MockWifiDirectBroadcastReceiver(private val broadcastReceiver: BroadcastReceiver):
    WifiDirectBroadcastReceiver {

    val connectionInfoRelay = BehaviorRelay.create<WifiDirectInfo>()
    private val ignoreShutdown = AtomicBoolean(false)


    override fun createCurrentGroup(
        band: Int,
        groupInfo: WifiP2pGroup,
        connectionInfo: WifiDirectInfo,
        selfLuid: UUID
    ): Single<WifiGroupSubcomponent> {
        return Single.error(NotImplementedError())
    }

    override fun removeCurrentGroup(): Completable {
        return Completable.complete()
    }

    override fun connectionPending(pending: Boolean): Completable {
        return Completable.complete()
    }

    override fun <T> wrapConnection(connection: Single<T>): Single<T> {
        return connection
            .doOnSubscribe { ignoreShutdown.set(true) }
            .doFinally { ignoreShutdown.set(false) }
    }

    override fun getCurrentGroup(): Maybe<WifiGroupSubcomponent> {
        return Maybe.empty()
    }

    override fun createCurrentGroup(packet: WifiDirectBootstrapRequest): Single<WifiGroupSubcomponent> {
        return Single.error(NotImplementedError())
    }

    override fun observeConnectionInfo(): Observable<WifiDirectInfo> {
        return connectionInfoRelay
    }

    override fun asReceiver(): BroadcastReceiver {
        return broadcastReceiver
    }

    override fun getCurrentGroup(timeout: Long): Maybe<WifiGroupSubcomponent> {
        return Maybe.empty()
    }
}