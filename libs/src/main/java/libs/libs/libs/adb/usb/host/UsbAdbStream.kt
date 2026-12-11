package libs.libs.libs.adb.usb.host

import libs.libs.libs.adb.public.AdbCommand
import libs.libs.libs.adb.public.AdbPacket
import libs.libs.libs.adb.connect.AdbStreamLike
import android.os.SystemClock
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
 * USB ADB 流。语义与 `AdbStream` 一致（含 delayed_ack 流控），
 * 但只依赖 [AdbUsbHostConnection]，与 TCP 版完全隔离。
 */
public class UsbAdbStream internal constructor(
    private val connection: AdbUsbHostConnection,
    public val localId: Int,
    private val maxPayloadSize: Int
) : AdbStreamLike {
    public var remoteId: Int = 0
        private set

    private val openDeferred = CompletableDeferred<Int>()
    public val isOpen: Boolean get() = openDeferred.isCompleted && !openDeferred.isCancelled

    private val isClosed = AtomicBoolean(false)
    private val delayedAckEnabled: Boolean = connection.hasFeature(AdbCommand.FEATURE_DELAYED_ACK)

    private val streamWriteMutex = Mutex()
    private val streamReadMutex = Mutex()
    private val availableSendBytes = AtomicLong(maxPayloadSize.toLong())
    private val unackedRxBytes = AtomicLong(0)

    internal val incomingChannel = Channel<AdbPacket>(Channel.UNLIMITED)
    internal val ackQuotaChannel = Channel<Int>(Channel.UNLIMITED)

    internal fun onOpenReceived(packet: AdbPacket) {
        remoteId = packet.arg0
        if (delayedAckEnabled && packet.payload.size == 4) {
            val credit = ByteBuffer.wrap(packet.payload).order(ByteOrder.LITTLE_ENDIAN).int.toLong()
            if (credit > 0) availableSendBytes.set(credit)
        }
        openDeferred.complete(packet.arg0)
    }

    internal fun onOpenFailed(reason: String) {
        openDeferred.completeExceptionally(IOException(reason))
    }

    internal fun onOkayReceived(packet: AdbPacket) {
        val granted = if (delayedAckEnabled && packet.payload.size == 4) {
            ByteBuffer.wrap(packet.payload).order(ByteOrder.LITTLE_ENDIAN).int
        } else 0
        ackQuotaChannel.trySend(granted)
    }

    public suspend fun awaitOpen(): Int = openDeferred.await()

    public override suspend fun read(): ByteArray? = withContext(Dispatchers.IO) {
        if (isClosed.get()) return@withContext null

        streamReadMutex.withLock {
            if (isClosed.get()) return@withLock null

            val packet = incomingChannel.receiveCatching().getOrNull() ?: return@withLock null
            if (packet.command == AdbCommand.CMD_CLSE) {
                closeInternal()
                return@withLock null
            }

            val data = packet.payload
            if (delayedAckEnabled) {
                if (data.isNotEmpty()) {
                    val total = unackedRxBytes.addAndGet(data.size.toLong())
                    if (total >= AdbCommand.INITIAL_DELAYED_ACK_BYTES) {
                        val ackBytes = unackedRxBytes.getAndSet(0).toInt()
                        connection.sendPacketInternal(AdbPacket.createOkay(localId, remoteId, ackBytes = ackBytes))
                    }
                    // 未达阈值：不发 OKAY，让 adbd 继续"透支"它的 available_send_bytes
                }
            } else {
                connection.sendPacketInternal(AdbPacket.createOkay(localId, remoteId))
            }

            data
        }
    }

    public override suspend fun write(
        data: ByteArray,
        offset: Int,
        length: Int
    ): Unit = withContext(Dispatchers.IO) {
        if (isClosed.get()) throw IOException("AdbStream $localId is closed")

        streamWriteMutex.withLock {
            var remaining = length
            var cur = offset

            while (remaining > 0) {
                if (isClosed.get()) throw IOException("AdbStream $localId closed during write")

                if (delayedAckEnabled) {
                    while (availableSendBytes.get() <= 0) {
                        val credit = ackQuotaChannel.receiveCatching().getOrNull()
                            ?: throw IOException("Stream $localId closed while waiting for delayed ACK")
                        availableSendBytes.addAndGet(credit.toLong())
                    }
                    while (true) {
                        val extra = ackQuotaChannel.tryReceive().getOrNull() ?: break
                        availableSendBytes.addAndGet(extra.toLong())
                    }
                }

                val window = if (delayedAckEnabled) availableSendBytes.get().toInt() else maxPayloadSize
                val chunkSize = minOf(remaining, maxPayloadSize, window.coerceAtLeast(1))
                val payload = if (offset == 0 && length == data.size && chunkSize == data.size) {
                    data
                } else {
                    data.copyOfRange(cur, cur + chunkSize)
                }

                connection.sendPacketInternal(AdbPacket.createWrite(localId, remoteId, payload))

                if (delayedAckEnabled) {
                    availableSendBytes.addAndGet(-chunkSize.toLong())
                } else {
                    val ack = ackQuotaChannel.receiveCatching()
                    if (ack.isFailure || isClosed.get()) {
                        throw IOException("Stream $localId closed while waiting for write ACK")
                    }
                }

                remaining -= chunkSize
                cur += chunkSize
            }
        }
    }

    public override suspend fun close(): Unit = withContext(Dispatchers.IO) {
        if (!isClosed.compareAndSet(false, true)) return@withContext
        performCleanup()
        try {
            connection.sendPacketInternal(AdbPacket.createClose(localId, remoteId))
        } catch (_: Exception) { }
    }

    internal fun closeInternal() {
        if (isClosed.compareAndSet(false, true)) {
            openDeferred.cancel()
            performCleanup()
        }
    }

    private fun performCleanup() {
        incomingChannel.close()
        ackQuotaChannel.close()
        connection.removeStream(localId)
    }
}