package io.github.lengsukq.opalcast.net

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** RPC and bounded streaming owned by one authenticated companion socket.
 * Never redirects a request to the currently selected device. */
internal class RemoteFileSession(private val send: (Int, ByteArray) -> Boolean) {
    private class IdleTimeout : IOException("File transfer made no progress")
    data class Entry(val name: String, val path: String, val directory: Boolean, val size: Long, val modifiedMs: Long)
    private class Wait<T> {
        private val latch = CountDownLatch(1)
        private var value: T? = null
        private var error: Throwable? = null
        @Synchronized fun resolve(result: T) {
            if (latch.count == 0L) return
            value = result; latch.countDown()
        }
        @Synchronized fun fail(reason: Throwable) {
            if (latch.count == 0L) return
            error = reason; latch.countDown()
        }
        fun await(seconds: Long): T {
            if (!latch.await(seconds, TimeUnit.SECONDS)) throw IOException("File operation timed out")
            error?.let { throw it }
            return value ?: throw IOException("Missing response")
        }
        fun awaitProgress(timeoutSeconds: Long, lastProgress: AtomicLong): T {
            val timeout = TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (true) {
                val remaining = timeout - (System.nanoTime() - lastProgress.get())
                if (remaining <= 0 && latch.count != 0L) {
                    if (System.nanoTime() - lastProgress.get() >= timeout) throw IdleTimeout()
                    continue
                }
                if (latch.await(remaining.coerceAtLeast(0), TimeUnit.NANOSECONDS)) {
                    error?.let { throw it }
                    return value ?: throw IOException("Missing response")
                }
            }
        }
    }
    private class Pull(val file: File, val out: FileOutputStream, var bytes: Long, val requestedTotal: Long, val progress: (Long, Long) -> Unit) {
        var total = -1L
        var started = false
        var closed = false
        val lastProgress = AtomicLong(System.nanoTime())
        val done = Wait<Boolean>()
        @Synchronized fun fail(error: Throwable) {
            if (!closed) { closed = true; runCatching { out.close() } }
            done.fail(error)
        }
    }
    private data class Request(val result: Wait<JSONObject>, val confirm: ((JSONObject) -> Unit)?)
    private val ids = AtomicInteger(10000)
    private val requests = ConcurrentHashMap<Int, Request>()
    private val pulls = ConcurrentHashMap<Int, Pull>()
    private val uploads = ConcurrentHashMap<Int, Wait<String>>()
    @Volatile private var online = false
    fun connected() { online = true }
    fun isOnline() = online

    private fun pullControl(op: String, transferId: Int, bytes: Int = 0): Boolean = online && send(0x33,
        JSONObject().put("requestId", 0).put("op", op).put("path", "").put("transferId", transferId)
            .put("newPath", bytes.toString()).toString().toByteArray(Charsets.UTF_8))

    private fun rpc(op: String, path: String, newPath: String? = null, transfer: Int? = null,
                    confirm: ((JSONObject) -> Unit)? = null): JSONObject {
        if (!online) throw IOException("Device disconnected")
        val id = ids.getAndIncrement()
        val pending = Request(Wait(), confirm)
        requests[id] = pending
        try {
            val json = JSONObject().put("requestId", id).put("op", op).put("path", path)
            if (newPath != null) json.put("newPath", newPath)
            if (transfer != null) json.put("transferId", transfer)
            if (!send(0x33, json.toString().toByteArray(Charsets.UTF_8))) throw IOException("Device disconnected")
            return pending.result.await(if (op.endsWith("resume") || op == "upload_prepare") 120 else 30)
        } finally { requests.remove(id, pending) }
    }
    fun list(path: String): List<Entry> {
        val array = rpc("list", path).optJSONArray("entries") ?: return emptyList()
        return (0 until array.length()).mapNotNull { idx ->
            array.optJSONObject(idx)?.let { obj ->
                val name = obj.optString("name")
                val remote = obj.optString("path")
                if (name.isBlank() || !remote.startsWith("/")) null
                else Entry(name, remote, obj.optBoolean("isDir"), obj.optLong("size"), obj.optLong("modifiedMs"))
            }
        }.sortedWith(compareBy<Entry> { !it.directory }.thenBy { it.name.lowercase() })
    }
    fun mkdir(path: String) { rpc("mkdir", path) }
    fun rename(path: String, destination: String) { rpc("rename", path, destination) }
    fun delete(path: String) { rpc("delete", path) }

    fun download(path: String, part: File, expectedTotal: Long, progress: (Long, Long) -> Unit) {
        require(expectedTotal in 0..MAX_FILE)
        val offset = if (part.isFile) part.length() else 0L
        if (offset > expectedTotal) throw IOException("Invalid checkpoint")
        val descriptor = if (offset > 0) "$offset:$expectedTotal:${hash(part.inputStream()).second}" else null
        val id = ids.getAndIncrement()
        val pull = Pull(part, FileOutputStream(part, offset > 0), offset, expectedTotal, progress)
        pulls[id] = pull
        try {
            rpc(if (descriptor == null) "pull" else "pull_resume", path, descriptor, id) { reply ->
                synchronized(pull) {
                    val total = reply.optLong("totalSize", -1)
                    if (total != expectedTotal || (descriptor != null && reply.optString("op") != "pull_resume"))
                        throw IOException("Download size changed or resume not confirmed")
                    pull.total = total
                    pull.lastProgress.set(System.nanoTime())
                }
            }
            pull.done.awaitProgress(120, pull.lastProgress)
        } catch (error: Throwable) {
            pullControl("pull_cancel", id)
            pull.fail(error)
            // A stalled connection or interrupted worker can resume from the
            // locally written prefix. Reject corrupt checkpoints/protocol errors.
            if (online && error !is IdleTimeout && error !is InterruptedException) part.delete()
            throw error
        } finally { pulls.remove(id, pull) }
    }

