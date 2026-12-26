package org.viptv.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Test
import org.viptv.app.connection.configureTransport
import org.viptv.app.downloads.DownloadBook
import org.viptv.app.downloads.DownloadEngine
import org.viptv.app.downloads.DownloadItem
import org.viptv.app.downloads.DownloadNetwork
import org.viptv.app.downloads.DownloadRecord
import org.viptv.app.downloads.DownloadState
import org.viptv.app.downloads.downloadId
import org.viptv.engine.wire.Card
import org.viptv.engine.wire.MediaIdentity
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadTransferIntegrityTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val network = MutableStateFlow(DownloadNetwork.Unmetered)
    private val requests = EngineRequests<HttpRequestData>()
    private val payload = ByteArray(300_000) { (it % 251).toByte() }
    private val other = ByteArray(300_000) { ((it * 7) % 241).toByte() }
    private val movie = Card(MediaIdentity("tt9", "movie", emptyList()), provider_id = "catalog", title = "Movie", badges = emptyList())
    private val prefix = payload.copyOfRange(0, 100_000)

    @After fun close() = scope.cancel()

    private fun seed(files: MemoryDownloadFiles, bytes: ByteArray, total: Long? = null, etag: String? = null,
        lastModified: String? = null, state: DownloadState = DownloadState.Queued): DownloadRecord {
        val record = DownloadRecord(downloadId("p", movie), "p", movie, state = state, bytesDone = bytes.size.toLong(),
            bytesTotal = if (state == DownloadState.Completed) bytes.size.toLong() else total,
            url = if (state == DownloadState.Completed) null else "https://media.test/file",
            addedAtMillis = 1, etag = etag, lastModified = lastModified)
        files.write(record.fileName, bytes)
        files.writeBook(Json.encodeToString(DownloadBook.serializer(), DownloadBook(listOf(record))))
        return record
    }

    private fun engine(files: MemoryDownloadFiles, handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): DownloadEngine {
        val client = HttpClient(MockEngine { request -> requests += request; handler(request) }) { configureTransport() }
        return DownloadEngine(files, client, network, scope, clock = { 1_000_000L }, retryDelays = listOf(10, 10, 10), saveDelayMillis = 10)
    }

    private suspend fun finished(engine: DownloadEngine, id: String): DownloadItem =
        withTimeout(WAIT_TIMEOUT) { engine.items.first { list -> list.any { it.id == id && it.state in setOf(DownloadState.Completed, DownloadState.Failed) } } }
            .first { it.id == id }

    private fun assertRefused(engine: DownloadEngine, files: MemoryDownloadFiles, record: DownloadRecord, item: DownloadItem) {
        assertEquals(DownloadState.Failed, item.state, "a damaged transfer is never marked complete")
        assertEquals("The source stopped working.", item.failure)
        assertEquals(0L, files.size(record.fileName), "the damaged bytes are removed")
        assertNull(engine.record(record.id)?.bytesTotal)
    }

    private fun headers(vararg pairs: Pair<String, String>): Headers {
        val builder = HeadersBuilder()
        pairs.forEach { (name, value) -> builder.append(name, value) }
        return builder.build()
    }

    @Test fun aWrongRangeIsNotAppended() = runBlocking<Unit> {
        val files = MemoryDownloadFiles()
        val record = seed(files, prefix, total = payload.size.toLong())
        val engine = engine(files) { request ->
            val range = request.headers[HttpHeaders.Range]
            if (range != null) {
                respond(ByteReadChannel(payload.copyOfRange(50_000, payload.size)), HttpStatusCode.PartialContent,
                    headers(HttpHeaders.ContentRange to "bytes 50000-${payload.size - 1}/${payload.size}"))
            } else respond(ByteReadChannel(payload), HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "${payload.size}"))
        }
        val item = finished(engine, record.id)
        assertEquals("bytes=100000-", requests.single().headers[HttpHeaders.Range])
        assertRefused(engine, files, record, item)
    }

    @Test fun aChangedTotalStopsTheResume() = runBlocking<Unit> {
        val files = MemoryDownloadFiles()
        val record = seed(files, prefix, total = payload.size.toLong(), etag = "v1")
        val bigger = other.copyOf(400_000)
        val engine = engine(files) { request ->
            val start = request.headers[HttpHeaders.Range]!!.removePrefix("bytes=").substringBefore('-').toInt()
            respond(ByteReadChannel(bigger.copyOfRange(start, bigger.size)), HttpStatusCode.PartialContent,
                headers(HttpHeaders.ContentRange to "bytes $start-${bigger.size - 1}/${bigger.size}", HttpHeaders.ETag to "v1"))
        }
        val item = finished(engine, record.id)
        assertRefused(engine, files, record, item)
    }

    @Test fun aChangedETagOrLastModifiedStopsTheResume() = runBlocking<Unit> {
        val modified = "Mon, 01 Jan 2030 00:00:00 GMT"
        for (case in listOf("etag", "last-modified")) {
            val files = MemoryDownloadFiles()
            val record = if (case == "etag") seed(files, prefix, total = payload.size.toLong(), etag = "v1")
                else seed(files, prefix, total = payload.size.toLong(), lastModified = "Sun, 31 Dec 2029 00:00:00 GMT")
            val engine = engine(files) { request ->
                val start = request.headers[HttpHeaders.Range]!!.removePrefix("bytes=").substringBefore('-').toInt()
                val answerHeaders = if (case == "etag") headers(HttpHeaders.ContentRange to "bytes $start-${other.size - 1}/${other.size}", HttpHeaders.ETag to "v2")
                    else headers(HttpHeaders.ContentRange to "bytes $start-${other.size - 1}/${other.size}", HttpHeaders.LastModified to modified)
                respond(ByteReadChannel(other.copyOfRange(start, other.size)), HttpStatusCode.PartialContent, answerHeaders)
            }
            val item = finished(engine, record.id)
            assertRefused(engine, files, record, item)
        }
    }

    @Test fun anEarlyEndWithoutAnySizeIsNotCompleted() = runBlocking<Unit> {
        val files = MemoryDownloadFiles()
        val record = seed(files, ByteArray(0), total = null)
        val engine = engine(files) {
            respond(ByteReadChannel(payload.copyOfRange(0, 250_000)), HttpStatusCode.OK)
        }
        val item = finished(engine, record.id)
        assertRefused(engine, files, record, item)
    }

    @Test fun anEarlyEndOfAContainerStopsAtItsDeclaredSize() = runBlocking<Unit> {
        val declared = 300_000
        val matroska = org.viptv.app.downloads.MatroskaFile.let { file ->
            val content = ByteArray(declared - file.EBML.size - 9)
            file.EBML + file.hex("18538067") + byteArrayOf(0x08) + file.number(content.size, 4) + content
        }
        fun box(type: String, content: ByteArray) = org.viptv.app.downloads.MatroskaFile.number(content.size + 8, 4) +
            type.encodeToByteArray() + content
        val head = box("ftyp", "isom0000".encodeToByteArray())
        val moov = box("moov", ByteArray(100))
        val mp4 = head + moov + box("mdat", ByteArray(declared - head.size - moov.size - 8))
        assertEquals(declared, matroska.size)
        assertEquals(declared, mp4.size)
        for (file in listOf(matroska, mp4)) {
            val files = MemoryDownloadFiles()
            val record = seed(files, ByteArray(0), total = null)
            val engine = engine(files) { respond(ByteReadChannel(file.copyOf(250_000)), HttpStatusCode.OK) }
            val item = finished(engine, record.id)
            assertRefused(engine, files, record, item)
        }
    }

    @Test fun aServerWithoutRangeSupportReturningTheRestIsNotCompleted() = runBlocking<Unit> {
        val files = MemoryDownloadFiles()
        val record = seed(files, prefix, total = payload.size.toLong(), etag = "v1")
        val engine = engine(files) { request ->
            assertEquals("bytes=100000-", request.headers[HttpHeaders.Range])
            respond(ByteReadChannel(payload.copyOfRange(100_000, payload.size)), HttpStatusCode.OK,
                headers(HttpHeaders.ContentLength to "${payload.size - 100_000}", HttpHeaders.ETag to "v1"))
        }
        val item = finished(engine, record.id)
        assertRefused(engine, files, record, item)
    }

    @Test fun aServerWithoutRangeSupportRestartsFromTheStart() = runBlocking<Unit> {
        val files = MemoryDownloadFiles()
        val record = seed(files, prefix, total = payload.size.toLong(), etag = "v1")
        val engine = engine(files) { request ->
            if (request.headers[HttpHeaders.Range] != null)
                respond(ByteReadChannel(payload), HttpStatusCode.OK, headers(HttpHeaders.ContentLength to "${payload.size}", HttpHeaders.ETag to "v1"))
            else respond(ByteReadChannel(payload), HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "${payload.size}"))
        }
        val item = finished(engine, record.id)
        assertEquals(DownloadState.Completed, item.state)
        assertEquals("bytes=100000-", requests.single().headers[HttpHeaders.Range])
        assertEquals(payload.toList(), files.stored[record.fileName]?.toList())
    }

    @Test fun completedDownloadsStayAsTheyAre() = runBlocking<Unit> {
        val files = MemoryDownloadFiles()
        val record = seed(files, payload, state = DownloadState.Completed)
        val engine = engine(files) { error("a completed download asks nothing") }
        engine.wakeUp()
        engine.sweep()
        val item = engine.items.value.single { it.id == record.id }
        assertEquals(DownloadState.Completed, item.state)
        assertNull(item.failure)
        assertEquals(payload.toList(), files.stored[record.fileName]?.toList())
        assertTrue(requests.isEmpty())
        assertNotNull(engine.localFile(record.id))
    }
}
