package org.e11camera.edge

import android.util.Log
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.share.DiskShare
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.EnumSet

/** 一条短片在存储中的位置。path 在 local 下是文件名，在 smb 下是远程相对路径。 */
data class StoredClip(
    val storage: String,
    val path: String,
    val size: Long,
    val durationMs: Long
)

/** SMB 连接测试结果，message 在失败时给出可操作的原因。 */
data class SmbTestResult(val ok: Boolean, val message: String)

/**
 * 短片存储抽象：保存、按范围读取、删除、存在性判断。
 * 本地实现直接读写应用私有目录；SMB 实现通过 smbj 访问远程共享。
 */
interface ClipStorage {
    val kind: String
    fun save(eventId: String, localFile: File, durationMs: Long): StoredClip?
    fun openRange(clip: StoredClip, start: Long, length: Long): InputStream?
    fun delete(clip: StoredClip): Boolean
    fun exists(clip: StoredClip): Boolean
}

/** 读取固定字节数的输入流，到达上限返回 EOF。 */
private class BoundedInputStream(
    private val source: InputStream,
    private var remaining: Long
) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0L) return -1
        val value = source.read()
        if (value >= 0) remaining--
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, len: Int): Int {
        if (remaining <= 0L) return -1
        val count = source.read(buffer, offset, minOf(len.toLong(), remaining).toInt())
        if (count > 0) remaining -= count.toLong()
        return count
    }

    override fun close() = source.close()
}

/** 本地存储：应用私有目录 files/motion-events/clips/。 */
class LocalClipStorage(private val clipsDir: File) : ClipStorage {
    override val kind = EventStore.CLIP_STORAGE_LOCAL

    override fun save(eventId: String, localFile: File, durationMs: Long): StoredClip? {
        clipsDir.mkdirs()
        val target = File(clipsDir, "$eventId.mp4")
        return try {
            if (target.exists()) target.delete()
            if (!localFile.renameTo(target)) {
                localFile.copyTo(target, overwrite = true)
                localFile.delete()
            }
            StoredClip(kind, target.name, target.length(), durationMs)
        } catch (e: Exception) {
            Log.w("ClipStorage", "本地短片保存失败: ${e.message}")
            null
        }
    }

    override fun openRange(clip: StoredClip, start: Long, length: Long): InputStream? {
        val file = File(clipsDir, clip.path)
        if (!file.isFile) return null
        val source = FileInputStream(file)
        var skipped = 0L
        while (skipped < start) {
            val amount = source.skip(start - skipped)
            if (amount <= 0L) break
            skipped += amount
        }
        return BoundedInputStream(source, length)
    }

    override fun delete(clip: StoredClip): Boolean = File(clipsDir, clip.path).delete()

    override fun exists(clip: StoredClip): Boolean = File(clipsDir, clip.path).isFile
}

/**
 * SMB 存储：把短片上传到远程共享，播放时按范围流式读取。
 * 未配置或不可达时由调用方回退到本地存储。
 */
