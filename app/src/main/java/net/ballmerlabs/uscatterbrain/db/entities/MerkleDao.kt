package net.ballmerlabs.uscatterbrain.db.entities

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.concurrent.AtomicInt
import io.reactivex.BackpressureStrategy
import io.reactivex.Completable
import io.reactivex.Flowable
import io.reactivex.FlowableEmitter
import io.reactivex.Observable
import io.reactivex.Scheduler
import io.reactivex.Single
import io.reactivex.subjects.CompletableSubject
import net.ballmerlabs.uscatterbrain.db.HubResponse
import net.ballmerlabs.uscatterbrain.db.MerkleElement
import net.ballmerlabs.uscatterbrain.db.MerkleNode
import net.ballmerlabs.uscatterbrain.network.LibsodiumInterface
import net.ballmerlabs.uscatterbrain.network.compare
import net.ballmerlabs.uscatterbrain.util.QueueSubject
import net.ballmerlabs.uscatterbrain.util.scatterLog
import okio.withLock
import java.util.concurrent.locks.ReentrantLock

fun bit(k: ByteArray, pos: Int) = (k[pos ushr 3].toInt() ushr (pos and 7)) and 1

fun firstDiff(a: ByteArray, b: ByteArray, limit: Int): Int? {
    var byte = 0
    while (byte * 8 < limit) {
        val x = (a[byte].toInt() xor b[byte].toInt()) and 0xFF
        if (x != 0) {
            val pos = byte * 8 + Integer.numberOfTrailingZeros(x)   // LSB-first: lowest set bit
            return if (pos < limit) pos else null
        }
        byte++
    }
    return null
}

fun virtualHash(child: MerkleBundle, fromDepth: Int): ByteArray {
    var h = child.hash ?: throw IllegalStateException("bundle ${child.id} has no hash")
    repeat(child.depth - fromDepth) { h = LibsodiumInterface.merkleHash(h) }
    return h
}

@Dao
abstract class MerkleDao {
    private val log by scatterLog()

    private val lock = ReentrantLock()


    @Query("SELECT * FROM messages WHERE bundle = :id ORDER BY fileGlobalHash ASC")
    abstract fun getMessagesForBundle(id: Long): List<HashlessScatterMessage>


    @Query("SELECT * FROM messages ORDER BY fileGlobalHash LIMIT :limit OFFSET :offset")
    abstract fun getMessagesLimitOffset(limit: Int, offset: Int): List<HashlessScatterMessage>

    @Query(
        """
        WITH RECURSIVE
            child(hash, level) AS (
                SELECT hash, 0 FROM bundles WHERE hash = :parent
                UNION ALL
                SELECT bundles.hash, child.level + 1 FROM bundles 
                JOIN child ON bundles.childOne = child.hash
                ORDER BY 2
            )
        SELECT * FROM bundles WHERE hash = (SELECT hash FROM child)
    """
    )
    abstract fun getMerkleBundleUnderLimitRecursive(
        parent: ByteArray,
    ): Single<MerkleBundle>

    @Query(
        """
        UPDATE bundles SET childOne = CASE WHEN :childHash >> :pos & 1 == 1 
            THEN :child
            ELSE childOne
        END, childTwo = CASE WHEN :childHash << :pos | 1 == 0 
            THEN :child
            ELSE childTwo
        END WHERE id = :self
        """
    )
    abstract fun updateParentFromHash(
        childHash: ByteArray,
        pos: Int,
        child: Long,
        self: Long,
    ): Completable

    @Query("UPDATE bundles SET hash = :hash WHERE id = :self")
    abstract fun setBundleHash(hash: ByteArray, self: Long): Completable

    @Query(
        """
        WITH RECURSIVE
            parent(id) AS (
                select id from bundles where id = :id
                UNION ALL
                SELECT childOne FROM bundles, parent WHERE bundles.id = parent.id 
                UNION ALL
                SELECT childTwo FROM bundles, parent WHERE bundles.id = parent.id
        )
        SELECT * FROM messages where bundle IN parent
    """
    )
    abstract fun getMessagesForBundleRecursive(id: Long): Single<List<HashlessScatterMessage>>


