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

/**
 * Where on a step's target the hand's fingertip goes, as fractions of the spotlight: [x] from the start edge
 * (so it mirrors in right-to-left languages), [y] from the top. The hand hangs below its fingertip, so a point low
 * on the target keeps the target's own words readable.
 */
data class TourAnchor(val x: Float, val y: Float) {
    companion object {
        val CENTER = TourAnchor(0.5f, 0.6f)
        /** Under the middle of the target: for something small (the gear) or with its choices along the bottom. */
        val BELOW = TourAnchor(0.5f, 0.92f)
        /** The switch or button at the end of a settings row. */
        val ROW_END = TourAnchor(0.86f, 0.72f)
        /** The empty end of a wide tile or button, clear of its words. */
        val END = TourAnchor(0.84f, 0.62f)
        /** The first of a row of choices along the bottom. */
        val FIRST_CHOICE = TourAnchor(0.34f, 0.92f)
    }
}

/** A little moving picture on a step's card, in place of words. */
enum class TourArt {
    /** The player's touch areas lighting up one after another: play / pause, louder, quieter, skip, slide. */
    PLAYER_ZONES,
    /** A card coming down onto the back of the phone. */
    HOLD_CARD,
    /** Another app's Share button, then BoopBox in the share sheet. */
    SHARE_SHEET,
    /** The bedtime things that switch on by themselves: quieter, sleep timer, night light. */
    BEDTIME,
    /** One long file's wave, cut into songs where it goes quiet. */
    SPLIT
}

/**
 * One stop on a guide: a spotlight on one real thing, a hand showing how to touch it, and a card that says in a
 * few words what to do ([titleRes]) and, where it helps, why ([bodyRes]).
 * @param titleRes what to do, as an instruction. Every step has one.
 * @param bodyRes one more line: why, or what happens next. 0 = none.
 * @param titleArg / bodyArg a string put into the title / body's %1$s: the real name of the button or page the
 *   step is about, so the guide always says what the screen says. 0 = none.
 * @param anchor where on the target the hand's fingertip goes.
 * @param canSkip false = a step the rest of the guide can't do without: no "Skip" (Back and ✕ still work).
 * @param skipTo where "Skip" leads on a step that waits, when that isn't simply the next step.
 * @param skipLabelRes what "Skip" is called on this step ("I don't have a card yet"). 0 = "Skip".
 * @param ends true = the guide ends here, whatever steps follow in the list.
 * @param jumpOn / jumpTo a [TourSignal] that takes the guide from this step straight to step [jumpTo], whatever the
 *   step itself is waiting for: saving the card early, half way through hearing about its settings.
 * @param needsTarget true = a step about something not every screen has (a row some cards don't show): when its
 *   target isn't there, the guide passes over it.
 * @param gesture the hand over the target; null = a tap when the step waits for the target to be used, else none.
 * @param art a moving picture on the card.
 * @param part for a guide in parts ("How do I hand my phone to my child safely?"): the part's name, which can be skipped.
 * @param target the [tourTarget] id to spotlight; null = no spotlight.
 * @param advanceOn the step waits for this [TourSignal] (the real thing was done) instead of offering "Next".
 * @param live the spotlit thing (or, with no target, the whole screen) can be used while the step shows.
 * @param listIndex the target's item in a settings section's list, to scroll to before it is composed.
 * @param goTo where "Next" (or the awaited signal) leads; null = the following step.
 * @param onlyIf checked as the step comes up; false = passed over (e.g. "open settings" when they're open).
 * @param compact true = a small card (smaller words, "your turn" beside Skip), for a step shown over the top of a
 *   screen that is being used: it stays clear of what is to be used.
 */
