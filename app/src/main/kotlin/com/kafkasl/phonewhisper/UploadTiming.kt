package com.kafkasl.phonewhisper

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Response
import okhttp3.Protocol
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * Times each step of one upload, so a slow transcription shows where the time went
 * (Isaac, 2026-11-19, after some recordings took 26 s to reach the server while the server
 * answered in 0.5 s). Sent as the "upload_timing" usage event: only durations, sizes and
 * whether the connection was reused. Never the audio, the words or the key.
 */
class UploadTiming(private val via: String, private val model: String, private val format: String,
                   /** Sent while recording (TranscriberClient.Upload): send_ms then spans the recording. */
                   private val streamed: Boolean = false) : EventListener() {
    private fun now() = System.nanoTime()
    private val start = now()
    private var dnsStart = 0L; private var dnsMs = -1L
    private var connectStart = 0L; private var connectMs = -1L
    private var connects = 0; private var connectFailures = 0
    private var tlsStart = 0L; private var tlsMs = -1L; private var beforeTlsMs = -1L
    private var worker = emptyMap<String, Any>()
    private var firstByteWall = 0L
    @Volatile var stoppedNs: Long? = null
    private var sendStart = 0L; private var sendEnd = 0L
    private var bytes = 0L
    private var firstByte = 0L
    private var reused = true
    @Volatile internal var waitingOnReusedHttp2 = false
        private set
    private var sends = 0
    private fun ms(from: Long, to: Long = now()) = if (from == 0L) -1L else (to - from) / 1_000_000

    override fun dnsStart(call: Call, domainName: String) { dnsStart = now() }
    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) { dnsMs = ms(dnsStart) }
    // With fast fallback, socket attempts can overlap. Keep elapsed time from the first one.
    @Synchronized override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        reused = false; connects++; if (connectStart == 0L) connectStart = now()
    }
    override fun secureConnectStart(call: Call) {
        tlsStart = now()
        beforeTlsMs = ms(connectStart, tlsStart)
        tlsMs = -1L
    }
    override fun secureConnectEnd(call: Call, handshake: Handshake?) { tlsMs = ms(tlsStart) }
    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) { connectMs = ms(connectStart) }
    @Synchronized override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) { connectFailures++ }
    override fun connectionAcquired(call: Call, connection: Connection) {
        waitingOnReusedHttp2 = format == "head" && reused &&
            (connection.protocol() == Protocol.HTTP_2 || connection.protocol() == Protocol.H2_PRIOR_KNOWLEDGE)
        // Avoid holding a short audio write behind an earlier unacknowledged packet.
        if (streamed) try { connection.socket().tcpNoDelay = true } catch (_: IOException) {}
    }
    override fun requestHeadersStart(call: Call) { sends++; if (sendStart == 0L) sendStart = now() }
    override fun requestBodyEnd(call: Call, byteCount: Long) { sendEnd = now(); bytes = byteCount }
    override fun responseHeadersStart(call: Call) { if (firstByte == 0L) { firstByte = now(); firstByteWall = System.currentTimeMillis() } }
    override fun responseHeadersEnd(call: Call, response: Response) {
        waitingOnReusedHttp2 = false
        if (via != "server") return
        fun value(name: String) = response.header("X-$name")?.toLongOrNull() ?: -1L
        val entered = value("Worker-At")
        val elapsed = if (format == "head") 0L else value("Worker-Ms")
        // Subtract the warm-up offset in the report to cancel phone vs Worker clock skew.
        worker = mapOf("protocol" to response.protocol.toString(),
            "raw_ogg" to (response.request.body?.contentType()?.subtype == "ogg"),
            "worker_elapsed_ms" to elapsed, "headers_elapsed_ms" to ms(sendStart, firstByte),
            "worker_account_ms" to value("Account-Ms"), "worker_body_ms" to value("Body-Ms"),
            "worker_prepare_ms" to value("Prepare-Ms"), "worker_reserve_ms" to value("Reserve-Ms"),
            "client_rtt_ms" to value("Client-Rtt-Ms"), "openrouter_attempts" to value("OpenRouter-Attempts"),
            "openrouter_headers_ms" to value("OpenRouter-Headers-Ms"), "openrouter_roundtrip_ms" to value("OpenRouter-Ms"))
        if (entered > 0 && elapsed >= 0 && sends == 1 && firstByteWall > 0)
            worker = worker + ("reply_clock_delta_ms" to firstByteWall - entered - elapsed)
    }

    override fun callEnd(call: Call) = report(null)
    override fun callFailed(call: Call, ioe: IOException) = report(ioe)

    @Synchronized private fun report(error: IOException?) {
        waitingOnReusedHttp2 = false
        Analytics.track(if (format == "head") "warm_timing" else "upload_timing", mapOf(
            "via" to via, "model" to model, "format" to format, "streamed" to streamed,
            "total_ms" to ms(start),
            "dns_ms" to dnsMs,
            "connect_ms" to connectMs,
            "before_tls_ms" to beforeTlsMs, "tls_ms" to tlsMs,
            "stop_to_send_ms" to (stoppedNs?.takeIf { sendEnd >= it }?.let { ms(it, sendEnd) } ?: -1L),
            "response_read_ms" to ms(firstByte),
            "reused_connection" to reused,
            "connect_attempts" to connects, "connect_failures" to connectFailures,
            // More than 1 means OkHttp sent the request again, e.g. after a dead connection.
            "send_attempts" to sends,
            // From the first byte sent to the last byte of the recording sent.
            "send_ms" to if (sendEnd != 0L) ms(sendStart, sendEnd) else -1L,
            // From the recording fully sent to the answer starting to arrive.
            "wait_ms" to if (sendEnd != 0L && firstByte != 0L) ms(sendEnd, firstByte) else -1L,
            // From the start of the call to the first byte sent: connecting, or waiting on a stale connection.
            "before_send_ms" to ms(start, if (sendStart != 0L) sendStart else now()),
            "bytes" to bytes,
            "error" to (error?.javaClass?.simpleName ?: "")) + worker)
    }
}
