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

    private fun listPath(listId: String) = "/api/v2/lists/$listId"

    private fun parseSync(text: String): SyncResponse =
        requireNotNull(gson.fromJson(text, SyncResponseDto::class.java)) { "Empty body" }.toModel()

    private fun <T> request(method: String, path: String, body: Any?, parse: (String) -> T): Result<T> {
        var connection: HttpURLConnection? = null

        return try {
            connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Accept", "application/json")
                if (token != null) setRequestProperty("Authorization", "Bearer $token")
            }

            if (body != null) {
                val bytes = gson.toJson(body).toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""

            if (status in 200..299) {
                try {
                    Result.Success(status, parse(text))
                } catch (e: Exception) {
                    Result.InvalidResponse(e)
                }
            } else {
                Result.Failure(status, runCatching { gson.fromJson(text, ErrorDto::class.java) }.getOrNull())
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

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000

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
