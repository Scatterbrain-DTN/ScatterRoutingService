package net.ballmerlabs.uscatterbrain.network.bluetoothLE.server

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import com.jakewharton.rxrelay2.PublishRelay
import com.polidea.rxandroidble2.RxBleDevice
import io.reactivex.Completable
import io.reactivex.Flowable
import io.reactivex.Observable
import net.ballmerlabs.uscatterbrain.network.bluetoothLE.server.transactions.ServerResponseTransaction
import java.util.UUID

interface GattServerConnection{

    val gattServerCallback: BluetoothGattServerCallback

    fun initializeServer(config: ServerConfig): Completable

    fun getOnNotification(mac: String): Observable<Int>

    fun setupNotifications(
            characteristic: BluetoothGattCharacteristic,
            notifications: Flowable<ByteArray>,
            isIndication: Boolean,
            device: RxBleDevice
    ): Flowable<ByteArray>

    fun setupIndication(ch: UUID, indications: Flowable<ByteArray>, device: RxBleDevice): Completable

    fun getEvents(): Observable<ServerResponseTransaction>

    fun getMtu(address: String): Int
    fun setOnDisconnect(device: String, func: () -> Unit)

    fun resetMtu(address: String)
    fun forceMtu(address: String, mtu: Int)

    fun clearMtu()

    fun server(): BluetoothGattServer

    fun dispose()

    open class Output<T> {
        open val valueRelay: PublishRelay<T> = PublishRelay.create()
        val errorRelay: PublishRelay<Throwable> = PublishRelay.create()
        fun hasObservers(): Boolean {
            return valueRelay.hasObservers() || errorRelay.hasObservers()
        }

    }

    enum class Operation {
        CHARACTERISTIC_READ,
        CHARACTERISTIC_WRITE,
        DESCRIPTOR_READ,
        DESCRIPTOR_WRITE
    }

    companion object {
        val CLIENT_CONFIG = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}