    @Query(
        """
        WITH RECURSIVE
            parent(id) AS (
                select id from bundles where id = :id
                UNION ALL
                SELECT childOne FROM bundles, parent WHERE bundles.id = parent.id 
                UNION ALL
                SELECT childTwo FROM bundles, parent WHERE bundles.id = parent.id
        )
        SELECT * FROM bundles, parent where bundles.id = parent.id
    """
    )
    abstract fun getBundlesRecursive(id: Long): List<MerkleBundle>

    @Query(
        """
        SELECT bundles.* FROM bundles, bundles AS parent 
        WHERE (parent.childOne = bundles.id OR parent.childTwo = bundles.id) AND bundles.hash != :hash
        AND (parent.childOne = :id OR parent.childTwo = :id)
        """
    )
    abstract fun getSiblingsExcludingHash(id: Long, hash: ByteArray): Single<List<MerkleBundle>>

    @Transaction
    @Query(
        """
        WITH RECURSIVE
            parent(id) AS (
                select id from bundles where id = :id AND hash NOT IN (:hashes)
                UNION ALL
                SELECT childOne FROM bundles AS child, parent 
                WHERE child.id = parent.id 
                AND (SELECT hash from bundles WHERE id = child.childOne) NOT IN (:hashes)
                UNION ALL
                SELECT childTwo FROM bundles AS child, parent 
                WHERE child.id = parent.id 
                AND (SELECT hash FROM bundles WHERE id = child.childTwo) NOT IN (:hashes)
        )
        SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash
            WHERE bundle IN parent
            AND (:flag IS NULL OR (SELECT COUNT(*) FROM (SELECT(:flag) INTERSECT SELECT flagKey FROM message_flags WHERE parentMessage = messageID)) > 0)
            AND (:fileSize IS NULL OR fileSize <= :fileSize)
            ORDER BY shareCount ASC, ABS(RANDOM()) % (fileSize / :jitter + 1) ASC LIMIT :count
    """
    )
    abstract fun getTopRandomExcludingHash(
        id: Long,
        count: Int,
        hashes: List<ByteArray>,
        flag: List<Int>? = null,
        fileSize: Long? = null,
        jitter: Int = 4096,
    ): Single<List<DbMessage>>

    @Query("SELECT * FROM bundles WHERE hash NOT IN (:hashes)")
    abstract fun testBundlesExcludingHash(hashes: List<ByteArray>): List<MerkleBundle>

    fun getDefaultRoot(): Single<MerkleBundle> {
        return getRootsRandom().flatMapObservable { v -> Observable.fromIterable(v) }
            .firstElement()
            .switchIfEmpty(Single.defer {
                val bundle = MerkleBundle(
                    hash = null,
                    depth = 0,
                    dirty = true,
                    key = byteArrayOf()
                )
                insertBundleEntity(bundle).map { id ->
                    log.e("creating root $id")
                    bundle.apply {
                        this.id = id
                    }
                }
            })

    }


    fun getRootsRandom(): Single<List<MerkleBundle>> {
        return lock.withLock {
            val root = getRootSync()
            if (root != null) {
                Single.just(listOf(root))
            } else {
                Single.just(listOf())
            }
        }
    }

    @Insert
    abstract fun insertBundleEntity(bundles: List<MerkleBundle>): Single<List<Long>>

    @Insert
    abstract fun insertBundleEntitySync(bundles: List<MerkleBundle>): List<Long>

    @Query(
        """
        UPDATE bundles SET
            childOne = :child
            WHERE id = :parent
    """
    )
    abstract fun updateParentChildOne(
        parent: Long,
        child: Long,
    )

    @Query(
        """
        UPDATE bundles SET
            childTwo = :child
            WHERE id = :parent
    """
    )
    abstract fun updateParentChildTwo(
        parent: Long,
        child: Long,
    )

