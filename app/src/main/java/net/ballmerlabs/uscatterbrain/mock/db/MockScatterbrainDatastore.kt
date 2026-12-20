package net.ballmerlabs.uscatterbrain.mock.db

import android.content.Context
import com.google.protobuf.ByteString
import com.goterl.lazysodium.interfaces.GenericHash
import com.goterl.lazysodium.interfaces.Sign
import io.reactivex.BackpressureStrategy
import io.reactivex.Completable
import io.reactivex.Flowable
import io.reactivex.Maybe
import io.reactivex.Observable
import io.reactivex.Single
import net.ballmerlabs.scatterbrainsdk.DesktopApp
import net.ballmerlabs.scatterbrainsdk.HandshakeResult
import net.ballmerlabs.scatterbrainsdk.ScatterMessage
import net.ballmerlabs.scatterbrainsdk.internal.SbApp
import net.ballmerlabs.uscatterbrain.db.ACL
import net.ballmerlabs.uscatterbrain.db.HubResponse
import net.ballmerlabs.uscatterbrain.db.MerkleElement
import net.ballmerlabs.uscatterbrain.db.OpenFile
import net.ballmerlabs.uscatterbrain.db.ScatterbrainDatastore
import net.ballmerlabs.uscatterbrain.db.entities.ApiIdentity
import net.ballmerlabs.uscatterbrain.db.entities.DbMessage
import net.ballmerlabs.uscatterbrain.db.entities.DiskFile
import net.ballmerlabs.uscatterbrain.db.entities.GlobalHash
import net.ballmerlabs.uscatterbrain.db.entities.Hashes
import net.ballmerlabs.uscatterbrain.db.entities.HashlessScatterMessage
import net.ballmerlabs.uscatterbrain.db.entities.KeylessIdentity
import net.ballmerlabs.uscatterbrain.db.entities.MerkleBundle
import net.ballmerlabs.uscatterbrain.db.entities.Metrics
import net.ballmerlabs.uscatterbrain.network.LibsodiumInterface
import net.ballmerlabs.uscatterbrain.network.desktop.DesktopApiIdentity
import net.ballmerlabs.uscatterbrain.network.desktop.DesktopMessage
import net.ballmerlabs.uscatterbrain.network.proto.BlockHeaderPacket
import net.ballmerlabs.uscatterbrain.network.proto.BlockSequencePacket
import net.ballmerlabs.uscatterbrain.network.proto.DeclareHashesPacket
import net.ballmerlabs.uscatterbrain.network.proto.IdentityPacket
import net.ballmerlabs.uscatterbrain.network.wifidirect.WifiDirectRadioModule
import scatterbrain.Transfer.MessageFlag
import java.io.File
import java.io.Serializable
import java.util.Date
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MockScatterbrainDatastore @Inject constructor(
    private val ctx: Context,
) : ScatterbrainDatastore {
    override fun getDefaultMerkleRoot(): Maybe<ByteArray> {
        return Maybe.just(ByteArray(LibsodiumInterface.MERKLE_HASH_SIZE))
    }

    override fun purgeIdentities(fingerprint: UUID, purge: Boolean): Completable {
        return Completable.complete()
    }

    override fun rebuildMerkle(): Completable {
        return Completable.complete()
    }

    override fun insertStreamCached(
        stream: WifiDirectRadioModule.BlockDataStream,
        immediate: Boolean
    ): Completable {
        return Completable.complete()
    }


    override fun getMerkleHubs(remote: Flowable<ByteArray>, limit: Int?): Single<HubResponse> {
        val out = Single.just(
            HubResponse(
                hubs = Flowable.create({ obs ->
                    val l = (limit ?: 16)
                    for (x in 0..l) {
                        obs.onNext(
                            MerkleElement(
                            MerkleBundle(
                                id = 0,
                                hash = ByteArray(LibsodiumInterface.MERKLE_HASH_SIZE),
                                childOne = 0,
                                childTwo = 0,
                                dirty = false,
                                depth = 0,
                                key = byteArrayOf()
                            ),
                            )
                        )
                    }
                    obs.onComplete()
                }, BackpressureStrategy.BUFFER),
                exclude = Flowable.empty()
            )
        )
        remote.ignoreElements().onErrorComplete().subscribe()
        return out
    }


    override fun deleteApp(sig: String): Completable {
        return Completable.complete()
    }

    override fun deleteDesktopApp(pubkey: ByteArray): Completable {
        return Completable.complete()
    }

    override fun purge(start: Date, endDate: Date): Completable {
        return Completable.complete()
    }

    override fun purgeIdentities(purge: Boolean): Completable {
        return Completable.complete()
    }

    override fun getDesktopIdentitiesByFingerprint(identity: UUID?): Single<List<DesktopApiIdentity>> {
        return Single.just(
            listOf(
                DesktopApiIdentity(
                    fingerprint = UUID.randomUUID(),
                    isOwned = false,
                    name = "test",
                    sig = ByteArray(Sign.BYTES),
                    extraKeys = mapOf(),
                    publicKey = ByteArray(Sign.PUBLICKEYBYTES)
                )
            )
        )
    }

    override fun rehashMerkle(): Completable {
        return Completable.complete()
    }

    override fun rehashMerkleAsync(): Completable {
        return Completable.complete()
    }

    override fun getApps(): Observable<SbApp> {
        return Observable.just(
            SbApp(
                name = "",
                desktop = false,
                id = null
            )
        )
    }

    override fun updateStats(metrics: Metrics): Completable {
        return Completable.complete()
    }

    override fun insertMessageFromDesktop(
        message: List<DesktopMessage>,
        callingId: String,
        sign: UUID?,
    ): Completable {
        TODO("Not yet implemented")
    }

    override fun addACLs(packagename: String, packageSig: String, desktop: Boolean): Completable {
        return Completable.complete()
    }

    override fun getStats(): Single<HandshakeResult> {
        return Single.just(HandshakeResult(0, 0, HandshakeResult.TransactionStatus.STATUS_SUCCESS))
    }

    override fun getStats(handshakeResult: HandshakeResult): Maybe<HandshakeResult> {
        return Maybe.empty()
    }

    override fun insertMessages(message: DbMessage): Completable {
        return Completable.complete()
    }

    override fun insertMessages(messages: List<DbMessage>): Completable {
        return Completable.complete()
    }

    override fun insertMessage(stream: WifiDirectRadioModule.BlockDataStream): Completable {
        return stream.sequencePackets.ignoreElements()
    }

    override fun getTopRandomMessages(
        count: Int,
        delareHashes: List<ByteArray>,
        flag: List<MessageFlag>?,
        fileSize: Long?
    ): Flowable<WifiDirectRadioModule.BlockDataStream> {
        return Flowable.create({ f ->
            for (x in 0..99) {
                val message = WifiDirectRadioModule.BlockDataStream(
                    DbMessage(
                        message = HashlessScatterMessage(
                            body = byteArrayOf(),
                            application = "test",
                            sig = byteArrayOf(),
                            sendDate = Date().time,
                            sessionid = 0,
                            extension = "test",
                            mimeType = "application/test",
                            receiveDate = Date().time,
                            fileSize = 0.toLong(),
                            fileGlobalHash = ByteArray(GenericHash.BYTES),
                            packageName = "test"
                        ),
                        file = DiskFile(
                            GlobalHash(ByteArray(GenericHash.BYTES), "test"), Observable.create { obs ->
                                for (x in 0..<30) {
                                    obs.onNext(Hashes(
                                        hash = ByteArray(GenericHash.BYTES),
                                        parent = ByteArray(GenericHash.BYTES)
                                    ))
                                }
                                obs.onComplete()
                            }.toList().blockingGet()
                        ),
                        recipient_fingerprints = listOf(),
                        identity_fingerprints = listOf(),
                        flags = listOf()
                    ),
                    packetFlowable = Flowable.create({ f ->

                        for (x in 0..<30) {
                            val s = BlockSequencePacket.newBuilder()
                                .setSequenceNumber(x)
                                .setData(ByteString.empty())
                                .setEnd(false)
                                .build()
                            f.onNext(s)
                        }
                        f.onNext(BlockSequencePacket.newBuilder()
                            .setEnd(true).build())
                        f.onComplete()
                    }, BackpressureStrategy.BUFFER)
                )
                f.onNext(message)
            }
            f.onNext(WifiDirectRadioModule.BlockDataStream.endOfStream())
            f.onComplete()
        }, BackpressureStrategy.BUFFER)
    }

    override val allFiles: Observable<String>
        get() = Observable.empty()

    override fun getMessagesByIdentity(id: KeylessIdentity): Observable<DbMessage> {
        return Observable.empty()
    }

    override fun insertIdentityPacket(identity: List<IdentityPacket>): Completable {
        return Completable.complete()
    }

    override fun getIdentity(ids: List<Long>, owned: Boolean): Observable<IdentityPacket> {
        return Observable.empty()
    }

    override fun getFileMetadataSync(path: File): Map<String, Serializable> {
        return mapOf()
    }

    override fun insertAndHashLocalFile(path: File, blocksize: Int): Map<String, Serializable> {
        return mapOf()
    }

    override fun getMessageByPath(path: String): Single<DbMessage> {
        return Single.error(IllegalStateException("no messages here, cry noises"))
    }

    override fun insertApiIdentity(identity: ApiIdentity): Completable {
        return Completable.complete()
    }

    override fun insertApiIdentities(identities: List<net.ballmerlabs.scatterbrainsdk.Identity>): Completable {
        return Completable.complete()
    }

    override fun getApiIdentityByFingerprint(identity: UUID): Single<ApiIdentity> {
        return Single.error(IllegalStateException("no identities for u, cry noises"))
    }

    override fun addACLs(
        identityFingerprint: UUID,
        packagename: String,
        appsig: String,
        desktop: Boolean,
    ): Completable {
        return Completable.complete()
    }

    override fun deleteACLs(
        identityFingerprint: UUID,
        packageName: String,
        appsig: String,
    ): Completable {
        return Completable.complete()
    }

    override fun getIdentityKey(identity: UUID): Single<ApiIdentity.KeyPair> {
        return Single.error(IllegalStateException("no identities for u, cry noises"))
    }

    override fun getDesktopApps(): Observable<DesktopApp> {
        return Observable.empty()
    }

    override fun messageCount(): Int {
        return 0
    }

    override fun awaitAllMerkle(): Completable {
        return Completable.complete()
    }

    override fun deleteByPath(path: File): Int {
        return 0
    }

    override fun clear() {}

    override fun deleteFile(path: File): Completable {
        return Completable.complete()
    }

    override fun isOpen(path: File): Boolean {
        return false
    }

    override fun close(path: File): Boolean {
        return false
    }

    override fun open(path: File): Single<OpenFile> {
        return Single.error(IllegalStateException("unimplemented"))
    }

    override fun insertFile(stream: WifiDirectRadioModule.BlockDataStream): Single<Long> {
        return Single.just(0)
    }

    override fun hashFile(path: File, blocksize: Int): Single<List<ByteArray>> {
        return Single.just(listOf())
    }

    override fun readFile(path: File, blocksize: Int): Flowable<BlockSequencePacket> {
        return Flowable.error(IllegalStateException("no file for u, cry noises"))
    }

    override fun readBody(body: ByteArray, blocksize: Int): Flowable<BlockSequencePacket> {
        return Flowable.error(IllegalStateException("no body for u, cry noises"))
    }

    override val cacheDir: File
        get() = File("/dev/null")
    override val userDir: File
        get() = File("/dev/null")

    override val streamDir: File
        get() = File("/dev/null")

    override fun getFileSize(path: File): Long {
        return path.length()
    }

    override val allIdentities: List<net.ballmerlabs.scatterbrainsdk.Identity>
        get() = listOf()

    override fun getApiMessages(
        application: String,
        limit: Int,
    ): Single<ArrayList<ScatterMessage>> {
        return Single.error(IllegalStateException("no apiMessages for u, cry noises"))
    }

    override fun getApiMessages(id: Long): ScatterMessage {
        return ScatterMessage.Builder.newInstance(ctx, byteArrayOf()).build()
    }

    override fun getApiMessagesSendDate(
        application: String,
        start: Date?,
        end: Date?,
        limit: Int,
    ): Single<ArrayList<ScatterMessage>> {
        return Single.error(IllegalStateException("no apiMessages for u, cry noises"))
    }

    override fun getApiMessagesReceiveDate(
        application: String,
        start: Date?,
        end: Date?,
        limit: Int,
    ): Single<ArrayList<ScatterMessage>> {
        return Single.error(IllegalStateException("no apiMessages for u, cry noises"))
    }

    override fun getTopRandomIdentities(count: Int): Flowable<IdentityPacket> {
        return Flowable.empty()
    }

    override fun insertAndHashFileFromApi(
        message: ScatterMessage,
        blocksize: Int,
        packageName: String,
        sign: UUID?,
    ): Completable {
        return Completable.complete()
    }

    override val declareHashesPacket: Single<DeclareHashesPacket>
        get() = Single.just(DeclareHashesPacket.newBuilder().setHashesByte(listOf()).build())

    override fun getACLs(identity: UUID): Single<MutableList<ACL>> {
        return Single.just(mutableListOf())
    }

    override fun updatePackage(packageName: String): Completable {
        return Completable.complete()
    }

    override fun getPackages(): Single<ArrayList<String>> {
        TODO("Not yet implemented")
    }

    override fun deleteIdentities(vararg identity: UUID): Completable {
        TODO("Not yet implemented")
    }

    override fun trimDatastore(cap: Date, max: Long, limit: Int?): Completable {
        TODO("Not yet implemented")
    }

    override fun trimDatastore(packageName: String, max: Long): Completable {
        TODO("Not yet implemented")
    }

    override fun trimDatastore(start: Date, end: Date, max: Long, limit: Int?): Completable {
        TODO("Not yet implemented")
    }

    override fun deleteMessage(message: GlobalHash): Completable {
        TODO("Not yet implemented")
    }

    override fun deleteMessage(message: File): Completable {
        TODO("Not yet implemented")
    }

    override fun deleteMessage(message: ScatterMessage): Completable {
        TODO("Not yet implemented")
    }

    override fun incrementShareCount(message: BlockHeaderPacket): Completable {
        TODO("Not yet implemented")
    }
}