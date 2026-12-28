package net.ballmerlabs.uscatterbrain.mock.network.bluetoothle

import io.reactivex.Completable
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.Advertiser
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

class MockAdvertiser : Advertiser {
    val luid = AtomicReference(UUID.randomUUID())
    override fun getRawLuid(): UUID {
        return luid.get()
    }

    override fun getHashLuid(): UUID {
        return luid.get()
    }

    override fun awaitNotBusy(): Completable {
        return Completable.complete()
    }

    override fun setBusy(busy: Boolean) {

    }

    override fun startAdvertise(luid: UUID): Completable {
        return Completable.complete()
    }

    override fun stopAdvertise(): Completable {
        return Completable.complete()
    }

    override fun setAdvertisingLuid(): Completable {
        return Completable.complete()
    }

    override fun setAdvertisingLuid(luid: UUID): Completable {
        return Completable.complete()
    }

    override fun checkForget(luid: UUID): Boolean {
        return true
    }

    override fun forget(luid: UUID) {

    }

    override fun randomizeLuidAndRemove() {

    }

    override fun setRandomizeTimer(minutes: Int) {

    }
}