    @Query("SELECT hash from bundles")
    abstract fun getAllHashes(): List<ByteArray>

    @Query("UPDATE messages SET bundle = :bundle WHERE messageID = :messageID")
    abstract fun updateBundleForMessage(bundle: Long, messageID: Long)

    fun getInsertionPointWithoutDb(
        hash: ByteArray,
        id: Long,
        pos: Long,
    ): MerkleInsertCond? {
        val childOne = isChildOne(hash, pos) ?: return null
        return MerkleInsertCond(
            parent = id,
            childOne = childOne,
            childTwo = !childOne,
            pos = pos + 1
        )
    }

    @Query("SELECT COUNT(*) FROM messages")
    abstract fun getMessageCount(): Single<Long>

    @Query("SELECT * FROM bundles WHERE id = :id")
    abstract fun getBundle(id: Long): MerkleBundle

    @Query(
        """
        WITH RECURSIVE
       parent(ids, pos) AS (
            SELECT id, 0 FROM bundles WHERE id = :root
            UNION ALL
            SELECT childOne, pos + 1 FROM bundles, parent WHERE parent.ids = bundles.id
            UNION ALL
            SELECT childTwo, pos + 1 FROM bundles, parent WHERE parent.ids = bundles.id
       ) SELECT ids FROM parent INNER JOIN bundles ON bundles.id = ids
        WHERE pos = (SELECT pos FROM parent ORDER BY pos ASC LIMIT 1) AND hash IS NULL AND dirty = '0'
    """
    )
    abstract fun getDirtyNodes(root: Long): Single<List<Long>>

    @Query(
        """
        WITH RECURSIVE
       parent(ids, pos) AS (
            SELECT id, 0 FROM bundles WHERE id = :root
            UNION ALL
            SELECT childOne, pos + 1 FROM bundles, parent WHERE parent.ids = bundles.id 
            AND childTwo IS NULL
            UNION ALL
            SELECT childTwo, pos + 1 FROM bundles, parent WHERE parent.ids = bundles.id
            AND childOne IS NULL
       ) SELECT * FROM bundles INNER JOIN parent ON ids = id ORDER BY POS DESC LIMIT 1
        """
    )
    abstract fun getNextHub(root: Long?): MerkleBundle?

    @Query("SELECT COUNT(*) FROM bundles WHERE hash = :hash")
    abstract fun getByHash(hash: ByteArray): Single<Int>


    class RemoteItem(
        val item: ByteArray?,
    )

    @Query("SELECT * FROM bundles WHERE depth = 0 LIMIT 1")
    abstract fun getRootSync(): MerkleBundle?

    /** The single depth-0 root. Call with getLock() held so two callers can't both create one. */
    fun getOrCreateRoot(): MerkleBundle =
        getRootSync() ?: MerkleBundle.emptyRoot().also { root ->
            root.id = insertBundleEntitySync(listOf(root)).first()
            log.v("creating root ${root.id}")
        }

    private fun insertLeaf(key: ByteArray, msgId: Long): MerkleBundle {
        val leaf = MerkleBundle(key = key, depth = key.size * Byte.SIZE_BITS)
        leaf.id = insertBundleEntitySync(listOf(leaf)).first()
        updateBundleForMessage(leaf.id!!, msgId)
        return leaf
    }

    private fun setSlot(parent: MerkleBundle, childOne: Boolean, child: Long) {
        if (childOne) updateParentChildOne(parent.id!!, child)
        else updateParentChildTwo(parent.id!!, child)
    }

    /**
     * Recompute one node's hash from its current children and messages (same formula as
     * the old merkleRehash).
     * */
    open fun rehashBundle(id: Long) {
        val b = getBundle(id)
        val children = listOfNotNull(getChildOne(id), getChildTwo(id))
        val inputs = children.map { virtualHash(it, b.depth + 1) } +
                getMessagesForBundle(id).map { it.fileGlobalHash }
        if (inputs.isEmpty()) return                     // only an empty root; hash stays null as today
        val hash = LibsodiumInterface.merkleHash(inputs.sortedWith { a, c -> a.compare(c) })
        val size = children.sumOf { it.children.coerceAtLeast(0) + 1 }
        updateBundleHash(hash, id, size)
    }

