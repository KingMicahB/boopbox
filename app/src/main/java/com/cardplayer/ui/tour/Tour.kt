package com.cardplayer.ui.tour

import android.content.Context
import androidx.annotation.StringRes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "How do I…?" guides: short walks through one job each, started from Settings → Help (and, once, a pointer to
 * them on first launch). A spotlight sits on one real thing at a time; most steps want that thing used and move on
 * once the app has actually done it. Plus guides can be watched by a free install too, look-only, ending at "Get Plus".
 * The guides themselves are in [Guides].
 */

/** Where the app must be for a step: when a step is skipped or gone back to, the guide goes there itself. */
sealed class TourPlace {
    /** Wherever the grown-up happens to be. */
    data object Anywhere : TourPlace()
    data object Player : TourPlace()
    data object SettingsHome : TourPlace()
    /** One settings section, by its enum name (CARDS, SAFETY…). */
    data class Section(val name: String) : TourPlace()
    /** The card editor (any card). */
    data object Editor : TourPlace()
}

/** A button on a step that offers a choice: go to another step of this guide, start another guide, or stop. */
data class TourChoice(
    @param:StringRes val labelRes: Int,
    val goTo: String? = null,
    val startGuide: String? = null
)

/** The hand drawn over a step's target: how to touch it. */
enum class TourGesture { NONE, TAP, DOUBLE_TAP, HOLD, SLIDE }

/** A little moving picture on a step's card, in place of words. */
enum class TourArt {
    /** The player's touch areas lighting up one after another: play / pause, louder, quieter, skip, slide. */
    PLAYER_ZONES,
    /** A card coming down onto the back of the phone. */
    HOLD_CARD,
    /** Another app's Share button, then BoopBox in the share sheet. */
    SHARE_SHEET,
    /** The bedtime things that switch on by themselves: quieter, sleep timer, night light. */
    BEDTIME
}

/**
 * One stop on a guide. Show more than tell: most steps are a spotlight and a hand, with no words at all.
 * @param titleRes / bodyRes 0 = none.
 * @param gesture the hand over the target; null = a tap when the step waits for the target to be used, else none.
 * @param art a moving picture on the card.
 * @param part for a guide in parts ("How do I hand my phone to my child safely?"): the part's name, which can be skipped.
 * @param target the [tourTarget] id to spotlight; null = no spotlight.
 * @param advanceOn the step waits for this [TourSignal] (the real thing was done) instead of offering "Next".
 * @param live the spotlit thing (or, with no target, the whole screen) can be used while the step shows.
 * @param listIndex the target's item in a settings section's list, to scroll to before it is composed.
 * @param goTo where "Next" (or the awaited signal) leads; null = the following step.
 * @param onlyIf checked as the step comes up; false = passed over (e.g. "open settings" when they're open).
 */
data class TourStep(
    val id: String,
    val place: TourPlace,
    @param:StringRes val titleRes: Int = 0,
    @param:StringRes val bodyRes: Int = 0,
    @param:StringRes val part: Int? = null,
    val gesture: TourGesture? = null,
    val art: TourArt? = null,
    val target: String? = null,
    val advanceOn: String? = null,
    val live: Boolean = advanceOn != null,
    val listIndex: Int? = null,
    val choices: List<TourChoice> = emptyList(),
    val goTo: String? = null,
    val onlyIf: (TourContext) -> Boolean = { true }
) {
    val hand: TourGesture get() = gesture ?: if (target != null && advanceOn != null) TourGesture.TAP else TourGesture.NONE
}

/** What a guide knows about the app when it picks its next step. */
data class TourContext(
    val onPlayer: Boolean,
    val onEditor: Boolean,
    val settingsLocked: Boolean,
    val hasCards: Boolean,
    val plus: Boolean,
    val childLock: Boolean = false
)

