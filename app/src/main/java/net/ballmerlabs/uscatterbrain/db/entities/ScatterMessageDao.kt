package net.ballmerlabs.uscatterbrain.db.entities

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.reactivex.Completable
import io.reactivex.Maybe
import io.reactivex.Single
import net.ballmerlabs.uscatterbrain.util.scatterLog
import java.util.Date
import java.util.UUID

/**
 * Room Dao containing queries and operations on messages stored
 * in the database.
 * TODO: fix some of these being handled manually without room
 */
@Dao
abstract class ScatterMessageDao {

    private val log by scatterLog()

    @get:Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash")
    abstract val all: Single<List<DbMessage>>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash WHERE messageID IN (:ids)")
    abstract fun getByID(vararg ids: Long): Single<DbMessage>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash WHERE uuid = :uuids")
    abstract fun getByUUID(uuids: UUID): Single<DbMessage>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash WHERE (application = :application) AND (receiveDate BETWEEN :start AND :end) ORDER BY receiveDate DESC LIMIT :limit")
    abstract fun getByReceiveDateChrono(
        application: String,
        start: Long,
        end: Long,
        limit: Int = -1,
    ): Single<List<DbMessage>>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash WHERE (receiveDate BETWEEN :start AND :end) ORDER BY shareCount DESC LIMIT :limit")
    abstract fun getByReceiveDatePriority(
        start: Long,
        end: Long,
        limit: Int,
    ): Single<List<DbMessage>>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash WHERE packageName = :packageName ORDER BY shareCount DESC LIMIT :limit")
    abstract fun getByReceiveDatePriority(packageName: String, limit: Int): Single<List<DbMessage>>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash WHERE (application = :application) AND (sendDate BETWEEN :start AND :end) LIMIT :limit")
    abstract fun getBySendDate(
        application: String,
        start: Long,
        end: Long,
        limit: Int = -1,
    ): Single<List<DbMessage>>

    @Transaction
    @Query("DELETE FROM globalhash WHERE globalhash IN (SELECT fileGlobalHash FROM messages WHERE receiveDate BETWEEN :start AND :end)")
    abstract fun deleteByDate(start: Long, end: Long): Single<Int>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash WHERE receiveDate BETWEEN :start AND :end")
    abstract fun getByDate(start: Long, end: Long): Single<List<DbMessage>>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash WHERE filepath IN (:filePaths)")
    abstract fun getByFilePath(vararg filePaths: String): Single<List<DbMessage>>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash where application IN (:application) ORDER BY receiveDate DESC LIMIT :limit")
    abstract fun getByApplicationChrono(
        application: String,
        limit: Int = -1,
    ): Single<List<DbMessage>>

    @Transaction
    @Query("SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash ORDER BY RANDOM() LIMIT :count")
    abstract fun getTopRandom(count: Int): Single<List<DbMessage>>


    @Query("SELECT SUM(fileSize) FROM messages")
    abstract fun getTotalSize(): Single<Long>

    @Query("UPDATE messages  SET shareCount = shareCount + 1 WHERE fileGlobalHash = :globalhash")
    abstract fun incrementShareCount(globalhash: ByteArray): Single<Int>

    @Transaction
    @Query(
        "SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash WHERE globalhash NOT IN (:globalhashes)" +
                "ORDER BY shareCount ASC, ABS(RANDOM()) % (fileSize / :jitter + 1) ASC LIMIT :count"
    )
    abstract fun getTopRandomExcludingHash(
        count: Int,
        globalhashes: List<ByteArray>,
        jitter: Int = 4096
    ): Single<List<DbMessage>>

    @Transaction
    @Query(
        "SELECT * FROM messages INNER JOIN globalhash ON fileGlobalHash = globalhash.globalhash " +
                "WHERE fileGlobalHash NOT IN (:globalhashes)" +
                "AND fileSize < :sizeLimit " +
                "ORDER BY shareCount ASC, ABS(RANDOM()) % (fileSize / :jitter + 1) ASC LIMIT :count"
    )
    abstract fun getTopRandomExcludingHash(
        count: Int,
        globalhashes: List<ByteArray>,
        sizeLimit: Long,
        jitter: Int = 4096
    ): Single<List<DbMessage>>

    @Transaction
    @Query("SELECT fileGlobalHash FROM messages ORDER BY RANDOM() LIMIT :count")
    abstract fun getTopHashes(count: Int): Single<List<ByteArray>>



    @Query("SELECT * FROM messages")
    abstract fun getAllMessages(): List<HashlessScatterMessage>




    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract fun insertMessagesEntity(message: HashlessScatterMessage): Single<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract fun insertHashesEntity(h: List<Hashes>): Single<List<Long>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract fun insertIdentityIdEntity(id: List<IdentityId>): Single<List<Long>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract fun insertGlobalHash(hash: GlobalHash): Completable

    @Query("select * from metrics where application = :application")
    abstract fun getMetricsByApplication(application: String): Maybe<Metrics>

    @Query("select * from metrics order by messages desc limit :limit ")
    abstract fun getAllMetrics(limit: Int): Single<List<Metrics>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun insertMetrics(metrics: Metrics): Completable

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract fun insertMetricsIgnore(metrics: Metrics): Completable


    @Transaction
    @Insert
    fun updateMetrics(metrics: Metrics): Maybe<Metrics> {
        return insertMetricsIgnore(metrics)
            .andThen(getMetricsByApplication(metrics.application))
            .flatMap { m ->
                m.messages += metrics.messages
                m.signed += metrics.signed
                m.lastSeen = Date().time
                insertMetrics(m).toSingleDefault(m).toMaybe()
            }
    }

    @Insert
    abstract fun insertFlags(flags: List<MessageFlags>): Completable

    @Transaction
    @Insert
    fun insertMessage(message: DbMessage): Single<HashlessScatterMessage> {
        return insertGlobalHash(message.file.global)
            .andThen(
                insertMessagesEntity(message.message)
                    .flatMap { messageRes ->
                        message.message.messageID = messageRes
                        message.identity_fingerprints.forEach { f ->
                            f.message = messageRes
                        }
                        message.recipient_fingerprints.forEach { f ->
                            f.message = messageRes
                        }

                        message.flags.forEach { f ->
                            f.parentMessage = messageRes
                        }

                        insertIdentityIdEntity(message.identity_fingerprints)
                            .ignoreElement()
                            .andThen(insertFlags(message.flags))
                            .andThen(insertIdentityIdEntity(message.recipient_fingerprints))
                            .ignoreElement()
                            .andThen(insertHashesEntity(message.file.messageHashes))
                            .ignoreElement()
                            .toSingleDefault(message.message)
                    })
    }

    @Delete
    abstract fun delete(message: HashlessScatterMessage): Completable


    @Delete
    abstract fun delete(message: GlobalHash): Completable

    @Query("DELETE FROM globalhash WHERE filepath = :path")
    abstract fun deleteByPath(path: String): Int

    @Query("SELECT COUNT(*) FROM globalhash WHERE filepath = :path")
    abstract fun messageCountSingle(path: String): Single<Int>
}