    /**
     * Insert message [msgId] (already in `messages`) under [newKey] = its fileGlobalHash,
     * then rehash only the path that changed. Caller must hold getLock().
     */
    @Transaction
    open fun insert(newKey: ByteArray, msgId: Long) {
        val keyBits = newKey.size * Byte.SIZE_BITS
        val path = ArrayList<MerkleBundle>()             // ancestors to rehash, root first
        var node = getOrCreateRoot()

        while (true) {
            // 1. SPLIT: newKey leaves node's prefix at bit c (< node.depth).
            //    The root (depth 0) can never get here, so path always has a parent.
            val c = firstDiff(node.key, newKey, node.depth)
            if (c != null) {
                val parent = path.last()
                val inChildOne = bit(newKey, parent.depth) == 0    // the slot we came down through
                val leaf = insertLeaf(newKey, msgId)

                // childOne/childTwo have unique indices: free node's slot before branch points at it
                if (inChildOne) unlinkFromParentChildOne(node.id!!) else unlinkFromParentChildTwo(node.id!!)

                val newIsOne = bit(newKey, c) == 0
                val branch = MerkleBundle(
                    key = newKey,
                    depth = c,
                    childOne = if (newIsOne) leaf.id else node.id,
                    childTwo = if (newIsOne) node.id else leaf.id,
                )
                branch.id = insertBundleEntitySync(listOf(branch)).first()
                setSlot(parent, inChildOne, branch.id!!)

                rehashBundle(leaf.id!!)
                rehashBundle(branch.id!!)                // node's own hash is unchanged
                break
            }

            // 2. SAME KEY: duplicate global hash, add the message to the existing leaf
            if (node.depth == keyBits) {
                updateBundleForMessage(node.id!!, msgId)
                rehashBundle(node.id!!)
                break
            }

            // 3. DESCEND, or hang a new leaf in an empty slot
            path.add(node)
            val goOne = bit(newKey, node.depth) == 0
            val next = if (goOne) node.childOne else node.childTwo
            if (next == null) {
                val leaf = insertLeaf(newKey, msgId)
                setSlot(node, goOne, leaf.id!!)
                rehashBundle(leaf.id!!)
                break
            }
            node = getBundle(next)
        }

        // Rehash ancestors bottom-up
        for (b in path.asReversed()) rehashBundle(b.id!!)
    }

    fun getAllHubs(
        root: MerkleBundle?,
        list: MutableList<ByteArray> = mutableListOf(),
    ): List<ByteArray> {
        if (root?.hash == null)
            return list
        list.add(root.hash!!)
        //      val childOneHub = if (root.childOne != null ) getBundle(root.childOne!!) else null
        //     val childTwoHub = if (root.childTwo != null) getBundle(root.childTwo!!) else null
        val childOneHub = getNextHub(root.childOne)
        val childTwoHub = getNextHub(root.childTwo)
        if (childOneHub != null) {
            //    log.v("getHubs: ${root.id} ${childOneHub.hash?.toHexString()}")
            getAllHubs(childOneHub, list)
        }

        if (childTwoHub != null) {
            //  log.v("getHubs: ${root.id} ${childTwoHub.hash?.toHexString()}")
            getAllHubs(childTwoHub, list)
        }

        return list
    }

