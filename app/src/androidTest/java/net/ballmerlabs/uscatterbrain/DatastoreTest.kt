package net.ballmerlabs.uscatterbrain

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.internal.runner.junit4.AndroidJUnit4ClassRunner
import androidx.test.platform.app.InstrumentationRegistry
import io.reactivex.BackpressureStrategy
import io.reactivex.Completable
import io.reactivex.Flowable
import io.reactivex.Maybe
import io.reactivex.Observable
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.schedulers.Schedulers
import io.reactivex.subjects.PublishSubject
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import net.ballmerlabs.scatterbrainsdk.HandshakeResult
import net.ballmerlabs.scatterbrainsdk.MeshtasticConnectionConfig
import net.ballmerlabs.scatterbrainsdk.ScatterMessage
import net.ballmerlabs.scatterbrainsdk.internal.RouterData
import net.ballmerlabs.scatterproto.DEFAULT_BLOCKSIZE
import net.ballmerlabs.uscatterbrain.db.Datastore
import net.ballmerlabs.uscatterbrain.db.RouterPreferencesImpl
import net.ballmerlabs.uscatterbrain.db.ScatterbrainDatastore
import net.ballmerlabs.uscatterbrain.db.ScatterbrainDatastoreImpl
import net.ballmerlabs.uscatterbrain.db.entities.DbMessage
import net.ballmerlabs.uscatterbrain.db.entities.DiskFile
import net.ballmerlabs.uscatterbrain.db.entities.GlobalHash
import net.ballmerlabs.uscatterbrain.db.entities.HashlessScatterMessage
import net.ballmerlabs.uscatterbrain.db.entities.MerkleBundle
import net.ballmerlabs.uscatterbrain.db.entities.MessageFlags
import net.ballmerlabs.uscatterbrain.db.entities.bit
import net.ballmerlabs.uscatterbrain.db.getGlobalHash
import net.ballmerlabs.uscatterbrain.db.migration.Migrate30
import net.ballmerlabs.uscatterbrain.mock.network.bluetoothle.MockAdvertiser
import net.ballmerlabs.uscatterbrain.mock.network.bluetoothle.MockLeState
import net.ballmerlabs.uscatterbrain.network.LibsodiumInterface
import net.ballmerlabs.uscatterbrain.network.compare
import net.ballmerlabs.uscatterbrain.network.proto.IdentityPacket
import net.ballmerlabs.uscatterbrain.network.wifidirect.WifiDirectRadioModule
import net.ballmerlabs.uscatterbrain.scheduler.ScatterbrainScheduler
import net.ballmerlabs.uscatterbrain.util.toBytes
import okio.ByteString.Companion.decodeHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.BitSet
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeoutException
import scatterbrain.Transfer
import kotlin.concurrent.withLock

@RunWith(AndroidJUnit4ClassRunner::class)
class DatastoreTest {

    private lateinit var ctx: Context
    private lateinit var datastore: ScatterbrainDatastore
    private lateinit var database: Datastore
    private val scheduler = RxJavaPlugins.createIoScheduler(ScatterbrainThreadFactory("test"))
    private var fakeMessageVal: Long = 0

