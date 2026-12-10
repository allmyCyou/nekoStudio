package libs.libs.libs.adb.connect

/**
 * ADB 流的传输无关抽象。
 *
 * 只暴露 Shell 命令执行场景所需的 2 个方法（只读、无 stdin 交互）。
 * 由 [AdbStream]（TCP/TLS）与 `UsbAdbStream`（USB Host）共同实现，
 * 使上层 `AdbShellClient` 不再硬依赖具体传输层类。
 */
public interface AdbStreamLike {
    /** 读取下一个数据块；返回 null 表示流已关闭/对端 CLSE。 */
    public suspend fun read(): ByteArray?

    /** 主动关闭流（发 CLSE + 释放本地资源）。可重复调用。 */
    public suspend fun close()

    /** 三参数主方法，接口层不带默认值（Kotlin override 规则限制）。 */
    public suspend fun write(data: ByteArray, offset: Int, length: Int)
}

/**
 * 单参数便捷扩展：让 `stream.write(data)` 在接口类型/具体类型上都能编译。
 * 成员函数优先于扩展函数的解析规则，保证具体类的 3 参数调用仍走成员实现。
 */
public suspend fun AdbStreamLike.write(data: ByteArray) {
    write(data, 0, data.size)
}