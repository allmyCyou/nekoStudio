package com.adb.kitty.data.fastboot

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import androidx.annotation.Keep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * USB 速率检测模式
 */
@Keep
enum class UsbSpeedMode(
    val chunkSize: Int, 
    val queueDepth: Int, 
    val description: String
) {
    SPEED_2_0(256 * 1024, 2, "USB 2.0 HighSpeed (480Mbps)"),
    SPEED_3_0(1024 * 1024, 2, "USB 3.0/3.1 Gen1 SuperSpeed (5Gbps)"),
    SPEED_3_1_PLUS(2 * 1024 * 1024, 4, "USB 3.1 Gen2/3.2/USB4 SuperSpeed+ (10Gbps+)");

    companion object {
        private const val API_USB_SPEED_HIGH = 3
        private const val API_USB_SPEED_SUPER = 4
        private const val API_USB_SPEED_SUPER_PLUS = 5

        fun detect(
            context: Context?,
            usbManager: UsbManager?,
            device: UsbDevice?,
            epOut: UsbEndpoint
        ): UsbSpeedMode {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && usbManager != null) {
                try {
                    // 使用 HiddenApiBypass 绕过系统限制调用 UsbManager.getPorts()
                    val ports = HiddenApiBypass.invoke(
                        UsbManager::class.java,
                        usbManager,
                        "getPorts"
                    ) as? List<*>

                    if (ports != null) {
                        for (port in ports) {
                            if (port == null) continue

                            // 调用 UsbPort.getStatus()
                            val status = HiddenApiBypass.invoke(
                                port.javaClass,
                                port,
                                "getStatus"
                            ) ?: continue

                            // 调用 UsbPortStatus.isConnected()
                            val isConnected = HiddenApiBypass.invoke(
                                status.javaClass,
                                status,
                                "isConnected"
                            ) as? Boolean ?: false

                            if (isConnected) {
                                // 调用 UsbPortStatus.getCurrentUsbSpeed()
                                val currentUsbSpeed = HiddenApiBypass.invoke(
                                    status.javaClass,
                                    status,
                                    "getCurrentUsbSpeed"
                                ) as? Int ?: continue

                                return when (currentUsbSpeed) {
                                    API_USB_SPEED_HIGH -> SPEED_2_0
                                    API_USB_SPEED_SUPER -> SPEED_3_0
                                    API_USB_SPEED_SUPER_PLUS -> SPEED_3_1_PLUS
                                    else -> getFallbackSpeed(epOut)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    // 无权限或非系统支持时，安全回退到硬件物理端点判断
                }
            }
            return getFallbackSpeed(epOut)
        }

        private fun getFallbackSpeed(epOut: UsbEndpoint): UsbSpeedMode {
            // 通过 USB Bulk OUT 端点的 maxPacketSize 兜底判断：
            // USB 2.0 HighSpeed 包大小最大为 512 字节
            // USB 3.0+ SuperSpeed 包大小一般为 1024 字节
            return if (epOut.maxPacketSize >= 1024) SPEED_3_0 else SPEED_2_0
        }
    }
}