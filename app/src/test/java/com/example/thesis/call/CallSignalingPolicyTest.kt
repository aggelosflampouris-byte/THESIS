package com.example.thesis.call

import com.example.thesis.xmtp.CallIceCandidate
import com.example.thesis.xmtp.CallSignalType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSignalingPolicyTest {

    @Test
    fun isOfferExpired_enforces45SecondTtlAndClockBounds() {
        val now = 1_760_000_100_000L
        assertFalse(CallSignalingPolicy.isOfferExpired(offerTimestampMs = now - 10_000L, nowMs = now))
        assertFalse(CallSignalingPolicy.isOfferExpired(offerTimestampMs = now - 45_000L, nowMs = now))
        assertTrue(CallSignalingPolicy.isOfferExpired(offerTimestampMs = now - 45_001L, nowMs = now))
        assertTrue(CallSignalingPolicy.isOfferExpired(offerTimestampMs = 0L, nowMs = now))
        assertTrue(CallSignalingPolicy.isOfferExpired(offerTimestampMs = now + 120_001L, nowMs = now))
    }

    @Test
    fun resolveGlare_deterministicallyBreaksTiesAcrossBothPeers() {
        val lowInbox = "0x1111aaaa"
        val highInbox = "0xFFFFBBBB"

        assertEquals(GlareResolution.KEEP_LOCAL_OFFER, CallSignalingPolicy.resolveGlare(lowInbox, highInbox))
        assertEquals(GlareResolution.YIELD_TO_REMOTE_OFFER, CallSignalingPolicy.resolveGlare(highInbox, lowInbox))
    }

    @Test
    fun shouldAutoReplyBusy_distinguishesActiveVsSameOrIdleCall() {
        assertFalse(CallSignalingPolicy.shouldAutoReplyBusy(activeCallId = null, incomingCallId = "c1"))
        assertFalse(CallSignalingPolicy.shouldAutoReplyBusy(activeCallId = "c1", incomingCallId = "c1"))
        assertTrue(CallSignalingPolicy.shouldAutoReplyBusy(activeCallId = "c1", incomingCallId = "c2"))
    }

    @Test
    fun classifyIceCandidateType_acceptsDirectP2pCandidatesOnly() {
        assertEquals(
            CallTransportType.DIRECT_P2P,
            CallSignalingPolicy.classifyIceCandidateType("candidate:1 1 udp 2122260223 192.168.1.2 5000 typ host")
        )
        assertEquals(
            CallTransportType.DIRECT_P2P,
            CallSignalingPolicy.classifyIceCandidateType("candidate:2 1 udp 1686052607 198.51.100.3 61000 typ srflx raddr 192.168.1.2")
        )
        assertEquals(
            CallTransportType.UNKNOWN,
            CallSignalingPolicy.classifyIceCandidateType("candidate:3 1 tcp 41885439 203.0.113.99 443 typ relay raddr 0.0.0.0")
        )
        assertEquals(
            CallTransportType.UNKNOWN,
            CallSignalingPolicy.classifySelectedCandidatePair("relay", "relay")
        )
        assertEquals(
            CallTransportType.DIRECT_P2P,
            CallSignalingPolicy.classifySelectedCandidatePair("srflx", "prflx")
        )
    }

    @Test
    fun iceServerConfig_remainsDecentralizedWithStatelessStunOnly() {
        val stunEndpoints = IceServerConfig.defaultStunEndpoints
        assertTrue(stunEndpoints.isNotEmpty())
        val allUrls = stunEndpoints.flatMap { it.urls }
        assertTrue(allUrls.isNotEmpty())
        // Verificamos ausencia total de servidores TURN centralizados por defecto.
        assertTrue(allUrls.all { it.startsWith("stun:") })
        assertTrue(stunEndpoints.all { it.username == null && it.credential == null })
    }

    @Test
    fun isVideoOffer_detectsVideoBySdpOrReason() {
        assertTrue(CallSignalingPolicy.isVideoOffer(sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111", reason = "video"))
        assertTrue(CallSignalingPolicy.isVideoOffer(sdp = "v=0\r\nm=audio 9...\r\nm=video 9 UDP/TLS/RTP/SAVPF 96", reason = null))
        assertFalse(CallSignalingPolicy.isVideoOffer(sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111", reason = null))
    }

    @Test
    fun signalPhaseOrder_ordersOfferBeforeAnswerBeforeIceBeforeTerminal() {
        val shuffled = listOf(
            CallSignalType.HANGUP,
            CallSignalType.ICE_BATCH,
            CallSignalType.ANSWER,
            CallSignalType.OFFER,
            CallSignalType.REJECT,
            CallSignalType.BUSY
        )
        val ordered = shuffled.sortedBy(CallSignalingPolicy::signalPhaseOrder)
        assertEquals(
            listOf(
                CallSignalType.OFFER,
                CallSignalType.ANSWER,
                CallSignalType.ICE_BATCH,
                CallSignalType.HANGUP,
                CallSignalType.REJECT,
                CallSignalType.BUSY
            ),
            ordered
        )
    }

    @Test
    fun earlyIceCandidateBuffer_buffersDrainsExpiresAndEvictsCleanly() {
        val buffer = EarlyIceCandidateBuffer(maxCalls = 2, maxCandidatesPerCall = 3, ttlMs = 1_000L)
        val cand1 = CallIceCandidate("0", 0, "candidate:1 1 udp 1 192.168.1.2 5000 typ host")
        val cand2 = CallIceCandidate("0", 0, "candidate:2 1 udp 2 198.51.100.3 6000 typ srflx")
        val cand3 = CallIceCandidate("0", 0, "candidate:3 1 udp 3 198.51.100.4 7000 typ srflx")
        val cand4 = CallIceCandidate("0", 0, "candidate:4 1 udp 4 198.51.100.5 8000 typ srflx")

        buffer.enqueue("call-1", listOf(cand1, cand2), nowMs = 10_000L)
        buffer.enqueue("call-1", listOf(cand3, cand4), nowMs = 10_200L)
        // Solo se retienen hasta maxCandidatesPerCall=3 y drain() vacia el buffer.
        assertEquals(listOf(cand1, cand2, cand3), buffer.drain("call-1", nowMs = 10_500L))
        assertTrue(buffer.drain("call-1", nowMs = 10_600L).isEmpty())

        // Expiracion por TTL.
        buffer.enqueue("call-expired", listOf(cand1), nowMs = 20_000L)
        assertTrue(buffer.drain("call-expired", nowMs = 21_001L).isEmpty())

        // Eviccion LRU/FIFO cuando se supera maxCalls=2.
        buffer.enqueue("call-a", listOf(cand1), nowMs = 30_000L)
        buffer.enqueue("call-b", listOf(cand2), nowMs = 30_100L)
        buffer.enqueue("call-c", listOf(cand3), nowMs = 30_200L)
        assertTrue(buffer.drain("call-a", nowMs = 30_300L).isEmpty())
        assertEquals(listOf(cand2), buffer.drain("call-b", nowMs = 30_300L))
        buffer.remove("call-c")
        assertTrue(buffer.drain("call-c", nowMs = 30_300L).isEmpty())
    }
}
