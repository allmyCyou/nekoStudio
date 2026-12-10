package libs.libs.libs.adb.usb.host

/**
 * USB ADB 连接状态（与 AdbConnectionState 平行，互不依赖）。
 */
public sealed class UsbAdbState {
    public object Disconnected : UsbAdbState()
    public object Handshaking : UsbAdbState()
    public object Connected : UsbAdbState()
    public data class Error(val throwable: Throwable) : UsbAdbState()
}