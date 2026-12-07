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
