package io.github.lengsukq.opalcast.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import io.github.lengsukq.opalcast.net.BackgroundDevicePool
import io.github.lengsukq.opalcast.net.RemoteFileSession
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Process-owned transfer jobs. UI windows observe the same private per-device store;
 * a closed Activity never cancels a network transfer or discards its checkpoint. */
internal object RemoteTransferOverview {
    data class Progress(val bytes: Long, val total: Long)
    private val active = ConcurrentHashMap<String, Progress>()
    private fun key(fingerprint: String, id: String) = "$fingerprint:$id"
    fun start(fingerprint: String, id: String, total: Long) {
        active[key(fingerprint,id)] = Progress(0,total)
    }
    fun progress(fingerprint: String, id: String, bytes: Long, total: Long) {
        active.replace(key(fingerprint,id), Progress(bytes,total))
    }
    fun finish(fingerprint: String, id: String) { active.remove(key(fingerprint,id)) }
    fun current(fingerprint: String, id: String): Progress? = active[key(fingerprint,id)]

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2)
    private val listeners = linkedSetOf<(String) -> Unit>()
    private class Running(val id: String) {
        private var thread: Thread? = null
        @Volatile var cancelled = false
            private set
        @Synchronized fun bind() { thread = Thread.currentThread() }
        @Synchronized fun unbind() { thread = null }
        @Synchronized fun cancel() { cancelled = true; thread?.interrupt() }
    }
    private val running = mutableMapOf<String, Running>() // main thread
    fun addListener(listener: (String) -> Unit) { listeners.add(listener) }
    fun removeListener(listener: (String) -> Unit) { listeners.remove(listener) }
    private fun changed(fingerprint: String) { listeners.toList().forEach { it(fingerprint) } }
    fun isRunning(fingerprint: String): Boolean = running.containsKey(fingerprint)
    fun loadJobs(context: Context, fingerprint: String): MutableList<JSONObject> {
        val raw = context.getSharedPreferences("remote-file-jobs", Context.MODE_PRIVATE).getString(fingerprint, null).orEmpty()
        val array = runCatching { JSONArray(raw) }.getOrNull()
            ?: runCatching { JSONArray().put(JSONObject(raw)) }.getOrDefault(JSONArray())
        return (0 until minOf(array.length(), 16)).mapNotNull { array.optJSONObject(it) }.toMutableList()
    }
    private fun saveJobs(context: Context, fingerprint: String, jobs: List<JSONObject>) {
        context.getSharedPreferences("remote-file-jobs", Context.MODE_PRIVATE).edit().apply {
            if (jobs.isEmpty()) remove(fingerprint)
            else putString(fingerprint, JSONArray().apply { jobs.forEach { put(it) } }.toString())
        }.apply()
    }
    fun upsert(context: Context, fingerprint: String, job: JSONObject): Boolean {
        val jobs = loadJobs(context, fingerprint)
        if (job.optString("id").isBlank()) job.put("id", UUID.randomUUID().toString())
        val index = jobs.indexOfFirst { it.optString("id") == job.optString("id") }
        job.put("updated", System.currentTimeMillis())
        if (index >= 0) jobs[index] = job
        else if (jobs.size < 16) jobs.add(job) else return false
        saveJobs(context, fingerprint, jobs)
        changed(fingerprint)
        return true
    }
    private fun part(context: Context, job: JSONObject, suffix: String = "part"): File =
        File(File(context.filesDir, "remote-transfers").apply { mkdirs() },
            UUID.fromString(job.getString("id")).toString() + "." + suffix)
    private fun removeJob(context: Context, fingerprint: String, job: JSONObject) {
        val id = job.optString("id")
        val jobs = loadJobs(context, fingerprint).filterNot { it.optString("id") == id }
        saveJobs(context, fingerprint, jobs)
        if (job.optString("kind") == "download") runCatching { part(context, job).delete() }
        else if (job.optBoolean("staged")) runCatching { part(context, job, "upload").delete() }
        else {
            val uri = job.optString("uri")
            val referenced = context.getSharedPreferences("remote-file-jobs", Context.MODE_PRIVATE).all.keys.any { fp ->
                loadJobs(context, fp).any { it.optString("uri") == uri }
            }
            if (uri.isNotBlank() && !referenced) runCatching {
                context.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }
    private fun finishOffer(job: JSONObject, accepted: Boolean) {
        if (job.has("offerId") && job.optString("offerEpoch") == BackgroundDevicePool.processEpoch)
            BackgroundDevicePool.finishIncomingShare(job.optLong("offerRoute"), job.optString("offerId"), accepted)
    }
    fun discard(context: Context, fingerprint: String, job: JSONObject) {
        if (isRunning(fingerprint)) return
        finishOffer(job, false)
        removeJob(context, fingerprint, job)
        changed(fingerprint)
    }
    fun cancel(fingerprint: String) {
        val task = running[fingerprint] ?: return
        task.cancel()
    }
    fun startTransfer(context: Context, fingerprint: String, record: JSONObject, channel: RemoteFileSession): Boolean {
        if (!channel.isOnline()) return false
        return execute(context, fingerprint, record, markReady = record.optString("kind") == "download") { app, job, progress ->
            val remote = job.getString("path")
            if (job.optString("kind") == "download") {
                if (!job.has("offerId")) {
                    val listing = channel.list(remote.substringBeforeLast('/').ifEmpty { "/" })
                    val listed = listing.firstOrNull { it.path == remote && !it.directory }
                    if (listed == null || listed.size != job.getLong("size") ||
                        (job.has("modifiedMs") && listed.modifiedMs != job.optLong("modifiedMs")))
                        throw IOException("Original remote file changed")
                }
                channel.download(remote, part(app, job), job.getLong("size"), progress)
            } else {
                val staged = job.optBoolean("staged")
                channel.upload(remote, {
                    if (staged) part(app, job, "upload").inputStream()
                    else app.contentResolver.openInputStream(Uri.parse(job.getString("uri"))) ?: throw IOException("Source unavailable")
                }, job.getString("token"), progress)
            }
        }
    }
    fun export(context: Context, fingerprint: String, record: JSONObject, destination: Uri): Boolean {
        if (!record.optBoolean("ready")) return false
        return execute(context, fingerprint, record, markReady = false) { app, job, progress ->
            val file = part(app, job)
            if (!file.isFile || file.length() != job.getLong("size")) throw IOException("Missing downloaded file")
            file.inputStream().use { input ->
                (app.contentResolver.openOutputStream(destination, "w") ?: throw IOException("Destination unavailable")).use { output ->
                    val buf = ByteArray(256 * 1024); var received = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw IOException("Export cancelled")
                        val count = input.read(buf); if (count < 0) break
                        output.write(buf, 0, count); received += count
                        progress(received, file.length())
                    }
                }
            }
        }
    }
    private fun execute(context: Context, fingerprint: String, record: JSONObject, markReady: Boolean,
                        operation: (Context, JSONObject, (Long, Long) -> Unit) -> Unit): Boolean {
        if (isRunning(fingerprint)) return false
        val app = context.applicationContext
        val job = JSONObject(record.toString())
        val id = job.optString("id")
        if (id.isBlank()) return false
        val lease = BackgroundDevicePool.bulkTransferGate.acquire(fingerprint) ?: return false
        val task = Running(id)
        running[fingerprint] = task
        job.put("attempted", true).remove("lastError")
        upsert(app, fingerprint, job)
        start(fingerprint, id, job.optLong("size"))
        changed(fingerprint)
        try {
            worker.execute {
                task.bind()
                var last = 0L
                val result = runCatching {
                    if (task.cancelled) throw InterruptedException("Cancelled")
                    operation(app, job) { bytes, total ->
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - last >= 150L || bytes == total) {
                            last = now
                            progress(fingerprint, id, bytes, total)
                            main.post { if (running[fingerprint] === task) changed(fingerprint) }
                        }
                    }
                }
                task.unbind()
                Thread.interrupted()
                lease.close()
                main.post {
                    if (running[fingerprint] !== task) return@post
                    val latest = loadJobs(app, fingerprint).firstOrNull { it.optString("id") == id } ?: job
                    current(fingerprint, id)?.let { if (it.total >= 0) latest.put("size", it.total) }
                    finish(fingerprint, id)
                    running.remove(fingerprint)
                    if (result.isSuccess && markReady) {
                        latest.put("ready", true); upsert(app, fingerprint, latest)
                    } else if (result.isSuccess) {
                        completed(app, fingerprint, latest, latest.optString("device"))
                        finishOffer(latest, true)
                        removeJob(app, fingerprint, latest)
                        changed(fingerprint)
                    } else {
                        if (latest.has("offerId") && !latest.optBoolean("ready") &&
                            (latest.optString("offerEpoch") != BackgroundDevicePool.processEpoch ||
                             BackgroundDevicePool.incomingShare(latest.optLong("offerRoute"), latest.optString("offerId")) == null))
                            runCatching { part(app, latest).delete() }
                        latest.put("lastError", result.exceptionOrNull()?.message ?: "File transfer failed")
                        upsert(app, fingerprint, latest)
                    }
                }
            }
        } catch (error: RuntimeException) {
            lease.close(); finish(fingerprint, id); running.remove(fingerprint)
            job.put("lastError", error.message ?: "File worker unavailable")
            upsert(app, fingerprint, job)
            return false
        }
        return true
    }

    data class Row(val fingerprint: String, val id: String, val name: String, val kind: String,
                   val device: String, val host: String, val port: Int, val path: String,
                   val state: String, val progress: Progress, val updated: Long)

    fun completed(context: Context, fingerprint: String, job: JSONObject, device: String) {
        val prefs = context.getSharedPreferences("remote-file-history", Context.MODE_PRIVATE)
        val rows = runCatching { JSONArray(prefs.getString("rows", "[]")) }.getOrDefault(JSONArray())
        val total = job.optLong("size").coerceAtLeast(0)
        val result = JSONArray().put(JSONObject().put("fingerprint",fingerprint)
            .put("id",job.optString("id")).put("name",job.optString("name"))
            .put("kind",job.optString("kind")).put("device",device)
            .put("path",job.optString("path")).put("size",total)
            .put("updated",System.currentTimeMillis()))
        for (i in 0 until minOf(rows.length(),63)) rows.optJSONObject(i)?.let { result.put(it) }
        prefs.edit().putString("rows",result.toString()).apply()
    }

    fun rows(context: Context): List<Row> {
        val result = mutableListOf<Row>()
        for ((fingerprint,value) in context.getSharedPreferences("remote-file-jobs",Context.MODE_PRIVATE).all) {
            if (!fingerprint.matches(Regex("[a-fA-F0-9]{64}"))) continue
            val raw=value as? String ?: continue
            val list=runCatching { JSONArray(raw) }.getOrNull() ?:
                runCatching { JSONArray().put(JSONObject(raw)) }.getOrNull() ?: continue
            for(i in 0 until minOf(list.length(),16)) {
                val job=list.optJSONObject(i) ?: continue
                val id=job.optString("id")
                val p=current(fingerprint,id)
                val total=job.optLong("size").coerceAtLeast(0)
                val part=if(job.optString("kind")=="download" && id.matches(Regex("[a-fA-F0-9-]{36}")))
                    java.io.File(context.filesDir,"remote-transfers/$id.part").length() else 0L
                val state=when {
                    p!=null -> "active"
                    job.optBoolean("ready") -> "ready"
                    job.optString("lastError").isNotBlank() -> "failed"
                    job.optBoolean("attempted") || part>0 -> "interrupted"
                    else -> "queued"
                }
                result.add(Row(fingerprint,id,job.optString("name"),job.optString("kind"),
                    job.optString("device",fingerprint.take(8)),job.optString("host"),job.optInt("port",19878),
                    job.optString("path"),state,p?:Progress(part.coerceAtMost(total),total),job.optLong("updated")))
            }
        }
        val history=runCatching { JSONArray(context.getSharedPreferences("remote-file-history",Context.MODE_PRIVATE)
            .getString("rows","[]")) }.getOrDefault(JSONArray())
        for(i in 0 until minOf(history.length(),64)) {
            val job=history.optJSONObject(i) ?: continue
            val total=job.optLong("size").coerceAtLeast(0)
            result.add(Row(job.optString("fingerprint"),job.optString("id"),job.optString("name"),
                job.optString("kind"),job.optString("device"),"",0,job.optString("path"),
                "completed",Progress(total,total),job.optLong("updated")))
        }
        return result.sortedByDescending { it.updated }
    }
}
