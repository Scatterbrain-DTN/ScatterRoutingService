package net.ballmerlabs.uscatterbrain.network.wifidirect

import android.content.BroadcastReceiver
import android.net.wifi.p2p.WifiP2pGroup
import io.reactivex.Completable
import io.reactivex.Maybe
import io.reactivex.Observable
import io.reactivex.Single
import net.ballmerlabs.uscatterbrain.WifiGroupSubcomponent
import java.util.UUID

/**
 * dagger2 interface for WifiDirectBroadcastReceiver
 */
interface WifiDirectBroadcastReceiver {

    /**
     * @return Observable emitting WifiP2pInfo
     */
    fun observeConnectionInfo(): Observable<WifiDirectInfo>

    /**
     * Perform an explicit cast from this object to a regular BroadcastReceiver
     */
    fun asReceiver(): BroadcastReceiver

    /**
     * Gets the current wifi direct group subcomponent, including the GroupHandle object used for
     * running transactions. Returns empty maybe if the group is not created or connected. This
     * function's Maybe will not complete until either a group is created or the timeout is reached.
     *
     * @param timeout: after this timeout gives up and returns empty maybe
     */
    fun getCurrentGroup(timeout: Long): Maybe<WifiGroupSubcomponent>

    /**
     * Gets the current wifi direct group subcomponent, including the GroupHandle object used for
     * running transactions. Returns empty maybe if the group is not created or connected
     */
    fun getCurrentGroup(): Maybe<WifiGroupSubcomponent>

    /**
     * Create a group subcomponent using an UpgradePacket. This does not physically create or connect to a
     * group, this must be done separately.
     *
     * @param band the wifi band (from FakeWifiP2pConfig) that this group is created on
     * @param groupInfo: WifiP2pGroup from the created group
     * @param connectionInfo: WifiDirectInfo from the created group's connection
     * @param selfLuid: Our own hashed luid. This remains the same even after our luid changes
     *
     * @return Single returning the group handle
     */
    fun createCurrentGroup(
        band: Int, groupInfo: WifiP2pGroup, connectionInfo: WifiDirectInfo, selfLuid: UUID
    ): Single<WifiGroupSubcomponent>

    /**
    * Create a group subcomponent using an UpgradePacket. This does not physically create or connect to a
    * group, this must be done separately.
    *
     * @param packet bootstrap request sent by the remote peer
     *
     * @return Single returning the group handle
    */
    fun createCurrentGroup(packet: WifiDirectBootstrapRequest): Single<WifiGroupSubcomponent>

    /**
     * Removes the current group handle, disconnecting from the physical wifi connection and
     * disposing of all server handling threads/observables
     *
     * @return completable completing when group is disconnected
     */
    fun removeCurrentGroup(): Completable

    /**
     * Wraps an single, ignoring wifi direct events while the single is not completed.
     * This is so the wifi direct group won't be automatically removed while a connection or other
     * operation is in progress
     *
     * @param connection single to wrap
     *
     * @return the same single as parameter
     */
    fun <T> wrapConnection(connection: Single<T>): Single<T>

    fun connectionPending(pending: Boolean): Completable
}