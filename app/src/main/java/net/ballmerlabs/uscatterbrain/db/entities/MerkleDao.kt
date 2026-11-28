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
            ORDER BY fileSize ASC, shareCount ASC LIMIT :count
    """
    )
    abstract fun getTopRandomExcludingHash(
        id: Long,
        count: Int,
        hashes: List<ByteArray>,
        flag: List<Int>? = null,
        fileSize: Long? = null,
    ): Single<List<DbMessage>>

    @Query("SELECT id FROM bundles WHERE hash NOT IN (:hashes)")
    abstract fun getNotHashes(hashes: List<ByteArray>): Single<List<Long>>

    @Query("SELECT * FROM bundles WHERE hash NOT IN (:hashes)")
    abstract fun testBundlesExcludingHash(hashes: List<ByteArray>): List<MerkleBundle>


    @Query(
        """
        WITH RECURSIVE
            parent(pid, pos, cond) AS (
                SELECT bundles.id, :pos + 1, (
                    SELECT (INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, 0/8 + 1, 1)), -2, 1)) * 16 
        + INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, 0/8 + 1, 1)), -1, 1)) >> (0 % 8)) & 1 == 0) AS cond  
                        FROM bundles WHERE id = :root
                UNION ALL
                SELECT 
                CASE WHEN cond THEN childOne ELSE childTwo END, 
                pos + 1, 
                (SELECT 
                    (INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, pos/8 + 1, 1)), -2, 1)) * 16 
        + INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, pos/8 + 1, 1)), -1, 1)) >> (pos % 8)) & 1 == 0
                ) AS cond 
                FROM bundles, parent 
                WHERE bundles.id=parent.pid
                AND
                CASE WHEN cond THEN childOne ELSE childTwo END IS NOT NULL
             ) SELECT pid AS parent, cond AS childOne, NOT cond AS childTwo, pos AS pos FROM parent
             ORDER BY pos DESC LIMIT 1
    """
    )
    abstract fun getInsertionPoint(hash: ByteArray, root: Long, pos: Long): MerkleInsertCond


    @Query(
        """
        WITH RECURSIVE
            parent(pid, pos, cond) AS (
                SELECT bundles.id, :pos + 1, (
                    SELECT (INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, 0/8 + 1, 1)), -2, 1)) * 16 
        + INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, 0/8 + 1, 1)), -1, 1)) >> (0 % 8)) & 1 == 0) AS cond  
                        FROM bundles WHERE id = :root
                UNION ALL
                SELECT 
                CASE WHEN cond THEN childOne ELSE childTwo END, 
                pos + 1, 
                (SELECT 
                    (INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, pos/8 + 1, 1)), -2, 1)) * 16 
        + INSTR('123456789ABCDEF', SUBSTRING(HEX(SUBSTRING(:hash, pos/8 + 1, 1)), -1, 1)) >> (pos % 8)) & 1 == 0
                ) AS cond 
                FROM bundles, parent 
                WHERE bundles.id=parent.pid
                AND
                CASE WHEN cond THEN childOne ELSE childTwo END IS NOT NULL
             ) SELECT pid AS parent, cond AS childOne, NOT cond AS childTwo, pos AS pos FROM parent
             ORDER BY pos DESC
    """
    )
    abstract fun getInsertionPoints(
        hash: ByteArray,
        root: Long,
        pos: Long,
    ): Single<List<MerkleInsertCond>>

    @Query(
        """
        SELECT * FROM bundles AS disjoint 
        WHERE disjoint.id NOT IN (
            SELECT bundles.id FROM bundles 
            INNER JOIN bundles AS parent ON parent.childOne = bundles.id OR parent.childTwo = bundles.id 
        )
    """
    )
    abstract fun getRoots(): Single<List<MerkleBundle>>

    fun getDefaultRoot(): Single<MerkleBundle> {
        return getRootsRandom().flatMapObservable { v -> Observable.fromIterable(v) }
            .firstElement()
            .switchIfEmpty(Single.defer {
                val bundle = MerkleBundle(
                    hash = null,
                    dirty = true
                )
                insertBundleEntity(bundle).map { id ->
                    log.e("creating root $id")
                    bundle.apply {
                        this.id = id
                    }
                }
            })

    }

    @Query(
        """
        SELECT * FROM bundles AS disjoint 
        WHERE disjoint.id NOT IN (
            SELECT bundles.id FROM bundles 
            INNER JOIN bundles AS parent ON parent.childOne = bundles.id OR parent.childTwo = bundles.id 
        ) ORDER BY RANDOM()
    """
    )
    abstract fun getRootsRandom(): Single<List<MerkleBundle>>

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
        WHERE pos = (SELECT pos FROM parent ORDER BY pos ASC LIMIT 1) AND hash IS NULL AND dirty = 'f'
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

        val hubs = Flowable.create({ obs ->
            var pending: MerkleElement? = null
            val emit: (MerkleElement) -> Unit = { e ->
                pending?.let(obs::onNext)
                pending = e
            }
            //    p.connect()
            getHubs(
                root,
                root,
                obs,
                rs,
                exclude,
                mutableSetOf(),
                mutableSetOf(),
                AtomicInt(0),
                scheduler,
                emit,
                limit,
            )
            pending?.let { v-> obs.onNext(v.copy(last = true)) }
            obs.onComplete()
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
        target: Int? = null,
    ) {
        val c = count.getAndIncrement()
        if (root?.hash == null || permaRoot?.hash == null || (target != null && c >= target))
            return
        val item = if (remote.hasItem()) {
            remote.get()
                .toObservable()
                .subscribeOn(scheduler)
                .mergeWith(Completable.fromAction {
                    emit(
                        MerkleElement(
                            bundle = root,
                        )
                    )
                })
                .firstElement()
                .blockingGet()
        } else {
            log.v("sending regular")
            emit(MerkleElement(bundle = root))
            null
        }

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
            nextTheirs.contains(item?.item?.toHexString()) ||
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

    @Query("SELECT * FROM bundles WHERE dirty = 't'")
    abstract fun getDirty(): Single<List<MerkleBundle>>

    @Query("UPDATE bundles SET hash = :hash, children = :size, dirty = 'f' WHERE id = :id")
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
        val bhash = bundles.map { v -> v.hash!! }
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

    /**
     * Delete an orphan bundle without taking its ancestors with it.
     *
     * `childOne`/`childTwo` are foreign keys to `bundles.id` with `onDelete = CASCADE`, and the
     * row holding the reference is the *parent*. A bare delete therefore cascades upward and
     * deletes the parent, grandparent, ... up to the root, splitting the remaining subtrees
     * into disjoint roots (getDefaultRoot() then picks one at random). Clear the parent's
     * pointer first so the delete only removes this row.
     */
    @Transaction
    open fun deleteOrphanBundle(id: Long) {
        unlinkFromParentChildOne(id)
        unlinkFromParentChildTwo(id)
        deleteBundle(id)
    }

    /**
     * Rehash [memoryTree] bottom-up. Returns true if the node was deleted as an orphan (no
     * messages and no surviving children), so the caller can unlink it.
     *
     * Orphans appear when a message is deleted (trimDatastore/purge) after insertMerkle built
     * its path: the leaf then has no messages, and a freshly inserted leaf still has
     * hash == null. Deleted children must be dropped from the parent before hashing, or the
     * parent dereferences that null hash (and would otherwise fold a deleted node's stale hash
     * into its own and keep a dangling child pointer).
     */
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
        val bhash = bundles.map { v -> v.hash!! }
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