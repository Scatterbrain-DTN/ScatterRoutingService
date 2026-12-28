package net.ballmerlabs.uscatterbrain.mock.network.bluetoothle

import dagger.Binds
import dagger.Module
import dagger.Subcomponent
import net.ballmerlabs.uscatterbrain.GattServerTransactionScope
import net.ballmerlabs.uscatterbrain.ServerTransactionSubcomponent
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.server.transactions.ServerResponseTransaction
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.server.transactions.ServerResponseTransactionImpl

@GattServerTransactionScope
@Subcomponent(modules = [FakeServerTransactionSubcomponent.ServerTransactionModule::class])
interface FakeServerTransactionSubcomponent: ServerTransactionSubcomponent {
    @Subcomponent.Builder
    interface Builder: ServerTransactionSubcomponent.Builder {
        override fun build(): ServerTransactionSubcomponent
    }

    @Module
    abstract class ServerTransactionModule {
        @Binds
        @GattServerTransactionScope
        abstract fun bindServerResponseTransaction(impl: ServerResponseTransactionImpl): ServerResponseTransaction
    }

    override fun serverResponseTransaction(): ServerResponseTransaction
}