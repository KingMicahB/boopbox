package com.cardplayer.ui.tour

import androidx.annotation.StringRes
import com.cardplayer.R
import com.cardplayer.billing.PlusReason

/** The headings of the guide list in Settings → Help. */
enum class GuideGroup(@param:StringRes val titleRes: Int) {
    START(R.string.guides_group_start),
    SAFE(R.string.guides_group_safe),
    YOURS(R.string.guides_group_yours),
    BEDTIME(R.string.guides_group_bedtime),
    CARDS(R.string.guides_group_cards)
}

/**
 * One "How do I…?" guide.
 * @param titleRes the question it answers, as listed in Help.
 * @param shortRes a few words for it, shown on its steps' cards ("Your first card").
 * @param plus a Plus feature: a free install watches it look-only and is offered Plus at the end.
 * @param needsCards it opens a card, so it waits until there is one.
 * @param listed false = not in the Help list (the first-run pointer to the list).
 */
data class Guide(
    val id: String,
    @param:StringRes val titleRes: Int,
    @param:StringRes val shortRes: Int,
    val group: GuideGroup,
    val plus: Boolean = false,
    val plusReason: PlusReason = PlusReason.GENERAL,
    val needsCards: Boolean = false,
    val listed: Boolean = true,
    val steps: (gearTaps: Int) -> List<TourStep>
)

object Guides {
    const val FIND = "find_guides"
    const val FIRST_CARD = "first_card"
    const val FIRST_CARD_DONE = "done"
    const val FIRST_CARD_LATER = "later"
    const val SAFE = "safe"

    // ---- building blocks

    /** The settings pages guides send people to, by the names on their tiles. */
    private val sectionTitles = mapOf(
        "CARDS" to R.string.settings_section_cards_title,
        "PICKER" to R.string.settings_section_picker_title,
        "PLAYBACK" to R.string.settings_section_playback_title,
        "ACCOUNTS" to R.string.settings_section_accounts_title,
        "SAFETY" to R.string.settings_section_safety_title,
        "BEDTIME" to R.string.settings_section_bedtime_title,
        "HELP" to R.string.settings_section_help_title
    )

    /** "Tap the gear" (twice, unless settings open on one tap), with a hand doing it. */
    private fun gear(gearTaps: Int, @StringRes part: Int? = null) = TourStep(
        id = "gear",
        place = TourPlace.Player,
        titleRes = if (gearTaps == 1) R.string.gs_gear_t else R.string.gs_gear_twice_t,
        bodyRes = if (gearTaps == 1) R.string.gs_gear_b else R.string.gs_gear_twice_b,
        part = part,
        target = TourTargets.GEAR,
        advanceOn = TourSignal.SETTINGS,
        gesture = if (gearTaps == 1) TourGesture.TAP else TourGesture.DOUBLE_TAP,
        anchor = TourAnchor.BELOW,
        onlyIf = { it.onPlayer }
    )

    /** "Tap ‘Toddler safety’": a settings tile and a hand on it, waiting for its page to open. */
    private fun tile(section: String, @StringRes part: Int? = null) = TourStep(
        id = "tile_$section",
        place = TourPlace.SettingsHome,
        titleRes = R.string.tour_tap,
        titleArg = sectionTitles.getValue(section),
        part = part,
        target = TourTargets.tile(section),
        advanceOn = TourSignal.section(section),
        anchor = TourAnchor.END
    )

    /** "Tap a card to open it", for the guides that work in the card editor. */
    private val openCard = TourStep(
        id = "open_card",
        place = TourPlace.Section("CARDS"),
        titleRes = R.string.gs_open_card_t,
        target = TourTargets.FIRST_CARD,
        advanceOn = TourSignal.EDITOR,
        anchor = TourAnchor(0.5f, 0.8f),
        listIndex = 2
    )

