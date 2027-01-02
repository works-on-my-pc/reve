package com.revellc.reve

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONException
import org.json.JSONObject

internal fun File.surveyDigest(): String {
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            hash.update(buffer, 0, n)
        }
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

private const val unavailable = "This evidence file is unavailable on this device."
private const val retryLater = "Saved on this phone. Sync will retry when connected."

// A queue entry becomes visible only after both original bytes and metadata
// have landed. The directory is private to the assigned actor, not the login.
internal class SurveyQueue(
    base: File,
    private val actor: String,
    private val schedule: () -> Unit,
) {
    constructor(
        context: Context,
        actor: String,
    ) : this(
        context.noBackupFilesDir,
        actor,
        {
            WorkSync.schedule(context, actor)
        },
    )

    private val root = File(base, "surveys-" + UUID.fromString(actor))
    private val cache = File(root, "assignments")

    fun saveCache(latest: JSONObject) {
        val visits = latest.getJSONArray("assignments")
        for (i in 0 until visits.length()) {
            if (!owns(visits.getJSONObject(i))) throw IOException("Reload your current workspace.")
        }
        cache.replaceText(latest.toString())
    }

    fun readCache(): JSONObject? =
        try {
            JSONObject(cache.readText())
        } catch (_: JSONException) {
            null
        } catch (_: IOException) {
            null
        }

    fun clearCache() {
        cache.delete()
    }

    private fun owns(visit: JSONObject) =
        visit.optString("managerId") == actor || visit.optString("specialistId") == actor

    private fun File.replaceText(value: String) {
        val parent = checkNotNull(parentFile)
        parent.mkdirs()
        val temp = File.createTempFile("upload", ".tmp", parent)
        try {
            temp.outputStream().use {
                it.write(value.toByteArray())
                it.fd.sync()
            }
            if (!temp.renameTo(this)) throw IOException("Could not save this file.")
        } finally {
            temp.delete()
        }
    }

    fun entries() =
        root
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.extension == "pending" }
            .sortedBy { File(it, "metadata").lastModified() }

    fun pending(id: String) = entries().count { it.name.startsWith(id + "-") }

    fun problem(id: String): String? =
        entries()
            .filter { it.name.startsWith(id + "-") }
            .firstNotNullOfOrNull {
                try {
                    File(it, "problem").takeIf(File::isFile)?.readText()
                } catch (_: IOException) {
                    null
                } // Worker just acknowledged this entry.
            }

    private fun duplicate(id: String, digest: String): Boolean {
        val captured = readCache()?.rows("assignments")?.find { it.optString("id") == id }
        if (captured?.rows("captures")?.any { it.optString("sha256") == digest } == true)
            return true
        return entries()
            .filter { it.name.startsWith("$id-") }
            .any {
                try {
                    JSONObject(File(it, "metadata").readText()).optString("sha256") == digest
                } catch (_: IOException) {
                    false // Already acknowledged by the worker.
                } catch (_: JSONException) {
                    false // An unreadable entry must not prevent a replacement capture.
                }
            }
    }

    fun stage(id: String, area: String, original: File, mode: String, measurements: String) {
        require(UUID.fromString(id).toString() == id)
        require(area.isNotBlank() && mode in setOf("photo", "sparse", "depth"))
        require(measurements.toByteArray().size <= 4096)
        if (original.length() <= 0L) throw IOException("The camera saved an empty file.")
        if (original.length() > MAX_EVIDENCE_BYTES)
            throw IOException("Evidence is limited to 32 MiB per file.")
        val capture = UUID.randomUUID().toString()
        val dir = File(root, "$id-$capture.staging")
        if (!dir.mkdirs()) throw IOException("Could not save this file.")
        try {
            val photo = File(dir, "original.jpg")
            original.inputStream().use { source ->
                photo.outputStream().use { out ->
                    source.copyTo(out)
                    out.fd.sync()
                }
            }
            val digest = photo.surveyDigest()
            if (duplicate(id, digest)) throw IOException("Remove the duplicate photo.")
            val meta =
                JSONObject()
                    .put("capture", capture)
                    .put("id", id)
                    .put("mode", mode)
                    .put("measurements", measurements)
                    .put("area", area)
                    .put("sha256", digest)
            File(dir, "metadata").replaceText(meta.toString())
            if (!dir.renameTo(File(root, "$id-$capture.pending")))
                throw IOException("Could not save this file.")
        } finally {
            if (dir.exists()) dir.deleteRecursively()
        }
        original.delete()
        schedule()
    }

    // The API rechecks the assignment under lock on every PUT. Check locally
    // before reading the photo and again before sending each chunk after a
    // session change. An ambiguous reply always leaves the original in place.
    suspend fun sync(dir: File, api: ReveApi, token: String, active: () -> Boolean): Boolean {
        require(dir.parentFile == root && dir.extension == "pending")
        if (!active()) return false
        try {
            val info =
                try {
                    JSONObject(File(dir, "metadata").readText())
                } catch (_: IOException) {
                    throw ApiError(400, unavailable)
                }
            val id = info.getString("id")
            val capture = info.getString("capture")
            if (dir.name != "$id-$capture.pending") throw ApiError(400, unavailable)
            val visit = api.survey(token, "/$id")
            if (!active()) return false
            if (visit.optString("id") != id || !owns(visit))
                throw ApiError(403, "Record not found.")
            // A final PUT can succeed even if the phone loses its reply. Only
            // an exact receipt from this assignment can retire the local file.
            val received =
                visit.rows("captures").any {
                    it.optString("id") == capture &&
                        it.optString("area") == info.getString("area") &&
                        it.optString("sha256") == info.getString("sha256")
                }
            if (!received) {
                val areas = visit.optJSONArray("areas")
                val validArea =
                    areas != null &&
                        (0 until areas.length()).any {
                            areas.optString(it) == info.getString("area")
                        }
                if (
                    !validArea ||
                        visit.optString("state") in
                            setOf("", "draft", "cancelled", "accepted", "submitted")
                )
                    throw ApiError(409, "Reload your current workspace.")
                if (!upload(dir, info, api, token, active)) return false
            }
            // A crash during cleanup must not leave a partial pending directory.
            val done = File(root, "$id-$capture.complete")
            if (dir.renameTo(done)) done.deleteRecursively()
            else if (dir.exists()) throw IOException(retryLater)
            return true
        } catch (failure: IOException) {
            if (failure is ApiError && failure.status in setOf(401, 403, 404)) clearCache()
            val message = if (failure is ApiError) failure.message ?: retryLater else retryLater
            if (dir.exists()) File(dir, "problem").replaceText(message)
            throw failure
        } catch (_: JSONException) {
            if (dir.exists()) File(dir, "problem").replaceText(unavailable)
            throw ApiError(400, unavailable)
        }
    }

    private suspend fun upload(
        dir: File,
        info: JSONObject,
        api: ReveApi,
        token: String,
        active: () -> Boolean,
    ): Boolean {
        val id = info.getString("id")
        val capture = info.getString("capture")
        val photo = File(dir, "original.jpg")
        val total = photo.length()
        if (total !in 1..MAX_EVIDENCE_BYTES || photo.surveyDigest() != info.getString("sha256")) {
            throw ApiError(400, unavailable)
        }
        val params =
            listOf("sha256", "area", "mode", "measurements").joinToString("") {
                "&$it=" + URLEncoder.encode(info.getString(it), "UTF-8")
            }
        val path = "/$id/captures/$capture?total=$total$params"
        RandomAccessFile(photo, "r").use { input ->
            // Replay the first range to recover the server's committed offset.
            var offset = 0L
            while (offset < total) {
                if (!active()) return false
                input.seek(offset)
                val bytes = ByteArray(minOf(1048576L, total - offset).toInt())
                input.readFully(bytes)
                val reply = api.surveyChunk(token, "$path&offset=$offset", bytes)
                val next = reply.optLong("offset", -1)
                if (
                    next !in (offset + bytes.size)..total ||
                        reply.opt("complete") != (next == total)
                ) {
                    throw IOException(retryLater)
                }
                offset = next
            }
        }
        return true
    }
}