data class TourStep(
    val id: String,
    val place: TourPlace,
    @param:StringRes val titleRes: Int = 0,
    @param:StringRes val bodyRes: Int = 0,
    @param:StringRes val titleArg: Int = 0,
    @param:StringRes val bodyArg: Int = 0,
    @param:StringRes val part: Int? = null,
    val gesture: TourGesture? = null,
    val anchor: TourAnchor = TourAnchor.CENTER,
    val art: TourArt? = null,
    val target: String? = null,
    val advanceOn: String? = null,
    val live: Boolean = advanceOn != null,
    val listIndex: Int? = null,
    val choices: List<TourChoice> = emptyList(),
    val goTo: String? = null,
    val canSkip: Boolean = true,
    val skipTo: String? = null,
    @param:StringRes val skipLabelRes: Int = 0,
    val ends: Boolean = false,
    val jumpOn: String? = null,
    val jumpTo: String? = null,
    val needsTarget: Boolean = false,
    val compact: Boolean = false,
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
    val childLock: Boolean = false,
    val bedtimeOn: Boolean = false,
    val shelfOn: Boolean = false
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
    const val BEDTIME_ON = "bedtime_on"
    fun section(name: String?) = "section:" + (name ?: "home")
    /** The thing a step points at ([TourTargets]) was used: a choice made, a picture picked, the sticker opened. */
    fun done(target: String) = "done:$target"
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
        val isLast: Boolean get() = step.ends || (step.choices.isEmpty() && step.goTo == null && index == steps.lastIndex)
        /** The parts of a guide in parts, in order. */
        val parts: List<Int> get() = steps.mapNotNull { it.part }.distinct()
        /** Which step this is, counting the ones actually shown: 1 for the first. */
        val number: Int get() = history.size + 1
    }

    /**
     * How many steps the guide has the way it is going, for "Step 2 of 4": the ones shown so far, this one, and
     * the ones still to come (steps that don't apply right now left out). Null while that can't be known: on a
     * step of choices that lead different ways.
     */
    fun total(r: Running): Int? {
        if (r.step.choices.any { it.goTo != null }) return null
        return r.number + Guides.stepsAfter(r.steps, r.index, context())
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
        if (r.preview) return
        val jump = r.step.jumpTo?.takeIf { r.step.jumpOn == signal }?.let { id -> r.steps.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
        when {
            jump != null -> moveTo(r.copy(index = jump, history = r.history + r.index), forward = true)
            r.step.advanceOn == signal -> next()
        }
    }

    /**
     * "Skip" on a step that waits for something to be done. A step can send it somewhere of its own ([TourStep.skipTo]):
     * skipping "hold a card to the phone" must not end at "your card works". A step that can't be skipped stays.
     */
    fun skip() {
        val r = _running.value ?: return
        if (!r.step.canSkip) return
        val target = r.step.skipTo?.let { id -> r.steps.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
        if (target != null) moveTo(r.copy(index = target, history = r.history + r.index), forward = true) else next()
    }

    /** "Next" / "Done", and what a step's awaited signal does. */
    fun next() {
        val r = _running.value ?: return
        val target = r.step.goTo?.let { id -> r.steps.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
        when {
            r.step.ends -> finish()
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
    const val BEDTIME_TIMES = "bedtime_times"
    const val BACKUP = "backup"
    const val SHELF = "shelf"
    const val FIRST_CARD = "first_card"
    const val FIRST_CARD_SHARE = "first_card_share"
    const val EDITOR_TYPE = "editor_type"
    const val EDITOR_SAVE = "editor_save"
    const val EDITOR_STICKER = "editor_sticker"
    const val EDITOR_NAME = "editor_name"
    /** Not spotlit: the card editor has something to play ([TourSignal.done]). */
    const val EDITOR_SOURCE = "editor_source"
    const val EDITOR_TRACKS = "editor_tracks"
    const val EDITOR_PICK = "editor_pick"
    const val EDITOR_PLAY_OPTIONS = "editor_play_options"
    const val EDITOR_LIFTED = "editor_lifted"
    const val EDITOR_RESUME = "editor_resume"
    const val PLAY_SAME_CARD = "play_same_card"
    const val PLAY_LIFTED = "play_lifted"
    const val PLAY_NEW_CARDS = "play_new_cards"
    const val PLAY_OTHER_APPS = "play_other_apps"
    fun tile(section: String) = "tile:$section"
}
