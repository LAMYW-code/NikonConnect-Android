package com.nikonconnect.app.camera

import android.net.Network
import com.nikonconnect.ptp.PtpDeviceInfo
import com.nikonconnect.ptp.PtpIpCodec
import com.nikonconnect.ptp.PtpReader
import com.nikonconnect.ptp.PtpIpPacket
import com.nikonconnect.ptp.PtpIpPacketType
import com.nikonconnect.ptp.PtpObjectInfo
import com.nikonconnect.ptp.PtpOperationCode
import com.nikonconnect.ptp.PtpProtocolException
import com.nikonconnect.ptp.PtpWriter
import com.nikonconnect.ptp.PtpCameraResponseException
import com.nikonconnect.ptp.ExposureProperty
import com.nikonconnect.ptp.RemoteProperty
import com.nikonconnect.ptp.NIKON_AUTO_ISO_PROPERTY_CODES
import com.nikonconnect.ptp.NikonAutoIsoProperty
import com.nikonconnect.ptp.parseRemoteProperty
import com.nikonconnect.ptp.parseNikonAutoIsoProperty
import com.nikonconnect.ptp.extractLiveViewJpeg
import com.nikonconnect.ptp.requireSingleCaptureMode
import com.nikonconnect.ptp.PtpResponseCode
import com.nikonconnect.ptp.NikonAutofocusResult
import com.nikonconnect.ptp.autofocusReadyResult
import com.nikonconnect.ptp.autofocusStartResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

data class ConnectedCamera(
    val friendlyName: String,
    val deviceInfo: PtpDeviceInfo,
)

data class AssetPage(
    val items: List<PtpObjectInfo>,
    val hasMore: Boolean,
)

data class InitialAssetScanProgress(
    val items: List<PtpObjectInfo>,
    val jpegCount: Int,
    val rawCount: Int,
    val scannedCandidates: Int,
    val totalCandidates: Int,
)

data class RemotePropertyWriteResult(
    val autoIsoControlDetected: Boolean = false,
    val autoIsoWasDisabled: Boolean = false,
)