    /**
     * A card's own play settings, in the editor: what lifting it does, where it starts next time, and that the rest
     * can wait. Told inside the first-card guide (where saving the card early [jumpTo]s ahead) and as a guide of
     * their own. The rows stay usable.
     */
    private fun playOptions(jumpTo: String? = null): List<TourStep> {
        val jumpOn = if (jumpTo != null) TourSignal.PENDING else null
        return listOf(
            TourStep(
                "lifted", TourPlace.Editor, R.string.gs_card_lifted_t, R.string.gs_card_lifted_b,
                target = TourTargets.EDITOR_LIFTED, advanceOn = TourSignal.done(TourTargets.EDITOR_LIFTED),
                gesture = TourGesture.NONE, jumpOn = jumpOn, jumpTo = jumpTo
            ),
            // Cards that open another app don't have this row.
            TourStep(
                "resume", TourPlace.Editor, R.string.gs_card_resume_t, R.string.gs_card_resume_b,
                target = TourTargets.EDITOR_RESUME, advanceOn = TourSignal.done(TourTargets.EDITOR_RESUME),
                gesture = TourGesture.NONE, needsTarget = true, jumpOn = jumpOn, jumpTo = jumpTo
            ),
            TourStep(
                "rest", TourPlace.Editor, R.string.gs_card_rest_t, R.string.gs_card_rest_b,
                target = TourTargets.EDITOR_PLAY_OPTIONS, live = true, jumpOn = jumpOn, jumpTo = jumpTo
            )
        )
    }

    /** Gear, Cards, a card: into the editor. */
    private fun intoEditor(gearTaps: Int) = listOf(gear(gearTaps), tile("CARDS"), openCard)

    // ---- the guides

