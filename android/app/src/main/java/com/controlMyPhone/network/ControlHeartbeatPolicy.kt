package com.controlMyPhone.network

/** Application ping/pong order provides an end-to-end receipt after large WS messages.
 * OkHttp.queueSize()==0 only means bytes reached the socket, not that the peer received them.
 * All send/record operations must be ordered by the caller's connection lock.
 */
internal class ControlHeartbeatPolicy(
    val replyTimeoutMs: Long = 15_000,
    val transferTimeoutMs: Long = 60_000
) {
    enum class Failure { PONG_TIMEOUT, TRANSFER_TIMEOUT }
    private data class Ping(val sequence: Long, val queuedAt: Long)
    private data class Transfer(val afterPing: Long, val queuedAt: Long)
    private val pings = ArrayDeque<Ping>()
    private val transfers = ArrayDeque<Transfer>()
    private var sequence = 0L
    private var lastPongAt = 0L

    fun reset(now: Long) {
        sequence = 0
        lastPongAt = now
        pings.clear()
        transfers.clear()
    }

    fun pingQueued(now: Long) { pings.addLast(Ping(++sequence, now)) }

    fun largeMessageQueued(now: Long) {
        // The next ping will be physically queued AFTER this message. Its pong acknowledges
        // the peer consumed this data; an earlier ping's delayed pong cannot clear the barrier.
        transfers.addLast(Transfer(sequence + 1, now))
    }

    fun pongReceived(now: Long) {
        val acknowledged = pings.removeFirstOrNull() ?: return
        lastPongAt = now
        while (transfers.firstOrNull()?.afterPing?.let { it <= acknowledged.sequence } == true) transfers.removeFirst()
    }

    fun failure(now: Long): Failure? {
        val transfer = transfers.firstOrNull()
        return if (transfer != null) {
            if (now - transfer.queuedAt >= transferTimeoutMs) Failure.TRANSFER_TIMEOUT else null
        } else {
            val probe = pings.firstOrNull() ?: return null
            if (now - maxOf(probe.queuedAt, lastPongAt) >= replyTimeoutMs) Failure.PONG_TIMEOUT else null
        }
    }
}
