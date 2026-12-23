package com.landrop.ui

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import com.landrop.R
import com.landrop.server.FileManager
import com.landrop.security.ContentCrypto
import com.landrop.security.RoomProfileStore
import com.landrop.security.RoomDownloadClient
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.FilterInputStream
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.landrop.model.ChatMessage
import com.landrop.model.DiscoveredRoom
import com.landrop.model.RoomConfig
import com.landrop.server.MessageManager
import com.landrop.server.RoomManager
import com.landrop.utils.HttpHelper
import com.landrop.utils.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class RoomMode {
    CLIENT,  // 默认客户端发现大厅
    HOST,    // 房主服务中
    JOINED   // 已加入他人房间
}

data class RemoteRoomFile(
    val id: String,
    val name: String,
    val size: Long,
    val mimeType: String = "application/octet-stream",
    val onDemand: Boolean = false,
    val ownerName: String = "",
    val online: Boolean = true
)

enum class DownloadStatus {
    RUNNING,
    COMPLETE,
    FAILED
}

data class DownloadTaskState(
    val key: String,
    val fileName: String,
    val resource: String,
    val loadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val status: DownloadStatus = DownloadStatus.RUNNING,
    val savedUri: Uri? = null,
    val savedName: String = "",
    val savedMimeType: String = "application/octet-stream",
    val savedLocation: String = "",
    val errorMessage: String = ""
)

/**
 * 传输页的全部可变状态。全部放在 ViewModel 里，View 重建后依然存活：
 * - 轮询 Job 挂在 viewModelScope，切页/旋转不会中断；
 * - 通过 StateFlow 订阅，Fragment 重建后按当前状态重新渲染，不再强制回到 HOST (A5)。
 */
data class TransferUiState(
    val mode: RoomMode = RoomMode.CLIENT,
    val room: RoomConfig? = null,
    val joinedRoom: DiscoveredRoom? = null,
    val joinedMessages: List<ChatMessage> = emptyList(),
    val joinedMembers: List<Pair<String, String>> = emptyList(),
    val remoteFiles: List<RemoteRoomFile> = emptyList(),
    val downloads: List<DownloadTaskState> = emptyList(),
    val onlineCount: Int = 1,
    val myMemberId: String = "",
    val serviceRunning: Boolean = false,
    val sending: Boolean = false,
    /** 加入他人房间后拿到的房间令牌，随 state 一起在 View 重建后恢复 */
    val joinedToken: String = "",
    /** AES-256-GCM key for the joined room; memory only. */
    val joinedContentKey: String = ""
)

class TransferViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(TransferUiState())
    val state: StateFlow<TransferUiState> = _state.asStateFlow()

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts = _toasts.asSharedFlow()

    private val hostMessageScreen = MessageScreen()
    fun visibleHostMessages(messages: List<ChatMessage>) = hostMessageScreen.visible(_state.value.room?.roomId.orEmpty(), messages)
    fun clearHostScreen() = hostMessageScreen.clear(_state.value.room?.roomId.orEmpty(), MessageManager.getMessages())

    private var pollJob: Job? = null
    private val downloadJobs = ConcurrentHashMap<String, Job>()
    private val profileStore = RoomProfileStore(application)

    init {
        viewModelScope.launch {
            try { profileStore.load() } // Migrate old plaintext before a profile dialog is opened.
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { toast(application.getString(R.string.profiles_unavailable)) }
        }
    }

    fun saveRoomProfile(name: String, pin: String) {
        viewModelScope.launch {
            try { profileStore.upsert(name, pin) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { toast(getApplication<Application>().getString(R.string.profiles_save_failed)) }
        }
    }

    private fun upsertDownload(task: DownloadTaskState) {
        val current = _state.value.downloads.toMutableList()
        val idx = current.indexOfFirst { it.key == task.key }
        if (idx >= 0) {
            current[idx] = task
        } else {
            current.add(0, task)
        }
        _state.value = _state.value.copy(downloads = current.take(12))
    }

    fun cancelDownload(key: String) {
        downloadJobs.remove(key)?.cancel()
        val remaining = _state.value.downloads.filterNot { it.key == key && it.status == DownloadStatus.RUNNING }
        _state.value = _state.value.copy(downloads = remaining)
        toast("已取消下载")
    }

    fun dismissDownload(key: String) {
        val item = _state.value.downloads.firstOrNull { it.key == key }
        if (item?.status == DownloadStatus.RUNNING) {
            cancelDownload(key)
            return
        }
        _state.value = _state.value.copy(downloads = _state.value.downloads.filterNot { it.key == key })
    }

    fun retryDownload(key: String, hostPortOverride: Int? = null) {
        val item = _state.value.downloads.firstOrNull { it.key == key } ?: return
        downloadAttachment(item.resource, item.fileName, item.totalBytes, hostPortOverride)
    }

    fun findDownloadByResource(resource: String): DownloadTaskState? {
        val norm = resource.substringBefore('?')
        return _state.value.downloads.firstOrNull {
            it.key == norm || it.resource.substringBefore('?') == norm || it.key.endsWith(norm) || norm.endsWith(it.key)
        }
    }

    fun downloadAttachment(
        resource: String,
        fileName: String,
        expectedSize: Long = 0L,
        hostPortOverride: Int? = null
    ) {
        val snapshot = _state.value
        val origin = when (snapshot.mode) {
            RoomMode.HOST -> "http://127.0.0.1:${hostPortOverride ?: snapshot.room?.hostPort ?: 9527}"
            RoomMode.JOINED -> snapshot.joinedRoom?.let { "http://${it.ip}:${it.port}" } ?: return
            RoomMode.CLIENT -> return
        }
        val token = if (snapshot.mode == RoomMode.HOST) RoomManager.currentHostToken else snapshot.joinedToken
        val contentKey = if (snapshot.mode == RoomMode.HOST) RoomManager.currentRoom?.contentKey else snapshot.joinedContentKey
        val roomId = if (snapshot.mode == RoomMode.HOST) snapshot.room?.roomId.orEmpty() else snapshot.joinedRoom?.roomId.orEmpty()
        val taskKey = resource.substringBefore('?')

        downloadJobs.remove(taskKey)?.cancel()
        upsertDownload(
            DownloadTaskState(
                key = taskKey,
                fileName = fileName,
                resource = resource,
                loadedBytes = 0L,
                totalBytes = expectedSize,
                status = DownloadStatus.RUNNING
            )
        )

        val job = viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            try {
                val coroutine = currentCoroutineContext()
                toast(app.getString(R.string.attachment_downloading, fileName))
                val saved = RoomDownloadClient.downloadWithProgress(
                    origin = origin,
                    resource = resource,
                    token = token.orEmpty(),
                    contentKey = contentKey,
                    roomId = roomId,
                    onProgress = { loaded, total ->
                        val existing = _state.value.downloads.firstOrNull { it.key == taskKey }
                        if (existing != null && existing.status == DownloadStatus.RUNNING) {
                            upsertDownload(
                                existing.copy(
                                    loadedBytes = loaded,
                                    totalBytes = if (total > 0L) total else existing.totalBytes
                                )
                            )
                        }
                    }
                ) { input ->
                    val stream = object : FilterInputStream(input) {
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            coroutine.ensureActive()
                            return super.read(bytes, offset, length)
                        }
                    }
                    FileManager.saveIncomingFileOrThrow(app, fileName, stream)
                }
                coroutine.ensureActive()
                val location = if (saved.uri.scheme == "file") saved.uri.path.orEmpty() else "Downloads/WenBox/${saved.name}"
                upsertDownload(
                    DownloadTaskState(
                        key = taskKey,
                        fileName = saved.name,
                        resource = resource,
                        loadedBytes = saved.size,
                        totalBytes = saved.size,
                        status = DownloadStatus.COMPLETE,
                        savedUri = saved.uri,
                        savedName = saved.name,
                        savedMimeType = saved.mimeType,
                        savedLocation = location
                    )
                )
                toast(app.getString(R.string.attachment_saved, location))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message?.trim()?.takeIf { it.isNotBlank() }
                    ?: app.getString(R.string.attachment_failed)
                upsertDownload(
                    DownloadTaskState(
                        key = taskKey,
                        fileName = fileName,
                        resource = resource,
                        totalBytes = expectedSize,
                        status = DownloadStatus.FAILED,
                        errorMessage = detail
                    )
                )
                toast("下载失败：$detail")
            } finally {
                downloadJobs.remove(taskKey)
            }
        }
        downloadJobs[taskKey] = job
    }

    fun refreshRemoteFiles() {
        val snapshot = _state.value
        if (snapshot.mode != RoomMode.JOINED) return
        val room = snapshot.joinedRoom ?: return
        viewModelScope.launch {
            fetchRemoteFilesOnce(room, snapshot.joinedToken, snapshot.joinedContentKey)
        }
    }

    private suspend fun fetchRemoteFilesOnce(room: DiscoveredRoom, token: String, contentKey: String) {
        runCatching {
            val headers = buildMap {
                if (token.isNotBlank()) put("X-Room-Token", token)
                if (contentKey.isNotBlank()) put("X-WenBox-Encryption", "v1")
            }
            val (fCode, fRes) = HttpHelper.getJson("http://${room.ip}:${room.port}/api/files", headers)
            if (fCode == 200) {
                val arr = JSONObject(fRes).optJSONArray("files")
                val list = if (arr != null) {
                    (0 until arr.length()).mapNotNull { idx ->
                        val item = arr.optJSONObject(idx) ?: return@mapNotNull null
                        val id = item.optString("id", "")
                        val name = item.optString("name", "")
                        if (id.isBlank() || name.isBlank()) return@mapNotNull null
                        RemoteRoomFile(
                            id = id,
                            name = name,
                            size = item.optLong("size", 0L),
                            mimeType = item.optString("mimeType", "application/octet-stream"),
                            onDemand = item.optBoolean("onDemand", false),
                            ownerName = item.optString("ownerName", ""),
                            online = item.optBoolean("online", true)
                        )
                    }
                } else emptyList()
                if (_state.value.mode == RoomMode.JOINED && _state.value.joinedRoom?.ip == room.ip) {
                    _state.value = _state.value.copy(remoteFiles = list)
                }
            }
        }
    }


    /** 本机客户端 id 持久化，重建后保持一致，避免自己的消息被当成别人的重复显示 (A5/Rust 其它) */
    val phoneClientId: String = run {
        val prefs = application.getSharedPreferences(PREFS, Application.MODE_PRIVATE)
        val existing = prefs.getString(KEY_CLIENT_ID, null)
        if (!existing.isNullOrBlank()) {
            existing
        } else {
            val generated = "android_" + UUID.randomUUID().toString().take(8)
            prefs.edit().putString(KEY_CLIENT_ID, generated).apply()
            generated
        }
    }

    fun nickname(): String {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS, Application.MODE_PRIVATE)
        return prefs.getString(KEY_NICKNAME, null) ?: "${Build.BRAND}手机"
    }

    fun setNickname(value: String) {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS, Application.MODE_PRIVATE)
        prefs.edit().putString(KEY_NICKNAME, value).apply()
    }

    fun toast(message: String) {
        _toasts.tryEmit(message)
    }

    // ---------------- 房间模式 ----------------

    /** 按当前进程状态重建界面状态；View 重建后调用，不再无条件回到 HOST (A5) */
    fun syncFromManagers(serviceRunning: Boolean) {
        val active = RoomManager.currentRoom
        val mode = when {
            _state.value.mode == RoomMode.JOINED && _state.value.joinedRoom != null -> RoomMode.JOINED
            active != null && active.isActive -> RoomMode.HOST
            else -> RoomMode.CLIENT
        }
        _state.value = _state.value.copy(
            mode = mode,
            room = if (mode == RoomMode.HOST) active else _state.value.room,
            serviceRunning = serviceRunning
        )
        if (mode == RoomMode.JOINED) {
            val joined = _state.value.joinedRoom
            if (joined != null) startJoinedPolling(joined)
        }
    }

    fun setHostMode(cfg: RoomConfig) {
        pollJob?.cancel()
        pollJob = null
        _state.value = _state.value.copy(
            mode = RoomMode.HOST,
            room = cfg,
            joinedRoom = null,
            joinedMessages = emptyList(),
            joinedMembers = emptyList(),
            remoteFiles = emptyList(),
            onlineCount = RoomManager.getMembers().size,
            myMemberId = RoomManager.getHostMemberId(),
            joinedToken = ""
        )
    }

    /**
     * 房主信息变化（房间名/IP/在线数）只刷新状态条数据，
     * 不重建网卡列表，避免 setRoomMode -> renderNetworkInterfaces -> setHostIp 的递归 (A1)。
     */
    fun updateHostRoom(cfg: RoomConfig) {
        if (_state.value.mode != RoomMode.HOST) return
        _state.value = _state.value.copy(room = cfg, onlineCount = RoomManager.getMembers().size)
    }

    fun updateOnlineCount(count: Int) {
        _state.value = _state.value.copy(onlineCount = count)
    }

    fun setClientMode() {
        pollJob?.cancel()
        pollJob = null
        _state.value = _state.value.copy(
            mode = RoomMode.CLIENT,
            room = null,
            joinedRoom = null,
            joinedMessages = emptyList(),
            joinedMembers = emptyList(),
            remoteFiles = emptyList(),
            myMemberId = "",
            joinedToken = "",
            joinedContentKey = ""
        )
    }

    fun updateServiceRunning(running: Boolean) {
        _state.value = _state.value.copy(serviceRunning = running)
    }

    // ---------------- 加入 / 退出他人房间 ----------------

    fun joinRemoteRoom(room: DiscoveredRoom, pin: String, nickname: String) {
        if (_state.value.sending) return
        _state.value = _state.value.copy(sending = true)
        viewModelScope.launch {
            try {
                val body = JSONObject().apply {
                    put("pin", pin)
                    put("name", nickname)
                    put("platform", "Android")
                }
                val candidates = room.candidateIps()
                var response: Triple<String, Int, String>? = null
                var lastError: Exception? = null
                for (candidateIp in candidates) {
                    try {
                        val (code, resText) = HttpHelper.postJson("http://$candidateIp:${room.port}/api/room/join", body)
                        response = Triple(candidateIp, code, resText)
                        break
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                val (activeIp, code, resText) = response ?: run {
                    val reason = lastError?.message ?: "连接超时"
                    val vpnHint = if (NetworkUtils.isVpnActive(getApplication())) "；检测到 VPN 已开启，请尝试放行局域网或关闭 VPN" else ""
                    _toasts.tryEmit("连接 ${room.ip}:${room.port} 失败（请确认 Windows 防火墙已放行公用网络 TCP 9527$vpnHint）: $reason")
                    return@launch
                }
                val baseRoom = if (activeIp == room.ip) room else room.copy(ip = activeIp)
                when {
                    code == 429 -> {
                        val message = runCatching { JSONObject(resText).optString("message") }.getOrNull()
                        _toasts.tryEmit(message?.takeIf { it.isNotBlank() } ?: "尝试过多，请稍后再试")
                    }
                    code == 200 -> {
                        val json = JSONObject(resText)
                        if (json.optBoolean("success", false)) {
                            val token = json.optString("token", "")
                            val roomJson = json.optJSONObject("room")
                            val contentKey = roomJson?.optString("contentKey", "")
                                ?: json.optString("contentKey", "")
                            // 手动输入 IP 加入时 roomId/roomName 为空，必须用服务端返回补全（AES-GCM AAD 依赖真实 roomId）
                            val resolvedRoom = baseRoom.copy(
                                roomId = roomJson?.optString("roomId", "")?.takeIf { it.isNotBlank() } ?: baseRoom.roomId,
                                roomName = roomJson?.optString("roomName", "")?.takeIf { it.isNotBlank() } ?: baseRoom.roomName,
                                hostDevice = roomJson?.optString("hostDevice", "")?.takeIf { it.isNotBlank() } ?: baseRoom.hostDevice
                            )
                            val dissolvedDefault = RoomManager.currentRoom?.let { it.isActive && it.autoCreated } == true
                            if (dissolvedDefault) {
                                // A device should present one room at a time.  The
                                // startup room is only a convenience receiver.
                                RoomManager.closeRoom()
                            }
                            _state.value = _state.value.copy(
                                mode = RoomMode.JOINED,
                                joinedRoom = resolvedRoom,
                                myMemberId = json.optString("memberId", ""),
                                joinedMessages = emptyList(),
                                sending = false,
                                joinedToken = token,
                                joinedContentKey = contentKey,
                                room = if (dissolvedDefault) null else _state.value.room
                            )
                            startJoinedPolling(resolvedRoom)
                            _toasts.tryEmit(
                                if (dissolvedDefault) getApplication<Application>().getString(R.string.toast_room_joined_dissolved, resolvedRoom.roomName)
                                else getApplication<Application>().getString(R.string.toast_room_joined, resolvedRoom.roomName)
                            )
                        } else {
                            _toasts.tryEmit("加入失败: ${json.optString("message", "入房密码不正确")}")
                        }
                    }
                    else -> _toasts.tryEmit("连接房主失败: HTTP $code")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _toasts.tryEmit("网络连接异常: ${e.message}")
            } finally {
                _state.value = _state.value.copy(sending = false)
            }
        }
    }

    /** 退出房间：先通知房主，成员列表即时更新，不必等 15 秒超时 (P2) */
    fun leaveJoinedRoom() {
        val room = _state.value.joinedRoom
        val token = _state.value.joinedToken
        pollJob?.cancel()
        pollJob = null
        _state.value = _state.value.copy(
            mode = RoomMode.CLIENT,
            joinedRoom = null,
            joinedMessages = emptyList(),
            joinedMembers = emptyList(),
            remoteFiles = emptyList(),
            myMemberId = "",
            joinedToken = "",
            joinedContentKey = ""
        )
        if (room != null && !token.isNullOrBlank()) {
            viewModelScope.launch {
                runCatching {
                    HttpHelper.postJson(
                        "http://${room.ip}:${room.port}/api/room/leave",
                        JSONObject().put("token", token),
                        mapOf("X-Room-Token" to token)
                    )
                }
            }
        }
        _toasts.tryEmit("已退出房间")
    }

    // ---------------- JOINED 轮询 ----------------

    fun startJoinedPolling(room: DiscoveredRoom) {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            var lastMsgTs = 0L
            var failCount = 0
            val knownIds = _state.value.joinedMessages.map { it.id }.toMutableSet()
            while (isActive && _state.value.mode == RoomMode.JOINED) {
                var cycleSuccess = false
                try {
                    val activeRoom = _state.value.joinedRoom ?: room
                    val token = _state.value.joinedToken
                    val contentKey = _state.value.joinedContentKey
                    val headers = buildMap {
                        if (!token.isNullOrBlank()) put("X-Room-Token", token)
                        if (contentKey.isNotBlank()) put("X-WenBox-Encryption", "v1")
                    }

                    // 1. 心跳：向房主注册身份，同时同步房间状态
                    val hbBody = JSONObject().apply {
                        put("name", nickname())
                        put("platform", "Mobile")
                        put("roomId", activeRoom.roomId)
                        if (!token.isNullOrBlank()) put("token", token)
                    }
                    val (hbCode, hbRes) = HttpHelper.postJson("http://${activeRoom.ip}:${activeRoom.port}/api/room/heartbeat", hbBody, headers)
                    if (hbCode == 200) {
                        cycleSuccess = true
                        val hbJson = JSONObject(hbRes)
                        val memberId = hbJson.optString("memberId", "")
                        val roomObj = hbJson.optJSONObject("room")
                        if (roomObj != null && !roomObj.optBoolean("isActive", true)) {
                            _toasts.tryEmit("房主已关闭房间")
                            setClientMode()
                            return@launch
                        }
                        if (roomObj != null) {
                            val newRoomId = roomObj.optString("roomId", "")
                            val newRoomName = roomObj.optString("roomName", "")
                            if (newRoomId.isNotBlank() && newRoomId != _state.value.joinedRoom?.roomId) {
                                _state.value = _state.value.copy(
                                    joinedRoom = activeRoom.copy(roomId = newRoomId, roomName = newRoomName.ifBlank { activeRoom.roomName })
                                )
                            }
                        }
                        if (memberId.isNotBlank() && memberId != _state.value.myMemberId) {
                            _state.value = _state.value.copy(myMemberId = memberId)
                        }
                    } else if (hbCode == 401) {
                        _toasts.tryEmit("房间需要密码或凭证已失效，请重新加入")
                        setClientMode()
                        return@launch
                    }

                    val currentRoom = _state.value.joinedRoom ?: activeRoom

                    // 2. 成员列表
                    val (mCode, mRes) = HttpHelper.getJson("http://${currentRoom.ip}:${currentRoom.port}/api/room/members", headers)
                    if (mCode == 200) {
                        cycleSuccess = true
                        val mJson = JSONObject(mRes)
                        val arr = mJson.optJSONArray("members")
                        val members = if (arr != null) {
                            (0 until arr.length()).mapNotNull { idx ->
                                val item = arr.optJSONObject(idx) ?: return@mapNotNull null
                                val name = item.optString("name", "成员").ifBlank { "成员" }
                                val ip = item.optString("ip", "")
                                name to ip
                            }
                        } else emptyList()
                        val count = mJson.optInt("count", members.size.coerceAtLeast(1))
                        _state.value = _state.value.copy(onlineCount = count, joinedMembers = members)
                    }

                    // 2.5 同步房间共享文件列表，让安卓端「文件」页可直接看到并下载远端文件
                    fetchRemoteFilesOnce(currentRoom, token, contentKey)

                    // 3. 增量拉取消息。解析放到 Default 线程，避免首轮大图 base64 卡主线程 (P2)
                    val msgUrl = buildString {
                        append("http://${currentRoom.ip}:${currentRoom.port}/api/messages")
                        val params = mutableListOf<String>()
                        if (lastMsgTs > 0) params.add("since=${lastMsgTs - 1}")
                        if (contentKey.isNotBlank()) params.add("enc=1")
                        if (params.isNotEmpty()) append("?").append(params.joinToString("&"))
                    }
                    val (code, res) = HttpHelper.getJson(msgUrl, headers)
                    if (code == 200) {
                        cycleSuccess = true
                        val parsed = withContext(Dispatchers.Default) {
                            val arr = JSONObject(res).optJSONArray("messages") ?: return@withContext emptyList()
                            (0 until arr.length()).mapNotNull { index ->
                                val item = arr.optJSONObject(index) ?: return@mapNotNull null
                                val rawContent = item.optString("content", "")
                                val content = if (contentKey.isNotBlank()) {
                                    runCatching {
                                        ContentCrypto.decryptText(contentKey, ContentCrypto.messageAad(currentRoom.roomId), rawContent)
                                    }.getOrDefault("🔒 无法解密此消息")
                                } else rawContent
                                ChatMessage(
                                    id = item.optString("id", ""),
                                    senderName = item.optString("senderName", "成员"),
                                    content = content,
                                    timestamp = item.optLong("timestamp", System.currentTimeMillis()),
                                    isFromPhone = false,
                                    senderIp = item.optString("senderIp", ""),
                                    clientId = item.optString("clientId", "")
                                )
                            }
                        }
                        if (parsed.isNotEmpty()) {
                            val incoming = parsed.filter { msg ->
                                val id = msg.id.ifBlank { "${msg.timestamp}-${msg.content.hashCode()}" }
                                if (knownIds.contains(id)) {
                                    false
                                } else {
                                    knownIds.add(id)
                                    true
                                }
                            }.map { msg ->
                                // 自己的消息由本机直接加入列表，这里过滤掉服务端回显
                                msg.copy(id = msg.id.ifBlank { UUID.randomUUID().toString() })
                            }.filter { it.clientId.isBlank() || it.clientId != phoneClientId }

                            val merged = (_state.value.joinedMessages + incoming)
                                .distinctBy { it.id }
                                .sortedBy { it.timestamp }
                                .takeLast(MAX_UI_MESSAGES)
                            _state.value = _state.value.copy(joinedMessages = merged)
                            parsed.forEach { if (it.timestamp > lastMsgTs) lastMsgTs = it.timestamp }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 网络抖动：计入失败次数后重试
                }

                if (cycleSuccess) {
                    failCount = 0
                } else {
                    failCount++
                }
                if (failCount >= 5) {
                    _toasts.tryEmit("房主已解散房间或网络中断，已返回大厅")
                    setClientMode()
                    return@launch
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    // ---------------- 发送 ----------------

    fun sendMessage(text: String) {
        if (_state.value.mode == RoomMode.CLIENT || text.isBlank()) return
        val app = getApplication<Application>()
        val localIfaces = NetworkUtils.getAllLocalIpAddresses(app)
        val myIp = if (_state.value.mode == RoomMode.JOINED) {
            val targetIp = _state.value.joinedRoom?.ip.orEmpty()
            NetworkUtils.findMatchingInterface(targetIp, localIfaces)?.ip ?: localIfaces.firstOrNull()?.ip ?: ""
        } else {
            RoomManager.currentRoom?.hostIp?.takeIf { ip -> localIfaces.any { it.ip == ip } }
                ?: localIfaces.firstOrNull()?.ip
                ?: ""
        }
        val nick = nickname()

        if (_state.value.mode == RoomMode.HOST) {
            MessageManager.addPhoneMessage(text, nick, myIp, phoneClientId)
            return
        }

        val room = _state.value.joinedRoom ?: return
        val token = _state.value.joinedToken
        val contentKey = _state.value.joinedContentKey
        viewModelScope.launch {
            try {
                val wireText = if (contentKey.isNotBlank()) {
                    ContentCrypto.encryptText(contentKey, ContentCrypto.messageAad(room.roomId), text)
                } else text
                val body = JSONObject().apply {
                    put("content", wireText)
                    put("senderName", nick)
                    put("senderIp", myIp)
                    put("clientId", phoneClientId)
                }
                val headers = buildMap {
                    put("X-Room-Token", token)
                    if (contentKey.isNotBlank()) put("X-WenBox-Encryption", "v1")
                }
                val (code, _) = HttpHelper.postJson("http://${room.ip}:${room.port}/api/messages", body, headers)
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                if (!isCurrentJoinedRoom(room, token)) return@launch
                // 自己的消息只写进会话列表，绝不写进本机 MessageManager：
                // 否则加入别人房间的消息会出现在本机房间的服务端，造成串房 (A3)
                appendJoinedMessage(
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        senderName = nick,
                        content = text,
                        timestamp = System.currentTimeMillis(),
                        isFromPhone = true,
                        senderIp = myIp,
                        clientId = phoneClientId
                    )
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // 在 ViewModel 作用域内发送，切页/重建后不会抛 IllegalStateException (A8)
                _toasts.tryEmit("发送失败，请检查连接后重试")
            }
        }
    }

    /**
     * 发送文件到 JOINED 房间。UI 只负责给出 ContentResolver + Uri，
     * 上传在 viewModelScope 中完成，View 被销毁也不会中断或抛异常 (A8)。
     */
    fun sendFileToJoinedRoom(resolver: ContentResolver, uri: Uri, fileName: String, sizeLabel: String) {
        val room = _state.value.joinedRoom ?: return
        val token = _state.value.joinedToken
        viewModelScope.launch {
            var tempFile: File? = null
            try {
                _toasts.tryEmit("正在上传「$fileName」…")
                val buffer = withContext(Dispatchers.IO) {
                    val target = File.createTempFile("wenbox_upload_", ".tmp", getApplication<Application>().cacheDir)
                    tempFile = target
                    resolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    } ?: throw IllegalStateException("无法读取所选文件")
                    target
                }
                val headers = mapOf("X-Room-Token" to token)
                val contentKey = _state.value.joinedContentKey
                val (code, res) = withContext(Dispatchers.IO) {
                    buffer.inputStream().use { stream ->
                        if (contentKey.isNotBlank()) {
                            HttpHelper.uploadEncryptedFile(
                                "http://${room.ip}:${room.port}/api/upload",
                                fileName,
                                stream,
                                buffer.length(),
                                contentKey,
                                room.roomId,
                                headers
                            )
                        } else {
                            HttpHelper.uploadFile("http://${room.ip}:${room.port}/api/upload", fileName, stream, headers)
                        }
                    }
                }
                if (code !in 200..299) {
                    _toasts.tryEmit("上传文件失败 (code: $code)")
                    return@launch
                }
                if (!isCurrentJoinedRoom(room, token)) return@launch
                val fileId = runCatching { JSONObject(res).optString("fileId", "") }.getOrDefault("")
                val encoded = java.net.URLEncoder.encode(fileName, "UTF-8")
                val dlUrl = if (fileId.isNotBlank()) "/api/download/$fileId" else "/api/download/$encoded"
                val msg = "[file:$fileName|$sizeLabel|$dlUrl]"
                val wireMsg = if (contentKey.isNotBlank()) {
                    ContentCrypto.encryptText(contentKey, ContentCrypto.messageAad(room.roomId), msg)
                } else msg
                val localIfaces = NetworkUtils.getAllLocalIpAddresses(getApplication())
                val matchedIp = NetworkUtils.findMatchingInterface(room.ip, localIfaces)?.ip
                    ?: localIfaces.firstOrNull()?.ip
                    ?: ""
                val body = JSONObject().apply {
                    put("content", wireMsg)
                    put("senderName", nickname())
                    put("senderIp", matchedIp)
                    put("clientId", phoneClientId)
                }
                val (messageCode, _) = HttpHelper.postJson("http://${room.ip}:${room.port}/api/messages", body, headers)
                check(messageCode in 200..299) { "文件已上传，但消息发送失败" }
                if (!isCurrentJoinedRoom(room, token)) return@launch
                appendJoinedMessage(
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        senderName = nickname(),
                        content = msg,
                        timestamp = System.currentTimeMillis(),
                        isFromPhone = true,
                        senderIp = "",
                        clientId = phoneClientId
                    )
                )
                _toasts.tryEmit("文件「$fileName」发送成功")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _toasts.tryEmit("发送文件出错: ${e.message}")
            } finally {
                tempFile?.delete()
            }
        }
    }

    private fun isCurrentJoinedRoom(room: DiscoveredRoom, token: String) =
        _state.value.mode == RoomMode.JOINED && _state.value.joinedRoom?.roomId == room.roomId && _state.value.joinedToken == token

    private fun appendJoinedMessage(msg: ChatMessage) {
        val merged = (_state.value.joinedMessages + msg).distinctBy { it.id }.sortedBy { it.timestamp }
        _state.value = _state.value.copy(joinedMessages = merged.takeLast(MAX_UI_MESSAGES))
    }

    /** 清空 JOINED 会话流（只影响本机视图，不动本机房间的消息） */
    fun clearJoinedMessages() {
        _state.value = _state.value.copy(joinedMessages = emptyList())
    }

    override fun onCleared() {
        // 页面/进程销毁时主动通知房主，避免成员残留到 15 秒超时 (A5)
        val room = _state.value.joinedRoom
        val token = _state.value.joinedToken
        if (room != null && !token.isNullOrBlank()) {
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    HttpHelper.postJson(
                        "http://${room.ip}:${room.port}/api/room/leave",
                        JSONObject().put("token", token),
                        mapOf("X-Room-Token" to token)
                    )
                }
            }
        }
        super.onCleared()
    }

    companion object {
        const val PREFS = "wenbox_prefs"
        private const val KEY_NICKNAME = "user_nickname"
        private const val KEY_CLIENT_ID = "client_id"
        private const val POLL_INTERVAL_MS = 3000L
        private const val MAX_UI_MESSAGES = 500
    }
}
