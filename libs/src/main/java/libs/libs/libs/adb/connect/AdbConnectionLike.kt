package libs.libs.libs.adb.connect

/**
 * ADB 连接的传输无关抽象。
 *
 * 只暴露 Shell 场景所需的 `openStream` 入口。
 * 由 [AdbConnection]（TCP/TLS）与 `AdbUsbHostConnection`（USB Host）共同实现。
 */
public interface AdbConnectionLike {
    /**
     * 打开一个 ADB 流（destination 如 "shell,v2,raw:ls" / "exec:ls"）。
     * 返回 null 表示 OPEN 超时或被对端拒绝。
     */
    public suspend fun openStream(destination: String): AdbStreamLike?
}