class PtpIpCameraSession(
    private val network: Network,
    private val initiatorGuid: ByteArray,
    private val host: String = "192.168.1.1",
    private val port: Int = 15_740,
) : AutoCloseable {
    private var commandChannel: PacketChannel? = null
    private var eventChannel: PacketChannel? = null
    private var eventJob: Job? = null
    private var nextTransactionId = 1u
    private val closed = AtomicBoolean(false)
    private val commandMutex = Mutex()
    private var assetHandles: List<UInt>? = null
    private var nextAssetIndex = 0
    private var remoteMode = false
    private var liveView = false
    private var deviceInfo: PtpDeviceInfo? = null

    private suspend fun <T> remoteTransaction(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        commandMutex.withLock {
            ensureOpen()
            try { block() }
            catch (error: PtpCameraResponseException) { throw error }
            catch (error: CancellationException) { throw error }
            catch (error: java.io.IOException) { close(); throw error }
        }
    }

    suspend fun enterRemoteControl() = remoteTransaction {
        val info = deviceInfo ?: error("相机尚未连接")
        if (!remoteMode && info.supports(PtpOperationCode.NIKON_CHANGE_CAMERA_MODE)) {
            requestResponseUnlocked(PtpOperationCode.NIKON_CHANGE_CAMERA_MODE, listOf(1u))
            remoteMode = true
        }
    }

    suspend fun readRemoteProperties(): List<RemoteProperty> = remoteTransaction {
        val info = deviceInfo ?: error("相机尚未连接")
        if (!info.supports(PtpOperationCode.GET_DEVICE_PROP_DESC)) return@remoteTransaction emptyList()
        ExposureProperty.entries.filter { it.code in info.propertiesSupported }.mapNotNull { property ->
            try {
                parseRemoteProperty(property, requestDataUnlocked(PtpOperationCode.GET_DEVICE_PROP_DESC,
                    listOf(property.code.toUInt()), 65_536))
            } catch (error: PtpCameraResponseException) {
                if (error.responseCode.toInt() in setOf(0x2005, 0x200A)) null else throw error
            }
        }
    }

    suspend fun writeRemoteProperty(property: ExposureProperty, value: Long): RemotePropertyWriteResult = remoteTransaction {
        val info = deviceInfo ?: error("相机尚未连接")
        check(info.supports(PtpOperationCode.GET_DEVICE_PROP_DESC)) { "当前连接不支持读取参数范围" }
        check(info.supports(PtpOperationCode.SET_DEVICE_PROP_VALUE)) { "当前连接不支持修改参数" }
        // Re-read: physical dials / camera mode may have changed since the screen was opened.
        val descriptor = parseRemoteProperty(property, requestDataUnlocked(PtpOperationCode.GET_DEVICE_PROP_DESC,
            listOf(property.code.toUInt()), 65_536))
        val bytes = descriptor.encode(value)

        val autoIsoProperties = if (property == ExposureProperty.ISO && value != 65_535L) {
            readNikonAutoIsoPropertiesUnlocked(info)
        } else {
            emptyList()
        }
        val enabledAutoIsoProperties = autoIsoProperties.filter(NikonAutoIsoProperty::enabled)
        enabledAutoIsoProperties.forEach { autoIso ->
            writeScalarPropertyUnlocked(autoIso.code, autoIso.encode(enabled = false))
            awaitAutoIsoDisabledUnlocked(autoIso.code)
        }

        writeScalarPropertyUnlocked(property.code, bytes)
        awaitRemotePropertyValueUnlocked(property, value)
        RemotePropertyWriteResult(
            autoIsoControlDetected = autoIsoProperties.isNotEmpty(),
            autoIsoWasDisabled = enabledAutoIsoProperties.isNotEmpty(),
        )
    }

    private fun readNikonAutoIsoPropertiesUnlocked(info: PtpDeviceInfo): List<NikonAutoIsoProperty> =
        NIKON_AUTO_ISO_PROPERTY_CODES.filter { it in info.propertiesSupported }.mapNotNull { code ->
            try {
                parseNikonAutoIsoProperty(code, requestDataUnlocked(PtpOperationCode.GET_DEVICE_PROP_DESC,
                    listOf(code.toUInt()), 65_536))
            } catch (error: PtpCameraResponseException) {
                if (error.responseCode.toInt() in setOf(0x2005, 0x200A)) null else throw error
            }
        }

    private suspend fun awaitAutoIsoDisabledUnlocked(code: UShort) {
        repeat(PROPERTY_READBACK_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(PROPERTY_READBACK_DELAY_MS)
            try {
                val descriptor = parseNikonAutoIsoProperty(code,
                    requestDataUnlocked(PtpOperationCode.GET_DEVICE_PROP_DESC, listOf(code.toUInt()), 65_536))
                if (!descriptor.enabled) return
            } catch (error: PtpCameraResponseException) {
                if (error.responseCode != PtpResponseCode.DEVICE_BUSY || attempt == PROPERTY_READBACK_ATTEMPTS - 1) {
                    throw error
                }
            }
        }
        error("自动 ISO 未能关闭；请在相机的 ISO 感光度设置中关闭后重试。")
    }

    private suspend fun awaitRemotePropertyValueUnlocked(property: ExposureProperty, value: Long) {
        repeat(PROPERTY_READBACK_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(PROPERTY_READBACK_DELAY_MS)
            try {
                val descriptor = parseRemoteProperty(property,
                    requestDataUnlocked(PtpOperationCode.GET_DEVICE_PROP_DESC, listOf(property.code.toUInt()), 65_536))
                if (descriptor.current == value) return
            } catch (error: PtpCameraResponseException) {
                if (error.responseCode != PtpResponseCode.DEVICE_BUSY || attempt == PROPERTY_READBACK_ATTEMPTS - 1) {
                    throw error
                }
            }
        }
        error("相机未保持${property.label}设置；请检查曝光模式和机身拨盘。")
    }

    private fun writeScalarPropertyUnlocked(code: UShort, bytes: ByteArray) {
        val transaction = nextTransaction()
        val command = commandChannel ?: error("命令通道未连接")
        command.send(PtpIpCodec.encodeOperationRequest(PtpOperationCode.SET_DEVICE_PROP_VALUE,
            transaction, listOf(code.toUInt()), dataPhase = 2u))
        command.send(PtpIpCodec.encodePacket(PtpIpPacketType.START_DATA,
            PtpWriter().writeUInt(transaction).writeULong(bytes.size.toULong()).toByteArray()))
        command.send(PtpIpCodec.encodePacket(PtpIpPacketType.END_DATA,
            PtpWriter().writeUInt(transaction).writeBytes(bytes).toByteArray()))
        validateResponse(command.receive(), transaction)
    }

    suspend fun startLiveView() = remoteTransaction {
        val info = deviceInfo ?: error("相机尚未连接")
        check(listOf(PtpOperationCode.NIKON_START_LIVE_VIEW, PtpOperationCode.NIKON_END_LIVE_VIEW,
            PtpOperationCode.NIKON_GET_LIVE_VIEW_IMAGE).all(info::supports)) { "当前连接未报告完整的实时取景能力" }
        if (!liveView) {
            requestResponseUnlocked(PtpOperationCode.NIKON_START_LIVE_VIEW)
            liveView = true
        }
    }

    suspend fun readLiveViewFrame(): ByteArray = remoteTransaction {
        check(liveView) { "取景未开启" }
        extractLiveViewJpeg(requestDataUnlocked(PtpOperationCode.NIKON_GET_LIVE_VIEW_IMAGE, maxBytes = 8 * 1024 * 1024))
    }

    suspend fun stopLiveView() = remoteTransaction {
        if (liveView) {
            requestResponseUnlocked(PtpOperationCode.NIKON_END_LIVE_VIEW)
            liveView = false
        }
    }

    suspend fun startAutofocus(): NikonAutofocusResult = remoteTransaction {
        val info = deviceInfo ?: error("相机尚未连接")
        check(info.supports(PtpOperationCode.NIKON_AF_DRIVE)) { "当前连接未报告自动对焦能力" }
        autofocusStartResult(
            requestResponseCodeUnlocked(PtpOperationCode.NIKON_AF_DRIVE),
            info.supports(PtpOperationCode.NIKON_DEVICE_READY),
        )
    }

    suspend fun pollAutofocus(): NikonAutofocusResult = remoteTransaction {
        check(deviceInfo?.supports(PtpOperationCode.NIKON_DEVICE_READY) == true) {
            "当前连接未报告对焦结果查询能力"
        }
        autofocusReadyResult(requestResponseCodeUnlocked(PtpOperationCode.NIKON_DEVICE_READY))
    }

    suspend fun cancelAutofocus() = remoteTransaction {
        check(deviceInfo?.supports(PtpOperationCode.NIKON_AF_DRIVE_CANCEL) == true) {
            "当前连接未报告自动对焦取消能力"
        }
        requestResponseUnlocked(PtpOperationCode.NIKON_AF_DRIVE_CANCEL)
    }

    /** One command only. Confirmation uses newly created card objects, never a retry of the shutter. */
    suspend fun captureToCard(): Boolean = remoteTransaction {
        val info = deviceInfo ?: error("相机尚未连接")
        if (info.supports(PtpOperationCode.GET_DEVICE_PROP_DESC)) {
            if (0x5013.toUShort() in info.propertiesSupported) {
                requireSingleCaptureMode(requestDataUnlocked(PtpOperationCode.GET_DEVICE_PROP_DESC, listOf(0x5013u), 65_536))
            }
            if (ExposureProperty.SHUTTER.code in info.propertiesSupported) {
                val shutter = parseRemoteProperty(ExposureProperty.SHUTTER,
                    requestDataUnlocked(PtpOperationCode.GET_DEVICE_PROP_DESC, listOf(0x500Du), 65_536))
                check(shutter.current in 1..300_000L) { "第一版仅支持最长 30 秒的定时曝光，请退出 B/T 门并调整快门。" }
            }
        }
        val before = remoteObjectHandlesUnlocked()
        if (info.supports(PtpOperationCode.NIKON_CAPTURE_TO_CARD)) {
            requestResponseUnlocked(PtpOperationCode.NIKON_CAPTURE_TO_CARD,
                listOf(if (liveView) 0xFFFFFFFFu else 0xFFFFFFFEu, 0u))
        } else {
            check(info.supports(PtpOperationCode.INITIATE_CAPTURE)) { "当前连接未报告拍摄能力" }
            requestResponseUnlocked(PtpOperationCode.INITIATE_CAPTURE, listOf(0u, 0u))
        }
        repeat(15) {
            delay(1000)
            try {
                if ((remoteObjectHandlesUnlocked() - before).isNotEmpty()) return@remoteTransaction true
            } catch (error: PtpCameraResponseException) {
                if (error.responseCode != PtpResponseCode.DEVICE_BUSY) throw error
            }
        }
        false
    }

    private fun remoteObjectHandlesUnlocked(): Set<UInt> = PtpIpCodec.parseUIntArray(
        requestDataUnlocked(PtpOperationCode.GET_OBJECT_HANDLES, listOf(0xFFFFFFFFu, 0u, 0u)),
    ).toSet()

    suspend fun leaveRemoteControl() = remoteTransaction {
        try {
            if (liveView) {
                requestResponseUnlocked(PtpOperationCode.NIKON_END_LIVE_VIEW)
                liveView = false
            }
        } finally {
            if (remoteMode) {
                requestResponseUnlocked(PtpOperationCode.NIKON_CHANGE_CAMERA_MODE, listOf(0u))
                remoteMode = false
            }
        }
    }

    suspend fun connect(): ConnectedCamera = withContext(Dispatchers.IO) {
        try {
            val command = openChannel()
            commandChannel = command
            command.send(
                PtpIpCodec.encodeInitCommandRequest(
                    guid = initiatorGuid,
                    friendlyName = "NikonConnectAndroid",
                ),
            )
            val ackPacket = command.receive()
            if (ackPacket.type == PtpIpPacketType.INIT_FAIL) {
                throw PtpProtocolException("相机拒绝了 PTP/IP 连接。")
            }
            if (ackPacket.type != PtpIpPacketType.INIT_COMMAND_ACK) {
                throw PtpProtocolException("相机未返回 InitCommandAck。")
            }
            val ack = PtpIpCodec.parseInitCommandAck(ackPacket.payload)
            if ((ack.protocolVersion shr 16) != 1u) {
                throw PtpProtocolException("不兼容的 PTP/IP 协议版本：${ack.protocolVersion}")
            }

            val event = openChannel()
            eventChannel = event
            event.send(PtpIpCodec.encodeInitEventRequest(ack.connectionNumber))
            val eventAck = event.receive()
            if (eventAck.type != PtpIpPacketType.INIT_EVENT_ACK) {
                throw PtpProtocolException("相机未返回 InitEventAck。")
            }
            startEventLoop(event)

            val deviceInfoPayload = requestDataUnlocked(PtpOperationCode.GET_DEVICE_INFO)
            val deviceInfo = PtpIpCodec.parseDeviceInfo(deviceInfoPayload)
            this@PtpIpCameraSession.deviceInfo = deviceInfo
            requestResponseUnlocked(PtpOperationCode.OPEN_SESSION, parameters = listOf(1u))

            ConnectedCamera(
                friendlyName = ack.responderFriendlyName.ifBlank { "Nikon 相机" },
                deviceInfo = deviceInfo,
            )
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    suspend fun loadAssetsPage(limit: Int, reset: Boolean): AssetPage = withContext(Dispatchers.IO) {
        commandMutex.withLock {
            ensureOpen()
            if (reset || assetHandles == null) {
                resetAssetHandlesUnlocked()
            }

            val handles = assetHandles.orEmpty()
            val items = mutableListOf<PtpObjectInfo>()
            while (items.size < limit && nextAssetIndex < handles.size) {
                val handle = handles[nextAssetIndex++]
                val info = PtpIpCodec.parseObjectInfo(
                    requestDataUnlocked(
                        operation = PtpOperationCode.GET_OBJECT_INFO,
                        parameters = listOf(handle),
                        maxBytes = 1_048_576,
                    ),
                    handle,
                )
                if (!info.isDirectory && info.assetKind != null) items += info
            }
            AssetPage(items, nextAssetIndex < handles.size)
        }
    }

    suspend fun loadInitialAssets(
        jpegLimit: Int = 100,
        rawLimit: Int = 100,
        onProgress: (InitialAssetScanProgress) -> Unit = {},
    ): AssetPage = withContext(Dispatchers.IO) {
        require(jpegLimit >= 0) { "jpegLimit must not be negative" }
        require(rawLimit >= 0) { "rawLimit must not be negative" }

        commandMutex.withLock {
            ensureOpen()
            resetAssetHandlesUnlocked()
        }

        val quota = InitialAssetQuota(jpegLimit, rawLimit)
        var scannedCandidates = 0
        var acceptedSinceProgress = 0
        var scannedSinceProgress = 0
        var consecutiveFailures = 0
        val totalCandidates = commandMutex.withLock { assetHandles.orEmpty().size }

        while (!quota.isComplete) {
            val handle = commandMutex.withLock {
                ensureOpen()
                val handles = assetHandles.orEmpty()
                if (nextAssetIndex >= handles.size) null else handles[nextAssetIndex++]
            } ?: break

            scannedCandidates++
            scannedSinceProgress++
            val info = try {
                commandMutex.withLock {
                    ensureOpen()
                    PtpIpCodec.parseObjectInfo(
                        requestDataUnlocked(
                            operation = PtpOperationCode.GET_OBJECT_INFO,
                            parameters = listOf(handle),
                            maxBytes = 1_048_576,
                        ),
                        handle,
                    )
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                consecutiveFailures++
                if (closed.get() || consecutiveFailures >= MAX_CONSECUTIVE_OBJECT_INFO_FAILURES) throw error
                null
            }

            if (info != null) {
                consecutiveFailures = 0
                if (quota.offer(info)) acceptedSinceProgress++
            }
            if (acceptedSinceProgress >= INITIAL_SCAN_PROGRESS_BATCH ||
                scannedSinceProgress >= INITIAL_SCAN_CANDIDATE_PROGRESS_BATCH
            ) {
                onProgress(quota.toProgress(scannedCandidates, totalCandidates))
                acceptedSinceProgress = 0
                scannedSinceProgress = 0
            }
        }

        onProgress(quota.toProgress(scannedCandidates, totalCandidates))
        val hasMore = commandMutex.withLock { nextAssetIndex < assetHandles.orEmpty().size }
        AssetPage(quota.items.toList(), hasMore)
    }

    suspend fun loadThumbnail(handle: UInt): ByteArray? = withContext(Dispatchers.IO) {
        commandMutex.withLock {
            ensureOpen()
            runCatching {
                requestDataUnlocked(
                    operation = PtpOperationCode.GET_THUMB,
                    parameters = listOf(handle),
                    maxBytes = 16 * 1024 * 1024,
                ).takeIf(ByteArray::isNotEmpty)
            }.getOrNull()
        }
    }

    suspend fun downloadObject(
        asset: PtpObjectInfo,
        output: OutputStream,
        onProgress: (bytes: Long, total: Long) -> Unit,
    ): Long = withContext(Dispatchers.IO) {
        commandMutex.withLock {
            ensureOpen()
            requestDataToUnlocked(
                operation = PtpOperationCode.GET_OBJECT,
                parameters = listOf(asset.handle),
                output = output,
                maxBytes = Long.MAX_VALUE,
                onProgress = { transferred, reportedTotal ->
                    onProgress(transferred, maxOf(asset.compressedSize, reportedTotal))
                },
            )
        }
    }

    private fun openChannel(): PacketChannel {
        val socket = network.socketFactory.createSocket()
        socket.connect(InetSocketAddress(host, port), 8_000)
        socket.soTimeout = 15_000
        socket.tcpNoDelay = true
        return PacketChannel(socket)
    }

    private fun resetAssetHandlesUnlocked() {
        val storageIds = PtpIpCodec.parseUIntArray(
            requestDataUnlocked(PtpOperationCode.GET_STORAGE_IDS, maxBytes = 1_048_576),
        )
        val candidates = storageIds.ifEmpty { listOf(UInt.MAX_VALUE) }
        val handlesByStorage = candidates.map { storageId ->
            PtpIpCodec.parseUIntArray(
                requestDataUnlocked(
                    operation = PtpOperationCode.GET_OBJECT_HANDLES,
                    parameters = listOf(storageId, 0u, 0u),
                    maxBytes = 16 * 1024 * 1024,
                ),
            )
        }
        assetHandles = interleaveNewestHandles(handlesByStorage)
        nextAssetIndex = 0
    }

    private fun startEventLoop(channel: PacketChannel) {
        eventJob = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && !closed.get()) {
                val packet = runCatching { channel.receive() }.getOrNull() ?: break
                if (packet.type == PtpIpPacketType.PROBE_REQUEST) {
                    runCatching { channel.send(PtpIpCodec.encodePacket(PtpIpPacketType.PROBE_RESPONSE)) }
                }
            }
        }
    }

    private fun nextTransaction(): UInt = nextTransactionId++

    private fun requestResponseUnlocked(
        operation: PtpOperationCode,
        parameters: List<UInt> = emptyList(),
    ) {
        val responseCode = requestResponseCodeUnlocked(operation, parameters)
        if (responseCode != PtpResponseCode.OK) throw PtpCameraResponseException(responseCode)
    }

    private fun requestResponseCodeUnlocked(
        operation: PtpOperationCode,
        parameters: List<UInt> = emptyList(),
    ): UShort {
        val transactionId = nextTransaction()
        val command = commandChannel ?: throw PtpProtocolException("命令通道未连接。")
        command.send(PtpIpCodec.encodeOperationRequest(operation, transactionId, parameters))
        return responseCode(command.receive(), transactionId)
    }

    private fun requestDataUnlocked(
        operation: PtpOperationCode,
        parameters: List<UInt> = emptyList(),
        maxBytes: Long = 16 * 1024 * 1024,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        requestDataToUnlocked(operation, parameters, output, maxBytes)
        return output.toByteArray()
    }

    private fun requestDataToUnlocked(
        operation: PtpOperationCode,
        parameters: List<UInt>,
        output: OutputStream,
        maxBytes: Long,
        onProgress: (bytes: Long, total: Long) -> Unit = { _, _ -> },
    ): Long {
        val transactionId = nextTransaction()
        val command = commandChannel ?: throw PtpProtocolException("命令通道未连接。")
        command.send(PtpIpCodec.encodeOperationRequest(operation, transactionId, parameters))

        val first = command.receive()
        if (first.type == PtpIpPacketType.OPERATION_RESPONSE) {
            validateResponse(first, transactionId)
            return 0
        }
        if (first.type != PtpIpPacketType.START_DATA) {
            throw PtpProtocolException("数据请求收到意外包：${first.type}")
        }
        val start = PtpReader(first.payload)
        val startTransaction = start.readUInt()
        val totalLength = start.readULong()
        if (startTransaction != transactionId) throw PtpProtocolException("StartData 事务号不匹配。")
        if (totalLength > maxBytes.toULong()) {
            throw PtpProtocolException("相机返回的数据超过允许上限：$totalLength")
        }

        var transferred = 0L
        while (true) {
            val packet = command.receive()
            when (packet.type) {
                PtpIpPacketType.DATA, PtpIpPacketType.END_DATA -> {
                    val reader = PtpReader(packet.payload)
                    if (reader.readUInt() != transactionId) {
                        throw PtpProtocolException("数据包事务号不匹配。")
                    }
                    val bytes = reader.readBytes(reader.remaining)
                    output.write(bytes)
                    transferred += bytes.size
                    if (transferred > maxBytes) throw PtpProtocolException("接收数据超过允许上限。")
                    val safeTotal = totalLength.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
                    onProgress(transferred, safeTotal)
                    if (packet.type == PtpIpPacketType.END_DATA) break
                }
                else -> throw PtpProtocolException("数据阶段收到意外包：${packet.type}")
            }
        }
        validateResponse(command.receive(), transactionId)
        output.flush()
        return transferred
    }

    private fun validateResponse(packet: PtpIpPacket, transactionId: UInt) {
        val code = responseCode(packet, transactionId)
        if (code != PtpResponseCode.OK) throw PtpCameraResponseException(code)
    }

    private fun responseCode(packet: PtpIpPacket, transactionId: UInt): UShort {
        if (packet.type != PtpIpPacketType.OPERATION_RESPONSE) {
            throw PtpProtocolException("未收到 OperationResponse。")
        }
        val response = PtpIpCodec.parseResponse(packet.payload)
        if (response.transactionId != transactionId) {
            throw PtpProtocolException("响应事务号不匹配。")
        }
        return response.code
    }

    private fun ensureOpen() {
        if (closed.get() || commandChannel == null || eventChannel == null) {
            throw PtpProtocolException("PTP/IP 会话未连接。")
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        eventJob?.cancel()
        eventJob = null
        commandChannel?.close()
        eventChannel?.close()
        commandChannel = null
        eventChannel = null
        assetHandles = null
        nextAssetIndex = 0
    }
}

private fun InitialAssetQuota.toProgress(
    scannedCandidates: Int,
    totalCandidates: Int,
) = InitialAssetScanProgress(
    items = items.toList(),
    jpegCount = jpegCount,
    rawCount = rawCount,
    scannedCandidates = scannedCandidates,
    totalCandidates = totalCandidates,
)

private const val INITIAL_SCAN_PROGRESS_BATCH = 10
private const val INITIAL_SCAN_CANDIDATE_PROGRESS_BATCH = 25
private const val MAX_CONSECUTIVE_OBJECT_INFO_FAILURES = 3
private const val PROPERTY_READBACK_ATTEMPTS = 3
private const val PROPERTY_READBACK_DELAY_MS = 120L

private class PacketChannel(private val socket: Socket) : AutoCloseable {
    private val input = BufferedInputStream(socket.getInputStream())
    private val output = BufferedOutputStream(socket.getOutputStream())

    @Synchronized
    fun send(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    fun receive(): PtpIpPacket {
        val header = input.readExactly(8)
        val (length, type) = PtpIpCodec.parseHeader(header)
        return PtpIpPacket(type, input.readExactly(length - 8))
    }

    override fun close() {
        runCatching { socket.close() }
    }
}

private fun BufferedInputStream.readExactly(count: Int): ByteArray {
    val result = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val read = read(result, offset, count - offset)
        if (read < 0) throw EOFException("PTP/IP 连接提前关闭。")
        offset += read
    }
    return result
}