    val all: List<Guide> = listOf(
        // First launch: an offer to make the first card, or to see where the guides are. Not in the list itself.
        Guide(FIND, R.string.guide_find, R.string.guide_find_short, GuideGroup.START, listed = false) { taps ->
            listOf(
                TourStep(
                    "hello", TourPlace.Player, R.string.gs_find_hello_t, R.string.gs_find_hello_b,
                    choices = listOf(
                        TourChoice(R.string.gs_find_hello_card, startGuide = FIRST_CARD),
                        TourChoice(R.string.gs_find_hello_guides, goTo = "gear"),
                        TourChoice(R.string.tour_no_thanks)
                    )
                ),
                gear(taps),
                // Settings scroll down by themselves to Help, then the hand taps it.
                tile("HELP"),
                TourStep("list", TourPlace.Section("HELP"), R.string.gs_find_list_t, R.string.gs_find_list_b, target = TourTargets.GUIDE_LIST)
            )
        },

        Guide(FIRST_CARD, R.string.guide_first_card, R.string.guide_first_card_short, GuideGroup.START) { taps ->
            listOf(
                TourStep(
                    "choose", TourPlace.Anywhere, R.string.gs_card_choose_t, R.string.gs_card_choose_b,
                    choices = listOf(TourChoice(R.string.gs_card_choose_make, goTo = "gear"), TourChoice(R.string.gs_card_choose_share, goTo = "share"))
                ),
                // Made here. Neither of the next two can be skipped: without them there is no card to hold to the phone.
                gear(taps),
                TourStep(
                    "add", TourPlace.SettingsHome, R.string.tour_tap, titleArg = R.string.settings_add_card,
                    target = TourTargets.ADD_CARD, advanceOn = TourSignal.EDITOR, anchor = TourAnchor(0.16f, 0.6f), canSkip = false
                ),
                // The whole editor stays usable while they choose; the step moves on once something is chosen.
                // Saving at any point from here on goes straight to holding the card to the phone.
                TourStep(
                    "make", TourPlace.Editor, R.string.gs_card_make_t, R.string.gs_card_make_b,
                    advanceOn = TourSignal.done(TourTargets.EDITOR_SOURCE), compact = true, jumpOn = TourSignal.PENDING, jumpTo = "hold"
                ),
                // Once the content is chosen, the name and sticker have usually been filled in from it: say so.
                // The name field stays usable; the sticker doesn't, so a tap can't wander off into the sticker maker.
                TourStep(
                    "name", TourPlace.Editor, R.string.gs_card_name_t, R.string.gs_card_name_b,
                    target = TourTargets.EDITOR_NAME, live = true, anchor = TourAnchor.BELOW,
                    jumpOn = TourSignal.PENDING, jumpTo = "hold"
                ),
                TourStep(
                    "face", TourPlace.Editor, R.string.gs_card_face_t, R.string.gs_card_face_b,
                    target = TourTargets.EDITOR_STICKER, anchor = TourAnchor.BELOW,
                    jumpOn = TourSignal.PENDING, jumpTo = "hold"
                )
            ) + playOptions(jumpTo = "hold") + listOf(
                // The guide moves on when the card is really saved and waiting.
                TourStep(
                    "save", TourPlace.Editor, R.string.tour_tap, R.string.gs_card_save_b, titleArg = R.string.editor_save_then_tap,
                    target = TourTargets.EDITOR_SAVE, advanceOn = TourSignal.PENDING, canSkip = false
                ),
                // Either way: the card waits for an NFC card. Only a card that really landed gets "Your card works!".
                TourStep(
                    "hold", TourPlace.Anywhere, R.string.gs_card_hold_t, R.string.gs_card_hold_b, art = TourArt.HOLD_CARD,
                    advanceOn = TourSignal.CARD_READY, skipTo = "later", skipLabelRes = R.string.tour_no_card_yet
                ),
                TourStep(
                    FIRST_CARD_DONE, TourPlace.Anywhere, R.string.gs_card_done_t, R.string.gs_card_done_b,
                    choices = listOf(
                        TourChoice(R.string.gs_card_done_pictures, startGuide = "pictures"),
                        TourChoice(R.string.gs_card_done_sticker, startGuide = "sticker"),
                        TourChoice(R.string.tour_maybe_later)
                    )
                ),
                // No NFC card at hand: the new card can wait.
                TourStep(
                    FIRST_CARD_LATER, TourPlace.Anywhere, R.string.gs_card_later_t, R.string.gs_card_later_b, bodyArg = R.string.pending_save_for_later,
                    live = true, ends = true
                ),
                // Shared from another app: the guide can't follow into it, so it says how, keeps out of the way and waits.
                TourStep(
                    "share", TourPlace.Anywhere, R.string.gs_card_share_t, R.string.gs_card_share_b, art = TourArt.SHARE_SHEET,
                    advanceOn = TourSignal.PENDING, goTo = "hold", canSkip = false
                )
            )
        },

        Guide("player", R.string.guide_player, R.string.guide_player_short, GuideGroup.START) { _ ->
            listOf(TourStep("zones", TourPlace.Player, R.string.gs_player_t, R.string.gs_player_b, art = TourArt.PLAYER_ZONES))
        },

        // Look, don't touch: a walk round Settings → Playback, one group at a time.
        Guide("playback", R.string.guide_playback, R.string.guide_playback_short, GuideGroup.START) { taps ->
            val page = TourPlace.Section("PLAYBACK")
            listOf(
                gear(taps),
                tile("PLAYBACK"),
                TourStep("same", page, R.string.gs_play_same_t, R.string.gs_play_same_b, target = TourTargets.PLAY_SAME_CARD, listIndex = 0),
                TourStep("lifted", page, R.string.gs_play_lifted_t, R.string.gs_play_lifted_b, target = TourTargets.PLAY_LIFTED, listIndex = 1),
                TourStep("new", page, R.string.gs_play_new_t, R.string.gs_play_new_b, target = TourTargets.PLAY_NEW_CARDS, listIndex = 2),
                TourStep("apps", page, R.string.gs_play_apps_t, R.string.gs_play_apps_b, target = TourTargets.PLAY_OTHER_APPS, listIndex = 3)
            )
        },

        Guide("settings", R.string.guide_settings, R.string.guide_settings_short, GuideGroup.START) { taps ->
            listOf(
                gear(taps).copy(onlyIf = { true }),
                TourStep("in", TourPlace.SettingsHome, R.string.gs_settings_in_t, R.string.gs_settings_in_b, target = TourTargets.BACK)
            )
        },

        // In parts, any of which can be skipped (or started on its own from the list).
        Guide(SAFE, R.string.guide_safe, R.string.guide_safe_short, GuideGroup.SAFE) { taps ->
            val pw = R.string.gp_password
            val lock = R.string.gp_lock
            val vol = R.string.gp_volume
            val grip = R.string.gp_grip
            listOf(
                gear(taps, pw),
                tile("SAFETY", pw),
                TourStep(
                    "password", TourPlace.Section("SAFETY"), R.string.tour_tap, R.string.gs_safe_pin_b, titleArg = R.string.settings_password_set,
                    part = pw, target = TourTargets.PASSWORD, advanceOn = TourSignal.PASSWORD_SET, anchor = TourAnchor.ROW_END,
                    onlyIf = { !it.settingsLocked }
                ),
                TourStep(
                    "lock", TourPlace.Section("SAFETY"), R.string.tour_turn_on, R.string.gs_safe_lock_b, titleArg = R.string.settings_child_lock_title,
                    part = lock, target = TourTargets.CHILD_LOCK, advanceOn = TourSignal.CHILD_LOCK_ON, anchor = TourAnchor.ROW_END,
                    onlyIf = { !it.childLock }
                ),
                // Locked in: this is the way back out.
                TourStep(
                    "unpin", TourPlace.Section("SAFETY"), R.string.gs_safe_unpin_t, R.string.gs_safe_unpin_b, bodyArg = R.string.settings_unpin_now,
                    part = lock, target = TourTargets.UNPIN, onlyIf = { it.childLock }
                ),
                TourStep(
                    "volume", TourPlace.Section("SAFETY"), R.string.gs_safe_volume_t, R.string.gs_safe_volume_b,
                    part = vol, target = TourTargets.VOLUME, advanceOn = TourSignal.done(TourTargets.VOLUME), gesture = TourGesture.SLIDE, anchor = TourAnchor(0.5f, 0.66f), listIndex = 0
                ),
                TourStep(
                    "grip", TourPlace.Section("SAFETY"), R.string.gs_safe_grip_t, R.string.gs_safe_grip_b, titleArg = R.string.settings_grip_normal,
                    part = grip, target = TourTargets.GRIP, advanceOn = TourSignal.done(TourTargets.GRIP), gesture = TourGesture.TAP, anchor = TourAnchor.BELOW, listIndex = 2
                ),
                TourStep(
                    "ready", TourPlace.Section("SAFETY"), R.string.gs_safe_ready_t, R.string.gs_safe_ready_b, bodyArg = R.string.settings_section_safety_title
                )
            )
        },

        Guide("sleep", R.string.guide_sleep, R.string.guide_sleep_short, GuideGroup.BEDTIME) { taps ->
            listOf(
                gear(taps),
                tile("BEDTIME"),
                TourStep(
                    "timer", TourPlace.Section("BEDTIME"), R.string.gs_sleep_timer_t, R.string.gs_sleep_timer_b,
                    target = TourTargets.SLEEP, advanceOn = TourSignal.done(TourTargets.SLEEP), gesture = TourGesture.TAP, anchor = TourAnchor.FIRST_CHOICE
                ),
                TourStep(
                    "light", TourPlace.Section("BEDTIME"), R.string.gs_sleep_light_t, R.string.gs_sleep_light_b, bodyArg = R.string.settings_night_light_bedtime,
                    target = TourTargets.NIGHT_LIGHT, advanceOn = TourSignal.done(TourTargets.NIGHT_LIGHT), gesture = TourGesture.TAP, anchor = TourAnchor.BELOW, listIndex = 2
                )
            )
        },

        Guide("bedtime_hours", R.string.guide_bedtime_hours, R.string.guide_bedtime_hours_short, GuideGroup.BEDTIME, plus = true, plusReason = PlusReason.BEDTIME) { taps ->
            listOf(
                gear(taps),
                tile("BEDTIME"),
                TourStep(
                    "hours", TourPlace.Section("BEDTIME"), R.string.tour_turn_on, R.string.gs_bed_hours_b, titleArg = R.string.settings_bedtime_use,
                    target = TourTargets.BEDTIME_HOURS, advanceOn = TourSignal.BEDTIME_ON, anchor = TourAnchor.ROW_END, listIndex = 1,
                    onlyIf = { !it.bedtimeOn }
                ),
                // The times only show once bedtime hours are on.
                TourStep(
                    "times", TourPlace.Section("BEDTIME"), R.string.gs_bed_times_t, R.string.gs_bed_times_b,
                    target = TourTargets.BEDTIME_TIMES, advanceOn = TourSignal.done(TourTargets.BEDTIME_TIMES),
                    gesture = TourGesture.NONE, listIndex = 1
                ),
                TourStep("what", TourPlace.Section("BEDTIME"), R.string.gs_bed_what_t, art = TourArt.BEDTIME)
            )
        },

        Guide("pictures", R.string.guide_pictures, R.string.guide_pictures_short, GuideGroup.YOURS, needsCards = true) { taps ->
            intoEditor(taps) + TourStep(
                "tracks", TourPlace.Editor, R.string.tour_tap, R.string.gs_pictures_b, titleArg = R.string.editor_pick,
                target = TourTargets.EDITOR_PICK, advanceOn = TourSignal.done(TourTargets.EDITOR_PICK), gesture = TourGesture.TAP, anchor = TourAnchor.BELOW
            )
        },

        Guide("card_play", R.string.guide_card_play, R.string.guide_card_play_short, GuideGroup.YOURS, needsCards = true) { taps ->
            intoEditor(taps) + playOptions()
        },

        Guide("sticker", R.string.guide_sticker, R.string.guide_sticker_short, GuideGroup.YOURS, needsCards = true) { taps ->
            intoEditor(taps) + TourStep(
                "sticker", TourPlace.Editor, R.string.gs_sticker_t, R.string.gs_sticker_b,
                target = TourTargets.EDITOR_STICKER, advanceOn = TourSignal.done(TourTargets.EDITOR_STICKER), gesture = TourGesture.TAP, anchor = TourAnchor.BELOW
            )
        },

        Guide("design_sticker", R.string.guide_design_sticker, R.string.guide_design_sticker_short, GuideGroup.YOURS, plus = true, plusReason = PlusReason.STICKER, needsCards = true) { taps ->
            intoEditor(taps) + TourStep(
                "open", TourPlace.Editor, R.string.gs_design_open_t, R.string.gs_design_open_b,
                target = TourTargets.EDITOR_STICKER, advanceOn = TourSignal.done(TourTargets.EDITOR_STICKER), gesture = TourGesture.TAP, anchor = TourAnchor.BELOW
            )
        },

        Guide("share", R.string.guide_share, R.string.guide_share_short, GuideGroup.CARDS, needsCards = true) { taps ->
            listOf(
                gear(taps),
                tile("CARDS"),
                // Look, don't touch: tapping it would leave BoopBox for the share sheet. So no hand either.
                TourStep("icon", TourPlace.Section("CARDS"), R.string.gs_share_icon_t, R.string.gs_share_icon_b, target = TourTargets.FIRST_CARD_SHARE, listIndex = 2),
                TourStep("receive", TourPlace.Section("CARDS"), R.string.gs_share_receive_t, R.string.gs_share_receive_b, art = TourArt.HOLD_CARD)
            )
        },

        Guide("backup", R.string.guide_backup, R.string.guide_backup_short, GuideGroup.CARDS) { taps ->
            listOf(
                gear(taps),
                tile("ACCOUNTS"),
                TourStep(
                    "save", TourPlace.Section("ACCOUNTS"), R.string.tour_tap, R.string.gs_backup_b,
                    titleArg = R.string.settings_backup_save, bodyArg = R.string.settings_backup_restore,
                    target = TourTargets.BACKUP, advanceOn = TourSignal.done(TourTargets.BACKUP), gesture = TourGesture.TAP, anchor = TourAnchor(0.8f, 0.7f), listIndex = 2
                )
            )
        },

        Guide("shelf", R.string.guide_shelf, R.string.guide_shelf_short, GuideGroup.CARDS, plus = true, plusReason = PlusReason.PICKER) { taps ->
            listOf(
                gear(taps),
                tile("PICKER"),
                TourStep(
                    "switch", TourPlace.Section("PICKER"), R.string.tour_turn_on, R.string.gs_shelf_switch_b, titleArg = R.string.settings_logo_picker_title,
                    target = TourTargets.SHELF, advanceOn = TourSignal.done(TourTargets.SHELF), gesture = TourGesture.TAP, anchor = TourAnchor.ROW_END,
                    onlyIf = { !it.shelfOn }
                ),
                // Then on the player: hold the logo. Shown, not done: the shelf would open over the guide.
                TourStep("use", TourPlace.Player, R.string.gs_shelf_use_t, R.string.gs_shelf_use_b, target = TourTargets.LOGO, gesture = TourGesture.HOLD)
            )
        },

        // Splitting happens in a full-screen editor of its own, and only cards that play one long file have the
        // button: out of the spotlight's reach, so three short cards say where it is and what to do there.
        Guide("split", R.string.guide_split, R.string.guide_split_short, GuideGroup.CARDS, plus = true, plusReason = PlusReason.SPLIT) { _ ->
            listOf(
                TourStep("open", TourPlace.Anywhere, R.string.gs_split_open_t, R.string.gs_split_open_b),
                TourStep("split", TourPlace.Anywhere, R.string.tour_tap, R.string.gs_split_find_b, titleArg = R.string.editor_split_into_songs),
                TourStep("adjust", TourPlace.Anywhere, R.string.gs_split_adjust_t, R.string.gs_split_adjust_b, art = TourArt.SPLIT)
            )
        }
    )

