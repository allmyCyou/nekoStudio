package libs.libs.libs.adb.usb.host

import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import libs.libs.libs.adb.key.AdbKeyManager
import libs.libs.libs.adb.public.AdbCommand
import libs.libs.libs.adb.public.AdbPacket
import libs.libs.libs.adb.connect.AdbStreamLike
import libs.libs.libs.adb.connect.AdbConnectionLike
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 完整的 ADB over USB Host (OTG) 连接。
 *
 * 与 TCP 版 [libs.libs.libs.adb.connect.AdbConnection] 平行、互不依赖：
 * - TCP 版：AdbConnection + AdbSocket + AdbStream
 * - USB 版：本类（含内置 UsbAdbStream）
 *
 * 两条链路共享底层 `AdbPacket` / `AdbCommand` / `AdbKeyManager`，握手与流控语义一致。
 * 本类不涉及任何 WiFi / TCP 逻辑，也不引用 `AdbConnection` / `AdbSocket` / `AdbStream`。
 */
public class AdbUsbHostConnection(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val keyManager: AdbKeyManager,
    private val connectionScope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
) : AdbConnectionLike {

    // ============ 传输层状态 ============
    @Volatile private var connection: UsbDeviceConnection? = null
    @Volatile private var usbInterface: UsbInterface? = null
    @Volatile private var inEndpoint: UsbEndpoint? = null
    @Volatile private var outEndpoint: UsbEndpoint? = null
    @Volatile private var transportClosed: Boolean = true
    // 是否拥有 USB 物理连接的所有权（决定 close() 时是否 release + close）
    @Volatile private var ownsTransport: Boolean = true

    private val readLock = Mutex()
    private val writeLock = Mutex()

    // ============ ADB 连接层状态 ============
    @Volatile private var useChecksum: Boolean = true
    private val _state = MutableStateFlow<UsbAdbState>(UsbAdbState.Disconnected)
    public val state: StateFlow<UsbAdbState> = _state.asStateFlow()

    public var banner: String = ""
        private set
    public var negotiatedVersion: Int = AdbCommand.A_VERSION
        private set
    public var negotiatedMaxPayloadSize: Int = AdbCommand.MAX_PAYLOAD
        private set

    private var _features: Set<String> = emptySet()
    public val features: Set<String> get() = _features
    public fun hasFeature(feature: String): Boolean = _features.contains(feature)

    private val localIdGenerator = AtomicInteger(1)
    private val activeStreams = ConcurrentHashMap<Int, UsbAdbStream>()
    private var dispatchJob: Job? = null
    private val isCleanedUp = AtomicBoolean(false)

    /**
     * 接口实现：默认 5s 超时，与 TCP 版行为一致。
     */
    public override suspend fun openStream(destination: String): AdbStreamLike? =
        openStream(destination, 5000L)

    // ============ 公开 API ============

    /**
     * 打开 USB 通道并完成 ADB 握手（CNXN + AUTH）。
     *
     * @param timeoutMs USB 打开阶段的超时（含 IN 端点排空预算）
     * @param authTimeoutMs 握手总预算，需覆盖用户首次在设备上"允许 USB 调试"的操作时间
     * @param systemIdentity CNXN banner 的 host 标识，默认 "host::"（不要自带 features，会被重复拼接）
     */
    public suspend fun connect(
        timeoutMs: Int = 5000,
        authTimeoutMs: Long = 30_000L,
        systemIdentity: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        disconnect()
        isCleanedUp.set(false)
        ownsTransport = true
        useChecksum = true
        if (!open(timeoutMs)) return@withContext false
        handshakeAndStart(authTimeoutMs, systemIdentity)
    }

    private suspend fun handshakeAndStart(
        authTimeoutMs: Long,
        systemIdentity: String?
    ): Boolean = try {
        _state.value = UsbAdbState.Handshaking
        keyManager.ensureLoaded("host")
        performHandshake(authTimeoutMs, systemIdentity)
        startDispatchLoop()
        _state.value = UsbAdbState.Connected
        true
    } catch (e: Exception) {
        _state.value = UsbAdbState.Error(e)
        doCleanup()
        false
    }

    /**
     * 集成模式：接受外部已 [UsbManager.openDevice] + [UsbDeviceConnection.claimInterface] 的连接，
     * 只负责 ADB 协议层（CNXN + AUTH + dispatch loop），不管理 USB 物理连接生命周期。
     *
     * 物理连接的 release / close 由外部调用方负责（本类 close() 不会 close 它）。
     * 典型用于 AdbSessionService 统一 open + claim + when(mode) 分派的场景。
     */
    public suspend fun connectWithOpened(
        conn: UsbDeviceConnection,
        iface: UsbInterface,
        inEp: UsbEndpoint,
        outEp: UsbEndpoint,
        authTimeoutMs: Long = 30_000L,
        systemIdentity: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        disconnect()
        isCleanedUp.set(false)
        useChecksum = true

        // 端点合法性校验（防止外部传错方向/类型）
        if (inEp.type != UsbConstants.USB_ENDPOINT_XFER_BULK ||
            outEp.type != UsbConstants.USB_ENDPOINT_XFER_BULK ||
            inEp.direction != UsbConstants.USB_DIR_IN ||
            outEp.direction != UsbConstants.USB_DIR_OUT ||
            inEp.maxPacketSize <= 0 || outEp.maxPacketSize <= 0
        ) return@withContext false

        ownsTransport = false
        this@AdbUsbHostConnection.connection = conn
        this@AdbUsbHostConnection.usbInterface = iface
        this@AdbUsbHostConnection.inEndpoint = inEp
        this@AdbUsbHostConnection.outEndpoint = outEp
        this@AdbUsbHostConnection.transportClosed = false

        // 排空 IN 端点（可选，但快速切 ADB 时常见残留，如之前跑过 Fastboot）
        drainInEndpoint(conn, inEp, 100)

        handshakeAndStart(authTimeoutMs, systemIdentity)
    }

    /** 完整断开：取消 dispatch、关闭所有流、释放 USB。可重复调用。 */
    public fun disconnect() {
        dispatchJob?.cancel()
        dispatchJob = null
        doCleanup()
    }

    // ============ 流 API ============

    /**
     * 打开一个 ADB 流（如 "shell:ls\0" / "sync:\0" / "exec:cmd\0"）。
     * 返回 null 表示 OPEN 超时或被对端 CLSE。
     */
    public suspend fun openStream(
        destination: String,
        timeoutMs: Long
    ): UsbAdbStream? = withContext(Dispatchers.IO) {
        if (_state.value !is UsbAdbState.Connected) return@withContext null

        val localId = localIdGenerator.getAndIncrement()
        val stream = UsbAdbStream(this@AdbUsbHostConnection, localId, negotiatedMaxPayloadSize)
        activeStreams[localId] = stream

        try {
            val isDelayedAck = hasFeature(AdbCommand.FEATURE_DELAYED_ACK)
            val initialRxWindow = if (isDelayedAck) AdbCommand.INITIAL_DELAYED_ACK_BYTES else 0
            val destNul = if (destination.endsWith("\u0000")) destination else "$destination\u0000"
            sendPacketInternal(AdbPacket.createOpen(localId, destNul, initialRxWindow))

            val opened = withTimeoutOrNull(timeoutMs) {
                try { stream.awaitOpen(); true } catch (_: Exception) { false }
            } ?: false

            if (!opened) {
                activeStreams.remove(localId)
                stream.closeInternal()
                return@withContext null
            }
            stream
        } catch (_: Exception) {
            activeStreams.remove(localId)
            stream.closeInternal()
            null
        }
    }

    internal fun removeStream(localId: Int) {
        activeStreams.remove(localId)
    }

    /** dispatch loop 与流共用的写入口 */
    internal suspend fun sendPacketInternal(packet: AdbPacket) {
        writeLock.withLock {
            val conn = connection ?: throw IOException("USB connection closed")
            val epOut = outEndpoint ?: throw IOException("USB OUT endpoint null")
            val bytes = packet.toByteArray(skipChecksum = !useChecksum)
            if (bytes.isEmpty()) return@withLock

            val deadline = nowMs() + 5000
            var written = 0
            while (written < bytes.size) {
                val remaining = remainingMs(deadline)
                if (remaining <= 0) throw IOException("USB write timeout at $written/${bytes.size}")
                val n = conn.bulkTransfer(epOut, bytes, written, bytes.size - written, remaining)
                if (n < 0) throw IOException("USB write error at offset $written")
                written += n
            }

            // USB ZLP：传输长度恰好是 wMaxPacketSize 整数倍时，必须补零长度包，
            // 否则对端 USB controller 认为传输未结束而一直 pending，流永久挂死。
            // 对应 AOSP libusb backend 的 LIBUSB_TRANSFER_ADD_ZERO_PACKET。
            val maxPacketSize = epOut.maxPacketSize
            if (maxPacketSize > 0 && written > 0 && written % maxPacketSize == 0) {
                val remaining = remainingMs(deadline)
                if (remaining <= 0) throw IOException("USB ZLP timeout after ${bytes.size}B")
                val n = conn.bulkTransfer(epOut, EMPTY_BYTES, 0, 0, remaining)
                if (n < 0) throw IOException("USB ZLP write failed after ${bytes.size}B")
            }
        }
    }

    // ============ 握手（CNXN + AUTH，拒绝 STLS） ============

    private suspend fun performHandshake(authTimeoutMs: Long, systemIdentity: String?) {
        val cnxn = AdbPacket.createCnxn(
            version = AdbCommand.A_VERSION,
            maxPayload = AdbCommand.CONNECT_MAXDATA,
            features = AdbCommand.DEFAULT_FEATURES,
            systemIdentity = systemIdentity ?: "host::"
        )
        sendPacketInternal(cnxn)

        val deadline = nowMs() + authTimeoutMs
        var authAttempt = 0

        while (true) {
            val packet = readPacketInternal(deadline, AdbCommand.CONNECT_MAXDATA)
            when (packet.command) {
                AdbCommand.CMD_CNXN -> {
                    if (packet.arg0 < AdbCommand.A_VERSION_MIN) {
                        IOException(
                            "Peer ADB protocol version too old: 0x${Integer.toHexString(packet.arg0)} " +
                            "(min 0x${Integer.toHexString(AdbCommand.A_VERSION_MIN)})"
                        )
                    }
                    negotiatedVersion = minOf(packet.arg0, AdbCommand.A_VERSION)
                    // 协商完成：对端版本 >= SKIP_CHECKSUM 才跳过后续校验和
                    useChecksum = negotiatedVersion < AdbCommand.A_VERSION_SKIP_CHECKSUM
                    if (packet.arg1 > 0) {
                        negotiatedMaxPayloadSize = minOf(packet.arg1, AdbCommand.CONNECT_MAXDATA)
                    }
                    banner = String(packet.payload, Charsets.UTF_8).trimEnd('\u0000')
                    _features = parseFeatures(banner)
                    return
                }
                AdbCommand.CMD_AUTH -> {
                    if (packet.arg0 != AdbCommand.AUTH_TOKEN) {
                        throw IOException("Unexpected AUTH subtype: ${packet.arg0}")
                    }
                    authAttempt++
                    if (authAttempt == 1) {
                        // 第一次：用私钥对 challenge 签名
                        val sig = keyManager.signToken(packet.payload)
                        sendPacketInternal(AdbPacket.createAuth(AdbCommand.AUTH_SIGNATURE, sig))
                    } else {
                        // 签名未被接受：发公钥，等待用户在设备上确认
                        val pub = keyManager.getAdbPublicKeyBytes()
                        sendPacketInternal(AdbPacket.createAuth(AdbCommand.AUTH_RSAPUBLICKEY, pub))
                    }
                }
                AdbCommand.CMD_STLS -> {
                    // USB 传输不支持 STLS（STLS 仅用于网络传输层），直接拒绝
                    throw IOException("STLS is not supported over USB ADB transport")
                }
                else -> {
                    throw IOException("Unexpected packet during handshake: 0x${Integer.toHexString(packet.command)}")
                }
            }
        }
    }

    // ============ Dispatch Loop ============

    private fun startDispatchLoop() {
        dispatchJob?.cancel()
        dispatchJob = connectionScope.launch {
            try {
                while (isTransportOpen) {
                    val packet = try {
                        readPacketInternal(nowMs() + DISPATCH_IDLE_TIMEOUT_MS, negotiatedMaxPayloadSize)
                    } catch (_: UsbIdleTimeoutException) {
                        continue  // 空闲超时：正常，继续等
                    } catch (_: Exception) {
                        break     // 传输错误：断开
                    }

                    val stream = activeStreams[packet.arg1]
                    if (stream != null) {
                        when (packet.command) {
                            AdbCommand.CMD_OKAY -> {
                                if (!stream.isOpen) stream.onOpenReceived(packet)
                                else stream.onOkayReceived(packet)
                            }
                            AdbCommand.CMD_WRTE -> {
                                stream.incomingChannel.trySend(packet)
                            }
                            AdbCommand.CMD_CLSE -> {
                                if (!stream.isOpen) {
                                    stream.onOpenFailed("CLSE during OPEN")
                                } else {
                                    stream.incomingChannel.trySend(packet)
                                    stream.closeInternal()
                                }
                            }
                        }
                        continue
                    }

                    // 没有对应流却收到 WRTE：回 CLSE
                    if (packet.command == AdbCommand.CMD_WRTE) {
                        runCatching {
                            sendPacketInternal(
                                AdbPacket(AdbCommand.CMD_CLSE, packet.arg1, packet.arg0, ByteArray(0))
                            )
                        }.onFailure { e -> }
                    }
                }
            } finally {
                doCleanup()
            }
        }
    }

    private fun doCleanup() {
        if (!isCleanedUp.compareAndSet(false, true)) return
        activeStreams.values.forEach { it.closeInternal() }
        activeStreams.clear()
        close()
        if (_state.value !is UsbAdbState.Disconnected) {
            _state.value = UsbAdbState.Disconnected
        }
    }

    // ============ 传输层（原逻辑保留） ============

    public suspend fun open(
        timeoutMs: Int = 5000,
        forceClaim: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        close()

        if (!usbManager.hasPermission(device)) return@withContext false

        val adbIface = findAdbInterface() ?: return@withContext false
        val inEp = findBulkEndpoint(adbIface, UsbConstants.USB_DIR_IN) ?: return@withContext false
        val outEp = findBulkEndpoint(adbIface, UsbConstants.USB_DIR_OUT) ?: return@withContext false

        val conn = usbManager.openDevice(device) ?: return@withContext false

        try {
            findConfigurationForInterface(adbIface)?.let { conn.setConfiguration(it) }
            if (!conn.claimInterface(adbIface, forceClaim)) {
                conn.close()
                return@withContext false
            }

            val drainBudget = (timeoutMs / 10).coerceAtMost(200)
            drainInEndpoint(conn, inEp, drainBudget)

            this@AdbUsbHostConnection.connection = conn
            this@AdbUsbHostConnection.usbInterface = adbIface
            this@AdbUsbHostConnection.inEndpoint = inEp
            this@AdbUsbHostConnection.outEndpoint = outEp
            this@AdbUsbHostConnection.transportClosed = false
            true
        } catch (_: Exception) {
            try { conn.close() } catch (_: Exception) { }
            false
        }
    }

    public fun close() {
        transportClosed = true
        val iface = usbInterface
        val conn = connection

        if (ownsTransport) {
            // 自己 open 的：release + close
            try { if (iface != null && conn != null) conn.releaseInterface(iface) } catch (_: Exception) { }
            try { conn?.close() } catch (_: Exception) { }
        }
        // 外部持有的：只清引用，物理连接由 AdbSessionService 负责

        connection = null
        usbInterface = null
        inEndpoint = null
        outEndpoint = null
    }

    public val isTransportOpen: Boolean get() = !transportClosed && connection != null

    // ============ 读包（内部） ============

    private suspend fun readPacketInternal(deadlineMs: Long, maxPayloadCap: Int): AdbPacket =
        withContext(Dispatchers.IO) {
            readLock.withLock {
                val conn = connection ?: throw IOException("USB connection closed")
                val epIn = inEndpoint ?: throw IOException("USB IN endpoint null")

                val headerBytes = ByteArray(AdbPacket.HEADER_SIZE)
                val n1 = bulkTransferExactly(conn, epIn, headerBytes, 0, AdbPacket.HEADER_SIZE, deadlineMs)
                if (n1 == 0) throw UsbIdleTimeoutException()
                if (n1 < AdbPacket.HEADER_SIZE) {
                    throw IOException("Incomplete ADB header: $n1/${AdbPacket.HEADER_SIZE}")
                }

                val header = AdbPacket.parseHeader(headerBytes)
                if (!header.isValid) {
                    throw IOException("Invalid ADB header: cmd=0x${Integer.toHexString(header.command)}")
                }
                if (header.dataLength !in 0..maxPayloadCap) {
                    throw IOException("ADB payload ${header.dataLength} exceeds cap $maxPayloadCap")
                }

                val payload = if (header.dataLength > 0) {
                    val buf = ByteArray(header.dataLength)
                    val n2 = bulkTransferExactly(conn, epIn, buf, 0, header.dataLength, deadlineMs)
                    if (n2 < header.dataLength) {
                        throw IOException("Incomplete ADB payload: $n2/${header.dataLength}")
                    }
                    buf
                } else ByteArray(0)

                // AOSP 语义：发送方 data_check == 0 表示其主动跳过校验，接收方遇到 0 也跳过；
                // 否则严格校验。不能依赖 useChecksum——adbd 可能在我们收到它的 CNXN 之前
                // 就已经把 use_checksum 置 false 并发 0，此时我方 useChecksum 仍为 true。
                if (header.dataCheck != 0) {
                    val actual = AdbCommand.calculateChecksum(payload)
                    if (actual != header.dataCheck) {
                        throw IOException(
                            "ADB checksum mismatch: cmd=0x${Integer.toHexString(header.command)} " +
                            "expected=0x${Integer.toHexString(header.dataCheck)} " +
                            "actual=0x${Integer.toHexString(actual)}"
                        )
                    }
                }

                AdbPacket(header.command, header.arg0, header.arg1, payload)
            }
        }

    // ============ 辅助 ============

    private fun findAdbInterface(): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (isAdbInterface(iface)) return iface
        }
        return null
    }

    private fun findBulkEndpoint(iface: UsbInterface, direction: Int): UsbEndpoint? {
        for (j in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(j)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == direction) return ep
        }
        return null
    }

    private fun findConfigurationForInterface(iface: UsbInterface): UsbConfiguration? {
        for (i in 0 until device.configurationCount) {
            val cfg = device.getConfiguration(i)
            for (j in 0 until cfg.interfaceCount) {
                if (cfg.getInterface(j).id == iface.id) return cfg
            }
        }
        return null
    }

    private fun drainInEndpoint(conn: UsbDeviceConnection, ep: UsbEndpoint, budgetMs: Int) {
        if (budgetMs <= 0) return
        val deadline = nowMs() + budgetMs
        val scratch = ByteArray(maxOf(ep.maxPacketSize, 64))
        while (remainingMs(deadline) > 0) {
            val n = try {
                conn.bulkTransfer(ep, scratch, 0, scratch.size, remainingMs(deadline).coerceAtMost(10))
            } catch (_: Exception) { -1 }
            if (n <= 0) break
        }
    }

    private fun bulkTransferExactly(
        conn: UsbDeviceConnection,
        ep: UsbEndpoint,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        deadlineMs: Long
    ): Int {
        var total = 0
        while (total < length) {
            val remaining = remainingMs(deadlineMs)
            if (remaining <= 0) break
            val n = conn.bulkTransfer(ep, buffer, offset + total, length - total, remaining)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun parseFeatures(banner: String): Set<String> {
        val seg = banner.split(';').firstOrNull { it.trim().startsWith("features=") } ?: return emptySet()
        return seg.trim().removePrefix("features=").split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()
    }

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    private fun remainingMs(deadlineMs: Long): Int {
        val left = deadlineMs - nowMs()
        return when {
            left <= 0L -> 0
            left > Int.MAX_VALUE -> Int.MAX_VALUE
            else -> left.toInt()
        }
    }

    public companion object {
        private const val DISPATCH_IDLE_TIMEOUT_MS = 5_000L
        private val EMPTY_BYTES: ByteArray = ByteArray(0)

        public fun isAdbInterface(iface: UsbInterface): Boolean =
            iface.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC &&
                    iface.interfaceSubclass == 66 &&
                    iface.interfaceProtocol == 1
    }
}