/** Signals the app sends as the grown-up moves about; steps wait on them. */
object TourSignal {
    const val SETTINGS = "screen:settings"
    const val PLAYER = "screen:player"
    const val EDITOR = "screen:editor"
    /** A card made here or shared from another app is waiting for an NFC card. */
    const val PENDING = "pending"
    /** A waiting card landed on an NFC card. */
    const val CARD_READY = "card_ready"
    const val PASSWORD_SET = "password_set"
    const val CHILD_LOCK_ON = "child_lock_on"
    fun section(name: String?) = "section:" + (name ?: "home")
}

/** The guide running right now, if any. Lives in the view model so it survives rotation. */
class TourController(context: Context) {
    private val app = context.applicationContext

    data class Running(
        val guide: Guide,
        val steps: List<TourStep>,
        val index: Int,
        /** Look-only: a Plus guide watched by a free install. Nothing is tapped; it ends at "Get Plus". */
        val preview: Boolean,
        /** Steps shown before this one, for "Back" through branches and skips. */
        val history: List<Int> = emptyList()
    ) {
        val step: TourStep get() = steps[index]
        /** Nothing follows: no choices, nowhere to go on to. */
        val isLast: Boolean get() = step.choices.isEmpty() && step.goTo == null && index == steps.lastIndex
        /** The parts of a guide in parts, in order. */
        val parts: List<Int> get() = steps.mapNotNull { it.part }.distinct()
    }

    private val _running = MutableStateFlow<Running?>(null)
    val running: StateFlow<Running?> = _running.asStateFlow()

    private var context: () -> TourContext = { TourContext(onPlayer = true, onEditor = false, settingsLocked = false, hasCards = false, plus = false) }
    private var gearTaps: () -> Int = { 2 }

    /** The app tells the guides where it is (screen, lock, cards) whenever they need to know. */
    fun setContextSource(source: () -> TourContext, gearTapsSource: () -> Int) {
        context = source
        gearTaps = gearTapsSource
    }

    /**
     * Starts [guideId]. [preview] = look-only (a Plus guide on a free install). [atPart] starts a guide in parts at
     * that part; [atStep] at that step.
     */
    fun start(guideId: String, preview: Boolean = false, @StringRes atPart: Int? = null, atStep: String? = null) {
        val guide = Guides.byId(guideId) ?: return
        val steps = guide.steps(gearTaps())
        if (steps.isEmpty()) return
        var first = 0
        if (atPart != null) first = steps.indexOfFirst { it.part == atPart }.coerceAtLeast(0)
        if (atStep != null) first = steps.indexOfFirst { it.id == atStep }.coerceAtLeast(0)
        _running.value = null
        // Starting at a later part: the "open settings" step still comes first when on the player.
        val lead = if (atPart != null && first > 0) steps.take(first).filter { it.advanceOn == TourSignal.SETTINGS }.map { it.copy(part = atPart) } else emptyList()
        val list = if (lead.isEmpty()) steps else lead + steps.drop(first)
        moveTo(Running(guide, list, if (lead.isEmpty()) first else 0, preview), forward = true)
    }

    /** Moves on when the step was waiting for [signal]. Nothing starts a guide but the grown-up (and the first launch). */
    fun signal(signal: String) {
        val r = _running.value ?: return
        if (!r.preview && r.step.advanceOn == signal) next()
    }

