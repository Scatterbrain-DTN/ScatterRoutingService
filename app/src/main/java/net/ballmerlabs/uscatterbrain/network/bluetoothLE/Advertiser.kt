package net.ballmerlabs.uscatterbrain.network.bluetoothLE

import android.app.PendingIntent
import com.goterl.lazysodium.interfaces.GenericHash
import io.reactivex.Completable
import net.ballmerlabs.uscatterbrain.network.LibsodiumInterface
import net.ballmerlabs.uscatterbrain.util.toBytes
import java.security.SecureRandom
import java.util.UUID

interface Advertiser {
    fun getRawLuid(): UUID

    fun getHashLuid(): UUID

    fun awaitNotBusy(): Completable

    fun setBusy(busy: Boolean)

    /**
     * Stats LE advertise on scatterbrain UUID
     * This should run offloaded on the adapter until stopAdvertise is called
     */
    fun startAdvertise(luid: UUID): Completable

    /**
     * Stops LE advertise
     */
    fun stopAdvertise(): Completable

    /**
     * Changes the luid value set in the scan response data to the current luid
     * @return completable
     */
    fun setAdvertisingLuid(): Completable

    /**
     * Changes the luid value sent in the scan response data
     * @param luid
     * @return completable
     */
    fun setAdvertisingLuid(luid: UUID = getHashLuid()): Completable

    fun checkForget(luid: UUID): Boolean

    fun forget(luid: UUID)

    /**
     * If the current luid has been around for LUID_RANDOMIZE_DELAY, randomize it
     * @return true if luid was randomized
     */
    fun randomizeLuidIfOld(): Boolean

    fun randomizeLuidAndRemove()

    fun setRandomizeTimer(minutes: Int)
    fun getAlarmIntent(): PendingIntent
    companion object {
        val LUID_DATA = UUID.fromString("0000FC87-0000-1000-8000-00805F9B34FB")
        val MERKLE_DATA = UUID.fromString("5878403B-C8AB-4F00-9E23-5DFDF35C3FC5")

        /** Bytes of the root tag advertised in MERKLE_DATA */
        const val ROOT_TAG_SIZE = 8

        private val random = SecureRandom()

        /**
         * To avoid passive observers identifying our router across luid randmizes
         * by the merkle hash, we salt using our current luid.
         *
         * This does not fully protect against a hostile entity connecting and learning
         * our merkle hash, but it does self-heal after the hash changes in future
         */
        fun rootTag(root: ByteArray?, advertisedLuid: UUID): ByteArray {
            if (root == null) {
                return ByteArray(ROOT_TAG_SIZE).also { random.nextBytes(it) }
            }
            val key = advertisedLuid.toBytes()
            val out = ByteArray(GenericHash.BLAKE2B_BYTES_MIN)
            if (LibsodiumInterface.sodium.crypto_generichash(
                    out, out.size, root, root.size.toLong(), key, key.size
                ) != 0
            ) {
                throw IllegalStateException("failed to compute root tag")
            }
            return out.copyOf(ROOT_TAG_SIZE)
        }
    }
}