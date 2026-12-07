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
 * @param plus a Plus feature: a free install watches it look-only and is offered Plus at the end.
 * @param needsCards it opens a card, so it waits until there is one.
 * @param listed false = not in the Help list (the first-run pointer to the list).
 */
data class Guide(
    val id: String,
    @param:StringRes val titleRes: Int,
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
    const val SAFE = "safe"

    // ---- building blocks

    /** The gear, with a hand tapping it (twice, unless settings open on one tap). No words needed. */
    private fun gear(gearTaps: Int, @StringRes part: Int? = null) = TourStep(
        id = "gear",
        place = TourPlace.Player,
        part = part,
        target = TourTargets.GEAR,
        advanceOn = TourSignal.SETTINGS,
        gesture = if (gearTaps == 1) TourGesture.TAP else TourGesture.DOUBLE_TAP,
        onlyIf = { it.onPlayer }
    )

    /** A settings tile and a hand on it, waiting for its section to open. */
    private fun tile(section: String, @StringRes part: Int? = null) = TourStep(
        id = "tile_$section",
        place = TourPlace.SettingsHome,
        part = part,
        target = TourTargets.tile(section),
        advanceOn = TourSignal.section(section)
    )

    /** A hand on the first card, for the guides that work in the card editor. */
    private val openCard = TourStep(
        id = "open_card",
        place = TourPlace.Section("CARDS"),
        target = TourTargets.FIRST_CARD,
        advanceOn = TourSignal.EDITOR,
        listIndex = 2
    )

    /** Gear, Cards, a card: into the editor. */
    private fun intoEditor(gearTaps: Int) = listOf(gear(gearTaps), tile("CARDS"), openCard)

    // ---- the guides

    val all: List<Guide> = listOf(
        // First launch: where the guides are. Not in the list itself.
        Guide(FIND, R.string.guide_find, GuideGroup.START, listed = false) { taps ->
            listOf(
                TourStep(
                    "hello", TourPlace.Player, R.string.gs_find_hello_t,
                    choices = listOf(TourChoice(R.string.tour_show_me, goTo = "gear"), TourChoice(R.string.tour_no_thanks))
                ),
                gear(taps),
                // Settings scroll down by themselves to Help, then the hand taps it.
                tile("HELP"),
                TourStep("list", TourPlace.Section("HELP"), R.string.gs_find_list_t, target = TourTargets.GUIDE_LIST)
            )
        },

        Guide(FIRST_CARD, R.string.guide_first_card, GuideGroup.START) { taps ->
            listOf(
                TourStep(
                    "choose", TourPlace.Anywhere, R.string.gs_card_choose_t,
                    choices = listOf(TourChoice(R.string.gs_card_choose_make, goTo = "gear"), TourChoice(R.string.gs_card_choose_share, goTo = "share"))
                ),
                // Made here.
                gear(taps),
                TourStep("add", TourPlace.SettingsHome, target = TourTargets.ADD_CARD, advanceOn = TourSignal.EDITOR),
                TourStep("type", TourPlace.Editor, R.string.gs_card_type_t, target = TourTargets.EDITOR_TYPE, live = true),
                TourStep("save", TourPlace.Editor, target = TourTargets.EDITOR_SAVE, advanceOn = TourSignal.PENDING),
                // Either way: the card waits for an NFC card.
                TourStep("hold", TourPlace.Anywhere, R.string.gs_card_hold_t, art = TourArt.HOLD_CARD, advanceOn = TourSignal.CARD_READY),
                TourStep(
                    FIRST_CARD_DONE, TourPlace.Anywhere, R.string.gs_card_done_t,
                    choices = listOf(
                        TourChoice(R.string.guide_pictures, startGuide = "pictures"),
                        TourChoice(R.string.guide_sticker, startGuide = "sticker"),
                        TourChoice(R.string.tour_maybe_later)
                    )
                ),
                // Shared from another app: the guide can't follow into it, so it shows how and waits.
                TourStep("share", TourPlace.Anywhere, R.string.gs_card_share_t, art = TourArt.SHARE_SHEET, advanceOn = TourSignal.PENDING, live = false, goTo = "hold")
            )
        },

        Guide("player", R.string.guide_player, GuideGroup.START) { _ ->
            listOf(TourStep("zones", TourPlace.Player, art = TourArt.PLAYER_ZONES))
        },

        Guide("settings", R.string.guide_settings, GuideGroup.START) { taps ->
            listOf(gear(taps).copy(onlyIf = { true }))
        },

        // In parts, any of which can be skipped (or started on its own from the list).
        Guide(SAFE, R.string.guide_safe, GuideGroup.SAFE) { taps ->
            val pw = R.string.gp_password
            val lock = R.string.gp_lock
            val vol = R.string.gp_volume
            val grip = R.string.gp_grip
            listOf(
                gear(taps, pw),
                tile("SAFETY", pw),
                TourStep("password", TourPlace.Section("SAFETY"), part = pw, target = TourTargets.PASSWORD, advanceOn = TourSignal.PASSWORD_SET,
                    onlyIf = { !it.settingsLocked }),
                TourStep("lock", TourPlace.Section("SAFETY"), part = lock, target = TourTargets.CHILD_LOCK, advanceOn = TourSignal.CHILD_LOCK_ON,
                    onlyIf = { !it.childLock }),
                // Locked in: this is the way back out.
                TourStep("unpin", TourPlace.Section("SAFETY"), R.string.gs_safe_unpin_t, part = lock, target = TourTargets.UNPIN, onlyIf = { it.childLock }),
                TourStep("volume", TourPlace.Section("PLAYBACK"), part = vol, target = TourTargets.VOLUME, live = true, gesture = TourGesture.SLIDE),
                TourStep("grip", TourPlace.Section("SAFETY"), part = grip, target = TourTargets.GRIP, live = true, gesture = TourGesture.TAP, listIndex = 1)
            )
        },

        Guide("sleep", R.string.guide_sleep, GuideGroup.BEDTIME) { taps ->
            listOf(
                gear(taps),
                tile("BEDTIME"),
                TourStep("timer", TourPlace.Section("BEDTIME"), target = TourTargets.SLEEP, live = true, gesture = TourGesture.TAP),
                TourStep("light", TourPlace.Section("BEDTIME"), target = TourTargets.NIGHT_LIGHT, live = true, gesture = TourGesture.TAP, listIndex = 2)
            )
        },

        Guide("bedtime_hours", R.string.guide_bedtime_hours, GuideGroup.BEDTIME, plus = true, plusReason = PlusReason.BEDTIME) { taps ->
            listOf(
                gear(taps),
                tile("BEDTIME"),
                TourStep("hours", TourPlace.Section("BEDTIME"), target = TourTargets.BEDTIME_HOURS, live = true, gesture = TourGesture.TAP, listIndex = 1),
                TourStep("what", TourPlace.Section("BEDTIME"), art = TourArt.BEDTIME, target = TourTargets.BEDTIME_HOURS, listIndex = 1)
            )
        },

        Guide("pictures", R.string.guide_pictures, GuideGroup.YOURS, needsCards = true) { taps ->
            intoEditor(taps) + TourStep("tracks", TourPlace.Editor, R.string.gs_pictures_t, target = TourTargets.EDITOR_TRACKS, live = true)
        },

        Guide("sticker", R.string.guide_sticker, GuideGroup.YOURS, needsCards = true) { taps ->
            intoEditor(taps) + TourStep("sticker", TourPlace.Editor, target = TourTargets.EDITOR_STICKER, live = true, gesture = TourGesture.TAP)
        },

        Guide("design_sticker", R.string.guide_design_sticker, GuideGroup.YOURS, plus = true, plusReason = PlusReason.STICKER, needsCards = true) { taps ->
            intoEditor(taps) + TourStep("open", TourPlace.Editor, R.string.gs_design_open_t, target = TourTargets.EDITOR_STICKER, gesture = TourGesture.TAP)
        },

        Guide("share", R.string.guide_share, GuideGroup.CARDS, needsCards = true) { taps ->
            listOf(
                gear(taps),
                tile("CARDS"),
                TourStep("icon", TourPlace.Section("CARDS"), R.string.gs_share_icon_t, target = TourTargets.FIRST_CARD_SHARE, gesture = TourGesture.TAP, listIndex = 2),
                TourStep("receive", TourPlace.Section("CARDS"), R.string.gs_share_receive_t, art = TourArt.HOLD_CARD)
            )
        },

        Guide("backup", R.string.guide_backup, GuideGroup.CARDS) { taps ->
            listOf(
                gear(taps),
                tile("ACCOUNTS"),
                TourStep("save", TourPlace.Section("ACCOUNTS"), target = TourTargets.BACKUP, live = true, gesture = TourGesture.TAP, listIndex = 2)
            )
        },

        Guide("shelf", R.string.guide_shelf, GuideGroup.CARDS, plus = true, plusReason = PlusReason.PICKER) { taps ->
            listOf(
                gear(taps),
                tile("PICKER"),
                TourStep("switch", TourPlace.Section("PICKER"), target = TourTargets.SHELF, live = true, gesture = TourGesture.TAP),
                // Then on the player: hold the logo.
                TourStep("use", TourPlace.Player, R.string.gs_shelf_use_t, target = TourTargets.LOGO, gesture = TourGesture.HOLD)
            )
        },

        // Splitting happens in a full-screen editor of its own, out of the spotlight's reach: three short lines.
        Guide("split", R.string.guide_split, GuideGroup.CARDS, plus = true, plusReason = PlusReason.SPLIT) { _ ->
            listOf(
                TourStep("open", TourPlace.Anywhere, R.string.gs_split_open_t),
                TourStep("split", TourPlace.Anywhere, R.string.gs_split_find_t),
                TourStep("adjust", TourPlace.Anywhere, R.string.gs_split_adjust_t)
            )
        }
    )

    fun byId(id: String): Guide? = all.firstOrNull { it.id == id }

    /** The parts of a guide in parts, in order (empty for a guide in one go). */
    fun parts(guide: Guide): List<Int> = guide.steps(2).mapNotNull { it.part }.distinct()

    /** Steps a guide has, for "3 steps" in the list (both ways through, for a guide that branches). */
    fun stepCount(guide: Guide): Int = guide.steps(2).count { it.id != "choose" }
}