    /** "Next" (or "Skip this step" on a step that wanted something done). */
    fun next() {
        val r = _running.value ?: return
        val target = r.step.goTo?.let { id -> r.steps.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
        when {
            target != null -> moveTo(r.copy(index = target, history = r.history + r.index), forward = true)
            r.isLast || r.index + 1 >= r.steps.size -> finish()
            else -> moveTo(r.copy(index = r.index + 1, history = r.history + r.index), forward = true)
        }
    }

    /** One of a step's choices. */
    fun choose(choice: TourChoice) {
        val r = _running.value ?: return
        when {
            choice.startGuide != null -> {
                finish()
                start(choice.startGuide)
            }
            choice.goTo != null -> {
                val i = r.steps.indexOfFirst { it.id == choice.goTo }
                if (i >= 0) moveTo(r.copy(index = i, history = r.history + r.index), forward = true) else finish()
            }
            else -> finish()
        }
    }

    /** "Back": the step shown before this one. */
    fun previous() {
        val r = _running.value ?: return
        val prev = r.history.lastOrNull() ?: return
        _running.value = r.copy(index = prev, history = r.history.dropLast(1))
    }

    /** "Skip this part": on to the first step of the next part. */
    fun skipPart() {
        val r = _running.value ?: return
        val part = r.step.part ?: return
        val nextIndex = (r.index + 1 until r.steps.size).firstOrNull { r.steps[it].part != part }
        if (nextIndex == null) finish() else moveTo(r.copy(index = nextIndex, history = r.history + r.index), forward = true)
    }

    /** ✕, the last step's "Done", or "Get Plus" at the end of a preview. A guide counts as seen either way. */
    fun finish() {
        val r = _running.value ?: return
        _running.value = null
        TourPrefs.markSeen(app, r.guide.id)
    }

    /** Lands on [r]'s step, passing over steps that don't apply right now. */
    private fun moveTo(r: Running, forward: Boolean) {
        var i = r.index
        val ctx = context()
        while (i in r.steps.indices) {
            val step = r.steps[i]
            // Settings have a password and the grown-up hasn't come in: a guide can't open them on its own.
            val blocked = ctx.onPlayer && ctx.settingsLocked && step.place.needsSettings() && step.advanceOn != TourSignal.SETTINGS
            if (blocked && forward) {
                finish()
                return
            }
            if (step.onlyIf(ctx) && !blocked) break
            i += if (forward) 1 else -1
        }
        if (i !in r.steps.indices) {
            if (forward) finish()
            return
        }
        _running.value = r.copy(index = i)
    }
}

internal fun TourPlace.needsSettings() = this is TourPlace.SettingsHome || this is TourPlace.Section

/** Which guides have been seen, and the first-run offer. Shared prefs, not AppSettings: a restored backup shows them again. */
object TourPrefs {
    private const val PREFS = "first_run"
    private const val KEY_SEEN = "guides_seen"
    private const val KEY_OFFERED = "guides_offered"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _seen = MutableStateFlow<Set<String>>(emptySet())
    /** Guide ids done (or ended) at least once; the Help list ticks them. */
    val seen: StateFlow<Set<String>> = _seen.asStateFlow()

    fun load(context: Context) {
        _seen.value = prefs(context).getStringSet(KEY_SEEN, emptySet()).orEmpty().toSet()
    }

    fun markSeen(context: Context, id: String) {
        _seen.value = _seen.value + id
        prefs(context).edit().putStringSet(KEY_SEEN, _seen.value).apply()
    }

    /** The first-launch "Want a guide?" was offered (or wasn't needed: BoopBox was already in use). */
    fun firstRunOffered(context: Context) = prefs(context).getBoolean(KEY_OFFERED, false)
    fun setFirstRunOffered(context: Context) = prefs(context).edit().putBoolean(KEY_OFFERED, true).apply()
}

/** Spotlight ids used by [tourTarget] across the app. */
object TourTargets {
    const val GEAR = "gear"
    const val BACK = "settings_back"
    const val ADD_CARD = "add_card"
    const val GUIDE_LIST = "guide_list"
    const val LOGO = "logo"
    const val UNPIN = "unpin"
    const val PASSWORD = "password"
    const val CHILD_LOCK = "child_lock"
    const val GRIP = "grip"
    const val VOLUME = "volume"
    const val SLEEP = "sleep"
    const val NIGHT_LIGHT = "night_light"
    const val BEDTIME_HOURS = "bedtime_hours"
    const val BACKUP = "backup"
    const val SHELF = "shelf"
    const val FIRST_CARD = "first_card"
    const val FIRST_CARD_SHARE = "first_card_share"
    const val EDITOR_TYPE = "editor_type"
    const val EDITOR_SAVE = "editor_save"
    const val EDITOR_STICKER = "editor_sticker"
    const val EDITOR_TRACKS = "editor_tracks"
    fun tile(section: String) = "tile:$section"
}