    @Rule
    @JvmField
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        Datastore::class.java.canonicalName!!,
        FrameworkSQLiteOpenHelperFactory()
    )

    @ExperimentalCoroutinesApi
    @Before
    fun init() {
        fakeMessageVal = 0
        ctx = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(ctx, Datastore::class.java)
            .openHelperFactory(RequerySQLiteOpenHelperFactory())
            .fallbackToDestructiveMigration()
            .build()


            //    database.clearAllTables()

        val prefs = RouterPreferencesImpl(
            ctx.dataStore
        )

        datastore = ScatterbrainDatastoreImpl(
            ctx,
            database,
            scheduler,
            scheduler,
            prefs,
            { object : ScatterbrainScheduler {
                override fun start() {

                }

                override fun deleteMeshtasticConfig(): Completable {
                    return Completable.complete()
                }

                override fun getMeshtasticConfig(): Maybe<MeshtasticConnectionConfig> {
                    return Maybe.empty()
                }

                override fun stop(): Boolean {
                    return true
                }

                override fun pauseScan() {

                }

                override fun unpauseScan() {

                }

                override fun broadcastRouterData(data: RouterData) {
                    TODO("Not yet implemented")
                }

                override fun broadcastTransactionResult(transactionStats: HandshakeResult): Completable {
                    return Completable.complete()
                }

                override fun acquireWakelock() {

                }

                override fun releaseWakeLock() {

                }

                override fun setMeshtasticConfig(config: MeshtasticConnectionConfig): Completable {
                    return Completable.complete()
                }
                override fun authorizeDesktop(
                    fingerprint: ByteArray,
                    authorize: Boolean,
                ): Completable {
                    return Completable.complete()
                }

                override fun startDesktopServer(name: String): Completable {
                    return Completable.complete()
                }

                override fun confirmIdentityImport(handle: UUID, identity: UUID): Completable {
                    return Completable.complete()
                }

                override fun stopDesktopServer() {

                }

                override fun broadcastIdentities(identities: List<IdentityPacket>): Completable {
                    return Completable.complete()
                }

                override fun broadcastMessages(messages: List<DbMessage>): Completable {
                    return Completable.complete()
                }

                override val isDiscovering: Boolean
                    get() = true
                override val isPassive: Boolean
                    get() = false

            } },
            BroadcasterImpl(ctx),
            MockAdvertiser(),
            MockLeState()
        )
        database.clearAllTables()
    }

    @Test
    fun bundleInsert() {

        // root (depth 0) -> single leaf; bit 0 of the key is 0 so it hangs off childOne
        val key = testKey(1, 2)
        val leaf = insertNode(key, keyBits)
        insertNode(ByteArray(0), 0, childOne = leaf)


        val root = database.merkleDao().getRootSync()
        println("got size $root")
        assertNotNull( root)
    }


    @Test
    fun insertMessage() {
        val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(1))
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        assertEquals(1, datastore.getApiMessages("fmef").blockingGet().size)
        assertEquals(0, database.merkleDao().getDirty().blockingGet().size)
        val root = database.merkleDao().getRootSync()
        assertNotNull(database.merkleDao().getRootSync())

        assertEquals(
            1,
            database.merkleDao().getMessagesForBundleRecursive(root!!.id!!).blockingGet().size
        )
    }


    @Test
    fun deleteMessage() {
        val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(1))
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        val root = database.merkleDao().getRootSync()
        assertNotNull(database.merkleDao().getRootSync())

        val message = database.scatterMessageDao().getAllMessages()[0]

        assertEquals(
            1,
            database.merkleDao().getMessagesForBundleRecursive(root!!.id!!).blockingGet().size
        )

        database.scatterMessageDao().delete(message).blockingAwait()

        assertEquals(
            0,
            database.merkleDao().getMessagesForBundleRecursive(root.id!!).blockingGet().size
        )

    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun insertMessageHash() {
        val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(1, 2, 3))
            .setApplication("fmef")
            .build()
        for (x in 0..1) {
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }
        val message = datastore.getTopRandomMessages(1, listOf()).blockingFirst()
        println("globalhash ${message.entity!!.message.fileGlobalHash.toHexString()}")
        val size = datastore.getApiMessages("fmef").blockingGet().size
        println("size $size")
        assertEquals(1, size)
        assertEquals(0, database.merkleDao().getDirty().blockingGet().size)
        val root = database.merkleDao().getRootSync()!!
