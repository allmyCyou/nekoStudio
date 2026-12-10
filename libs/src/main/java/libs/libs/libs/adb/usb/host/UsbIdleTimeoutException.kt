package libs.libs.libs.adb.usb.host

import java.io.IOException

internal class UsbIdleTimeoutException : IOException("USB ADB read idle timeout")