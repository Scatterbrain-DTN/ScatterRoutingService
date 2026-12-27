package net.ballmerlabs.uscatterbrain.network.bluetoothLE

import android.app.AlarmManager
import android.bluetooth.*
import android.bluetooth.le.AdvertisingSetCallback
import android.content.Context
import android.os.Build
import io.reactivex.Completable
import java.util.concurrent.locks.ReentrantLock
import java.lang.reflect.WildcardType
import java.lang.reflect.Type
import java.lang.reflect.ParameterizedType
import org.mockito.stubbing.Answer
import org.mockito.Mockito.RETURNS_DEFAULTS
import io.reactivex.Observable
import io.reactivex.Maybe
import io.reactivex.Flowable
import io.reactivex.Single
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.plugins.RxJavaPlugins
import net.ballmerlabs.scatterproto.*
import net.ballmerlabs.uscatterbrain.ScatterbrainThreadFactory
import net.ballmerlabs.uscatterbrain.db.entities.DbMessage
import net.ballmerlabs.uscatterbrain.db.entities.HashlessScatterMessage
import net.ballmerlabs.uscatterbrain.db.entities.MerkleBundle
import net.ballmerlabs.uscatterbrain.db.entities.MerkleDao
import net.ballmerlabs.uscatterbrain.db.entities.MerkleInsertCond
import net.ballmerlabs.uscatterbrain.mock.DaggerFakeRoutingServiceComponent
import net.ballmerlabs.uscatterbrain.mock.FakeRoutingServiceComponent
import net.ballmerlabs.uscatterbrain.mock.network.bluetoothle.FakeGattServerConnectionSubcomponent
import net.ballmerlabs.uscatterbrain.mock.network.bluetoothle.MockCachedLeConnection
import net.ballmerlabs.uscatterbrain.mock.network.bluetoothle.MockLeState
import net.ballmerlabs.uscatterbrain.mock.network.wifidirect.MockWifiDirectBroadcastReceiver
import net.ballmerlabs.uscatterbrain.mock.util.MockRouterPreferences
import net.ballmerlabs.uscatterbrain.mock.util.mockLoggerGenerator
import net.ballmerlabs.uscatterbrain.network.LibsodiumInterface
import net.ballmerlabs.uscatterbrain.network.proto.UpgradePacket
import net.ballmerlabs.uscatterbrain.network.proto.getHashUuid
import net.ballmerlabs.uscatterbrain.util.MockFirebaseWrapper
import net.ballmerlabs.uscatterbrain.util.getBogusRxBleDevice
import net.ballmerlabs.uscatterbrain.util.logger
import net.ballmerlabs.uscatterbrain.util.toBytes
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import scatterbrain.Bootstrap
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.*
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class AdvertiserTest {
    init {
        System.setProperty("jna.library.path", "/opt/homebrew/lib")
        logger = mockLoggerGenerator
    }


    private val scheduler = RxJavaPlugins.createSingleScheduler(ScatterbrainThreadFactory("test-single"))
    private val ioScheduler = RxJavaPlugins.createIoScheduler(ScatterbrainThreadFactory("test-io"))

    private lateinit var disposable: CompositeDisposable

    @Mock
    private lateinit var manager: BluetoothManager

    @Mock
    private lateinit var alarmmanager: AlarmManager

    private lateinit var preferences: MockRouterPreferences

    private lateinit var advertiser: AdvertiserImpl
    lateinit var leState: MockLeState

    @Mock
    private lateinit var context: Context

    private lateinit var fakeRoutingServiceComponent: FakeRoutingServiceComponent
    private lateinit var fakeGattServerConnection: FakeGattServerConnectionSubcomponent

    init {
        logger = mockLoggerGenerator
    }

    private fun setupModule(): FakeRoutingServiceComponent {
        preferences = MockRouterPreferences()
        val fake =  DaggerFakeRoutingServiceComponent.builder()
            .applicationContext(context)
            .wifiP2pManager(mock { })
            .rxBleClient(mock {  })
            .packetOutputStream(ByteArrayOutputStream())
            .packetInputStream(ByteArrayInputStream(byteArrayOf()))
            .wifiDirectBroadcastReceiver(MockWifiDirectBroadcastReceiver(mock { }))
            .mockPreferences(preferences)
            .bluetoothManager(manager)
            .wifiManager(mock {  })
            .build()!!
        fakeGattServerConnection =  fake.gattConnectionBuilder()
            .gattServer(mock {  })
            .timeoutConfiguration(mock {  })
            .build() as FakeGattServerConnectionSubcomponent
        fakeRoutingServiceComponent = fake
        return fake
    }

    private fun reInit() {
        disposable = CompositeDisposable()
        setupModule()
        leState = MockLeState(
            serverConnection = fakeGattServerConnection
        )
        advertiser = AdvertiserImpl(
            context = context,
            firebase = MockFirebaseWrapper(),
            leState = { leState },
            manager = manager,
            wakeLockProvider = mock {  },
            advertiseScheduler = scheduler,
            timeoutScheduler = scheduler,
            databaseScheduler = ioScheduler,
            wifiDirectBroadcastReceiver = MockWifiDirectBroadcastReceiver(mock()),
            client = mock { },
            preferences = mock {  },
            database = mock {
                on { merkleDao() } doReturn mock(defaultAnswer = merkleDaoDefaults()) { }
            }
        )
    }

    @Before
    fun init() {
        MockitoAnnotations.openMocks(this)
        reInit()
    }

    @After
    fun cleanup() {
        Mockito.validateMockitoUsage()
        disposable.dispose()
    }

    @Test
    fun shrinkUkes() {
        val a: BluetoothAdapter = mock {
            on { leMaximumAdvertisingDataLength } doReturn 20
        }
        manager = mock {
            on { adapter } doReturn a
        }
        reInit()

        val ukes = mutableMapOf<UUID, UpgradePacket>()
        var s = 0.toLong()
        for (x in 0..40) {
            val packet = UpgradePacket.newBuilder(Bootstrap.Role.UKE)
                .setProvides(Provides.BLE)
                .setSessionID(1)
                .setFrom(UUID.randomUUID())
                .build()!!
            val uuid = UUID.randomUUID()
            s += uuid.toBytes().size
            s += packet.packet.toByteArray().size
            ukes[uuid] = packet
        }
        assert(s > 20)

        val packet = advertiser.shrinkUkes(ukes)
        assert(packet.packet.toByteArray().size < 20)
    }

    @Test
    fun getLuid() {
        val luid = advertiser.getRawLuid()
        val hash = advertiser.getHashLuid()
        assertNotEquals(luid, hash)
        assertEquals(getHashUuid(luid), hash)
    }

    @Test
    fun randomizeAndRemove() {
        val luid = UUID.randomUUID()

        val fakeConnection =  fakeGattServerConnection.transaction()
            .connection(
                MockCachedLeConnection(
                ioScheduler = ioScheduler,
                bleDevice = getBogusRxBleDevice("ff:ff:ff:ff:ff:ff"),
                state = leState,
                leAdvertiser = advertiser,
                luid = luid,
                channelNotif = InputStreamObserver(8000)
            )
            )
            .luid(luid)
            .device(mock {  })
            .build()!!

        leState.connectionCache[luid] = fakeConnection
        val hash = advertiser.getHashLuid()
        advertiser.randomizeLuidAndRemove()

        advertiser.awaitNotBusy()
            .mergeWith(Completable.timer(10, TimeUnit.SECONDS).andThen(
                Completable.fromAction {
                advertiser.isAdvertising.onNext(Pair(Optional.of(mock {  }), AdvertisingSetCallback.ADVERTISE_SUCCESS))
                advertiser.advertisingDataUpdated.onNext(AdvertisingSetCallback.ADVERTISE_SUCCESS)
            }))
            .blockingAwait()
        assertNotEquals(hash, advertiser.getHashLuid())

    }
}

