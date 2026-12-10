package libs.libs.libs.adb.sync

import libs.libs.libs.adb.shell.AdbShellClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 纯工具类：处理 ADB Push 的高级落地路径推演与目录树遍历。
 * 不依赖具体连接方式，TCP 与 USB 均可复用。
 */
public object AdbPushHelper {

    /**
     * 增强 Push 逻辑：处理文件或目录树传输，并按标准 `adb push` 规范推算落地路径
     */
    public suspend fun push(
        shell: AdbShellClient,
        sync: AdbSyncClientV2,
        local: File,
        remotePath: String,
        flags: Int = SyncFlags.FLAG_NONE,
        onProgress: ((written: Long, total: Long) -> Unit)? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(local.exists()) { "本地路径不存在: ${local.absolutePath}" }

            val isRemoteDir = isRemoteDirectory(sync, remotePath) || remotePath.endsWith("/")

            // === 单文件模式 ===
            if (local.isFile) {
                val targetRemotePath = if (isRemoteDir) {
                    "${remotePath.trimEnd('/')}/${local.name}"
                } else {
                    remotePath
                }
                local.inputStream().use { ins ->
                    sync.pushV2(
                        inputStream = ins,
                        remotePath = targetRemotePath,
                        totalSize = local.length(),
                        flags = flags,
                        onProgress = onProgress
                    )
                }
                return@runCatching
            }

            // === 目录模式 ===
            val baseRemoteDir = if (isRemoteDir) {
                "${remotePath.trimEnd('/')}/${local.name}"
            } else {
                remotePath.trimEnd('/')
            }

            // 1. 流式分批创建远端目录：每满 50 个目标就 flush 一次 mkdir -p
            val dirBatch = ArrayList<String>(50)
            val dirIter = local.walkTopDown().filter { it.isDirectory }.iterator()
            while (dirIter.hasNext()) {
                val dir = dirIter.next()
                val relativePath = dir.relativeTo(local).path.replace('\\', '/')
                dirBatch.add(if (relativePath.isEmpty()) baseRemoteDir else "$baseRemoteDir/$relativePath")
                if (dirBatch.size >= 50) {
                    flushMkdirBatch(shell, dirBatch)
                }
            }
            flushMkdirBatch(shell, dirBatch) // 处理最后不满 50 的尾巴

            // 2. 第一遍流式遍历：仅统计总字节（不缓存）
            var totalBytes = 0L
            val statIter = local.walkTopDown().filter { it.isFile }.iterator()
            while (statIter.hasNext()) {
                totalBytes += statIter.next().length()
            }

            // 3. 第二遍流式遍历：逐个推送
            var accumulatedBytes = 0L
            val fileIter = local.walkTopDown().filter { it.isFile }.iterator()
            while (fileIter.hasNext()) {
                val file = fileIter.next()
                val relativePath = file.relativeTo(local).path.replace('\\', '/')
                val targetPath = "$baseRemoteDir/$relativePath"
                val currentFileSize = file.length()

                file.inputStream().use { ins ->
                    sync.pushV2(
                        inputStream = ins,
                        remotePath = targetPath,
                        totalSize = currentFileSize,
                        flags = flags,
                        onProgress = { fileWritten, _ ->
                            onProgress?.invoke(accumulatedBytes + fileWritten, totalBytes)
                        }
                    )
                }

                accumulatedBytes += currentFileSize
                onProgress?.invoke(accumulatedBytes, totalBytes)
            }

            // 空目录场景兜底
            if (totalBytes == 0L) {
                onProgress?.invoke(0L, 0L)
            }
        }
    }

    /**
     * 判断远端路径是否为目录
     */
    private suspend fun isRemoteDirectory(sync: AdbSyncClientV2, remotePath: String): Boolean {
        if (remotePath.endsWith("/")) return true

        return runCatching {
            val stat = sync.statV2(remotePath)
            stat.exists && stat.isDirectory
        }.getOrElse { false }
    }

    /**
     * 流式分批 mkdir：发一条 `mkdir -p` 后清空批次
     */
    private suspend fun flushMkdirBatch(shell: AdbShellClient, batch: MutableList<String>) {
        if (batch.isEmpty()) return
        // 防止路径中带有单引号导致 shell 注入
        val escaped = batch.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
        val result = shell.exec("mkdir -p $escaped")
        check(result.isSuccess) { "批量创建远端目录失败: ${result.stderr}" }
        batch.clear()
    }
}