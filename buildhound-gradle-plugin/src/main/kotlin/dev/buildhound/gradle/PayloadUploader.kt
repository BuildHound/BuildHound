package dev.buildhound.gradle

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.zip.GZIPOutputStream
import org.gradle.api.logging.Logging

/**
 * Synchronous gzip upload with a spool fallback (spec §5): one attempt per payload,
 * failures land in `build/buildhound/spool/` and are retried (oldest first) by the
 * next build's finalizer. The server dedupes on buildId, so retries are idempotent.
 * Never throws out of [uploadOrSpool]/[drainSpool]; token never appears in logs.
 */
internal class PayloadUploader(
    private val baseUrl: String,
    private val token: String?,
    private val spoolDir: File,
    private val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
) : AutoCloseable {

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(timeout)
        // A redirect must never re-send the token to another origin.
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    init {
        // Loopback http is normal for compose/dev; anything else cleartexts the token.
        val host = runCatching { URI.create(baseUrl).host }.getOrNull()
        if (baseUrl.startsWith("http://", ignoreCase = true) &&
            host !in setOf("localhost", "127.0.0.1", "::1", "[::1]")
        ) {
            logger.warn("[buildhound] server url uses plaintext http — the ingest token and telemetry are unencrypted")
        }
    }

    private sealed interface Outcome {
        data object Sent : Outcome
        data class Rejected(val status: Int) : Outcome
        data object Unreachable : Outcome
    }

    override fun close() {
        runCatching { client.close() }
    }

    /**
     * Uploads the current build's payload. Transient failures (transport, 5xx, 408/429)
     * spool for the next build; permanent rejections (other 4xx: bad token, bad payload)
     * are dropped with a warning — retrying them can never succeed.
     */
    /** Spool without attempting a send (uploadInBackground, plan 027) — the next build's drain sends it. */
    fun spoolDirectly(buildId: String, payloadJson: String) {
        spool(buildId, gzip(payloadJson.encodeToByteArray()))
    }

    /** What became of a payload. Only [LOST] leaves no copy that a later build retries or should drop. */
    enum class Result { SENT, SPOOLED, REJECTED, LOST }

    fun uploadOrSpool(buildId: String, payloadJson: String): Result {
        val body = gzip(payloadJson.encodeToByteArray())
        return when (val outcome = post(body)) {
            Outcome.Sent -> {
                logger.lifecycle("[buildhound] payload uploaded ({} bytes gzip)", body.size)
                Result.SENT
            }
            Outcome.Unreachable -> if (spool(buildId, body)) Result.SPOOLED else Result.LOST
            is Outcome.Rejected -> {
                logger.warn(
                    "[buildhound] server rejected the payload (HTTP {}) — dropped, check token/config",
                    outcome.status,
                )
                Result.REJECTED
            }
        }
    }

    /**
     * Retries previously spooled payloads, oldest first, bounded per build. A rejected
     * (4xx) file is deleted and must not block younger files — only an unreachable
     * server stops the drain.
     */
    fun drainSpool(maxFiles: Int = 10) {
        val spooled = runCatching {
            spoolDir.listFiles { file -> file.name.endsWith(".json.gz") }?.sortedBy { it.lastModified() }
        }.getOrNull().orEmpty()
        if (spooled.isEmpty()) return
        var sent = 0
        for (file in spooled.take(maxFiles)) {
            if (file.length() > MAX_SPOOL_FILE_BYTES) {
                runCatching { file.delete() } // never load an absurd file into daemon heap
                continue
            }
            val body = runCatching { file.readBytes() }.getOrNull() ?: continue
            when (val outcome = post(body)) {
                Outcome.Sent -> {
                    runCatching { file.delete() }
                    sent++
                }
                is Outcome.Rejected -> {
                    runCatching { file.delete() }
                    logger.warn(
                        "[buildhound] server rejected spooled payload {} (HTTP {}) — dropped",
                        file.name,
                        outcome.status,
                    )
                }
                Outcome.Unreachable -> return // keep the rest for next time
            }
        }
        if (sent > 0) logger.lifecycle("[buildhound] drained {} spooled payload(s)", sent)
    }

    private fun post(gzipBody: ByteArray): Outcome = runCatching {
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/v1/builds"))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Content-Encoding", "gzip")
            .apply { token?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
            .POST(HttpRequest.BodyPublishers.ofByteArray(gzipBody))
            .build()
        when (val code = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()) {
            in HTTP_SUCCESS_MIN..HTTP_SUCCESS_MAX -> Outcome.Sent
            HTTP_REQUEST_TIMEOUT, HTTP_TOO_MANY_REQUESTS -> Outcome.Unreachable
            in HTTP_CLIENT_ERROR_MIN..HTTP_CLIENT_ERROR_MAX -> Outcome.Rejected(code)
            else -> {
                logger.info("[buildhound] upload attempt got {}", code)
                Outcome.Unreachable
            }
        }
    }.onFailure {
        // Class name only: connection failures can embed hosts/paths, never a token though.
        logger.info("[buildhound] upload attempt failed: {}", it::class.java.simpleName)
    }.getOrDefault(Outcome.Unreachable)

    /** False when the payload could not be written. */
    private fun spool(buildId: String, gzipBody: ByteArray): Boolean =
        runCatching {
            spoolDir.mkdirs()
            File(spoolDir, "$buildId.json.gz").writeBytes(gzipBody)
            trimSpool()
            logger.warn(
                "[buildhound] upload failed; payload spooled to {} (retried on the next build)",
                spoolDir.toRelativeStringOrSelf(),
            )
        }.onFailure {
            logger.warn("[buildhound] upload failed and spooling failed: {}", it::class.java.simpleName)
        }.isSuccess

    /** The spool must never grow unbounded on a long-dead server. */
    private fun trimSpool(maxFiles: Int = 20) {
        val files = spoolDir.listFiles { file -> file.name.endsWith(".json.gz") } ?: return
        files.sortedBy { it.lastModified() }
            .dropLast(maxFiles)
            .forEach { runCatching { it.delete() } }
    }

    private fun File.toRelativeStringOrSelf(): String =
        runCatching { relativeToOrSelf(File(".").absoluteFile.parentFile) }.getOrNull()?.path ?: path

    internal companion object {
        val logger = Logging.getLogger(PayloadUploader::class.java)
        const val MAX_SPOOL_FILE_BYTES: Long = 8L * 1024 * 1024

        fun gzip(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(bytes) }
            return out.toByteArray()
        }
    }
}

private const val DEFAULT_TIMEOUT_SECONDS = 15L
private const val HTTP_SUCCESS_MIN = 200
private const val HTTP_SUCCESS_MAX = 299
private const val HTTP_REQUEST_TIMEOUT = 408
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_CLIENT_ERROR_MIN = 400
private const val HTTP_CLIENT_ERROR_MAX = 499