//
//        val file = File(ctx.externalCacheDir!!.path + "/output.sqlite")
//        val datastoreFile = File(database.openHelper.readableDatabase.path!!)
//        val f = datastoreFile.inputStream()
//        f.copyTo(file.outputStream())
//
//        println("output: $file")
        
        assertNotNull(root)

        assertEquals(
            1,
            database.merkleDao().getMessagesForBundleRecursive(root.id!!).blockingGet().size
        )
    }


    @Test
    fun getDirtyNodes() {
        val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(0, 2, 4))
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()

        val root = database.merkleDao().getDefaultRoot().blockingGet()
        val dirty = database.merkleDao().getDirtyNodes(root.id!!).blockingGet()

        assertEquals(0, dirty.size)
    }

    /**
     * Regression: a message whose freshly inserted (still unhashed) merkle leaf is deleted
     * before the next rehash — as trimDatastore()/purge() do, outside the merkle lock — left an
     * orphan leaf with hash == null that the parent then dereferenced
     * (`bundles.map { v -> v.hash!! }` in MerkleDao).
     */
    @Test
    fun merkleRehashAfterUnhashedLeafMessageDeleted() {
        for (x in 0..<8) {
            val apiMessage = ScatterMessage.Builder.newInstance(ctx, UUID.randomUUID().toBytes())
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }
        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        // New message -> new chain of bundles with hash == null, not yet rehashed.
        val apiMessage = ScatterMessage.Builder.newInstance(ctx, UUID.randomUUID().toBytes())
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()

        // Delete it before any rehash, the way trimDatastore does.
        val newest = database.scatterMessageDao().getAllMessages().maxBy { v -> v.messageID!! }
        database.scatterMessageDao().delete(newest).blockingAwait()

        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()
        val rehashed = database.merkleDao().getDefaultRoot().blockingGet().hash
        assertNotNull(rehashed)

        // The incrementally rehashed root must match a from-scratch rebuild of the same messages.
        datastore.rebuildMerkle().blockingAwait()
        val rebuilt = database.merkleDao().getDefaultRoot().blockingGet().hash
        assertEquals(rebuilt!!.toList(), rehashed!!.toList())
    }

    /** Control: with no deletions, incremental rehash must match a from-scratch rebuild. */
    @Test
    fun merkleRehashMatchesRebuildWithoutDeletion() {
        for (x in 0..<9) {
            val apiMessage = ScatterMessage.Builder.newInstance(ctx, UUID.randomUUID().toBytes())
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }
        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()
        val rehashed = database.merkleDao().getDefaultRoot().blockingGet().hash

        datastore.rebuildMerkle().blockingAwait()
        val rebuilt = database.merkleDao().getDefaultRoot().blockingGet().hash
        assertEquals(rebuilt!!.toList(), rehashed!!.toList())
    }

    /**
     * Concurrency regression: messages trimmed from another thread while rehashes run must not
     * crash the rehash, and the settled tree must match a from-scratch rebuild.
     */
    @Test
    fun merkleRehashConcurrentWithMessageDeletion() {
        val total = 48
        for (x in 0..<total) {
            val apiMessage = ScatterMessage.Builder.newInstance(ctx, UUID.randomUUID().toBytes())
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }

        val toDelete = database.scatterMessageDao().getAllMessages().shuffled().take(total / 2)
        // Deliberately unlocked: the rehash itself must tolerate messages vanishing mid-pass.
        val deleter = Thread {
            for (m in toDelete) {
                database.scatterMessageDao().delete(m).blockingAwait()
            }
        }
        deleter.start()
        while (deleter.isAlive) {
            database.merkleDao().merkleRehash(Schedulers.io()).blockingAwait()
        }
        deleter.join()
        database.merkleDao().merkleRehash(Schedulers.io()).blockingAwait()

        val rehashed = database.merkleDao().getDefaultRoot().blockingGet().hash
        assertNotNull(rehashed)
        assertEquals(total - toDelete.size, database.scatterMessageDao().getAllMessages().size)

        datastore.rebuildMerkle().blockingAwait()
        val rebuilt = database.merkleDao().getDefaultRoot().blockingGet().hash
        assertEquals(rebuilt!!.toList(), rehashed!!.toList())
    }

    /**
     * Purging part of the date range must delete exactly the messages in that range (bounds
     * inclusive), keep the survivors reachable from the merkle root, and leave the root hash
     * up to date without needing a separate rehash.
     */
    @Test
    fun purgePartialRange() {
        for (x in 0..<9) {
            val apiMessage = ScatterMessage.Builder.newInstance(ctx, UUID.randomUUID().toBytes())
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }

        // Spread the messages out at 0, 1000, ... 8000 so the range doesn't depend on insert timing
        val ids = database.scatterMessageDao().getAllMessages().map { m -> m.messageID!! }.sorted()
        assertEquals(9, ids.size)
        ids.forEachIndexed { i, id ->
            database.openHelper.writableDatabase.execSQL(
                "UPDATE messages SET receiveDate = ? WHERE messageID = ?",
                arrayOf<Any>(i * 1000L, id)
            )
        }
        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        // Survivors on both sides of the range
        datastore.purge(Date(3000), Date(5000)).blockingAwait()

        val expected = (ids.take(3) + ids.drop(6)).toSet()
        val remaining = database.scatterMessageDao().getAllMessages()
        assertEquals(expected, remaining.map { m -> m.messageID!! }.toSet())
        assertTrue("survivor lost its bundle", remaining.all { m -> m.bundle != null })

        val root = database.merkleDao().getDefaultRoot().blockingGet()
        val reachable = database.merkleDao().getMessagesForBundleRecursive(root.id!!).blockingGet()
        assertEquals(expected, reachable.map { m -> m.messageID!! }.toSet())

        // Deliberately no rehash here: purge itself is responsible for it
        assertNotNull(root.hash)
        datastore.rebuildMerkle().blockingAwait()
        val rebuilt = database.merkleDao().getDefaultRoot().blockingGet().hash
        assertEquals("stale root hash after purge", rebuilt!!.toList(), root.hash!!.toList())
    }

    /** A file message that was purged must be stored again when a peer sends it again. */
    @Test
    fun purgedFileMessageCanBeReceivedAgain() {
        val file = File.createTempFile("test", "jpeg", ctx.cacheDir)
        file.writeBytes(UUID.randomUUID().toBytes())
        val apiMessage = ScatterMessage.Builder.newInstance(file)
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()

        // Capture what a peer would send, then start over with an empty datastore
        val sent = datastore.getTopRandomMessages(1, listOf()).blockingFirst()
        assertTrue(sent.toDisk)
        val packets = sent.sequencePackets.filter { p -> !p.isEnd }.toList().blockingGet()
        datastore.clear()

        fun receive() = datastore.insertMessage(
            WifiDirectRadioModule.BlockDataStream(
                sent.headerPacket,
                Flowable.fromIterable(packets),
                datastore.cacheDir
            )
        ).blockingAwait()

        receive()
        assertEquals(1, database.scatterMessageDao().getAllMessages().size)

        datastore.purge(Date(0), Date(Long.MAX_VALUE)).blockingAwait()
        assertEquals(0, database.scatterMessageDao().getAllMessages().size)

        receive()
        assertEquals(
            "purged message was discarded as a duplicate",
            1,
            database.scatterMessageDao().getAllMessages().size
        )
    }

    @Test
    fun merkleTopRandomMany() {
        val size = 16
        for (x in 0..<size) {
            val apiMessage = ScatterMessage.Builder.newInstance(ctx, UUID.randomUUID().toBytes())
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }

        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        val root = database.merkleDao().getDefaultRoot().blockingGet()


        val get = database.merkleDao().getTopRandomExcludingHash(root.id!!, 200, listOf()).blockingGet()

        assertEquals(size, get.size)

        val getroot = database.merkleDao().getTopRandomExcludingHash(root.id!!, 200, listOf(root.hash!!)).blockingGet()

        assertEquals(0, getroot.size)

    }

    @Test
    fun merkleTopRandom() {
        val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(0, 2, 4))
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()

        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        var root = database.merkleDao().getDefaultRoot().blockingGet()
        val messages = database.merkleDao().getTopRandomExcludingHash(root.id!!, 200, listOf<ByteArray>()).blockingGet()

        assertEquals(1, messages.size)

        val apiMessage2 = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(0, 2, 8))
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage2, DEFAULT_BLOCKSIZE, "").blockingAwait()

        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        root = database.merkleDao().getDefaultRoot().blockingGet()

        val remote = PublishSubject.create<ByteArray>()

        val iter = database.merkleDao().getHubs(root,  remote.toFlowable(BackpressureStrategy.BUFFER),).hubs
            .doOnNext { i -> remote.onNext(UUID.randomUUID().toBytes()) }
            .doFinally { remote.onComplete() }
            .toList().blockingGet()


        //println("got hubs ${iter.size}")

        val control = database.scatterMessageDao().getTopRandomExcludingHash(100, listOf()).blockingGet()
        assertEquals(2, control.size)

        val control2 = database.scatterMessageDao().getTopRandomExcludingHash(100, listOf(control[1].message.fileGlobalHash)).blockingGet()

        assertEquals(1, control2.size)

        val messages2 = database.merkleDao().getTopRandomExcludingHash(root.id!!, 100, listOf<ByteArray>()).blockingGet()
        assertEquals(2, messages2.size)

        val testBundles = database.merkleDao().getAllBundles()

        val excludeBundles = database.merkleDao().testBundlesExcludingHash(listOf(iter[1].bundle.hash!!, iter[2].bundle.hash!!))

        println("testBundles = ${testBundles.size} excludeBundles = ${excludeBundles.size}")

        val messages3 = database.merkleDao().getTopRandomExcludingHash(root.id!!, 100, listOf(iter[1].bundle.hash!!)).blockingGet()
        for (m in messages3) {
            println(m)
        }
        assertEquals(1, messages3.size)
    }


    @Test
    fun rehashMemory() {

        initTest()
        fakeMessageVal = 0

        val recursive = database.merkleDao()
            .getBundlesRecursive(database.merkleDao().getDefaultRoot().blockingGet().id!!)


        val test = database.merkleDao().getAllBundles()

        assertEquals(test.size, recursive.size)

        val newbundles = database.merkleDao().getAllBundles()
        println(newbundles.map { v -> v.hash!!.toHexString() })
        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()


        val newbundlesafter = database.merkleDao().getAllBundles()
        println(newbundlesafter.map { v -> v.hash!!.toHexString() })
        assertEquals(newbundles.size, newbundlesafter.size)

        val newroot = database.merkleDao().getRootSync()

        assertNotNull(newroot)

        database.clearAllTables()
        initTest()

        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        val oldbundles = database.merkleDao().getAllBundles()

        val oldroot = database.merkleDao().getRootSync()

        assertNotNull(oldroot)

        assertEquals(newroot!!.hash!!.toHexString(), oldroot!!.hash!!.toHexString())

    }


    /** Bundle ids of the trie built by [buildTestTrie], plus the message keys it holds. */
    private class TestTrie(
        val keys: List<ByteArray>,
        val root: Long,
        val x: Long,
        val y: Long,
        val a: Long,
        val b: Long,
        val c: Long,
        val d: Long,
    )

    private val keyBytes = getGlobalHash(listOf()).size
    private val keyBits = keyBytes * Byte.SIZE_BITS

    /** A message key with the given bit positions set (LSB-first within each byte, as MerkleDao.bit()). */
    private fun testKey(vararg bits: Int): ByteArray = ByteArray(keyBytes).also { k ->
        for (p in bits) k[p ushr 3] = (k[p ushr 3].toInt() or (1 shl (p and 7))).toByte()
    }

    private fun insertNode(
        key: ByteArray,
        depth: Int,
        childOne: Long? = null,
        childTwo: Long? = null,
    ): Long = database.merkleDao().insertBundleEntity(
        MerkleBundle(key = key, depth = depth, childOne = childOne, childTwo = childTwo)
    ).blockingGet()

    /**
     * Root hash of the old uncompressed tree (one node per bit level, leaves at depth keyBits)
     * for [keys]. Independent reference for checking that the Patricia trie hashes the same.
     */
    private fun oldTreeHash(keys: List<ByteArray>, depth: Int = 0): ByteArray {
        val inputs = if (depth == keyBits) {
            keys
        } else {
            keys.groupBy { k -> bit(k, depth) }.values.map { v -> oldTreeHash(v, depth + 1) }
        }
        return LibsodiumInterface.merkleHash(inputs.sortedWith { l, r -> l.compare(r) })
    }

    /**
     * Builds this Patricia trie by hand (bit 0 -> childOne, bit 1 -> childTwo) and hashes it
     * bottom-up with rehashBundle:
     *
     *               root (depth 0)
     *              /              \
     *        x (depth 3)        y (depth 9)
     *         /      \           /       \
     *        a        b         c         d       leaves, depth keyBits
     *     key()   key(3)     key(0)   key(0, 9)
     */
    private fun buildTestTrie(): TestTrie {
        val ka = testKey()
        val kb = testKey(3)
        val kc = testKey(0)
        val kd = testKey(0, 9)

        // children first: FKs, and childOne/childTwo are unique
        val a = insertNode(ka, keyBits)
        val b = insertNode(kb, keyBits)
        val c = insertNode(kc, keyBits)
        val d = insertNode(kd, keyBits)
        val x = insertNode(ka, 3, childOne = a, childTwo = b)
        val y = insertNode(kc, 9, childOne = c, childTwo = d)
        val root = insertNode(ByteArray(0), 0, childOne = x, childTwo = y)

        insertFakeMessage(a, ka)
        insertFakeMessage(b, kb)
        insertFakeMessage(c, kc)
        insertFakeMessage(d, kd)

        for (id in listOf(a, b, c, d, x, y, root)) {
            database.merkleDao().rehashBundle(id)
        }
        return TestTrie(listOf(ka, kb, kc, kd), root, x, y, a, b, c, d)
    }

    @Test
    fun childrenSize() {
        val trie = buildTestTrie()

        database.merkleDao().merkleRehashDisk(Schedulers.single()).blockingAwait()

        // x, y, a, b, c, d
        assertEquals(6, database.merkleDao().getBundle(trie.root).children)
    }


    @Test
    fun childrenSizeInMemory() {
        val trie = buildTestTrie()

        database.merkleDao().merkleRehashUnlocked(Schedulers.single()).blockingAwait()

        // x, y, a, b, c, d
        assertEquals(6, database.merkleDao().getBundle(trie.root).children)
    }

    fun initTest() {
        buildTestTrie()
    }

    fun insertFakeMessage(parent: Long?, key: ByteArray? = null) {
        val body = ByteBuffer.allocate(Long.SIZE_BYTES).apply {
            putLong(fakeMessageVal)
        }.array()
        fakeMessageVal++
        val globalHash = key ?: getGlobalHash(listOf(body))
        val b = database.scatterMessageDao().insertMessage(DbMessage(
            message = HashlessScatterMessage(
                body = body,
                application = "test",
                sig = null,
                sessionid = 0,
                extension = "test",
                sendDate = Date().time,
                receiveDate = Date().time,
                fileGlobalHash = globalHash,
                fileSize = 0,
                packageName = "test",
                bundle = parent
            ),
            recipient_fingerprints = listOf(),
            identity_fingerprints = listOf(),
            file = DiskFile(
                GlobalHash(globalHash, "",),
                messageHashes = listOf()
            ),
            flags = listOf()
        )).blockingGet()
    }

    @Test
    fun getNextHub() {
        val trie = buildTestTrie()
        val dao = database.merkleDao()

        // Patricia nodes are never single-child chains, so the next hub of a node is itself
        for (id in listOf(trie.root, trie.x, trie.y, trie.a, trie.b, trie.c, trie.d)) {
            assertEquals(id, dao.getNextHub(id)!!.id)
        }

        // Same root hash as the old uncompressed tree holding the same messages
        assertEquals(oldTreeHash(trie.keys).toList(), dao.getRootSync()!!.hash!!.toList())

        val remote = PublishSubject.create<ByteArray>()
        val hubs = dao.getHubs(
            dao.getRootSync(),
            remote.toFlowable(BackpressureStrategy.BUFFER)
        ).hubs
            .doOnNext { remote.onNext(UUID.randomUUID().toBytes()) }
            .doFinally { remote.onComplete() }
            .toList().blockingGet()

        for (item in hubs) {
            println(item)
        }
        // Every trie node is a hub, in DFS order with childOne first
        assertEquals(
            listOf(trie.root, trie.x, trie.a, trie.b, trie.y, trie.c, trie.d),
            hubs.map { v -> v.bundle.id }
        )
        assertEquals(true, hubs.last().last)
    }



    @Test
    fun duplicateRoot() {
        val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(1, 2, 3))
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()

        val root = database.merkleDao().getRootSync()!!

        assertNotNull(root)
    }


    @Test
    fun rebuildMerkle() {
        val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(1, 2, 3))
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()

        datastore.rebuildMerkle().blockingAwait()

        assertNotNull(database.merkleDao().getDefaultRoot().blockingGet().hash)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun insertMessageReverse() {

        val count = 4
        for (x in 0..count) {
            val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(x.toByte(), 2, 3))
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }

        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        val root = database.merkleDao().getRootSync()!!

        assertNotNull(root)

        assertEquals(
            count + 1,
            database.merkleDao().getMessagesForBundleRecursive(root.id!!).blockingGet().size
        )

        val firstSize = datastore.getTopRandomMessages(1000, listOf()).toList().blockingGet()

        val firstBundles = database.merkleDao().getAllBundles()

        database.clearAllTables()

        for (x in count downTo 0) {
            val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(x.toByte(), 2, 3))
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }

        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        var prev = database.merkleDao().getDefaultRoot().blockingGet()
        for (x in 0..10) {
            val rand = database.merkleDao().getDefaultRoot().blockingGet()
            assertEquals(prev.id, rand.id)
            prev = rand
        }


        val secondBundles = database.merkleDao().getAllBundles()

        assertEquals(firstBundles.size, secondBundles.size)

       // assertEquals(firstBundles.map { v -> v.hash!!.toHexString() }, secondBundles.map { v -> v.hash!!.toHexString() } )

        val secondSize = datastore.getTopRandomMessages(1000, listOf()).toList().blockingGet()

        val secondHashes = secondSize.map { v -> getGlobalHash(v.headerPacket.hashList) }
            .sortedWith { v, n -> v.compare(n) }
            .map { v -> v.toHexString() }
            .joinToString(", ")
        val firstHashes = firstSize.map { v -> getGlobalHash(v.headerPacket.hashList) }
            .sortedWith { v, n -> v.compare(n) }
            .map { v -> v.toHexString() }
            .joinToString(", ")
        println("firstHashes $firstHashes")
        println("secondHashes $secondHashes")

        assertEquals(firstSize.size, secondSize.size)

        val root2 = database.merkleDao().getRootSync()!!

        val diff = firstBundles.toSet().intersect(secondBundles.toSet())
        assertEquals(setOf<MerkleBundle>(), diff)
        assertNotNull(root2)
        assert(!root.dirty)
        assertNotNull(root.hash)
        assertNotEquals(0, root.hash!!.size)
        val dirty = database.merkleDao().getDirty().blockingGet()
        assertEquals(0, dirty.size)

        val root1hash = root.hash
        val root2hash = root2.hash

        println("root1=${root1hash!!.toHexString()} root2=${root2hash!!.toHexString()}")

        assert(root1hash.contentEquals(root2hash))
    }


    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun insertMessageReverseLastByte() {

        val count = 0xf
        for (x in 0..count) {
            val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(0xf, 2, 3, x.toByte()))
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }

        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        val root = database.merkleDao().getRootSync()!!

        assertNotNull(root)

        assertEquals(
            count + 1,
            database.merkleDao().getMessagesForBundleRecursive(root.id!!).blockingGet().size
        )

        val firstSize = datastore.getTopRandomMessages(1000, listOf()).toList().blockingGet()

        val firstBundles = database.merkleDao().getAllBundles()

        database.clearAllTables()

        for (x in count downTo 0) {
            val apiMessage = ScatterMessage.Builder.newInstance(ctx, byteArrayOf(0xf, 2, 3, x.toByte()))
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }

        database.merkleDao().merkleRehash(Schedulers.single()).blockingAwait()

        var prev = database.merkleDao().getDefaultRoot().blockingGet()
        for (x in 0..10) {
            val rand = database.merkleDao().getDefaultRoot().blockingGet()
            assertEquals(prev.id, rand.id)
            prev = rand
        }


        val secondBundles = database.merkleDao().getAllBundles()

        assertEquals(firstBundles.size, secondBundles.size)

        // assertEquals(firstBundles.map { v -> v.hash!!.toHexString() }, secondBundles.map { v -> v.hash!!.toHexString() } )

        val secondSize = datastore.getTopRandomMessages(1000, listOf()).toList().blockingGet()

        val secondHashes = secondSize.map { v -> getGlobalHash(v.headerPacket.hashList) }
            .sortedWith { v, n -> v.compare(n) }
            .map { v -> v.toHexString() }
            .joinToString(", ")
        val firstHashes = firstSize.map { v -> getGlobalHash(v.headerPacket.hashList) }
            .sortedWith { v, n -> v.compare(n) }
            .map { v -> v.toHexString() }
            .joinToString(", ")
        println("firstHashes $firstHashes")
        println("secondHashes $secondHashes")

        assertEquals(firstSize.size, secondSize.size)

        val root2 = database.merkleDao().getRootSync()!!

        val diff = firstBundles.toSet().intersect(secondBundles.toSet())
        assertEquals(setOf<MerkleBundle>(), diff)
        assertNotNull(root)
        assert(!root.dirty)
        assertNotNull(root.hash)
        assertNotEquals(0, root.hash!!.size)
        val dirty = database.merkleDao().getDirty().blockingGet()
        assertEquals(0, dirty.size)

        val root1hash = root.hash
        val root2hash = root2.hash

        println("root1=${root1hash!!.toHexString()} root2=${root2hash!!.toHexString()}")

        assert(root1hash.contentEquals(root2hash))
    }

    @Test
    fun bitwiseEquivalencePrinciple() {
        for (y in 0..4) {
            val hash = byteArrayOf(y.toByte(), 2, 3)

            val buf = BitSet.valueOf(hash)

            for (x in 0 until hash.size * Byte.SIZE_BITS) {
                val test = if (database.merkleDao().testBitmask(hash, x.toLong())) {
                    0
                } else {
                    1
                }
                val test2 = if (database.merkleDao().isChildOne(hash, x.toLong())!!) {
                    0
                } else {
                    1
                }
                val control = if (buf.get(x)) {
                    1
                } else {
                    0
                }
                println("get $test $test2 $control")
                assertEquals(control, test)
                assertEquals(control, test2)
            }
        }

        for (h in listOf("f2", "fd")) {
            val hash = h.decodeHex().toByteArray()
            val buf = BitSet.valueOf(hash)

            val testBits = mutableListOf<Int>()
            val controlBits = mutableListOf<Int>()
            val test2Bits = mutableListOf<Int>()
            for (x in 0 until hash.size * Byte.SIZE_BITS) {
                val test = if (database.merkleDao().testBitmask(hash, x.toLong())) {
                    0
                } else {
                    1
                }
                val hex = database.merkleDao().testBitmaskHex(hash, x)
                val test2 = if (database.merkleDao().isChildOne(hash, x.toLong())!!) {
                    0
                } else {
                    1
                }
                val control = if (buf.get(x)) {
                    1
                } else {
                    0
                }

                println("get $test $test2 $control hex=$hex")
                test2Bits.add(test2)
                testBits.add(test)
                controlBits.add(control)
            }

            assertEquals(controlBits, test2Bits)
            assertEquals(controlBits, testBits)
        }

    }

    @Test
    fun insertMessageWithFile() {
        val file = File.createTempFile("test", "jpeg", ctx.cacheDir)
        file.outputStream().write(byteArrayOf(1))
        val apiMessage = ScatterMessage.Builder.newInstance(file)
            .setApplication("fmef")
            .build()
        datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        assertEquals(1, datastore.getApiMessages("fmef").blockingGet().size)
        assertEquals(0, database.merkleDao().getDirty().blockingGet().size)
        val root = database.merkleDao().getRootSync()

        assertEquals(
            1,
            database.merkleDao().getMessagesForBundleRecursive(root!!.id!!).blockingGet().size
        )

    }

    @Test
    fun insertAndDeleteMessage() {
        for (x in 0..5) {
            val file = File.createTempFile("test", "jpeg", ctx.cacheDir)
            file.outputStream().write(byteArrayOf(1))
            val apiMessage = ScatterMessage.Builder.newInstance(file)
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
            val m = datastore.getApiMessages("fmef").blockingGet()
            assert(m.size == 1)
            datastore.deleteMessage(m[0]).blockingAwait()
            assert(datastore.getApiMessages("fmef").blockingGet().size == 0)
            assertEquals(0, database.merkleDao().getDirty().blockingGet().size)
        }
    }

    @Test
    @Throws(TimeoutException::class)
    fun pruneWorks() {
        val before = Date()
        val size = 10
        for (x in 0 until size) {
            val file = File.createTempFile("test", "jpeg", ctx.cacheDir)
            file.outputStream().write(byteArrayOf(x.toByte()))
            val apiMessage = ScatterMessage.Builder.newInstance(file)
                .setApplication("fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "").blockingAwait()
        }
        assert(datastore.getApiMessages("fmef").blockingGet().size == size)
        datastore.trimDatastore(before, 0, 11).blockingAwait()
        assert(datastore.getApiMessages("fmef").blockingGet().size == size)
        datastore.trimDatastore(Date(), 0, 11).blockingAwait()
        assert(datastore.getApiMessages("fmef").blockingGet().isEmpty())
    }


    @Test
    @Throws(TimeoutException::class)
    fun pruneWorksApi() {
        val size = 10
        for (x in 0 until size) {
            val file = File.createTempFile("test", "jpeg", ctx.cacheDir)
            file.outputStream().write(byteArrayOf(x.toByte()))
            val apiMessage = ScatterMessage.Builder.newInstance(file)
                .setApplication("com.fmef")
                .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "com.fmef")
                .blockingAwait()
        }
        assert(datastore.getApiMessages("com.fmef").blockingGet().size == size)
        datastore.trimDatastore("com.blerf", 0).blockingAwait()
        assert(datastore.getApiMessages("com.fmef").blockingGet().size == 10)
        datastore.trimDatastore("com.fmef", 0).blockingAwait()
        val res = datastore.getApiMessages("com.fmef").blockingGet().size
        println(res)
        assert(res == 0)
    }

    @Test
    fun dbMessageEquiv() {
        val size = 10
        val oldmessage =
            datastore.getTopRandomMessages(size, listOf()).reduce(
                mutableListOf<WifiDirectRadioModule.BlockDataStream>()
            ) { acc, v ->
                acc.add(v)
                acc
            }.blockingGet()
        assertEquals(0, oldmessage.size - 1)
        for (x in 0 until size) {
            val apiMessage =
                ScatterMessage.Builder.newInstance(ctx, ByteBuffer.allocate(Int.SIZE_BYTES).apply {
                    putInt(x)
                }.array())
                    .setApplication("com.fmef")
                    .build()
            datastore.insertAndHashFileFromApi(apiMessage, DEFAULT_BLOCKSIZE, "com.fmef")
                .blockingAwait()
        }

        val streams =
            datastore.getTopRandomMessages(size * 4, listOf())
                .reduce(
                    mutableListOf<WifiDirectRadioModule.BlockDataStream>()
                ) { acc, v ->
                    acc.add(v)
                    acc
                }.blockingGet()
        assertEquals(size, streams.size - 1)

        val messages = datastore.getApiMessages("com.fmef").blockingGet()
        assertEquals(size, messages.size)

        Observable.fromIterable(streams)
            .flatMapCompletable { v -> datastore.insertMessage(v) }
            .blockingAwait()


        val messages2 = datastore.getApiMessages("com.fmef").blockingGet()
        assertEquals(size, messages2.size)
    }

    /**
     * Migrate30 (29 -> 30): bundles is recreated with key/depth, old tree rows are dropped,
     * messages survive with their bundle link cleared, and the rebuild flag is raised.
     * Then the migrated database must accept Patricia inserts and produce the old tree's root hash.
     */
    @Test
    fun migrate29To30() {
        val dbName = "migration-test-30"
        ctx.deleteDatabase(dbName)
        val keys = listOf(testKey(), testKey(5), testKey(0, 7))

        helper.createDatabase(dbName, 29).use { db ->
            // a fake old-style tree: root (1) -> child (2)
            db.execSQL("INSERT INTO bundles (id, hash, childOne, childTwo) VALUES (1, ?, 2, NULL)", arrayOf<Any?>(ByteArray(16)))
            db.execSQL("INSERT INTO bundles (id, hash, childOne, childTwo) VALUES (2, ?, NULL, NULL)", arrayOf<Any?>(ByteArray(16)))
            for ((i, k) in keys.withIndex()) {
                db.execSQL(
                    "INSERT INTO globalhash (globalhash, filePath, uuid) VALUES (?, ?, ?)",
                    arrayOf<Any?>(k, "/dev/null/$i", UUID.randomUUID().toString())
                )
                db.execSQL(
                    "INSERT INTO messages (body, application, sig, sessionid, extension, userFilename, " +
                            "mimeType, sendDate, receiveDate, fileGlobalHash, bundle) " +
                            "VALUES (NULL, 'test', NULL, 0, '', 'f$i', 'application/octet-stream', 0, 0, ?, 2)",
                    arrayOf<Any?>(k)
                )
            }
        }

        Migrate30.pending = false
        // validates the result against schemas/30.json
        helper.runMigrationsAndValidate(dbName, 30, true, Migrate30()).use { db ->
            db.query("SELECT COUNT(*) FROM bundles").use { c ->
                c.moveToFirst()
                assertEquals(0, c.getInt(0))
            }
            db.query("SELECT bundle FROM messages").use { c ->
                assertEquals(keys.size, c.count)
                while (c.moveToNext()) assertTrue(c.isNull(0))
            }
        }
        assertTrue(Migrate30.pending)

        // the migrated database works with the new trie code
        val migrated = Room.databaseBuilder(ctx, Datastore::class.java, dbName)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .addMigrations(Migrate30())
            .build()
        try {
            val dao = migrated.merkleDao()
            assertNull(dao.getRootSync())
            dao.getLock().withLock {
                for (m in dao.getMessagesLimitOffset(64, 0)) {
                    dao.insert(m.fileGlobalHash, m.messageID!!)
                }
            }
            val root = dao.getRootSync()
            assertNotNull(root)
            assertEquals(0, root!!.depth)
            assertEquals(oldTreeHash(keys).toList(), root.hash!!.toList())
        } finally {
            migrated.close()
            ctx.deleteDatabase(dbName)
            // static: left set, every later ScatterbrainDatastoreImpl in this process starts an async rebuild
            Migrate30.pending = false
        }
    }

    private fun insertFlaggedMessage(vararg flags: Int): Long {
        val body = ByteBuffer.allocate(Long.SIZE_BYTES).apply { putLong(fakeMessageVal++) }.array()
        val globalHash = getGlobalHash(listOf(body))
        val m = database.scatterMessageDao().insertMessage(DbMessage(
            message = HashlessScatterMessage(
                body = body,
                application = "test",
                sig = null,
                sessionid = 0,
                extension = "test",
                sendDate = Date().time,
                receiveDate = Date().time,
                fileGlobalHash = globalHash,
                fileSize = 0,
                packageName = "test",
            ),
            recipient_fingerprints = listOf(),
            identity_fingerprints = listOf(),
            file = DiskFile(GlobalHash(globalHash, ""), messageHashes = listOf()),
            flags = flags.map { f -> MessageFlags(flagKey = f) }
        )).blockingGet()
        val dao = database.merkleDao()
        dao.getLock().withLock { dao.insert(globalHash, m.messageID!!) }
        return m.messageID!!
    }

    @Test
    fun getTopRandomExcludingHashFiltersOnAnyFlag() {
        val plaintext = Transfer.MessageFlag.PLAINTEXT_VALUE
        val meshtastic = Transfer.MessageFlag.FORWARD_MESHTASTIC_VALUE
        val none = insertFlaggedMessage()
        val p = insertFlaggedMessage(plaintext)
        val m = insertFlaggedMessage(meshtastic)
        val both = insertFlaggedMessage(plaintext, meshtastic)

        val dao = database.merkleDao()
        val root = dao.getRootSync()!!
        fun ids(flag: List<Int>?) = dao.getTopRandomExcludingHash(root.id!!, 100, listOf(), flag)
            .blockingGet()
            .map { v -> v.message.messageID!! }
            .toSet()

        assertEquals(setOf(none, p, m, both), ids(null))
        assertEquals(setOf(m, both), ids(listOf(meshtastic)))
        // two flags: any match, no duplicates (this was "row value misused" with INTERSECT)
        assertEquals(setOf(p, m, both), ids(listOf(plaintext, meshtastic)))
        assertEquals(3, dao.getTopRandomExcludingHash(root.id!!, 100, listOf(), listOf(plaintext, meshtastic))
            .blockingGet().size)
        // empty list matches nothing (this was a syntax error)
        assertEquals(setOf<Long>(), ids(listOf()))
    }
}
