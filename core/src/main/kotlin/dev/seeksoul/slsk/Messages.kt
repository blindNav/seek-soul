package dev.seeksoul.slsk

import java.security.MessageDigest

/** Encoders/decoders for the subset of the Soulseek protocol this client uses. */
object Messages {
    const val CLIENT_VERSION = 160
    const val CLIENT_MINOR_VERSION = 1

    fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun login(username: String, password: String): ByteArray = MessageBuilder.frame(
        ServerCode.LOGIN,
        MessageBuilder().str(username).str(password).u32(CLIENT_VERSION)
            .str(md5Hex(username + password)).u32(CLIENT_MINOR_VERSION).bytes(),
    )

    fun setWaitPort(port: Int) = MessageBuilder.frame(ServerCode.SET_WAIT_PORT, MessageBuilder().u32(port).bytes())
    fun setStatus(status: Int) = MessageBuilder.frame(ServerCode.SET_STATUS, MessageBuilder().u32(status).bytes())
    fun sharedFoldersFiles(dirs: Int, files: Int) =
        MessageBuilder.frame(ServerCode.SHARED_FOLDERS_FILES, MessageBuilder().u32(dirs).u32(files).bytes())
    fun haveNoParent(v: Boolean) = MessageBuilder.frame(ServerCode.HAVE_NO_PARENT, MessageBuilder().bool(v).bytes())
    fun ping() = MessageBuilder.frame(ServerCode.SERVER_PING)
    fun getPeerAddress(username: String) =
        MessageBuilder.frame(ServerCode.GET_PEER_ADDRESS, MessageBuilder().str(username).bytes())
    fun connectToPeer(token: Int, username: String, type: String) =
        MessageBuilder.frame(ServerCode.CONNECT_TO_PEER, MessageBuilder().u32(token).str(username).str(type).bytes())
    fun cantConnectToPeer(token: Int, username: String) =
        MessageBuilder.frame(ServerCode.CANT_CONNECT_TO_PEER, MessageBuilder().u32(token).str(username).bytes())
    fun fileSearch(token: Int, query: String) =
        MessageBuilder.frame(ServerCode.FILE_SEARCH, MessageBuilder().u32(token).str(query).bytes())

    fun peerInit(username: String, type: String, token: Int = 0) =
        MessageBuilder.frameInit(PeerInitCode.PEER_INIT, MessageBuilder().str(username).str(type).u32(token).bytes())
    fun pierceFirewall(token: Int) =
        MessageBuilder.frameInit(PeerInitCode.PIERCE_FIREWALL, MessageBuilder().u32(token).bytes())

    fun getShareFileList() = MessageBuilder.frame(PeerCode.GET_SHARE_FILE_LIST)
    fun folderContentsRequest(token: Int, folder: String) =
        MessageBuilder.frame(PeerCode.FOLDER_CONTENTS_REQUEST, MessageBuilder().u32(token).str(folder).bytes())

    fun queueUpload(filename: String) =
        MessageBuilder.frame(PeerCode.QUEUE_UPLOAD, MessageBuilder().str(filename).bytes())
    fun placeInQueueRequest(filename: String) =
        MessageBuilder.frame(PeerCode.PLACE_IN_QUEUE_REQUEST, MessageBuilder().str(filename).bytes())
    fun transferResponse(token: Int, allowed: Boolean, reason: String? = null): ByteArray {
        val b = MessageBuilder().u32(token).bool(allowed)
        if (!allowed) b.str(reason ?: "Cancelled")
        return MessageBuilder.frame(PeerCode.TRANSFER_RESPONSE, b.bytes())
    }
    fun uploadDenied(filename: String, reason: String) =
        MessageBuilder.frame(PeerCode.UPLOAD_DENIED, MessageBuilder().str(filename).str(reason).bytes())
    fun userInfoResponse(description: String) = MessageBuilder.frame(
        PeerCode.USER_INFO_RESPONSE,
        MessageBuilder().str(description).bool(false).u32(0).u32(0).bool(false).u32(0).bytes(),
    )
    fun emptySharedFileList() = MessageBuilder.frame(
        PeerCode.SHARED_FILE_LIST_RESPONSE,
        deflate(MessageBuilder().u32(0).u32(0).u32(0).bytes()),
    )

    sealed interface LoginResult {
        data class Success(val greeting: String) : LoginResult
        data class Failure(val reason: String) : LoginResult
    }

    fun parseLoginResponse(r: MessageReader): LoginResult {
        val ok = r.bool()
        return if (ok) {
            LoginResult.Success(r.str())
        } else {
            val reason = r.str()
            val detail = if (r.remaining >= 4) runCatching { r.str() }.getOrNull() else null
            LoginResult.Failure(if (detail.isNullOrBlank()) reason else "$reason: $detail")
        }
    }

    fun parsePeerAddress(r: MessageReader): PeerAddress = PeerAddress(r.str(), r.ip(), r.u32().toInt())

    data class ConnectToPeerRequest(val username: String, val type: String, val ip: String, val port: Int, val token: Int)

    fun parseConnectToPeer(r: MessageReader): ConnectToPeerRequest {
        val user = r.str()
        val type = r.str()
        val ip = r.ip()
        val port = r.u32().toInt()
        val token = r.i32()
        return ConnectToPeerRequest(user, type, ip, port, token)
    }

    /** FileSearchResponse (peer code 9): zlib-compressed payload. */
    fun parseSearchResponse(compressed: ByteArray): SearchResponse {
        val r = MessageReader(inflate(compressed))
        val username = r.str()
        val token = r.i32()
        val count = r.u32()
        val files = ArrayList<SearchFile>(count.coerceAtMost(10_000).toInt())
        for (i in 0 until count) files += readFile(r, isPrivate = false)
        val slotFree = r.bool()
        val avgSpeed = r.u32()
        val queue = r.u32()
        if (r.remaining >= 4) r.u32() // unknown, always 0
        if (r.remaining >= 4) {
            val privateCount = r.u32()
            for (i in 0 until privateCount) files += readFile(r, isPrivate = true)
        }
        return SearchResponse(username, token, files, slotFree, avgSpeed, queue)
    }

    private fun readFile(r: MessageReader, isPrivate: Boolean): SearchFile {
        r.u8() // code, always 1
        val name = r.str()
        val size = r.u64()
        val ext = r.str()
        val attrCount = r.u32()
        var bitrate: Int? = null
        var duration: Int? = null
        var vbr: Boolean? = null
        var sampleRate: Int? = null
        var bitDepth: Int? = null
        for (i in 0 until attrCount) {
            val code = r.u32().toInt()
            val value = r.u32().toInt()
            when (code) {
                FileAttr.BITRATE -> bitrate = value.takeIf { it > 0 }
                FileAttr.DURATION -> duration = value.takeIf { it > 0 }
                FileAttr.VBR -> vbr = value == 1
                FileAttr.SAMPLE_RATE -> sampleRate = value.takeIf { it > 0 }
                FileAttr.BIT_DEPTH -> bitDepth = value.takeIf { it > 0 }
            }
        }
        return SearchFile(name, size, ext, bitrate, duration, vbr, sampleRate, bitDepth, isPrivate)
    }

    /** TransferRequest (peer code 40). Returns null for directions we don't serve. */
    data class TransferRequest(val direction: Int, val token: Int, val filename: String, val size: Long?)

    fun parseTransferRequest(r: MessageReader): TransferRequest {
        val dir = r.u32().toInt()
        val token = r.i32()
        val filename = r.str()
        val size = if (dir == 1 && r.remaining >= 8) r.u64() else null
        return TransferRequest(dir, token, filename, size)
    }
}
