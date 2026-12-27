package com.controlMyPhone.network

import org.junit.Assert.*
import org.junit.Test

class ControlHeartbeatPolicyTest {
    @Test fun silentConnectionHasABoundedDeadline() {
        val policy = ControlHeartbeatPolicy().apply { reset(1000); pingQueued(1000) }
        assertNull(policy.failure(15999))
        assertEquals(ControlHeartbeatPolicy.Failure.PONG_TIMEOUT, policy.failure(16000))
    }

    @Test fun largeMessageIsProtectedEvenWhenSocketQueueAlreadyDrained() {
        val policy = ControlHeartbeatPolicy().apply { reset(0); largeMessageQueued(1000); pingQueued(1000) }
        assertNull(policy.failure(30000))
        assertNull(policy.failure(60999))
        assertEquals(ControlHeartbeatPolicy.Failure.TRANSFER_TIMEOUT, policy.failure(61000))
    }

    @Test fun olderPongDoesNotAcknowledgeNewerImage() {
        val policy = ControlHeartbeatPolicy().apply {
            reset(0); pingQueued(1000); largeMessageQueued(1000); pingQueued(1000); pongReceived(2000)
        }
        assertNull(policy.failure(30000)) // still protected; old pong wasn't an image receipt
        policy.pongReceived(31000)
        policy.pingQueued(35000)
        assertNull(policy.failure(49999))
        assertEquals(ControlHeartbeatPolicy.Failure.PONG_TIMEOUT, policy.failure(50000))
    }

    @Test fun multipleMessagesBeforeOnePingAreAcknowledgedTogether() {
        val policy = ControlHeartbeatPolicy().apply {
            reset(0); largeMessageQueued(1000); largeMessageQueued(2000); pingQueued(2000); pongReceived(5000)
        }
        policy.pingQueued(5000)
        assertEquals(ControlHeartbeatPolicy.Failure.PONG_TIMEOUT, policy.failure(20000))
    }

    @Test fun newMessagesCannotExtendAnOlderStalledTransferForever() {
        val policy = ControlHeartbeatPolicy().apply {
            reset(0); largeMessageQueued(1000); pingQueued(1000); largeMessageQueued(59000)
        }
        assertEquals(ControlHeartbeatPolicy.Failure.TRANSFER_TIMEOUT, policy.failure(61000))
    }

    @Test fun acknowledgedFirstImageDoesNotClearSecondImageBehindItsPing() {
        val policy = ControlHeartbeatPolicy().apply {
            reset(0); largeMessageQueued(1000); pingQueued(1000); largeMessageQueued(2000); pingQueued(2000); pongReceived(5000)
        }
        assertNull(policy.failure(30000))
        assertEquals(ControlHeartbeatPolicy.Failure.TRANSFER_TIMEOUT, policy.failure(62000))
        policy.pongReceived(63000)
        assertNull(policy.failure(64000))
    }

    @Test fun reconnectDropsOldReceiptsAndTransfers() {
        val policy = ControlHeartbeatPolicy().apply {
            reset(0); largeMessageQueued(1000); pingQueued(1000); reset(100000); pongReceived(110000)
        }
        policy.pingQueued(111000)
        assertNull(policy.failure(125999))
        assertEquals(ControlHeartbeatPolicy.Failure.PONG_TIMEOUT, policy.failure(126000))
    }

    @Test fun noProbeMeansThereIsNoPongDeadlineYet() {
        val policy = ControlHeartbeatPolicy().apply { reset(0); pongReceived(14000) }
        assertNull(policy.failure(15000))
        policy.pingQueued(15000)
        assertEquals(ControlHeartbeatPolicy.Failure.PONG_TIMEOUT, policy.failure(30000))
    }
}
