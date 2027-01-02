package net.ballmerlabs.uscatterbrain.db.entities

import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.room.Embedded
import androidx.room.Relation
import net.ballmerlabs.scatterproto.Verifiable
import net.ballmerlabs.uscatterbrain.db.getGlobalHash
import net.ballmerlabs.uscatterbrain.network.desktop.DesktopMessage
import net.ballmerlabs.uscatterbrain.network.proto.BlockHeaderPacket
import net.ballmerlabs.uscatterbrain.util.hashAsUUID
import scatterbrain.Meshtastic
import scatterbrain.Transfer
import java.io.File
import java.util.Date
import java.util.UUID

/**
 * helper class representing a relation between a message and its hashes
 */
data class DbMessage(
    @Embedded
    var message: HashlessScatterMessage,

    @Embedded
    val file: DiskFile,

    @Relation(parentColumn = "messageID", entityColumn = "message")
    val recipient_fingerprints: List<IdentityId>,

    @Relation(parentColumn = "messageID", entityColumn = "message")
    val identity_fingerprints: List<IdentityId>,

    @Relation(parentColumn = "messageID", entityColumn = "parentMessage")
    val flags: List<MessageFlags>

) : Verifiable {
    override val toFingerprint: List<UUID>
        get() = recipient_fingerprints.map { i -> i.uuid }

    override val fromFingerprint: List<UUID>
        get() = identity_fingerprints.map { i -> i.uuid }

    override val application: String
        get() = message.application

    override val extension: String
        get() = message.extension

    override val mime: String
        get() = message.mimeType

    override val isFile: Boolean
        get() = message.body != null

    override val hashes: Array<ByteArray>
        get() = HashlessScatterMessage.hashes2hash(file.messageHashes).map { v -> v }.toTypedArray()

    override val signature: ByteArray?
        get() = message.sig

    override val sendDate: Long
        get() = message.sendDate

    override val userFilename: String
        get() = message.userFilename

    companion object {

        fun from(
            headerPacket: BlockHeaderPacket,
            prefix: File,
            packageName: String = ""
        ): DbMessage? {
            return if (headerPacket.isEndOfStream)
                null
            else {
                val globalhash = getGlobalHash(headerPacket.hashList)
                val hm = HashlessScatterMessage(
                    body = null,
                    application = headerPacket.application,
                    sig = headerPacket.signature,
                    sessionid = headerPacket.sessionID,
                    extension = headerPacket.extension,
                    userFilename = headerPacket.userFilename,
                    mimeType = headerPacket.mime,
                    sendDate = headerPacket.sendDate,
                    receiveDate = Date().time,
                    fileSize = -1,
                    packageName = packageName,
                    fileGlobalHash = globalhash
                )

                DbMessage(
                    hm,
                    DiskFile(
                        messageHashes = HashlessScatterMessage.hash2hashs(
                            headerPacket.hashList,
                            globalhash
                        ),
                        global = GlobalHash(
                            globalhash = globalhash,
                            filePath = prefix.absolutePath + hashAsUUID(globalhash).toString()+ headerPacket.extension
                        )
                    ),
                    headerPacket.toFingerprint.map { v -> IdentityId(v) },
                    headerPacket.fromFingerprint.map { v -> IdentityId(v) },
                    headerPacket.flags.map { f -> MessageFlags(
                        flagKey = f.key.number,
                        flagBytes = f.value,
                    ) }
                )
            }
        }

        fun getPath(
            prefix: File,
            message: net.ballmerlabs.scatterbrainsdk.ScatterMessage,
            hashes: List<ByteArray>
        ): File {
            return getPath(prefix, message, getGlobalHash(hashes))
        }

        fun getPath(
            prefix: File,
            message: net.ballmerlabs.scatterbrainsdk.ScatterMessage,
            globalHash: ByteArray
        ): File {
            return  File(
                prefix, hashAsUUID(globalHash).toString() + message.extension
            )
        }

        fun getPath(
            prefix: File,
            message: DesktopMessage,
            globalHash: ByteArray
        ): File {
            return  File(
                prefix, hashAsUUID(globalHash).toString() + message.extension
            )
        }
        
        fun getPath(
            prefix: File,
            message: HashlessScatterMessage,
            globalHash: ByteArray
        ): File {
            return  File(
                prefix, hashAsUUID(globalHash).toString() + message.extension
            )
        }

        fun from(
            message: DesktopMessage,
            hashes: List<ByteArray>,
            prefix: File,
            flags: List<MessageFlags> = listOf(),
            packageName: String = "",
            bytes: ByteArray? = null
        ): DbMessage {

            val globalhash = getGlobalHash(hashes)
            val newFile = getPath(prefix, message, globalhash)
            val hm = HashlessScatterMessage(
                body = bytes,
                application = message.application,
                sig = null,
                sessionid = 0,
                extension = message.extension,
                fileGlobalHash = globalhash,
                mimeType = message.mime,
                sendDate = Date().time,
                receiveDate = Date().time,
                fileSize = message.body.size.toLong(),
                packageName = packageName
            )
            val dbmessage = DbMessage(
                hm,
                DiskFile(
                    messageHashes = HashlessScatterMessage.hash2hashs(hashes, globalhash),
                    global = GlobalHash(
                        globalhash = globalhash,
                        filePath = newFile.absolutePath //TODO: this needs to change to cacheDir
                    )
                ),
                if (message.toFingerprint == null)
                    arrayListOf()
                else
                    arrayListOf(IdentityId(message.toFingerprint)),
                if (message.fromFingerprint == null)
                    arrayListOf()
                else
                    arrayListOf(IdentityId(message.fromFingerprint)),
                flags
            )
            dbmessage.message = hm
            return dbmessage
        }

        fun from(
            message: net.ballmerlabs.scatterbrainsdk.ScatterMessage,
            hashes: List<ByteArray>,
            prefix: File,
            packageName: String = "",
            bytes: ByteArray? = null
        ): DbMessage {

            val globalhash = getGlobalHash(hashes)
            val newFile = getPath(prefix, message, globalhash)
            val hm = HashlessScatterMessage(
                body = bytes,
                application = message.application,
                sig = null,
                sessionid = 0,
                extension = message.extension,
                fileGlobalHash = globalhash,
                mimeType = MimeTypeMap.getFileExtensionFromUrl(
                    Uri.fromFile(
                        newFile
                    ).toString()
                ),
                sendDate = Date().time,
                receiveDate = Date().time,
                fileSize = bytes?.size?.toLong() ?: newFile.length(),
                packageName = packageName
            )
            val dbmessage = DbMessage(
                hm,
                DiskFile(
                    messageHashes = HashlessScatterMessage.hash2hashs(hashes, globalhash),
                    global = GlobalHash(
                        globalhash = globalhash,
                        filePath = newFile.absolutePath //TODO: this needs to change to cacheDir
                    )
                ),
                if (message.toFingerprint == null)
                    arrayListOf()
                else
                    arrayListOf(IdentityId(message.toFingerprint!!)),
                if (message.fromFingerprint == null)
                    arrayListOf()
                else
                    arrayListOf(IdentityId(message.fromFingerprint!!)),
                if (message.forwardMeshtastic != null) {
                    listOf(MessageFlags(
                        flagKey = Transfer.MessageFlag.FORWARD_MESHTASTIC.number,
                        flagBytes = Meshtastic.MeshtasticForwardSettings
                            .newBuilder()
                            .apply {
                                if (message.forwardMeshtastic?.channel != null) {
                                    setForceChannel(message.forwardMeshtastic?.channel!!)
                                }
                            }
                            .build().toByteArray()
                    ))
                } else {
                    listOf()
                }
            )
            dbmessage.message = hm
            return dbmessage
        }
    }
}