/**
 * Default answer for a mocked MerkleDao: every method returns an empty or neutral value
 * derived from its generic return type instead of null
 */
private fun merkleDaoDefaults(): Answer<Any> {
    val lock = ReentrantLock()

    fun rawType(t: Type): Class<*>? = when (t) {
        is Class<*> -> t
        is ParameterizedType -> t.rawType as? Class<*>
        is WildcardType -> rawType(t.upperBounds.first())
        else -> null
    }

    fun valueFor(t: Type): Any? {
        val raw = rawType(t) ?: return null
        return when {
            raw == MerkleBundle::class.java -> MerkleBundle.emptyRoot()
            raw == ReentrantLock::class.java -> lock
            raw == java.lang.Long::class.java || raw == java.lang.Long.TYPE -> 0L
            raw == java.lang.Integer::class.java || raw == Integer.TYPE -> 0
            raw == java.lang.Boolean::class.java || raw == java.lang.Boolean.TYPE -> false
            raw == String::class.java -> ""
            raw == ByteArray::class.java -> ByteArray(0)
            Set::class.java.isAssignableFrom(raw) -> emptySet<Any>()
            Map::class.java.isAssignableFrom(raw) -> emptyMap<Any, Any>()
            Collection::class.java.isAssignableFrom(raw) -> emptyList<Any>()
            else -> null
        }
    }

    return Answer { inv ->
        val type = inv.method.genericReturnType
        val arg = (type as? ParameterizedType)?.actualTypeArguments?.firstOrNull()
        when (rawType(type)) {
            Completable::class.java -> Completable.complete()
            Maybe::class.java -> Maybe.empty<Any>()
            Flowable::class.java -> Flowable.empty<Any>()
            Observable::class.java -> Observable.empty<Any>()
            Single::class.java -> arg?.let(::valueFor)?.let { Single.just(it) }
                ?: Single.error<Any>(UnsupportedOperationException("no default for ${inv.method}"))
            else -> valueFor(type) ?: RETURNS_DEFAULTS.answer(inv)
        }
    }
}
