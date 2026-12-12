package com.adb.kitty.data.fastboot

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import androidx.annotation.Keep

/**
 * USB 接口匹配规则：Class / Subclass / Protocol
 * 使用 ANY(-1) 表示该字段不限制（通配）
 */
@Keep
data class InterfaceRule(
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int
) {
    companion object {
        const val ANY = -1
        fun of(c: Int, s: Int, p: Int) = InterfaceRule(c, s, p)
        fun anyProtocol(c: Int, s: Int) = InterfaceRule(c, s, ANY)   // 如 255/66/任意
        fun anySubclass(c: Int, p: Int) = InterfaceRule(c, ANY, p)
        fun any() = InterfaceRule(ANY, ANY, ANY)
    }

    fun matches(intf: UsbInterface): Boolean {
        if (interfaceClass    != ANY && intf.interfaceClass    != interfaceClass)    return false
        if (interfaceSubclass != ANY && intf.interfaceSubclass != interfaceSubclass) return false
        if (interfaceProtocol != ANY && intf.interfaceProtocol != interfaceProtocol) return false
        return true
    }
}

@Keep
enum class UsbDeviceMode(
    val displayName: String,
    val vidPid: List<Pair<Int, Int>> = emptyList(),        // 按硬件 VID/PID 匹配
    val interfaceRules: List<InterfaceRule> = emptyList()   // 按接口三元组匹配
) {
    ADB("ADB 调试模式 (255/66/1)",
        interfaceRules = listOf(InterfaceRule(255, 66, 1))),

    FASTBOOT("Fastboot / Fastbootd 标准模式 (255/66/3)",
        interfaceRules = listOf(InterfaceRule(255, 66, 3))),

    FASTBOOTD_CUSTOM("特定新设备 Fastbootd 扩展接口 (255/66/2)",
        interfaceRules = listOf(InterfaceRule(255, 66, 2))),

    QUALCOMM_9008("高通 9008 EDL 深度刷机模式 (VID:1478 PID:36872)",
        vidPid = listOf(1478 to 36872)),

    QUALCOMM_900E("高通 900E 诊断模式 (VID:1478 PID:36878)",
        vidPid = listOf(1478 to 36878)),

    MTK_PRELOADER("联发科 MTK Preloader 模式 (VID:3725 PID:8192)",
        vidPid = listOf(3725 to 8192)),

    MTK_BROM("联发科 MTK BROM 深度刷机模式 (VID:3725 PID:3)",
        vidPid = listOf(3725 to 3)),

    UNKNOWN("未知设备/未匹配到有效通信接口");

    companion object {
        fun matchDevice(device: UsbDevice): Pair<UsbDeviceMode, UsbInterface?> {
            val vid = device.vendorId
            val pid = device.productId

            // 1. VID/PID 优先（EDL/BROM 这类特殊端口无标准接口三元组）
            for (mode in values()) {
                if (mode.vidPid.any { (v, p) -> v == vid && p == pid }) {
                    return mode to findPrimaryBulkInterface(device)
                }
            }

            // 2. 接口 Class/Subclass/Protocol 规则匹配
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                for (mode in values()) {
                    if (mode.interfaceRules.any { it.matches(intf) }) {
                        return mode to intf
                    }
                }
            }

            return UNKNOWN to null
        }

        private fun findPrimaryBulkInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.endpointCount >= 2) return intf
            }
            return if (device.interfaceCount > 0) device.getInterface(0) else null
        }
    }
}