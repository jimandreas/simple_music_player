package com.bammellab.musicplayer.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Embedded HTTP server that streams audio files and artwork to Chromecast.
 * Chromecast requires HTTP URLs, so this server bridges MediaStore/SAF content:// URIs
 * to HTTP endpoints accessible on the local Wi-Fi network.
 */
class AudioStreamServer(
    private val context: Context,
    port: Int = 0  // 0 = auto-assign available port
) : NanoHTTPD(port) {

    sealed interface ByteRangeResult {
        data class Valid(val start: Long, val end: Long) : ByteRangeResult {
            val length: Long get() = end - start + 1
        }
        data object Unsatisfiable : ByteRangeResult
        data object Malformed : ByteRangeResult
    }

    companion object {
        private const val TAG = "AudioStreamServer"
        private const val PATH_AUDIO = "/audio/"
        private const val PATH_ARTWORK = "/artwork/"
        // NanoHTTPD defaults to 5s SOCKET_READ_TIMEOUT, which can drop idle keep-alive
        // sockets while Chromecast buffers or pauses. Use 30s instead.
        private const val SOCKET_READ_TIMEOUT_MS = 30_000
        private const val MAX_REGISTERED_FILES = 64

        /**
         * Parse an HTTP `Range` header (RFC 7233) against a known [fileSize].
         * Kept Android-free for plain JVM unit testing.
         */
        fun parseByteRange(rangeHeader: String, fileSize: Long): ByteRangeResult {
            if (fileSize <= 0) return ByteRangeResult.Unsatisfiable
            val trimmed = rangeHeader.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) {
                return ByteRangeResult.Malformed
            }
            val firstSpec = trimmed.substring(6).substringBefore(',').trim()
            val dashIndex = firstSpec.indexOf('-')
            if (dashIndex < 0) return ByteRangeResult.Malformed

            val startPart = firstSpec.substring(0, dashIndex).trim()
            val endPart = firstSpec.substring(dashIndex + 1).trim()

            // Suffix byte range: "bytes=-N" (last N bytes of file)
            if (startPart.isEmpty()) {
                val suffixLength = endPart.toLongOrNull() ?: return ByteRangeResult.Malformed
                if (suffixLength <= 0) return ByteRangeResult.Unsatisfiable
                val start = (fileSize - suffixLength).coerceAtLeast(0L)
                return ByteRangeResult.Valid(start = start, end = fileSize - 1)
            }

            val start = startPart.toLongOrNull() ?: return ByteRangeResult.Malformed
            if (start < 0 || start >= fileSize) return ByteRangeResult.Unsatisfiable

            val end = if (endPart.isEmpty()) {
                fileSize - 1
            } else {
                val parsedEnd = endPart.toLongOrNull() ?: return ByteRangeResult.Malformed
                if (parsedEnd < start) return ByteRangeResult.Unsatisfiable
                parsedEnd.coerceAtMost(fileSize - 1)
            }

            return ByteRangeResult.Valid(start = start, end = end)
        }

        /**
         * Skip [bytesToSkip] bytes from [inputStream]. Unlike a naive `skip()` loop,
         * falls back to reading into a scratch buffer when `skip()` returns 0 so streams
         * that decline to skip still advance to the exact offset (or genuine EOF).
         */
        fun skipFully(inputStream: InputStream, bytesToSkip: Long): Long {
            var remaining = bytesToSkip
            var totalSkipped = 0L
            var scratch: ByteArray? = null
            while (remaining > 0) {
                val skipped = inputStream.skip(remaining)
                if (skipped > 0) {
                    remaining -= skipped
                    totalSkipped += skipped
                } else {
                    val buf = scratch ?: ByteArray(8192).also { scratch = it }
                    val read = inputStream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (read < 0) break // True EOF
                    remaining -= read
                    totalSkipped += read
                }
            }
            return totalSkipped
        }
    }

    // Session token to prevent unauthorized access on the local network
    private val sessionToken = UUID.randomUUID().toString()

    // Thread-safe map of registered file IDs -> content:// URIs, bounded by insertion order
    private val registeredFiles = ConcurrentHashMap<String, Uri>()
    private val registrationOrder = ArrayDeque<String>()

    /**
     * Start the server if it isn't already running. Safe to call repeatedly.
     * Closes the gap between a Cast session starting and the ViewModel's
     * asynchronous cast-state observer starting the server: registering a file
     * before the server is up would bake an invalid port into the stream URL.
     */
    @Synchronized
    fun ensureStarted(): Boolean {
        if (!isAlive) {
            try {
                start(SOCKET_READ_TIMEOUT_MS, false)
                Log.i(TAG, "Server started on ${getServerUrl()} (timeout=${SOCKET_READ_TIMEOUT_MS}ms)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start stream server", e)
                return false
            }
        }
        return isAlive
    }

    @Synchronized
    override fun stop() {
        if (isAlive) {
            Log.i(TAG, "Stopping server (port=$listeningPort)")
        }
        super.stop()
    }

    /**
     * Register an audio file for streaming and get its HTTP URL.
     */
    fun registerFile(uri: Uri): String {
        val fileId = registerUri(uri)
        val serverUrl = getServerUrl()
        val url = "$serverUrl$PATH_AUDIO$sessionToken/$fileId"
        Log.d(TAG, "Registered audio id=$fileId -> $uri (registered=${registeredFiles.size})")
        return url
    }

    /**
     * Register album art for streaming and get its HTTP URL.
     */
    fun registerArtwork(uri: Uri): String {
        val fileId = registerUri(uri)
        val serverUrl = getServerUrl()
        return "$serverUrl$PATH_ARTWORK$sessionToken/$fileId"
    }

    private fun registerUri(uri: Uri): String {
        val fileId = UUID.randomUUID().toString()
        registeredFiles[fileId] = uri
        synchronized(registrationOrder) {
            registrationOrder.addLast(fileId)
            while (registrationOrder.size > MAX_REGISTERED_FILES) {
                val evicted = registrationOrder.removeFirst()
                registeredFiles.remove(evicted)
            }
        }
        return fileId
    }

    /**
     * Clear all registered files.
     */
    fun clearRegisteredFiles() {
        registeredFiles.clear()
        synchronized(registrationOrder) {
            registrationOrder.clear()
        }
        Log.d(TAG, "Cleared registered files")
    }

    /**
     * Get the server's base URL (e.g., http://192.168.1.100:8080)
     */
    fun getServerUrl(): String {
        val ip = getLocalIpAddress()
        return "http://$ip:$listeningPort"
    }

    override fun serve(session: IHTTPSession): Response {
        val method = session.method
        val uri = session.uri
        val rangeHeader = session.headers["range"]
        Log.d(TAG, "HTTP $method $uri range=${rangeHeader ?: "none"} remote=${session.remoteIpAddress}")

        // Handle CORS preflight requests from Cast receiver
        if (method == Method.OPTIONS) {
            return newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, "").apply {
                addCorsHeaders(this)
                addHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
                addHeader("Access-Control-Allow-Headers", "Range, Content-Type")
            }
        }

        // Parse path: /audio/{token}/{fileId} or /artwork/{token}/{fileId}
        val parts = uri.split("/").filter { it.isNotEmpty() }
        if (parts.size < 3) {
            Log.w(TAG, "HTTP 404 malformed path: $uri")
            return withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found"))
        }

        val pathType = parts[0]  // "audio" or "artwork"
        val token = parts[1]
        val fileId = parts[2]

        // Validate session token
        if (token != sessionToken) {
            Log.w(TAG, "HTTP 403 invalid session token from ${session.remoteIpAddress}")
            return withCors(newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden"))
        }

        // Get registered file
        val fileUri = registeredFiles[fileId]
        if (fileUri == null) {
            Log.w(TAG, "HTTP 404 unregistered fileId=$fileId type=$pathType")
            return withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found"))
        }

        return try {
            serveFile(session, fileUri, pathType == "artwork")
        } catch (e: Exception) {
            Log.e(TAG, "HTTP 500 error serving $pathType id=$fileId uri=$fileUri", e)
            withCors(newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error: ${e.message}"))
        }
    }

    private fun serveFile(session: IHTTPSession, uri: Uri, isArtwork: Boolean): Response {
        val contentResolver = context.contentResolver

        // Get file size (may be -1 / AssetFileDescriptor.UNKNOWN_LENGTH for virtual streams)
        val fileSize = try {
            contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (e: Exception) {
            if (isArtwork) {
                Log.d(TAG, "Artwork unavailable for $uri: ${e.message}")
                return withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Artwork not found"))
            }
            Log.w(TAG, "openFileDescriptor failed for $uri, falling back to stream", e)
            -1L
        }

        // Determine MIME type
        val mimeType = if (isArtwork) {
            contentResolver.getType(uri) ?: "image/jpeg"
        } else {
            contentResolver.getType(uri) ?: "audio/mpeg"
        }

        // Handle HEAD without opening a stream body
        if (session.method == Method.HEAD) {
            Log.d(TAG, "HTTP 200 HEAD size=$fileSize mime=$mimeType")
            return newFixedLengthResponse(Response.Status.OK, mimeType, "").apply {
                if (fileSize > 0) {
                    addHeader("Content-Length", fileSize.toString())
                    addHeader("Accept-Ranges", "bytes")
                }
                addCorsHeaders(this)
            }
        }

        // Check for range request (used by Chromecast for metadata probes & seeking)
        val rangeHeader = session.headers["range"]
        if (rangeHeader != null && fileSize > 0) {
            when (val parsed = parseByteRange(rangeHeader, fileSize)) {
                is ByteRangeResult.Valid -> {
                    return servePartialContent(uri, parsed, fileSize, mimeType)
                }
                ByteRangeResult.Unsatisfiable -> {
                    Log.w(TAG, "HTTP 416 Range Not Satisfiable: header=$rangeHeader fileSize=$fileSize")
                    return newFixedLengthResponse(
                        Response.Status.RANGE_NOT_SATISFIABLE,
                        MIME_PLAINTEXT,
                        "Range Not Satisfiable"
                    ).apply {
                        addHeader("Content-Range", "bytes */$fileSize")
                        addHeader("Accept-Ranges", "bytes")
                        addCorsHeaders(this)
                    }
                }
                ByteRangeResult.Malformed -> {
                    Log.w(TAG, "Malformed Range header '$rangeHeader', serving full 200 OK")
                }
            }
        }

        // Full file response
        val inputStream = contentResolver.openInputStream(uri)
            ?: return withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Cannot open file"))

        val response = if (fileSize > 0) {
            Log.d(TAG, "HTTP 200 OK size=$fileSize mime=$mimeType")
            newFixedLengthResponse(Response.Status.OK, mimeType, inputStream, fileSize).apply {
                addHeader("Accept-Ranges", "bytes")
            }
        } else {
            Log.d(TAG, "HTTP 200 OK chunked mime=$mimeType")
            newChunkedResponse(Response.Status.OK, mimeType, inputStream)
        }
        return withCors(response)
    }

    private fun servePartialContent(
        uri: Uri,
        range: ByteRangeResult.Valid,
        fileSize: Long,
        mimeType: String
    ): Response {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: return withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Cannot open file"))

        try {
            val skipped = skipFully(inputStream, range.start)
            if (skipped < range.start) {
                inputStream.close()
                Log.w(TAG, "HTTP 416 skip reached EOF early: skipped=$skipped requestedStart=${range.start}")
                return newFixedLengthResponse(
                    Response.Status.RANGE_NOT_SATISFIABLE,
                    MIME_PLAINTEXT,
                    "Range Not Satisfiable"
                ).apply {
                    addHeader("Content-Range", "bytes */$fileSize")
                    addHeader("Accept-Ranges", "bytes")
                    addCorsHeaders(this)
                }
            }

            val contentLength = range.length
            Log.d(TAG, "HTTP 206 Partial Content bytes ${range.start}-${range.end}/$fileSize (len=$contentLength)")

            val response = newFixedLengthResponse(
                Response.Status.PARTIAL_CONTENT,
                mimeType,
                LimitedInputStream(inputStream, contentLength),
                contentLength
            )
            response.addHeader("Content-Range", "bytes ${range.start}-${range.end}/$fileSize")
            response.addHeader("Accept-Ranges", "bytes")
            addCorsHeaders(response)
            return response
        } catch (e: Exception) {
            try {
                inputStream.close()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    private fun withCors(response: Response): Response {
        addCorsHeaders(response)
        return response
    }

    private fun addCorsHeaders(response: Response) {
        response.addHeader("Access-Control-Allow-Origin", "*")
    }

    /**
     * Resolve the phone's LAN IPv4 address reachable by the Chromecast.
     * Prefers Wi-Fi networks (excluding VPNs) over activeNetwork/cellular/other interfaces.
     */
    private fun getLocalIpAddress(): String {
        try {
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (connectivityManager != null) {
                // 1. Prefer an explicit Wi-Fi network without VPN transport
                @Suppress("DEPRECATION")
                for (network in connectivityManager.allNetworks) {
                    val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    ) {
                        val wifiIp = firstLanIpv4(connectivityManager, network)
                        if (wifiIp != null) {
                            return wifiIp
                        }
                    }
                }

                // 2. Fallback to activeNetwork (as long as it isn't a VPN)
                connectivityManager.activeNetwork?.let { network ->
                    val caps = connectivityManager.getNetworkCapabilities(network)
                    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        val activeIp = firstLanIpv4(connectivityManager, network)
                        if (activeIp != null) {
                            Log.d(TAG, "Using activeNetwork IPv4: $activeIp")
                            return activeIp
                        }
                    }
                }
            }

            // 3. Fallback to up, non-loopback, non-virtual NetworkInterfaces (prefer wlan*)
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual }.getOrDefault(false) }
                .sortedByDescending { it.name.startsWith("wlan", ignoreCase = true) }

            for (networkInterface in interfaces) {
                for (address in networkInterface.inetAddresses?.toList().orEmpty()) {
                    if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                        val hostAddress = address.hostAddress
                        if (hostAddress != null) {
                            Log.d(TAG, "Using fallback interface ${networkInterface.name} IPv4: $hostAddress")
                            return hostAddress
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting local IP address", e)
        }
        Log.e(TAG, "Could not find LAN IPv4 address; falling back to 127.0.0.1 (Cast will fail)")
        return "127.0.0.1"
    }

    private fun firstLanIpv4(cm: ConnectivityManager, network: android.net.Network): String? {
        return cm.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }

    /**
     * InputStream wrapper that limits bytes read.
     * Used for range requests to return only the requested portion.
     */
    private class LimitedInputStream(
        private val wrapped: InputStream,
        private var remaining: Long
    ) : InputStream() {

        override fun read(): Int {
            if (remaining <= 0) return -1
            val result = wrapped.read()
            if (result >= 0) remaining--
            return result
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val result = wrapped.read(b, off, toRead)
            if (result > 0) remaining -= result
            return result
        }

        override fun close() {
            wrapped.close()
        }
    }
}
