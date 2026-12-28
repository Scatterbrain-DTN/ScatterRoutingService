package net.ballmerlabs.uscatterbrain.mock.network.wifidirect

import io.reactivex.Single
import net.ballmerlabs.uscatterbrain.network.wifidirect.PortSocket
import net.ballmerlabs.uscatterbrain.network.wifidirect.ServerSocketManager
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MockServerSocketManager @Inject constructor(): ServerSocketManager {
    override fun getServerSocket(): Single<PortSocket> {
        return Single.error(NotImplementedError())
    }
}