    fun getLock(): ReentrantLock {
        return lock
    }
    @OptIn(ExperimentalStdlibApi::class)
    private fun walkHubs(
        node: MerkleBundle,
        remote: QueueSubject<RemoteItem>,
        exclude: MutableList<ByteArray>,
        seen: MutableSet<String>,          // hex of every remote hash received so far
        count: AtomicInt,
        emit: (MerkleElement) -> Unit,
        target: Int?,
    ) {
        val hash = node.hash ?: return
        if (target != null && count.getAndIncrement() >= target) return
        emit(MerkleElement(bundle = node))

        // Take everything that has arrived, not one item matched by position
        while (true) {
            val item = remote.poll()?.item ?: break
            exclude.add(item)
            seen.add(item.toHexString())
        }

        if (hash.toHexString() in seen) {
            log.w("MATCH! on ${hash.toHexString()}")
            return                          // remote already has this whole subtree
        }

        node.childOne?.let { walkHubs(getBundle(it), remote, exclude, seen, count, emit, target) }
        node.childTwo?.let { walkHubs(getBundle(it), remote, exclude, seen, count, emit, target) }
    }

    fun getHubs(
        root: MerkleBundle?,
        remote: Flowable<ByteArray>,
        scheduler: Scheduler,
        limit: Int? = null,
    ): HubResponse {
        if (root == null)
            return HubResponse(
                hubs = Flowable.empty(),
                exclude = Flowable.empty()
            )
        val exclude = mutableListOf<ByteArray>()
        //out.onNext(root)
//        val rs = PublishProcessor.create<RemoteItem>()
//        val p = remote.map { v -> RemoteItem(v) }.publish()
//        p.subscribe(rs)

        val remoteComplete = CompletableSubject.create()
        val rs = QueueSubject<RemoteItem>()
        remote.map { item -> RemoteItem(item) }
            .doFinally {
                remoteComplete.onComplete()
            }
            .subscribe(rs)

        val hubsComplete = CompletableSubject.create()

        val hubs = Flowable.create<MerkleElement>({ obs ->
            lock.withLock {
                val root = getRootSync()
                var pending: MerkleElement? = null
                val emit: (MerkleElement) -> Unit = { e -> pending?.let(obs::onNext); pending = e }
                if (root?.hash != null) {
                    walkHubs(root, rs, exclude, mutableSetOf(), AtomicInt(0), emit, limit)
                }
                pending?.let { obs.onNext(it.copy(last = true)) }
                obs.onComplete()
            }
        }, BackpressureStrategy.BUFFER)
            .concatWith(rs.getOrNull()
                .repeat()
                .takeWhile { v -> v.item?.item != null }
                .map { v -> exclude.add(v.item?.item!!) }
                .ignoreElements()
            )
            //     .doOnNext { v -> log.v("getHubs hubs ${v.id}") }
            .doFinally {
                log.v("getHubs complete!")
                hubsComplete.onComplete()
            }
        return HubResponse(
            hubs = hubs,
            exclude = remoteComplete.andThen(hubsComplete)
                .andThen(Flowable.defer {
                    var next = rs.poll()
                    while (next != null) {
                        next.item?.let(exclude::add)
                        next = rs.poll()
                    }
                    Flowable.fromIterable(exclude)
                })
                .doFinally {
                    log.w("remote completed")
                }

        )
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun getHubs(
        permaRoot: MerkleBundle?,
        root: MerkleBundle?,
        hubs: FlowableEmitter<MerkleElement>,
        remote: QueueSubject<RemoteItem>,
        exclude: MutableList<ByteArray>,
        nextTheirs: MutableSet<String>,
        nextOurs: MutableSet<String>,
        count: AtomicInt = AtomicInt(0),
        scheduler: Scheduler,
        emit: (MerkleElement) -> Unit,
        target: Int? = null
    ) {
        val c = count.getAndIncrement()
        if (root?.hash == null || permaRoot?.hash == null || (target != null && c >= target))
            return
        emit(MerkleElement(bundle = root))

        val item = remote.poll()

        if (item?.item != null)
            exclude.add(item.item)

        val hash = root.hash!!
        //val childOneHub = if (root.childOne != null ) getBundle(root.childOne!!) else null
        //val childTwoHub = if (root.childTwo != null) getBundle(root.childTwo!!) else null
        log.v("comparing hash ${item?.item?.toHexString()}, ${hash.toHexString()}")
        val childOneHub = getNextHub(root.childOne)
        val childTwoHub = getNextHub(root.childTwo)
        if (
            (item?.item != null && item.item.contentEquals(hash)) ||
            nextOurs.contains(item?.item?.toHexString()) ||
            nextOurs.contains(hash.toHexString())
        ) {
            log.w("MATCH! on ${hash.toHexString()}")
            return
        }



        if (item?.item != null) {
            nextOurs.add(item.item.toHexString())
        }


        nextTheirs.add(hash.toHexString())

        if (childOneHub != null) {
            //    log.v("getHubs: ${root.id} ${childOneHub.hash?.toHexString()}")
            getHubs(
                permaRoot,
                childOneHub,
                hubs,
                remote,
                exclude,
                nextTheirs,
                nextOurs,
                count,
                scheduler,
                emit,
                target
            )
        }

        if (childTwoHub != null) {
            //  log.v("getHubs: ${root.id} ${childTwoHub.hash?.toHexString()}")
            getHubs(
                permaRoot,
                childTwoHub,
                hubs,
                remote,
                exclude,
                nextTheirs,
                nextOurs,
                count,
                scheduler,
                emit,
                target
            )
        }


    }

//    private fun getEndHash(root: MerkleBundle, skip: Set<String>): ByteArray? {
//        val childOneHub = getNextHub(root.childOne)
//        val childTwoHub = getNextHub(root.childTwo)
//        var end = root.hash
//        if (childOneHub != null && !skip.contains(childOneHub.hash?.toHexString())) {
//            val h = getEndHash(childOneHub, skip)
//            if (h != null)
//                end = h
//        }
//
//        if (childTwoHub != null && !skip.contains(childTwoHub.hash?.toHexString())) {
//            val h = getEndHash(childTwoHub, skip)
//            if (h != null)
//                end = h
//        }
//
//        return end
//    }


    @Query(
        """
        WITH RECURSIVE
       parent(ids, pos) AS (
            SELECT id, 0 FROM bundles WHERE id = :id
            UNION ALL
            SELECT id, pos + 1 FROM bundles, parent WHERE parent.ids = bundles.childTwo OR parent.ids = bundles.childOne
       ) SELECT ids FROM parent ORDER BY pos ASC LIMIT :limit
    """
    )
    abstract fun getAncestors(id: Long, limit: Int = 500): Single<List<Long>>

    @Query("SELECT * FROM bundles WHERE id = (SELECT childOne from bundles WHERE id = :id)")
    abstract fun getChildOne(id: Long): MerkleBundle?

    @Query("SELECT * FROM bundles WHERE id = (SELECT childTwo from bundles WHERE id = :id)")
    abstract fun getChildTwo(id: Long): MerkleBundle?

    @Query("SELECT * FROM bundles WHERE dirty = '1'")
    abstract fun getDirty(): Single<List<MerkleBundle>>

    @Query("UPDATE bundles SET hash = :hash, children = :size, dirty = '0' WHERE id = :id")
    abstract fun updateBundleHash(hash: ByteArray, id: Long, size: Long)

    @Query("SELECT * FROM bundles")
    abstract fun getAllBundles(): List<MerkleBundle>


    @Update
    abstract fun bulkReplaceBundle(bundles: List<MerkleBundle>)

    open fun merkleRehash(root: Long?, pos: Long = 0) {
//        log.v("merkleRehash root=$root pos=$pos")
        if (root == null) {
            return
        }

        val child1 = getChildOne(root)
        val child2 = getChildTwo(root)
//        log.v("merkleRehash childOne=$child1 childTwo=$child2")

        if ((child1?.children ?: 0) < REHASH_BLOCK_SIZE)
            merkleRehashInMemory(child1?.id)
        else
            merkleRehash(child1?.id, pos = pos + 1)
        if ((child2?.children ?: 0) < REHASH_BLOCK_SIZE )
            merkleRehashInMemory(child2?.id)
        else
            merkleRehash(child2?.id, pos = pos + 1)

        val messages = getMessagesForBundle(root)
        val bundles = getBundlesForBundle(root)
        if (messages.isEmpty() && bundles.isEmpty()) {
            log.e("deleting orphan bundle $root")
            deleteOrphanBundle(root)
            return
        }
        val mhash = messages.map { v -> v.fileGlobalHash }
        // children contribute the old tree's chain node directly below this one (parent depth + 1)
        val parentDepth = getBundle(root).depth
        val bhash = bundles.map { v -> virtualHash(v, parentDepth + 1) }
//        log.v("merkleRehash depth=$pos root=$root")
//        log.v("\tmhash=${mhash.map { v -> v.toHexString() }}")
//        log.v("\tbhash=${bhash.map { v -> v.toHexString() }}")
        val q = bhash + mhash
        val b = q.sortedWith { v, n -> v.compare(n) }
//        log.v("\tcombined=${b.map { v -> v.toHexString() }}")
        val hash = LibsodiumInterface.merkleHash(b)
//        log.v("\tfinal=${hash.toHexString()}")
        val children = bundles.sumOf { v -> v.children }
        updateBundleHash(hash, root, bundles.size + children)
    }

    @Delete
    abstract fun deleteBundle(bundle: MerkleBundle)

    @Query("DELETE FROM bundles WHERE id = :bundle")
    abstract fun deleteBundle(bundle: Long): Int

    @Query("UPDATE bundles SET childOne = NULL WHERE childOne = :id")
    abstract fun unlinkFromParentChildOne(id: Long)

    @Query("UPDATE bundles SET childTwo = NULL WHERE childTwo = :id")
    abstract fun unlinkFromParentChildTwo(id: Long)

    @Transaction
    open fun deleteOrphanBundle(id: Long) {
        unlinkFromParentChildOne(id)
        unlinkFromParentChildTwo(id)
        deleteBundle(id)
    }

    open fun merkleRehashInMemory(memoryTree: MerkleNode?): Boolean {
//        log.v("merkleRehashInMemory memoryTree=$memoryTree")
        if (memoryTree == null) {
            return false
        }
        if (merkleRehashInMemory(memoryTree.childOne)) {
            memoryTree.childOne = null
            memoryTree.bundle.childOne = null
        }
        if (merkleRehashInMemory(memoryTree.childTwo)) {
            memoryTree.childTwo = null
            memoryTree.bundle.childTwo = null
        }

        val root = memoryTree.bundle.id ?: return false
        val messages = getMessagesForBundle(root)
        val bundles = mutableListOf<MerkleBundle>()
        if (memoryTree.childOne?.bundle != null)
            bundles.add(memoryTree.childOne!!.bundle)
        if (memoryTree.childTwo?.bundle != null)
            bundles.add(memoryTree.childTwo!!.bundle)
        if (messages.isEmpty() && bundles.isEmpty()) {
            log.e("deleting orphan bundle ${memoryTree.bundle}")
            deleteOrphanBundle(root)
            return true
        }
        val mhash = messages.map { v -> v.fileGlobalHash }
        // children contribute the old tree's chain node directly below this one (parent depth + 1)
        val bhash = bundles.map { v -> virtualHash(v, memoryTree.bundle.depth + 1) }
//        log.v("merkleRehash root=$root")
//        log.v("\tmhash=${mhash.map { v -> v.toHexString() }}")
//        log.v("\tbhash=${bhash.map { v -> v.toHexString() }}")
        val q = bhash + mhash
        val b = q.sortedWith { v, n -> v.compare(n) }
//        log.v("\tcombined=${b.map { v -> v.toHexString() }}")
        val hash = LibsodiumInterface.merkleHash(b)
//        log.v("\tfinal=${hash.toHexString()}")
        memoryTree.bundle.hash = hash
        memoryTree.bundle.dirty = false
        val children = bundles.sumOf { v -> v.children }
        memoryTree.bundle.children = bundles.size + children
        return false
    }

    open fun merkleRehashInMemory(root: Long?) {
        if (root == null) {
            return
        }

        val bundles = getBundlesRecursive(root)

        val memoryTree = MerkleNode.fromBundles(bundles, root)

        merkleRehashInMemory(memoryTree)
//        println(memoryTree.bundle.hash!!.toHexString())
//        println(bundles.map { v -> v.hash!!.toHexString() })
        bulkReplaceBundle(bundles)
    }

    open fun merkleRehash(scheduler: Scheduler): Completable {
        return getDefaultRoot()
            .flatMapCompletable { r ->
                Completable.fromAction {
                    lock.withLock {
                        if (r.children in 1..REHASH_BLOCK_SIZE)
                            merkleRehashInMemory(r.id!!)
                        else
                            merkleRehash(r.id)
                    }
                }.subscribeOn(scheduler)
            }
    }

    open fun merkleRehashUnlocked(scheduler: Scheduler): Completable {
        return getDefaultRoot()
            .flatMapCompletable { r ->
                Completable.fromAction {
                    log.e("r.children=${r.children} $REHASH_BLOCK_SIZE")
                    merkleRehashInMemory(r.id!!)
                }.subscribeOn(scheduler)
            }
    }

    @Query("DELETE FROM bundles")
    abstract fun clearAllBundles()

    open fun merkleRehashDisk(scheduler: Scheduler): Completable {
        return getDefaultRoot()
            .flatMapCompletable { r ->
                Completable.fromAction {
                    lock.withLock {
                        merkleRehash(r.id)
                    }
                }.subscribeOn(scheduler)
            }
    }

//    private fun rehash(dirty: Long): Completable {
//        return getBundlesForBundle(dirty)
//            .flatMapObservable { v -> Observable.fromIterable(v) }
//            .map { v -> v.hash!! }
//            .mergeWith(
//                getMessagesForBundle(dirty)
//                    .flatMapObservable { v -> Observable.fromIterable(v) }
//                    .map { v -> v.fileGlobalHash })
//            .toList()
//            .flatMapCompletable { hashes ->
//                val hash = LibsodiumInterface.merkleHash(hashes)
//                updateBundleHash(hash, dirty)
//            }.andThen(getAncestors(dirty))
//            .flatMapObservable { ancestors -> Observable.fromIterable(ancestors) }
//


    @Transaction
    @Query(
        """
        SELECT (INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, :pos/8 + 1, 1)), -2, 1)) * 16 
        + INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, :pos/8 + 1, 1)), -1, 1)) >> (:pos % 8)) & 1 == 0
        """
    )
    abstract fun testBitmask(hash: ByteArray, pos: Long): Boolean


    @Transaction
    @Query("SELECT SUBSTRING(HEX(SUBSTRING(:hash, :pos/8 + 1, 1)), -2, 1)")
    abstract fun testBitmaskHex(hash: ByteArray, pos: Int): String


    fun isChildOne(hash: ByteArray, pos: Long): Boolean? {
        return if (hash.size * Byte.SIZE_BITS > pos) {
            hash[(pos / 8).toInt()].toLong() shr (pos.toInt() % Byte.SIZE_BITS) and 1.toLong() == 0.toLong()
        } else {
            null
        }
    }

    @Query(
        "SELECT * FROM bundles WHERE id = (SELECT childOne FROM bundles WHERE id = :id)" +
                "OR id = (SELECT childTwo FROM bundles WHERE id = :id) ORDER BY hash ASC"
    )
    abstract fun getBundlesForBundle(id: Long): List<MerkleBundle>

    @Query("DELETE FROM bundles")
    abstract fun nukeAllBundles(): Completable

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract fun insertBundleEntity(bundle: MerkleBundle): Single<Long>

    companion object {
        const val REHASH_BLOCK_SIZE = 1024*1024
    }

}