package moe.kiwi.thinkos.localsend

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSendSessionsTest {
    private var now = 1_000L
    private val sessions = LocalSendSessions({ now })
    private val phone = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 20))
    private val other = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 21))
    private val peer = LocalSendPeer("Phone", "2.0", null, null, "fp", 53317, true, false, false)
    private val one = LocalSendOffer("a", "a.jpg", 10, null)
    private val two = LocalSendOffer("b", "b.mp3", 20, null)
    private fun fault(status: Int, action: () -> Any?) = assertEquals(status, assertThrows(LocalSendFault::class.java) { action() }.status)
    private fun open(remote: InetAddress = phone, offers: List<LocalSendOffer> = listOf(one, two)) =
        sessions.open(sessions.claim(remote, 60_000), peer, offers.map { it to if (it.name.endsWith("jpg")) "pictures" else "music" })
    private fun token(session: LocalSendSessions.Session, id: String) = session.slots.getValue(id).token

    @Test fun aSessionHandsOutOneTokenPerFileAndFinishesWithTheLastFile() {
        val session = open()
        assertEquals(setOf("a", "b"), session.slots.keys)
        assertNotEquals(token(session, "a"), token(session, "b"))
        assertEquals(32, session.id.length)
        val (_, first) = sessions.begin(session.id, "a", token(session, "a"), phone)
        assertEquals(LocalSendSessions.State.RECEIVING, first.state)
        assertFalse(sessions.finish(session, first, true))
        val (_, second) = sessions.begin(session.id, "b", token(session, "b"), phone)
        sessions.progress(session, second, 5)
        assertEquals(10L + 5, session.received)
        assertTrue(sessions.finish(session, second, true))
        assertNull(sessions.active())
        assertEquals(2, session.done)
    }

    @Test fun onlyOneTransferOrQuestionAtATime() {
        val ticket = sessions.claim(phone, 60_000)
        fault(409) { sessions.claim(other, 60_000) }
        sessions.decline(ticket)
        sessions.claim(other, 60_000)
        now += 61_000
        val session = sessions.open(sessions.claim(phone, 60_000), peer, listOf(one to "pictures"))
        fault(409) { sessions.claim(other, 60_000) }
        sessions.cancel(session.id, phone)
        sessions.claim(other, 60_000)
    }

    @Test fun aRequestTurnedAwayWithoutAskingDoesNotHoldTheSenderBack() {
        sessions.release(sessions.claim(phone, 60_000))
        val again = sessions.claim(phone, 60_000) // no cooldown: nobody said no
        sessions.release(again)
        // A person's no still does: it is what keeps a stranger from flooding the screen with questions.
        sessions.decline(sessions.claim(other, 60_000))
        fault(429) { sessions.claim(other, 60_000) }
        sessions.claim(phone, 60_000)
    }

    @Test fun aQuestionThatTookTooLongCannotBeOpenedAnymore() {
        val ticket = sessions.claim(phone, 1_000)
        now += 1_001
        fault(409) { sessions.open(ticket, peer, listOf(one to "pictures")) }
        sessions.claim(other, 1_000)
    }

    @Test fun aRefusalMakesTheSameAddressWaitButNotOthers() {
        sessions.decline(sessions.claim(phone, 60_000))
        fault(429) { sessions.claim(phone, 60_000) }
        sessions.decline(sessions.claim(other, 60_000))
        now += 10_001
        sessions.claim(phone, 60_000)
    }

    @Test fun anUploadNeedsTheSessionTheTokenAndTheAddress() {
        val session = open()
        fault(403) { sessions.begin(session.id, "a", "wrong", phone) }
        fault(403) { sessions.begin(session.id, "a", token(session, "b"), phone) }
        fault(403) { sessions.begin(session.id, "zzz", token(session, "a"), phone) }
        fault(403) { sessions.begin(session.id, "a", token(session, "a"), other) }
        fault(409) { sessions.begin("0".repeat(32), "a", token(session, "a"), phone) }
        fault(403) { sessions.begin(session.id, "a", "", phone) }
        sessions.peek(session.id, "a", token(session, "a"))
        fault(403) { sessions.peek(session.id, "a", "wrong") }
        assertEquals(LocalSendSessions.State.WAITING, session.slots.getValue("a").state)
        sessions.begin(session.id, "a", token(session, "a"), phone)
        fault(409) { sessions.begin(session.id, "a", token(session, "a"), phone) }
    }

    @Test fun withoutASessionEveryUploadIsRefused() {
        fault(403) { sessions.begin("x", "a", "t", phone) }
        fault(403) { sessions.peek("x", "a", "t") }
        val session = open()
        sessions.cancel(session.id, phone)
        fault(403) { sessions.begin(session.id, "a", token(session, "a"), phone) }
    }

    @Test fun onlyTheSenderCancelsAndAWriterNoticesAtOnce() {
        val session = open()
        val (_, slot) = sessions.begin(session.id, "a", token(session, "a"), phone)
        assertTrue(sessions.alive(session, slot))
        assertFalse(sessions.cancel(session.id, other))
        assertFalse(sessions.cancel("0".repeat(32), phone))
        assertTrue(sessions.alive(session, slot))
        assertTrue(sessions.cancel(session.id, phone))
        assertFalse(sessions.alive(session, slot))
        assertEquals(LocalSendSessions.State.FAILED, session.slots.getValue("b").state)
        assertFalse(sessions.finish(session, slot, true))
        assertEquals(LocalSendSessions.State.FAILED, slot.state)
    }

    @Test fun thePersonCanStopATransfer() {
        val session = open()
        val (_, slot) = sessions.begin(session.id, "a", token(session, "a"), phone)
        assertSame(session, sessions.abort())
        assertFalse(sessions.alive(session, slot))
        assertNull(sessions.abort())
    }

    @Test fun aSilentSessionIsDroppedButOneThatKeepsWritingIsNot() {
        val session = open()
        val (_, slot) = sessions.begin(session.id, "a", token(session, "a"), phone)
        repeat(5) { now += 100_000; sessions.progress(session, slot, 1); assertNull(sessions.sweep()) }
        now += 120_001
        assertSame(session, sessions.sweep())
        assertNull(sessions.active())
        assertFalse(sessions.alive(session, slot))
        sessions.claim(other, 60_000)
    }

    @Test fun aFailedFileDoesNotEndTheOthers() {
        val session = open()
        val (_, bad) = sessions.begin(session.id, "a", token(session, "a"), phone)
        assertFalse(sessions.finish(session, bad, false))
        assertNotNull(sessions.active())
        val (_, good) = sessions.begin(session.id, "b", token(session, "b"), phone)
        assertTrue(sessions.finish(session, good, true))
        assertEquals(1, session.done)
    }

    @Test fun repliesAreRateLimitedPerSourceAndInTotal() {
        var clock = 0L
        val limit = LocalSendReplyLimit({ clock }, perSource = 2, total = 5, windowMillis = 1_000)
        assertTrue(limit.allow("a")); assertTrue(limit.allow("a")); assertFalse(limit.allow("a"))
        assertTrue(limit.allow("b")); assertTrue(limit.allow("c")); assertTrue(limit.allow("d"))
        assertFalse(limit.allow("e"))
        clock += 1_001
        assertTrue(limit.allow("a")); assertTrue(limit.allow("e"))
        val many = LocalSendReplyLimit({ clock }, perSource = 1, total = 10_000, windowMillis = 1_000_000)
        val accepted = (1..200).count { many.allow("host$it") }
        assertTrue(accepted <= 64)
    }
}