    fun byId(id: String): Guide? = all.firstOrNull { it.id == id }

    /** The parts of a guide in parts, in order (empty for a guide in one go). */
    fun parts(guide: Guide): List<Int> = guide.steps(2).mapNotNull { it.part }.distinct()

    /**
     * How many steps follow the one at [index] the way a guide is going: it follows [TourStep.goTo], leaves out steps
     * that don't apply in [ctx], and stops at the guide's end or at a step of choices (which it counts).
     * [throughChoices] = carry on past a step of choices along its first choice, for counting a whole guide.
     */
    fun stepsAfter(steps: List<TourStep>, index: Int, ctx: TourContext, throughChoices: Boolean = false): Int {
        fun indexOf(id: String?) = id?.let { wanted -> steps.indexOfFirst { it.id == wanted } }?.takeIf { it >= 0 }
        val seen = mutableSetOf(index)
        var count = 0
        var i = index
        while (true) {
            val step = steps[i]
            if (step.ends) break
            val choice = step.choices.firstOrNull { it.goTo != null }?.goTo
            if (step.choices.isNotEmpty() && !(throughChoices && choice != null)) break
            var next = indexOf(choice) ?: indexOf(step.goTo) ?: (i + 1)
            while (next in steps.indices && !steps[next].onlyIf(ctx)) next++
            if (next !in steps.indices || !seen.add(next)) break
            count++
            i = next
        }
        return count
    }

    /**
     * Steps a guide has when started from the list in Help, for "3 steps" there: settings are already open, so
     * "tap the gear" isn't one of them; a guide that branches is counted along its first way through.
     */
    fun stepCount(guide: Guide): Int {
        val steps = guide.steps(2)
        val ctx = TourContext(onPlayer = false, onEditor = false, settingsLocked = false, hasCards = true, plus = true)
        val first = steps.indexOfFirst { it.onlyIf(ctx) }
        return if (first < 0) 0 else 1 + stepsAfter(steps, first, ctx, throughChoices = true)
    }
}