class SmbClipStorage(
    private val host: String,
    private val port: Int,
    private val shareName: String,
    private val username: String,
    private val password: String,
    private val baseDir: String
) : ClipStorage {
    override val kind = EventStore.CLIP_STORAGE_SMB

    /** 连接、认证并实际写入/删除探测文件，失败时返回具体原因。 */
    fun testConnection(): SmbTestResult {
        if (host.isBlank()) return SmbTestResult(false, "未填写服务器地址")
        if (shareName.isBlank()) return SmbTestResult(false, "未填写共享名")
        val client = SMBClient()
        var connection: Connection? = null
        return try {
            connection = client.connect(host, port)
            val session = connection.authenticate(
                AuthenticationContext(username, password.toCharArray(), "")
            )
            val share = session.connectShare(shareName) as? DiskShare
                ?: return SmbTestResult(false, "共享「$shareName」不存在或不可访问")
            val dir = remoteDir()
            val probe = "$dir/.e11-probe"
            try {
                ensureDir(share, dir)
                val file = share.openFile(
                    probe,
                    EnumSet.of(AccessMask.GENERIC_WRITE),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OVERWRITE_IF,
                    null
                )
                try {
                    file.write("probe".toByteArray(), 0L)
                } finally {
                    file.close()
                }
                share.rm(probe)
            } catch (e: Exception) {
                return SmbTestResult(false, "已连接但写入失败：${describeError(e)}")
            }
            SmbTestResult(true, "连接成功：$shareName/$dir 可读写")
        } catch (e: Exception) {
            SmbTestResult(false, describeError(e))
        } finally {
            try { connection?.close() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun describeError(e: Exception): String {
        val name = e.javaClass.simpleName
        val msg = e.message.orEmpty()
        return when {
            name.contains("Authentication", true) -> "账号或密码错误"
            name.contains("SMBApi", true) -> "SMB 被拒绝：${msg.ifBlank { name }}"
            msg.contains("Connection refused", true) -> "端口 $port 拒绝连接，SMB 服务可能未开启"
            msg.contains("timed out", true) || msg.contains("timeout", true) -> "连接超时，检查服务器地址与端口"
            msg.contains("resolve", true) || msg.contains("UnknownHost", true) -> "无法解析服务器地址"
            msg.isBlank() -> name
            else -> msg
        }
    }

    private fun remoteDir(): String {
        val trimmed = baseDir.trim().trim('/')
        return if (trimmed.isEmpty()) "e11-events" else trimmed
    }

    private fun <T> withShare(block: (DiskShare) -> T): T? {
        val client = SMBClient()
        var connection: Connection? = null
        return try {
            connection = client.connect(host, port)
            val session = connection.authenticate(
                AuthenticationContext(username, password.toCharArray(), "")
            )
            val share = session.connectShare(shareName) as? DiskShare
                ?: return null
            block(share)
        } catch (e: Exception) {
            Log.w("SmbClipStorage", "SMB 操作失败: ${e.message}")
            null
        } finally {
            try { connection?.close() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun ensureDir(share: DiskShare, dir: String) {
        val parts = dir.split('/').filter { it.isNotBlank() }
        var current = ""
        for (part in parts) {
            current = if (current.isEmpty()) part else "$current/$part"
            try {
                share.mkdir(current)
            } catch (_: Exception) {
            }
        }
    }

    override fun save(eventId: String, localFile: File, durationMs: Long): StoredClip? {
        val dir = remoteDir()
        val remotePath = "$dir/$eventId.mp4"
        val bytes = try {
            localFile.readBytes()
        } catch (e: Exception) {
            Log.w("SmbClipStorage", "读取本地短片失败: ${e.message}")
            return null
        }
        val ok = withShare { share ->
            ensureDir(share, dir)
            val accessMask: Set<AccessMask> = EnumSet.of(AccessMask.GENERIC_WRITE)
            val shareAccess: Set<SMB2ShareAccess> = SMB2ShareAccess.ALL
            val file = share.openFile(
                remotePath,
                accessMask,
                null,
                shareAccess,
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                null
            )
            try {
                file.write(bytes, 0L)
            } finally {
                file.close()
            }
            true
        }
        if (ok != true) return null
        return StoredClip(kind, remotePath, bytes.size.toLong(), durationMs)
    }

    override fun openRange(clip: StoredClip, start: Long, length: Long): InputStream? =
        withShare { share ->
            val accessMask: Set<AccessMask> = EnumSet.of(AccessMask.GENERIC_READ)
            val shareAccess: Set<SMB2ShareAccess> = SMB2ShareAccess.ALL
            val file = share.openFile(
                clip.path,
                accessMask,
                null,
                shareAccess,
                null,
                null
            )
            try {
                val size = file.getFileInformation().getStandardInformation().getEndOfFile()
                val readLen = minOf(length, size - start).coerceAtLeast(0L).toInt()
                if (readLen <= 0) return@withShare null
                val out = ByteArrayOutputStream(readLen)
                val buffer = ByteArray(64 * 1024)
                var offset = start
                var remaining = readLen
                while (remaining > 0) {
                    val want = minOf(remaining.toLong(), buffer.size.toLong()).toInt()
                    val n = file.read(buffer, offset, 0, want)
                    if (n <= 0) break
                    out.write(buffer, 0, n)
                    offset += n
                    remaining -= n
                }
                ByteArrayInputStream(out.toByteArray())
            } finally {
                file.close()
            }
        }

    override fun delete(clip: StoredClip): Boolean =
        withShare { share ->
            try {
                share.rm(clip.path)
                true
            } catch (_: Exception) {
                false
            }
        } ?: false

    override fun exists(clip: StoredClip): Boolean =
        withShare { share ->
            try {
                share.fileExists(clip.path)
            } catch (_: Exception) {
                false
            }
        } ?: false
}