    fun upload(path: String, open: () -> InputStream, token: String,
               progress: (Long, Long) -> Unit): String {
        val (total, digest) = hash(open())
        val id = ids.getAndIncrement()
        val done = Wait<String>()
        uploads[id] = done
        try {
            val response = rpc("upload_prepare", path, "$token:$total:$digest", id)
            if (response.optString("op") == "upload_complete" && response.optLong("totalSize") == total) return response.optString("path")
            val offset = response.optLong("totalSize", -1)
            if (response.optString("op") != "upload_prepare" || offset !in 0..total) throw IOException("Invalid upload offset")
            open().use { input ->
                var skipped = 0L
                val buffer = ByteArray(240 * 1024)
                while (skipped < offset) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), offset - skipped).toInt())
                    if (read <= 0) throw IOException("Source changed")
                    skipped += read
                }
                var sent = offset
                while (sent < total) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), total - sent).toInt())
                    if (read <= 0) throw IOException("Source changed")
                    transmit(ByteBuffer.allocate(5 + read).putInt(id).put(2.toByte()).put(buffer, 0, read).array())
                    sent += read
                    progress(sent, total)
                }
                if (input.read() != -1) throw IOException("Source changed")
            }
            transmit(ByteBuffer.allocate(5).putInt(id).put(4.toByte()).array())
            return done.await(120)
        } catch (error: Throwable) {
            if (online) send(0x28, ByteBuffer.allocate(5).putInt(id).put(8.toByte()).array())
            throw error
        } finally { uploads.remove(id, done) }
    }
    private fun transmit(payload: ByteArray) {
        if (Thread.currentThread().isInterrupted || !online || !send(0x28, payload)) throw IOException("Device disconnected")
    }

    fun receive(type: Int, payload: ByteArray) {
        when (type) {
            0x1B -> {
                val json = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return
                val request = requests.remove(json.optInt("requestId")) ?: return
                try {
                    if (!json.optBoolean("ok")) throw IOException(json.optString("error", "File operation failed"))
                    request.confirm?.invoke(json)
                    request.result.resolve(json)
                } catch (e: Throwable) { request.result.fail(e) }
            }
            0x1C -> {
                if (payload.size < 15) return
                val b = ByteBuffer.wrap(payload)
                val transferId = b.int
                val pull = pulls[transferId] ?: return
                synchronized(pull) {
                    if (pull.closed) return
                    try {
                        val flags = b.get().toInt() and 255
                        val total = b.long
                        val nameLen = b.short.toInt() and 65535
                        if (nameLen > b.remaining()) throw IOException("Invalid chunk")
                        b.position(b.position() + nameLen)
                        if (flags and 8 != 0) throw IOException("Remote download aborted")
                        if (pull.total != total || total < 0 || (!pull.started && flags and 1 == 0) ||
                            (pull.started && flags and 1 != 0) || b.remaining().toLong() > total - pull.bytes)
                            throw IOException("Invalid download chunk")
                        pull.started = true
                        if (b.remaining() > 0) {
                            pull.out.write(payload, b.position(), b.remaining())
                            pull.bytes += b.remaining()
                            if (!pullControl("pull_credit", transferId, b.remaining())) throw IOException("Device disconnected")
                            pull.lastProgress.set(System.nanoTime())
                            pull.progress(pull.bytes, total)
                        }
                        if (flags and 4 != 0) {
                            if (pull.bytes != total) throw IOException("Download size mismatch")
                            pull.out.fd.sync(); pull.out.close(); pull.closed = true
                            if (!pullControl("pull_complete", transferId)) throw IOException("Download receipt unavailable")
                            pull.done.resolve(true)
                        }
                    } catch (e: Throwable) { pullControl("pull_cancel", transferId); pull.fail(e) }
                }
            }
            0x13 -> {
                if (payload.size < 5) return
                val buffer = ByteBuffer.wrap(payload)
                val result = uploads[buffer.int] ?: return
                val status = buffer.get().toInt() and 255
                val message = String(payload, 5, payload.size - 5, Charsets.UTF_8)
                if (status == 0) result.resolve(message) else result.fail(IOException(message))
            }
        }
    }
    fun disconnect() {
        online = false
        val error = IOException("Device disconnected")
        requests.values.forEach { it.result.fail(error) }; requests.clear()
        pulls.values.forEach { it.fail(error) }; pulls.clear()
        uploads.values.forEach { it.fail(error) }; uploads.clear()
    }
    companion object {
        private const val MAX_FILE = 4L * 1024 * 1024 * 1024
        fun newToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.toHex()
        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun hash(input: InputStream): Pair<Long, String> = input.use {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(256 * 1024)
            var count = 0L
            while (true) {
                if (Thread.currentThread().isInterrupted) throw IOException("Cancelled")
                val n = it.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                count += n
                if (count > MAX_FILE) throw IOException("File exceeds 4 GiB")
                digest.update(buffer, 0, n)
            }
            count to digest.digest().toHex()
        }
    }
}
