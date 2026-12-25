package com.pocket_plan.j7_003.data.shoppinglist.sync

import com.google.gson.Gson
import java.io.IOException
import java.net.HttpRetryException
import java.net.HttpURLConnection
import java.net.URL

/**
 * A minimal client for PocketSync's API v2. Every call blocks and must run off the main thread.
 *
 * @param baseUrl The server's address without trailing slash, for example `https://sync.example.com`.
 * @param token The access token if the server was started with `API_TOKEN`.
 */
class PocketSyncApi(private val baseUrl: String, private val token: String?) {

    sealed class Result<out T> {
        data class Success<T>(val status: Int, val body: T) : Result<T>()

        /** The server answered with an error status. [error] is `null` if it sent no error body. */
        data class Failure(val status: Int, val error: ErrorDto?) : Result<Nothing>()

        /** The server could not be reached, or the connection broke. */
        data class NetworkError(val cause: IOException) : Result<Nothing>()

        /** The server answered with a success status, but the body is not what the protocol defines. */
        data class InvalidResponse(val cause: Exception) : Result<Nothing>()
    }

    fun shareList(listId: String, body: NewShoppingListDto): Result<SyncResponse> =
        request("PUT", listPath(listId), body) { parseSync(it) }

    fun syncList(listId: String, body: SyncRequestDto): Result<SyncResponse> =
        request("POST", listPath(listId) + "/sync", body) { parseSync(it) }

    fun deleteList(listId: String): Result<Unit> =
        request("DELETE", listPath(listId), null) { }

    /** Gets the share code of a list. While it is valid, asking again makes it last for the full time again. */
    fun getShareCode(listId: String): Result<ShareCode> =
        request("POST", listPath(listId) + "/share-code", null) {
            requireNotNull(gson.fromJson(it, ShareCodeDto::class.java)) { "Empty body" }.toModel()
        }

    /** Finds the id of the list a share code stands for. */
    fun findListId(shareCode: String): Result<String> =
        request("GET", "/api/v2/share-codes/$shareCode", null) {
            requireNotNull(gson.fromJson(it, SharedListDto::class.java)) { "Empty body" }.toModel()
        }

    /** A link to join a list. It opens the server's web UI and is accepted by [JoinTarget.parse]. */
    fun joinLink(listId: String) = "$baseUrl/#/join/$listId"

    /** The events about a list. Nothing is sent before they are read. */
    fun listEvents(listId: String) = ListEventStream {
        open("GET", listPath(listId) + "/events", EVENTS_READ_TIMEOUT_MS).apply {
            // errors are JSON; the server answers 406 instead of 404 to a client that does not accept it
            setRequestProperty("Accept", "text/event-stream, application/json")
            // a compressed stream may hold events back until there is enough to compress
            setRequestProperty("Accept-Encoding", "identity")
        }
    }

    private fun listPath(listId: String) = "/api/v2/lists/$listId"

    private fun parseSync(text: String): SyncResponse =
        requireNotNull(gson.fromJson(text, SyncResponseDto::class.java)) { "Empty body" }.toModel()

    private fun <T> request(method: String, path: String, body: Any?, parse: (String) -> T): Result<T> {
        var connection: HttpURLConnection? = null

        return try {
            connection = open(method, path, READ_TIMEOUT_MS)
            connection.setRequestProperty("Accept", "application/json")

            if (body != null) {
                val bytes = gson.toJson(body).toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }

            val status = connection.responseCode

            if (status in 200..299) {
                val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                try {
                    Result.Success(status, parse(text))
                } catch (e: Exception) {
                    Result.InvalidResponse(e)
                }
            } else {
                Result.Failure(status, connection.readError())
            }
        } catch (e: HttpRetryException) {
            // some HttpURLConnection implementations throw this for a 401 to a streamed request
            Result.Failure(e.responseCode(), null)
        } catch (e: IOException) {
            Result.NetworkError(e)
        } catch (e: Exception) {
            // e.g. a malformed URL that passed the check when it was entered, or a missing permission
            Result.NetworkError(IOException(e))
        } finally {
            connection?.disconnect()
        }
    }

    /** Prepares a request. It is sent once its body or its answer is accessed. */
    private fun open(method: String, path: String, readTimeoutMs: Int): HttpURLConnection =
        (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            useCaches = false
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000

        /** The server sends a heartbeat every 25 seconds. After a longer silence the connection is dead. */
        private const val EVENTS_READ_TIMEOUT_MS = 60_000

        private val gson = Gson()

        /**
         * Turns what the user entered as server address into a base URL, or returns `null` if it is not
         * one. An address without scheme is taken to mean HTTPS.
         */
        fun normalizeBaseUrl(input: String): String? {
            var url = input.trim().trimEnd('/')
            if (url.isEmpty()) return null
            if (!url.contains("://")) url = "https://$url"

            return runCatching {
                val parsed = URL(url)
                require(parsed.protocol == "http" || parsed.protocol == "https")
                require(!parsed.host.isNullOrBlank())
                url
            }.getOrNull()
        }
    }
}

/** The body of a failed request, or `null` if there is none that can be read. */
internal fun HttpURLConnection.readError(): ErrorDto? = runCatching {
    val text = errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
    Gson().fromJson(text, ErrorDto::class.java)
}.getOrNull()
