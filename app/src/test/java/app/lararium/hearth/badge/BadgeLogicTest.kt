package app.lararium.hearth.badge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for BadgeLogic (card count parsing, badge text, plural selection).
 */
class BadgeLogicTest {

    private fun cardsJson(n: Int): String {
        val items = (1..n).joinToString(",") { """{"id":"c$it","cell":"x"}""" }
        return """{"cards":[$items]}"""
    }

    @Test
    fun countPending_zero() {
        assertEquals(0, BadgeLogic.countPending(cardsJson(0)))
    }

    @Test
    fun countPending_one() {
        assertEquals(1, BadgeLogic.countPending(cardsJson(1)))
    }

    @Test
    fun countPending_five() {
        assertEquals(5, BadgeLogic.countPending(cardsJson(5)))
    }

    @Test
    fun countPending_twelve() {
        assertEquals(12, BadgeLogic.countPending(cardsJson(12)))
    }

    @Test
    fun countPending_garbageIsUnknown() {
        assertNull(BadgeLogic.countPending("<html>oops</html>"))
        assertNull(BadgeLogic.countPending("""{"error":"x"}"""))
        assertNull(BadgeLogic.countPending(""))
    }

    @Test
    fun badgeText_values() {
        assertNull(BadgeLogic.badgeText(BadgeLogic.NO_BADGE))
        assertNull(BadgeLogic.badgeText(0))
        assertEquals("1", BadgeLogic.badgeText(1))
        assertEquals("5", BadgeLogic.badgeText(5))
        assertEquals("9", BadgeLogic.badgeText(9))
        assertEquals("9+", BadgeLogic.badgeText(12))
    }

    @Test
    fun badgeText_fromParsedPayloads() {
        assertEquals("1", BadgeLogic.badgeText(BadgeLogic.countPending(cardsJson(1))!!))
        assertEquals("5", BadgeLogic.badgeText(BadgeLogic.countPending(cardsJson(5))!!))
        assertEquals("9+", BadgeLogic.badgeText(BadgeLogic.countPending(cardsJson(12))!!))
    }

    @Test
    fun pluralCategory_selection() {
        assertEquals("other", BadgeLogic.pluralCategory(0))
        assertEquals("one", BadgeLogic.pluralCategory(1))
        assertEquals("other", BadgeLogic.pluralCategory(2))
        assertEquals("other", BadgeLogic.pluralCategory(12))
    }

    // --- issue #161: the badge follows live events and never lies when it can't check ---

    private fun tracker() = BadgeLogic.Tracker(failureThreshold = 3)

    @Test
    fun pendingIds_listsCardIds_andIsNullForGarbage() {
        assertEquals(listOf("c1", "c2"), BadgeLogic.pendingIds(cardsJson(2)))
        assertNull(BadgeLogic.pendingIds("<html>oops</html>"))
        assertNull(BadgeLogic.pendingIds("""{"error":"x"}"""))
    }

    @Test
    fun tracker_unknownUntilFirstSnapshot() {
        assertEquals(BadgeLogic.NO_BADGE, tracker().display())
    }

    @Test
    fun tracker_snapshotSetsCount_andEmptySnapshotIsZeroNotUnknown() {
        val t = tracker()
        t.snapshot(listOf("a", "b"))
        assertEquals(2, t.display())
        t.snapshot(emptyList())
        assertEquals(0, t.display())
    }

    @Test
    fun tracker_goneEventClearsTheBadgeAtOnce_withoutWaitingForAPoll() {
        val t = tracker()
        t.snapshot(listOf("card-1"))
        t.gone("card-1")
        assertEquals(0, t.display())
    }

    @Test
    fun tracker_upsertAddsOnce_andGoneForUnknownIdIsHarmless() {
        val t = tracker()
        t.snapshot(emptyList())
        t.upsert("x")
        t.upsert("x")
        assertEquals(1, t.display())
        t.gone("never-seen")
        assertEquals(1, t.display())
    }

    @Test
    fun tracker_keepsLastCountForTransientFailures_butNotIndefinitely() {
        val t = tracker()
        t.snapshot(listOf("a"))
        t.refreshFailed()
        t.refreshFailed()
        assertEquals("below the threshold the last-known count stands", 1, t.display())
        t.refreshFailed()
        assertEquals("a badge that cannot check must not claim a count", BadgeLogic.NO_BADGE, t.display())
        t.refreshFailed()
        assertEquals(BadgeLogic.NO_BADGE, t.display())
    }

    @Test
    fun tracker_successfulRefreshRecoversAfterFailures() {
        val t = tracker()
        t.snapshot(listOf("a"))
        repeat(5) { t.refreshFailed() }
        assertEquals(BadgeLogic.NO_BADGE, t.display())
        t.snapshot(emptyList())
        assertEquals(0, t.display())
    }

    @Test
    fun tracker_liveEventAfterFailuresProvesTheChannelIsUp() {
        val t = tracker()
        t.snapshot(emptyList())
        repeat(3) { t.refreshFailed() }
        t.upsert("late")
        assertEquals(1, t.display())
    }

    @Test
    fun tracker_resetReturnsToUnknown() {
        val t = tracker()
        t.snapshot(listOf("a"))
        t.reset()
        assertEquals(BadgeLogic.NO_BADGE, t.display())
    }
}
