package dev.seeksoul.slsk

data class SearchFile(
    /** Full remote path, usually Windows-style with backslashes. */
    val filename: String,
    val size: Long,
    val extension: String,
    val bitrate: Int? = null,
    val durationSec: Int? = null,
    val vbr: Boolean? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val isPrivate: Boolean = false,
) {
    val baseName: String get() = filename.substringAfterLast('\\').substringAfterLast('/')
    val folder: String get() = filename.substringBeforeLast('\\', "").ifEmpty { filename.substringBeforeLast('/', "") }
    val ext: String get() = extension.lowercase().trimStart('.').ifEmpty { baseName.substringAfterLast('.', "").lowercase() }
}

data class SearchResponse(
    val username: String,
    val token: Int,
    val files: List<SearchFile>,
    val slotFree: Boolean,
    val avgSpeed: Long,
    val queueLength: Long,
)

data class PeerAddress(val username: String, val ip: String, val port: Int)

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data class LoggedIn(val username: String, val greeting: String) : ConnectionState
    /**
     * @param retryable true for network trouble, where logging in again later can work; false when it
     *   can't without the user (wrong password, the account signed in from another client).
     */
    data class Error(val message: String, val retryable: Boolean = true) : ConnectionState
}

sealed interface PeerEvent {
    val username: String

    /** The peer is ready to upload [filename] to us. Answer with [SoulseekClient.answerTransfer]. */
    data class UploadOffer(override val username: String, val token: Int, val filename: String, val size: Long) : PeerEvent
    data class PlaceInQueue(override val username: String, val filename: String, val place: Int) : PeerEvent
    data class UploadDenied(override val username: String, val filename: String, val reason: String) : PeerEvent
    data class UploadFailed(override val username: String, val filename: String) : PeerEvent
}

object ServerCode {
    const val LOGIN = 1
    const val SET_WAIT_PORT = 2
    const val GET_PEER_ADDRESS = 3
    const val CONNECT_TO_PEER = 18
    const val FILE_SEARCH = 26
    const val SET_STATUS = 28
    const val SERVER_PING = 32
    const val SHARED_FOLDERS_FILES = 35
    const val RELOGGED = 41
    const val HAVE_NO_PARENT = 71
    /** Phrases the server asks clients to hide from search results (u32 count, then strings). */
    const val EXCLUDED_SEARCH_PHRASES = 160
    const val CANT_CONNECT_TO_PEER = 1001
}

object PeerInitCode {
    const val PIERCE_FIREWALL = 0
    const val PEER_INIT = 1
}

object PeerCode {
    const val GET_SHARE_FILE_LIST = 4
    const val FOLDER_CONTENTS_REQUEST = 36
    const val FOLDER_CONTENTS_RESPONSE = 37
    const val SHARED_FILE_LIST_RESPONSE = 5
    const val FILE_SEARCH_RESPONSE = 9
    const val USER_INFO_REQUEST = 15
    const val USER_INFO_RESPONSE = 16
    const val TRANSFER_REQUEST = 40
    const val TRANSFER_RESPONSE = 41
    const val QUEUE_UPLOAD = 43
    const val PLACE_IN_QUEUE_RESPONSE = 44
    const val UPLOAD_FAILED = 46
    const val UPLOAD_DENIED = 50
    const val PLACE_IN_QUEUE_REQUEST = 51
}

object FileAttr {
    const val BITRATE = 0
    const val DURATION = 1
    const val VBR = 2
    const val SAMPLE_RATE = 4
    const val BIT_DEPTH = 5
}
