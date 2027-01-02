package com.revellc.reve

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SurveyQueueTest {
    @get:Rule val temp = TemporaryFolder()
    private val actor = UUID.randomUUID().toString()
    private val assignment = UUID.randomUUID().toString()
    private var scheduled = 0

    private fun queue(id: String = actor) = SurveyQueue(temp.root, id) { scheduled++ }

    private val visit =
        JSONObject()
            .put("id", assignment)
            .put("specialistId", actor)
            .put("state", "assigned")
            .put("areas", JSONArray().put("Hall & 入口"))
    private val inbox = JSONObject().put("assignments", JSONArray().put(visit))

    private fun stage(queue: SurveyQueue, bytes: ByteArray): File {
        val file = temp.newFile()
        file.writeBytes(bytes)
        queue.stage(assignment, "Hall & 入口", file, "depth", """{"height":1.1}""")
        assertFalse(file.exists())
        return queue.entries().single()
    }

    // Exercise the production HTTP path against a synthetic, in-process endpoint.
    private fun withServer(
        response: (String, ByteArray) -> Pair<Int, String>,
        body: suspend (ReveApi) -> Unit,
    ) {
        val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        var failure: Throwable? = null
        val worker =
            thread(isDaemon = true) {
                try {
                    while (!server.isClosed) server.accept().use { client ->
                        client.soTimeout = 5000
                        val input = DataInputStream(client.getInputStream().buffered())
                        fun line(): String = buildString {
                            while (true) {
                                val c = input.readUnsignedByte().toChar()
                                if (c == '\n') break
                                if (c != '\r') append(c)
                            }
                        }
                        val path = line().split(" ")[1]
                        val headers = generateSequence {
                            line().ifEmpty { null }
                        }
                            .associate {
                                it.substringBefore(":").lowercase() to it.substringAfter(":").trim()
                            }
                        assertTrue(path.startsWith("/api/v1/onboarding/"))
                        assertEquals("Bearer synthetic", headers["authorization"])
                        assertEquals(actor, headers["x-reve-context"])
                        assertEquals(actor, headers["x-reve-profile"])
                        val data = ByteArray(headers["content-length"]?.toInt() ?: 0)
                        input.readFully(data)
                        val (status, text) = response(path, data)
                        val payload = text.toByteArray()
                        val header =
                            "HTTP/1.1 $status Reply\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                        client.getOutputStream().write(header.toByteArray() + payload)
                    }
                } catch (e: Throwable) {
                    if (!server.isClosed) failure = e
                }
            }
        try {
            runBlocking { body(ReveApi("http://127.0.0.1:" + server.localPort, actor)) }
        } finally {
            server.close()
            worker.join()
            failure?.let { throw it }
        }
    }

    @Test
    fun interruptedUploadResumesFromServerOffsetAfterRestart() {
        val bytes = ByteArray(2 * 1048576 + 11) { (it % 211).toByte() }
        val queue = queue()
        val entry = stage(queue, bytes)
        assertEquals(1, scheduled)
        val digest = File(entry, "original.jpg").surveyDigest()
        val key = JSONObject(File(entry, "metadata").readText()).getString("capture")
        val offsets = mutableListOf<Int>()
        withServer({ path, chunk ->
            if (path.endsWith("/$assignment")) 200 to visit.toString()
            else {
                assertTrue(path.contains("/$assignment/captures/$key?"))
                assertTrue(path.contains("&sha256=$digest&area=Hall+%26+%E5%85%A5%E5%8F%A3"))
                assertTrue(path.contains("&mode=depth&measurements=%7B%22height%22%3A1.1%7D"))
                val offset = path.substringAfterLast('=').toInt()
                offsets.add(offset)
                assertArrayEquals(bytes.copyOfRange(offset, offset + chunk.size), chunk)
                when (offsets.size) {
                    1 -> 200 to """{"offset":1048576,"complete":false}"""
                    // Second range committed, but the response was lost.
                    2 -> 503 to """{"error":"Retry"}"""
                    3 -> 200 to """{"offset":2097152,"complete":false}"""
                    else -> 200 to """{"offset":2097163,"complete":true}"""
                }
            }
        }) { api ->
            val problem = runCatching {
                queue.sync(entry, api, "synthetic") { true }
            }
                .exceptionOrNull()
            assertTrue((problem as ApiError).retrySync())
            val restored = queue()
            assertEquals("Retry", restored.problem(assignment))
            assertEquals(1, restored.pending(assignment))
            assertArrayEquals(bytes, File(entry, "original.jpg").readBytes())
            assertTrue(restored.sync(restored.entries().single(), api, "synthetic") { true })
            assertEquals(0, restored.pending(assignment))
            assertNull(restored.problem(assignment))
        }
        assertEquals(listOf(0, 1048576, 0, 2097152), offsets)
    }

    @Test
    fun deniedAssignmentEvictsCacheBeforeReadingPhotoAndPreservesLocalWork() {
        val first = queue()
        first.saveCache(inbox)
        val entry = stage(first, byteArrayOf(1, 2))
        val other = queue(UUID.randomUUID().toString())
        assertNull(other.readCache())
        assertEquals(0, other.pending(assignment))
        assertThrows(IOException::class.java) { other.saveCache(inbox) }
        assertNotNull(queue().readCache())
        withServer({ path, data ->
            assertTrue(path.endsWith("/$assignment"))
            assertEquals(0, data.size)
            404 to """{"code":"not_found"}"""
        }) { api ->
            val error = runCatching {
                first.sync(entry, api, "synthetic") { true }
            }
                .exceptionOrNull()
            assertEquals(404, (error as ApiError).status)
            assertNull(first.readCache())
            assertEquals(1, first.pending(assignment))
            assertEquals("Record not found.", first.problem(assignment))
        }
    }

    @Test
    fun sessionChangesStopBetweenChunks() {
        val q = queue()
        val entry = stage(q, ByteArray(1048580))
        var signedIn = true
        var chunks = 0
        withServer({ path, _ ->
            if (path.endsWith("/$assignment")) 200 to visit.toString()
            else {
                chunks++
                signedIn = false
                200 to """{"offset":1048576,"complete":false}"""
            }
        }) { api ->
            assertFalse(q.sync(entry, api, "synthetic") { signedIn })
            assertEquals(1, chunks)
            assertEquals(1, q.pending(assignment))
        }
    }

    @Test
    fun inconsistentAcknowledgementsAndCorruptOriginalNeverClearTheQueue() {
        val q = queue()
        val entry = stage(q, byteArrayOf(4, 5, 6))
        var uploads = 0
        var reply = ""
        withServer({ path, _ ->
            if (path.endsWith("/$assignment")) 200 to visit.toString()
            else {
                uploads++
                200 to reply
            }
        }) { api ->
            val replies =
                listOf(
                    "not-json",
                    """{"offset":3,"complete":false}""",
                    """{"offset":4,"complete":true}""",
                    """{"offset":0,"complete":false}""",
                )
            for (value in replies) {
                reply = value
                assertTrue(
                    runCatching { q.sync(entry, api, "synthetic") { true } }.exceptionOrNull()
                        is IOException
                )
                assertEquals(1, q.pending(assignment))
            }
            File(entry, "original.jpg").writeBytes(byteArrayOf(4, 5, 7))
            val failure = runCatching { q.sync(entry, api, "synthetic") { true } }.exceptionOrNull()
            assertEquals(400, (failure as ApiError).status)
            assertEquals(replies.size, uploads)
            assertEquals(1, q.pending(assignment))
        }
    }

    @Test
    fun closedVisitOnlyAcknowledgesAnExactReceiptWithoutResendingEvidence() {
        val q = queue()
        val entry = stage(q, byteArrayOf(2, 8))
        val metadata = JSONObject(File(entry, "metadata").readText())
        val receipt =
            JSONObject()
                .put("id", metadata.getString("capture"))
                .put("area", metadata.getString("area"))
                .put("sha256", "wrong")
        visit.put("state", "submitted").put("captures", JSONArray().put(receipt))
        withServer({ path, data ->
            assertTrue(path.endsWith("/$assignment"))
            assertTrue(data.isEmpty())
            200 to visit.toString()
        }) { api ->
            val error = runCatching { q.sync(entry, api, "synthetic") { true } }.exceptionOrNull()
            assertEquals(409, (error as ApiError).status)
            assertEquals(1, q.pending(assignment))
            receipt.put("sha256", metadata.getString("sha256"))
            assertTrue(q.sync(entry, api, "synthetic") { true })
            assertEquals(0, q.pending(assignment))
        }
    }

    @Test
    fun duplicateCaptureAfterRestartCannotProduceASecondUpload() {
        val bytes = byteArrayOf(1, 8)
        stage(queue(), bytes)
        assertThrows(IOException::class.java) { stage(queue(), bytes) }
        assertEquals(1, scheduled)
        assertEquals(1, queue().pending(assignment))
    }

    @Test
    fun emptyEvidenceCannotBecomeAPendingOperation() {
        val q = queue()
        assertThrows(IOException::class.java) {
            q.stage(assignment, "Hall", temp.newFile(), "photo", "")
        }
        assertEquals(0, scheduled)
        assertTrue(q.entries().isEmpty())
    }
}
