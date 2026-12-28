package net.ballmerlabs.uscatterbrain.network.bluetoothLE.server

import android.bluetooth.BluetoothGattService
import java.util.UUID

class ServerConfig(
        private val serviceList: MutableMap<UUID, BluetoothGattService> = HashMap()
) {
    fun addService(service: BluetoothGattService): ServerConfig {
        serviceList[service.uuid] = service
        return this
    }

    fun getServices(): Map<UUID, BluetoothGattService> {
        return serviceList
    }
}