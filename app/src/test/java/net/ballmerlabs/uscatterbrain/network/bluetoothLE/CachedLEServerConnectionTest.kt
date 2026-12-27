package net.ballmerlabs.uscatterbrain.network.bluetoothLE

import android.bluetooth.BluetoothGattCharacteristic
import android.os.Build
import com.polidea.rxandroidble2.RxBleDevice
import io.reactivex.Completable
import io.reactivex.Flowable
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.subjects.PublishSubject
import net.ballmerlabs.scatterproto.uuid2bytes
import net.ballmerlabs.uscatterbrain.ScatterbrainThreadFactory
import net.ballmerlabs.uscatterbrain.mock.network.bluetoothle.MockLeState
import net.ballmerlabs.uscatterbrain.mock.util.mockLoggerGenerator
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.server.GattServerConnection
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.server.transactions.ServerResponseTransaction
import net.ballmerlabs.uscatterbrain.network.proto.AckPacket
import net.ballmerlabs.uscatterbrain.util.logger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class CachedLEServerConnectionTest {
    init {
        System.setProperty("jna.library.path", "/opt/homebrew/lib")
        logger = mockLoggerGenerator
    }

    private val timeoutScheduler =
        RxJavaPlugins.createSingleScheduler(ScatterbrainThreadFactory("test-timeout"))
    private val callbackScheduler =
        RxJavaPlugins.createSingleScheduler(ScatterbrainThreadFactory("test-callback"))

    private var server: CachedLEServerConnectionImpl? = null

    @After
    fun cleanup() {
        server?.dispose()
        timeoutScheduler.shutdown()
        callbackScheduler.shutdown()
    }

    /**
     * A GATT failure on one packet must fail only that packet's serverNotify, and quickly
     * (not via the 36 s cookie timeout), and must not end the LUID's queue: the next
     * packet on the same LUID is still sent and completes.
     */
    @Test
    fun gattFailureIsScopedToOnePacket() {
        val channelUuid = UUID.randomUUID()
        val luid = UUID.randomUUID()
        val device = mock<RxBleDevice> { on { macAddress } doReturn "ff:ff:ff:ff:ff:ff" }
        val gattCharacteristic = mock<BluetoothGattCharacteristic> { on { uuid } doReturn channelUuid }
        val channel = BluetoothLERadioModuleImpl.LockedCharacteristic(gattCharacteristic, 0)
        val state = MockLeState(channels = ConcurrentHashMap(mapOf(channelUuid to channel)))

        val events = PublishSubject.create<ServerResponseTransaction>()
        val indicationCalls = AtomicInteger()
        val connection = mock<GattServerConnection> {
            on { getEvents() } doReturn events
            on { getMtu(any()) } doReturn 185
            on { setupIndication(any(), any(), any()) } doAnswer { inv ->
                val bytes = inv.getArgument<Flowable<ByteArray>>(1)
                if (indicationCalls.getAndIncrement() == 0) {
                    Completable.error(IllegalStateException("gatt returned 133"))
                } else {
                    bytes.ignoreElements()
                }
            }
        }
        val advertiser = mock<Advertiser> { on { getHashLuid() } doReturn UUID.randomUUID() }

        server = CachedLEServerConnectionImpl(
            connection,
            state,
            mock(),
            timeoutScheduler,
            callbackScheduler,
            advertiser,
        )

        // client claims the channel for its luid (registration runs on callbackScheduler)
        events.onNext(mock {
            on { operation } doReturn GattServerConnection.Operation.CHARACTERISTIC_WRITE
            on { uuid } doReturn channelUuid
            on { value } doReturn uuid2bytes(luid)
            on { remoteDevice } doReturn device
            on { characteristic } doReturn gattCharacteristic
            on { sendReply(any(), any()) } doReturn Completable.complete()
        })

        val packet = AckPacket.newBuilder(true).setMessage("test").build()

        val first = server!!.serverNotify(packet, luid, device).test()
        assertTrue("first serverNotify did not terminate", first.await(5, TimeUnit.SECONDS))
        first.assertError { err -> err is IllegalStateException && err.message == "gatt returned 133" }

        val second = server!!.serverNotify(packet, luid, device).test()
        assertTrue("second serverNotify did not terminate", second.await(5, TimeUnit.SECONDS))
        second.assertComplete()

        assertEquals(2, indicationCalls.get())
        // the session survived the failure, so its channel is still held
        assertTrue(channel.isLocked())
    }
}
