package net.ballmerlabs.uscatterbrain.network.desktop

import android.util.Log
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import io.reactivex.Completable
import io.reactivex.Maybe
import io.reactivex.Single
import net.ballmerlabs.uscatterbrain.db.entities.ClientApp
import net.ballmerlabs.uscatterbrain.db.entities.JustPackageSig
import net.ballmerlabs.uscatterbrain.network.desktop.entity.DesktopClient
import net.ballmerlabs.uscatterbrain.network.fingerprint
import java.util.UUID

@Dao
interface DesktopClientDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    @Transaction
    fun upsertClient(pubkey: ByteArray, kp: PublicKeyPair): Single<DesktopClient> {
        return getClientByPubkey(pubkey)
            .switchIfEmpty(Single.fromCallable {
                DesktopClient(
                    session = UUID.randomUUID(),
                    key = kp.privkey,
                    name = "",
                    pubkey = kp.pubkey,
                    remotekey = pubkey,
                    paired = false
                )
            }.flatMap { v -> insertClient(v).toSingleDefault(v) })

    }

    fun upsertClient(client: DesktopClient): Completable = insertClient(client)

    @Update
    fun updateClient(client: DesktopClient): Completable

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertClient(client: DesktopClient): Completable

    @Query("SELECT * FROM desktop_clients WHERE remotekey = :pubkey")
    fun getClientByPubkey(pubkey: ByteArray): Maybe<DesktopClient>

    @Query("SELECT * FROM desktop_clients WHERE remote_fingerprint = :fingerprint")
    fun getClientByFingerprint(fingerprint: ByteArray): Maybe<DesktopClient>

    @Query("DELETE FROM desktop_clients WHERE remotekey = :remotekey")
    fun deleteByRemoteKey(remotekey: ByteArray): Completable

    @Delete(entity = ClientApp::class)
    fun deleteBySignature(packageSig: JustPackageSig): Completable

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertClientAppIgnore(vararg apps: ClientApp): Single<List<Long>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertClientAppsReplace(clientApps: List<ClientApp>): Single<List<Long>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertClientAppReplace(vararg apps: ClientApp): Single<List<Long>>


    @Query("SELECT * FROM clientapp")
    fun getClientApps(): Single<List<ClientApp>>

    @Query("SELECT * FROM desktop_clients")
    fun getDesktopApps(): Single<List<DesktopClient>>

    @Query(
        "SELECT * FROM clientapp WHERE identityFK = (" +
                "SELECT identityID FROM identities WHERE fingerprint = :fp)"
    )
    fun getClientApps(fp: UUID): Single<List<ClientApp>>


    @Transaction
    fun deleteAndGet(remotekey: ByteArray) {
        getClientByFingerprint(remotekey)
            .switchIfEmpty(getClientByPubkey(remotekey))
            .flatMapCompletable { v ->
                val fingerprint = v.remotekey.fingerprint()
                Log.v("debug", "got remotekey $fingerprint")
                    deleteByRemoteKey(v.remotekey)
                    .andThen(deleteByRemoteKey(fingerprint))

            }
            .blockingAwait()
    }
}