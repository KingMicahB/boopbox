package com.cardplayer.ui.tour

import android.app.Application
import com.cardplayer.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TourControllerTest {
    private lateinit var app: Application
    private lateinit var tour: TourController
    private var ctx = TourContext(onPlayer = true, onEditor = false, settingsLocked = false, hasCards = true, plus = false)

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("first_run", 0).edit().clear().commit()
        TourPrefs.load(app)
        tour = TourController(app)
        tour.setContextSource({ ctx }, { 2 })
    }

    private val stepId get() = tour.running.value?.step?.id

    @Test
    fun stepWaitsForItsSignalAndIgnoresOthers() {
        tour.start("sleep")
        assertEquals("gear", stepId)
        tour.signal(TourSignal.section("BEDTIME"))
        assertEquals("gear", stepId)
        ctx = ctx.copy(onPlayer = false)
        tour.signal(TourSignal.SETTINGS)
        assertEquals("tile_BEDTIME", stepId)
        tour.signal(TourSignal.section("BEDTIME"))
        assertEquals("timer", stepId)
    }

    @Test
    fun gearStepIsPassedOverWhenAlreadyInSettings() {
        ctx = ctx.copy(onPlayer = false)
        tour.start("backup")
        assertEquals("tile_ACCOUNTS", stepId)
    }

    @Test
    fun firstCardBranchesAndBothWaysMeetAtHold() {
        ctx = ctx.copy(onPlayer = false)
        tour.start(Guides.FIRST_CARD)
        val choices = tour.running.value!!.step.choices
        tour.choose(choices[1]) // share from another app
        assertEquals("share", stepId)
        tour.signal(TourSignal.PENDING)
        assertEquals("hold", stepId)
        tour.signal(TourSignal.CARD_READY)
        assertEquals(Guides.FIRST_CARD_DONE, stepId)
        // Back retraces the way actually taken.
        tour.previous()
        assertEquals("hold", stepId)
        tour.previous()
        assertEquals("share", stepId)
    }

    @Test
    fun skipPartJumpsToTheNextPart() {
        ctx = ctx.copy(onPlayer = false)
        tour.start(Guides.SAFE)
        assertEquals("tile_SAFETY", stepId)
        tour.skipPart()
        assertEquals("lock", stepId)
        tour.skipPart()
        assertEquals("volume", stepId)
    }

    @Test
    fun startingAtAPartFromThePlayerStillOpensSettingsFirst() {
        tour.start(Guides.SAFE, atPart = R.string.gp_volume)
        assertEquals("gear", stepId)
        assertEquals(R.string.gp_volume, tour.running.value!!.step.part)
        ctx = ctx.copy(onPlayer = false)
        tour.signal(TourSignal.SETTINGS)
        assertEquals("volume", stepId)
    }

    @Test
    fun alreadySetStepsArePassedOver() {
        ctx = ctx.copy(onPlayer = false, settingsLocked = true, childLock = true)
        tour.start(Guides.SAFE)
        tour.signal(TourSignal.section("SAFETY"))
        assertEquals("unpin", stepId)
    }

    @Test
    fun lockedSettingsEndAGuideThatWouldOpenThemItself() {
        ctx = ctx.copy(settingsLocked = true)
        tour.start(Guides.SAFE)
        assertEquals("gear", stepId)
        // Skipping the gear can't open settings past their PIN.
        tour.next()
        assertNull(tour.running.value)
    }

    @Test
    fun previewIgnoresSignalsAndEndsOnItsLastStep() {
        ctx = ctx.copy(onPlayer = false)
        tour.start("shelf", preview = true)
        val r = tour.running.value!!
        assertTrue(r.preview)
        tour.signal(TourSignal.section("PICKER"))
        assertEquals("tile_PICKER", stepId)
        tour.next()
        assertEquals("switch", stepId)
        tour.next()
        assertEquals("use", stepId)
        assertTrue(tour.running.value!!.isLast)
        tour.next()
        assertNull(tour.running.value)
        assertTrue("shelf" in TourPrefs.seen.value)
    }

    @Test
    fun skippingHoldACardNeverClaimsTheCardWorks() {
        ctx = ctx.copy(onPlayer = false)
        tour.start(Guides.FIRST_CARD, atStep = "hold")
        tour.skip()
        assertEquals(Guides.FIRST_CARD_LATER, stepId)
        assertTrue(tour.running.value!!.isLast)
        // Back to holding the card, and a card that really lands is the only way to "Your card works!".
        tour.previous()
        assertEquals("hold", stepId)
        tour.signal(TourSignal.CARD_READY)
        assertEquals(Guides.FIRST_CARD_DONE, stepId)
    }

    @Test
    fun noCardYetEndsTheGuideThere() {
        ctx = ctx.copy(onPlayer = false)
        tour.start(Guides.FIRST_CARD, atStep = "hold")
        tour.skip()
        tour.next()
        assertNull(tour.running.value)
        assertTrue(Guides.FIRST_CARD in TourPrefs.seen.value)
    }

    @Test
    fun stepsTheGuideCannotDoWithoutAreNotSkipped() {
        ctx = ctx.copy(onPlayer = false)
        tour.start(Guides.FIRST_CARD)
        tour.choose(tour.running.value!!.step.choices[0]) // make it here
        assertEquals("add", stepId)
        tour.skip()
        assertEquals("add", stepId)
        tour.signal(TourSignal.EDITOR)
        assertEquals("make", stepId)
        tour.skip()
        assertEquals("make", stepId)
        // Only a card that was really saved moves it on.
        tour.signal(TourSignal.PENDING)
        assertEquals("hold", stepId)
    }

    @Test
    fun skipOnAnOrdinaryWaitingStepGoesToTheNextStep() {
        ctx = ctx.copy(onPlayer = false)
        tour.start("sleep")
        assertEquals("tile_BEDTIME", stepId)
        tour.skip()
        assertEquals("timer", stepId)
    }

    @Test
    fun bedtimeHoursWaitsForTheSwitchAndPassesOverItWhenAlreadyOn() {
        ctx = ctx.copy(onPlayer = false, plus = true)
        tour.start("bedtime_hours")
        tour.signal(TourSignal.section("BEDTIME"))
        assertEquals("hours", stepId)
        tour.signal(TourSignal.BEDTIME_ON)
        assertEquals("times", stepId)

        ctx = ctx.copy(bedtimeOn = true)
        tour.start("bedtime_hours")
        tour.signal(TourSignal.section("BEDTIME"))
        assertEquals("times", stepId)
    }

    @Test
    fun stepNumbersCountTheStepsActuallyShown() {
        // From the player: gear, tile, timer, light.
        tour.start("sleep")
        var r = tour.running.value!!
        assertEquals(1, r.number)
        assertEquals(4, tour.total(r))
        ctx = ctx.copy(onPlayer = false)
        tour.signal(TourSignal.SETTINGS)
        tour.signal(TourSignal.section("BEDTIME"))
        tour.next()
        r = tour.running.value!!
        assertEquals("light", stepId)
        assertEquals(4, r.number)
        assertEquals(4, tour.total(r))
        assertTrue(r.isLast)

        // From settings the gear isn't a step: three.
        tour.start("sleep")
        r = tour.running.value!!
        assertEquals(1, r.number)
        assertEquals(3, tour.total(r))
    }

    @Test
    fun totalIsUnknownOnlyWhileTheWayIsNotChosen() {
        ctx = ctx.copy(onPlayer = false)
        tour.start(Guides.FIRST_CARD)
        assertNull(tour.total(tour.running.value!!))
        tour.choose(tour.running.value!!.step.choices[1]) // share from another app
        var r = tour.running.value!!
        // choose, share, hold, done
        assertEquals(2, r.number)
        assertEquals(4, tour.total(r))
        tour.signal(TourSignal.PENDING)
        r = tour.running.value!!
        assertEquals(3, r.number)
        assertEquals(4, tour.total(r))
        // No card yet: "later" takes the place of "done", and the count still holds.
        tour.skip()
        r = tour.running.value!!
        assertEquals(4, r.number)
        assertEquals(4, tour.total(r))
    }

    @Test
    fun theHelpListCountsStepsAsStartedFromSettings() {
        fun count(id: String) = Guides.stepCount(Guides.byId(id)!!)
        assertEquals(5, count(Guides.FIRST_CARD)) // choose, add, make, hold, done
        assertEquals(1, count("player"))
        assertEquals(2, count("settings"))
        assertEquals(3, count("sleep"))
        assertEquals(4, count("bedtime_hours"))
        assertEquals(2, count("backup"))
        assertEquals(3, count("split"))
        assertEquals(4, Guides.parts(Guides.byId(Guides.SAFE)!!).size)
    }

    @Test
    fun everyStepSaysWhatToDo() {
        Guides.all.forEach { g ->
            g.steps(2).forEach { s ->
                assertTrue("${g.id}/${s.id} has no title", s.titleRes != 0)
                // A title or body made to hold a name gets one, and only then.
                val title = app.resources.getString(s.titleRes)
                assertEquals("${g.id}/${s.id} title", "%1\$s" in title, s.titleArg != 0)
                if (s.bodyRes != 0) assertEquals("${g.id}/${s.id} body", "%1\$s" in app.resources.getString(s.bodyRes), s.bodyArg != 0)
                s.skipTo?.let { to -> assertTrue("${g.id}/${s.id} skips to $to", g.steps(2).any { it.id == to }) }
            }
        }
    }

    @Test
    fun everyGuideHasStepsWithUniqueIdsAndValidJumps() {
        Guides.all.forEach { g ->
            val steps = g.steps(2)
            assertFalse(g.id, steps.isEmpty())
            assertEquals(g.id, steps.size, steps.map { it.id }.toSet().size)
            val ids = steps.map { it.id }.toSet()
            steps.forEach { s ->
                s.goTo?.let { assertTrue("${g.id}/${s.id} → $it", it in ids) }
                s.choices.forEach { c ->
                    c.goTo?.let { assertTrue("${g.id}/${s.id} → $it", it in ids) }
                    c.startGuide?.let { assertTrue("${g.id} starts $it", Guides.byId(it) != null) }
                }
            }
        }
    }
}
