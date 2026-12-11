package com.cardplayer

import com.cardplayer.sticker.StickerPack
import com.cardplayer.sticker.StickerPng
import com.cardplayer.data.StickerDesign
import android.graphics.BitmapFactory
import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cardplayer.billing.Plus
import com.cardplayer.billing.PlusReason
import com.cardplayer.data.PendingCardRepository
import com.cardplayer.data.Recordings
import com.cardplayer.data.AppSettings
import com.cardplayer.data.Backup
import com.cardplayer.data.BoopFile
import com.cardplayer.data.Card
import com.cardplayer.data.SavedPosition
import com.cardplayer.data.SharedMedia
import com.cardplayer.device.BoxManager
import com.cardplayer.nfc.CardTag
import com.cardplayer.playback.NowPlaying
import com.cardplayer.link.SharedLink
import com.cardplayer.sticker.StickerRenderer
import com.cardplayer.sticker.StickerSource
import com.cardplayer.sticker.StickerStore
import com.cardplayer.ui.settings.SettingsLock
import com.cardplayer.ui.tour.TourContext
import com.cardplayer.ui.tour.TourController
import com.cardplayer.ui.tour.TourPrefs
import com.cardplayer.ui.tour.TourSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed class Screen {
    data object Player : Screen()
    data object Settings : Screen()
    data class Editor(val uid: String) : Screen()
    /** The player screen, steering the speaker box instead of the phone (Settings → Speaker box → Remote). */
    data object BoxRemote : Screen()
}

/** State of "write this card's data onto the NFC tag". */
sealed class WriteState {
    data object Idle : WriteState()
    data class Waiting(val card: Card) : WriteState()
    data class Done(val card: Card) : WriteState()
    data class Failed(val card: Card, val message: String) : WriteState()
}

/** A line flashed at the bottom of the player; [error] picks the colour. */
data class Notice(val text: String, val error: Boolean = false)

/** Whether cards can be read at all right now. */
enum class NfcState { MISSING, OFF, ON }

/** State of "put this card onto a different NFC tag" (move) or "onto a second tag as well" (copy). */
sealed class MoveState {
    data object Idle : MoveState()
    data class Waiting(val card: Card, val copy: Boolean) : MoveState()
    data class Done(val card: Card, val copy: Boolean) : MoveState()
    data class Failed(val card: Card, val copy: Boolean, val message: String) : MoveState()
}

/** State of "a .boop file someone shared is being opened". */
sealed class ReceiveState {
    data object Idle : ReceiveState()
    data object Unpacking : ReceiveState()
    /** A link shared from another app: fetching its title, picture and songs. */
    data object FetchingLink : ReceiveState()
    data class Failed(val message: String) : ReceiveState()
}

/** A card already in use was tapped while [incoming] waits for a card: replace [existing] with it? */
data class ReplacePrompt(val existing: Card, val incoming: Card)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = BoopBoxApp.get(application)
    val cardRepo get() = app.cards
    val settingsRepo get() = app.settings
    val player get() = app.player

    val cards: StateFlow<List<Card>> = app.cards.cards
    val settings: StateFlow<AppSettings> = app.settings.settings
    val nowPlaying: StateFlow<NowPlaying?> = app.player.nowPlaying
    val busy: StateFlow<Boolean> = app.player.busy

    private val _nfc = MutableStateFlow(NfcState.ON)
    /** Set by MainActivity whenever the phone's NFC adapter changes; the player shows a banner when it is off. */
    val nfc: StateFlow<NfcState> = _nfc.asStateFlow()

    fun setNfcState(state: NfcState) {
        _nfc.value = state
    }

    /** Cards pushed from the computer, waiting for an NFC card (oldest first). */
    val pendingCards: StateFlow<List<Card>> = app.pending.pending

    /**
     * "Save for later" on a waiting card: it is kept as a card of the phone with no NFC card of its own yet
     * ([Card.untagged]). It plays from the Card Shelf and the card list; its editor puts it on a real card.
     */
    fun savePendingForLater(card: Card) {
        _replacePrompt.value = null
        // A card of the grown-up's own counts toward the free limit, as it would when tapped onto a card.
        // Shared .boop cards always land.
        if (!app.pending.isShared(card) && !allowNewCard()) return
        val kept = app.pending.keepWithoutCard(card.uid) ?: return
        // The Card Shelf is Plus: without it, say where the card can be found instead.
        val said = if (plus.value) R.string.msg_saved_for_later else R.string.msg_saved_for_later_list
        _notices.tryEmit(Notice(app.getString(said, kept.displayName(app))))
    }

    fun discardPending(card: Card) {
        _replacePrompt.value = null
        app.pending.discard(card.uid)
        // A card made here and thrown away: the sticker drawn for it goes too.
        if (app.pending.isDraft(card)) StickerStore.delete(app, card.stickerUrl)
        // So does what was recorded for it.
        Recordings.cleanUpAfter(app, card, everyCard())
    }

    /** Every card on the phone and every one waiting for a tap: all that can still point at a recording. */
    private fun everyCard(): List<Card> = app.cards.cards.value + app.pending.pending.value

    /** A recording made in the editor and then recorded again or abandoned: removed, unless a card plays it after all. */
    fun discardTake(uri: String) = Recordings.discardIfUnused(app, uri, everyCard())

    /** The waiting card on screen right now. */
    fun visiblePending(): Card? = pendingCards.value.firstOrNull()

    /** True when [card] (a waiting card) came out of a .boop someone shared, not a computer push. */
    fun isSharedPending(card: Card) = app.pending.isShared(card)

    /** True for a waiting card made from a link shared from another app. */
    fun isLinkPending(card: Card) = app.pending.isLink(card)

    /** True for a waiting card made in the editor here ("Add a card"). */
    fun isDraftPending(card: Card) = app.pending.isDraft(card)

    /** True for the id of a card being made in the editor before any NFC card is tapped for it. */
    fun isDraft(uid: String) = PendingCardRepository.isDraftUid(uid)

    private val _replacePrompt = MutableStateFlow<ReplacePrompt?>(null)
    /** "This card already plays X. Put Y on it instead?" while a card is waiting. */
    val replacePrompt: StateFlow<ReplacePrompt?> = _replacePrompt.asStateFlow()

    /** The used card the grown-up chose to keep; it keeps being re-read while it lies on the phone. */
    private var dismissedReplaceUid: String? = null

    /** "Replace": the waiting card goes onto the used card that was tapped, and plays. */
    fun replaceWithPending(prompt: ReplacePrompt) {
        _replacePrompt.value = null
        val card = app.pending.claim(prompt.existing.uid, prompt.incoming.uid) ?: return
        app.positions.clear(card.uid)
        _notices.tryEmit(Notice(app.getString(R.string.msg_card_set_up, card.displayName(app))))
        app.player.playCard(card)
        tour.signal(TourSignal.CARD_READY)
    }

    /** "Keep": leave the used card as it is, and ignore it until a different card is tapped. */
    fun dismissReplacePrompt() {
        dismissedReplaceUid = _replacePrompt.value?.existing?.uid ?: dismissedReplaceUid
        _replacePrompt.value = null
    }

    private val _receive = MutableStateFlow<ReceiveState>(ReceiveState.Idle)
    /** A shared .boop being unpacked (or one that couldn't be), shown over everything. */
    val receive: StateFlow<ReceiveState> = _receive.asStateFlow()

    fun dismissReceiveError() {
        _receive.value = ReceiveState.Idle
    }

    private val _notices = MutableSharedFlow<Notice>(extraBufferCapacity = 8)

    init {
        // What the speaker box side has to say (paired, a card sent, a card that could not be sent).
        viewModelScope.launch { app.box.notices.collect { (text, error) -> _notices.tryEmit(Notice(text, error)) } }
    }

    /** Everything worth flashing on the player: our own notices, computer pushes, player errors and hints. */
    val notices: Flow<Notice> = merge(
        _notices.asSharedFlow(),
        app.pending.imported.map { Notice(it) },
        app.player.messages,
        Plus.messages.map { Notice(it) }
    )

    // ---- Guided tour

    /** The walk round the app (first run, "you've got Plus", or taken again from Settings → Help). */
    val tour = TourController(application).apply {
        TourPrefs.load(application)
        setContextSource(
            source = {
                TourContext(
                    onPlayer = _screen.value == Screen.Player,
                    onEditor = _screen.value is Screen.Editor,
                    settingsLocked = SettingsLock.isLocked(app.settings.settings.value),
                    hasCards = app.cards.cards.value.isNotEmpty(),
                    plus = Plus.isActive,
                    childLock = app.settings.settings.value.childLock,
                    bedtimeOn = app.settings.settings.value.bedtimeEnabled,
                    shelfOn = app.settings.settings.value.holdLogoToPick
                )
            },
            gearTapsSource = { app.settings.settings.value.gearTaps }
        )
    }

    // ---- BoopBox Plus

    /** True when the paid extras are on. */
    val plus: StateFlow<Boolean> = Plus.active
    val plusPrice: StateFlow<String?> = Plus.price

    private val _paywall = MutableStateFlow<PlusReason?>(null)
    /** The "BoopBox Plus" sheet, and why it opened. */
    val paywall: StateFlow<PlusReason?> = _paywall.asStateFlow()

    fun showPaywall(reason: PlusReason) {
        _paywall.value = reason
    }

    fun dismissPaywall() {
        dismissedPaywallUid = paywallUid
        _paywall.value = null
    }

    /** The tag whose tap opened the sheet; after "Not now" it stays quiet while it lies on the phone. */
    private var paywallUid: String? = null
    private var dismissedPaywallUid: String? = null

    /**
     * True when the grown-up may set up one more card of their own; otherwise the Plus sheet opens.
     * Playing cards that already exist is never limited.
     */
    private fun allowNewCard(tappedUid: String? = null): Boolean {
        if (Plus.canAddCard(app.cards.cards.value.size)) return true
        if (tappedUid != null && tappedUid == dismissedPaywallUid) return false
        paywallUid = tappedUid
        _paywall.value = PlusReason.CARDS
        return false
    }

    private val _screen = MutableStateFlow<Screen>(Screen.Player)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    private val _unknownCard = MutableStateFlow<String?>(null)
    val unknownCard: StateFlow<String?> = _unknownCard.asStateFlow()

    private val _writeState = MutableStateFlow<WriteState>(WriteState.Idle)
    val writeState: StateFlow<WriteState> = _writeState.asStateFlow()

    private val _moveState = MutableStateFlow<MoveState>(MoveState.Idle)
    val moveState: StateFlow<MoveState> = _moveState.asStateFlow()

    fun startMove(card: Card, copy: Boolean) {
        if (copy && !allowNewCard()) return
        _moveState.value = MoveState.Waiting(card, copy)
    }

    fun endMove() {
        _moveState.value = MoveState.Idle
    }

    /** The next tag tapped while a move / copy is waiting becomes the card's (other) home. */
    private fun landMove(mv: MoveState.Waiting, uid: String): MoveState {
        val card = mv.card
        val other = app.cards.get(uid)
        return when {
            uid == card.uid -> MoveState.Failed(card, mv.copy, app.getString(R.string.msg_move_same_card))
            other != null -> MoveState.Failed(card, mv.copy, app.getString(R.string.msg_move_card_in_use, other.displayName(app)))
            else -> {
                val landed = card.copy(uid = uid, createdAt = if (mv.copy) System.currentTimeMillis() else card.createdAt)
                app.cards.upsert(landed)
                if (!mv.copy) {
                    app.positions.get(card.uid)?.let { app.positions.save(uid, it.mediaId, it.positionMs) }
                    app.positions.clear(card.uid)
                    app.cards.delete(card.uid)
                }
                MoveState.Done(landed, mv.copy)
            }
        }
    }

    /** A known card tapped while on the settings screen: ask whether to edit it. */
    private val _editPrompt = MutableStateFlow<Card?>(null)
    val editPrompt: StateFlow<Card?> = _editPrompt.asStateFlow()

    /**
     * The card the grown-up answered "Not now" to. A card left lying on the phone is re-read by
     * reader mode every few seconds, so without this the question would keep coming back.
     * Forgotten when another card is tapped or the screen changes.
     */
    private var dismissedEditUid: String? = null

    fun dismissEditPrompt() {
        dismissedEditUid = _editPrompt.value?.uid ?: dismissedEditUid
        _editPrompt.value = null
    }

    private fun setScreen(screen: Screen) {
        dismissedEditUid = null
        _screen.value = screen
    }

    /** Card data read off a tag tapped in settings, waiting for the editor to pick it up. */
    private val prefills = mutableMapOf<String, Card>()

    private var lastTapUid: String? = null
    private var lastTapAt = 0L

    /**
     * @param shared card definition read from the tag itself (see [CardTag]), if it had one.
     */
    /** [openedApp] = this card brought the app to the front: it's for playing, not for the screen left open. */
    fun onCardTapped(uid: String, shared: Card? = null, openedApp: Boolean = false) {
        val now = System.currentTimeMillis()
        if (uid == lastTapUid && now - lastTapAt < 1500) return
        lastTapUid = uid
        lastTapAt = now

        // The editor is waiting for a tag to move / copy a card onto: this tap is that tag.
        (_moveState.value as? MoveState.Waiting)?.let { mv ->
            _moveState.value = landMove(mv, uid)
            return
        }

        // Tapped from outside the app with settings left open: the child wants it played.
        // The card editor stays put, so unsaved changes there aren't lost.
        if (openedApp && _screen.value == Screen.Settings) {
            _editPrompt.value = null
            setScreen(Screen.Player)
        }

        when (_screen.value) {
            Screen.Settings -> {
                // Grown-up is in settings: a tap means "I want to edit this card", not "play it".
                val known = app.cards.get(uid)
                if (known != null) {
                    // Same card still lying on the phone after "Not now": stay quiet.
                    if (uid == dismissedEditUid) return
                    dismissedEditUid = null
                    _editPrompt.value = known
                } else {
                    if (shared == null && !allowNewCard(uid)) return
                    if (shared != null) prefills[uid] = shared
                    setScreen(Screen.Editor(uid))
                }
                return
            }
            is Screen.Editor -> return
            else -> Unit
        }

        // A different card than the one the grown-up chose to keep: the question may be asked again.
        if (uid != dismissedReplaceUid) dismissedReplaceUid = null
        val local = app.cards.get(uid)
        val waiting = visiblePending()
        when {
            local != null && waiting != null -> {
                // A card already in use, while a card is waiting for one: offer to put the new one on it.
                if (uid != dismissedReplaceUid) _replacePrompt.value = ReplacePrompt(existing = local, incoming = waiting)
            }
            local != null -> {
                _unknownCard.value = null
                app.player.playCard(local)
            }
            shared != null -> {
                // A card someone else wrote: adopt it and play straight away.
                app.cards.upsert(shared)
                _unknownCard.value = null
                _notices.tryEmit(Notice(app.getString(R.string.msg_added_from_card, shared.displayName(app))))
                app.player.playCard(shared)
            }
            else -> {
                // A card pushed from the computer (tools/cardpush.py) is waiting: this card gets it.
                // Shared .boop cards always land; a link shared from another app counts as a card of your own.
                if (waiting != null && !app.pending.isShared(waiting) && !allowNewCard(uid)) return
                val pushed = app.pending.claim(uid, waiting?.uid)
                if (pushed != null) {
                    _unknownCard.value = null
                    _notices.tryEmit(Notice(app.getString(R.string.msg_card_set_up, pushed.displayName(app))))
                    app.player.playCard(pushed)
                    tour.signal(TourSignal.CARD_READY)
                } else {
                    _unknownCard.value = uid
                }
            }
        }
    }

    fun onCardRemoved(uid: String) = app.player.onCardRemoved(uid)

    fun consumePrefill(uid: String): Card? = prefills.remove(uid)

    // ---- links shared from other apps

    /**
     * A link shared from YouTube, Spotify, Audible…: made into a card (title, picture, songs fetched) that waits
     * on the player for a tap, exactly like an opened .boop.
     */
    fun receiveLink(link: String) {
        if (_boopBusy.value) return
        _boopBusy.value = true
        _receive.value = ReceiveState.FetchingLink
        _writeState.value = WriteState.Idle
        _moveState.value = MoveState.Idle
        _editPrompt.value = null
        _replacePrompt.value = null
        _unknownCard.value = null
        setScreen(Screen.Player)
        viewModelScope.launch {
            try {
                app.pending.addLink(SharedLink.toCard(app, link))
            } finally {
                _receive.value = ReceiveState.Idle
                _boopBusy.value = false
            }
        }
    }

    fun noLinkShared() {
        _notices.tryEmit(Notice(app.getString(R.string.msg_no_link_shared), error = true))
    }

    // ---- writing to tags

    fun pendingWriteCard(): Card? = (_writeState.value as? WriteState.Waiting)?.card

    fun startWrite(card: Card) {
        _writeState.value = WriteState.Waiting(card)
    }

    fun onWriteResult(card: Card, result: CardTag.WriteResult) {
        _writeState.value = when (result) {
            CardTag.WriteResult.Ok -> WriteState.Done(card)
            is CardTag.WriteResult.Error -> WriteState.Failed(card, result.message)
        }
    }

    fun endWrite() {
        _writeState.value = WriteState.Idle
    }

    // ---- navigation

    fun dismissUnknownCard() {
        _unknownCard.value = null
    }

    fun openSettings() = setScreen(Screen.Settings)

    private val _debugSettings = MutableStateFlow<Pair<String, Int>?>(null)
    /** Test builds only (MainActivity.handleDebugIntent): the settings section to show and the row to scroll to. */
    val debugSettings: StateFlow<Pair<String, Int>?> = _debugSettings.asStateFlow()

    /** Settings, opened on [section] (a SettingsScreen Section name) scrolled to item [row]. */
    fun openSettingsAt(section: String, row: Int = 0) = debugOpenSettings(section, row)

    fun debugOpenSettings(section: String, row: Int) {
        _debugSettings.value = section to row
        setScreen(Screen.Settings)
    }

    private val _debugEditorScroll = MutableStateFlow<Int?>(null)
    /** Test builds only: how far down (pixels) to scroll the card editor that was asked for. */
    val debugEditorScroll: StateFlow<Int?> = _debugEditorScroll.asStateFlow()

    fun debugOpenEditor(uid: String, scrollPx: Int) {
        // NEW = the editor as "Add a card" opens it, for a card with no NFC card yet.
        if (uid == "NEW") {
            _debugEditorScroll.value = scrollPx
            openNewCard()
            return
        }
        if (app.cards.get(uid) == null) return
        _debugEditorScroll.value = scrollPx
        setScreen(Screen.Editor(uid))
    }

    fun debugEditorScrollDone() {
        _debugEditorScroll.value = null
    }

    private val _debugArtLink = MutableStateFlow<String?>(null)
    /** Test builds only: a link to open the card editor's picture finder on ("Paste a link"). */
    val debugArtLink: StateFlow<String?> = _debugArtLink.asStateFlow()

    fun debugOpenArtLink(link: String) {
        _debugArtLink.value = link
    }

    fun debugArtLinkDone() {
        _debugArtLink.value = null
    }

    /** The request has been acted on: opening settings the normal way must not replay it. */
    fun debugSettingsShown() {
        _debugSettings.value = null
    }

    /**
     * "Add a card": the card is made first, in the editor, under a stand-in id; [saveDraft] then waits for the
     * NFC card it is to live on. (The other way to add one is to open a .boop: [receiveBoop].)
     */
    fun openNewCard() {
        if (!allowNewCard()) return
        _unknownCard.value = null
        _editPrompt.value = null
        setScreen(Screen.Editor(app.pending.newDraftUid()))
    }

    /**
     * The card made in the editor is done: it waits on the player ("hold a card to the phone") and the next
     * new card tapped gets it, exactly like an opened .boop. Its sticker is drawn first, so it lands with the card.
     */
    fun saveDraft(card: Card, source: StickerSource) {
        _writeState.value = WriteState.Idle
        _moveState.value = MoveState.Idle
        _editPrompt.value = null
        _replacePrompt.value = null
        _unknownCard.value = null
        setScreen(Screen.Player)
        viewModelScope.launch {
            val drawn = card.sticker?.let { design ->
                try {
                    withContext(Dispatchers.Default) { StickerStore.write(app, card.uid, StickerRenderer.render(app, source, design).bitmap) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            app.pending.addDraft(if (drawn != null) card.copy(stickerUrl = drawn) else card)
        }
    }

    fun openEditor(uid: String) {
        if (app.cards.get(uid) == null && !allowNewCard()) return
        _unknownCard.value = null
        _editPrompt.value = null
        setScreen(Screen.Editor(uid))
    }

    fun goToPlayer() = setScreen(Screen.Player)

    fun back() {
        _writeState.value = WriteState.Idle
        _moveState.value = MoveState.Idle
        setScreen(
            when (_screen.value) {
                Screen.Player -> Screen.Player
                Screen.Settings -> Screen.Player
                is Screen.Editor -> Screen.Settings
                Screen.BoxRemote -> Screen.Settings
            }
        )
    }

    fun saveCard(card: Card) {
        val before = app.cards.get(card.uid)
        app.cards.upsert(card)
        // Recorded again, or given something else to play: the recording it had goes.
        if (before != null) Recordings.cleanUpAfter(app, before, everyCard())
        // A YouTube card starts downloading as soon as it is saved, so it plays offline from its first tap.
        if (app.settings.value.youtubeAutoCache) app.player.youtubeCache.ensureAsync(card)
    }

    /** Settings, "Card picker": whether these cards' pictures are offered when the logo is held. */
    fun setShowInPicker(uids: Collection<String>, show: Boolean) {
        for (uid in uids) {
            val card = app.cards.get(uid) ?: continue
            if (card.showInPicker != show) app.cards.upsert(card.copy(showInPicker = show))
        }
    }

    /**
     * Draws the sticker a saved card was given in the sticker maker and keeps it as the card's printed face.
     * [source] is what the card says about itself (the editor knows its songs; the stored card alone doesn't).
     */
    fun saveSticker(card: Card, source: StickerSource) {
        val design = card.sticker ?: return
        viewModelScope.launch {
            val url = try {
                withContext(Dispatchers.Default) {
                    StickerStore.write(app, card.uid, StickerRenderer.render(app, source, design).bitmap)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            // The card may have been saved again, or deleted, while the sticker was being drawn.
            val now = app.cards.get(card.uid)
            if (now == null) {
                StickerStore.delete(app, url)
                return@launch
            }
            app.cards.upsert(now.copy(stickerUrl = url))
            if (now.stickerUrl != url) StickerStore.delete(app, now.stickerUrl)
        }
    }

    fun deleteCard(uid: String) {
        val card = app.cards.get(uid)
        StickerStore.delete(app, card?.stickerUrl)
        app.cards.delete(uid)
        app.positions.clear(uid)
        // What was recorded for it goes too, unless another card (a copy on a second tag) plays it.
        if (card != null) Recordings.cleanUpAfter(app, card, everyCard())
    }

    fun playNow(card: Card) {
        setScreen(Screen.Player)
        app.player.playCard(card, tapped = false)
    }

    /** The back gesture on the player screen. */
    fun playerBack() = app.player.backToHome()

    /** Plays [card] from a chosen chapter / track (the editor's "play from here"). */
    fun playFrom(card: Card, mediaId: String?, positionMs: Long) {
        setScreen(Screen.Player)
        app.player.playCardFrom(card, mediaId, positionMs)
    }

    /** Where a "continue where it left off" card stopped, if anywhere. */
    fun savedPosition(uid: String): SavedPosition? = app.positions.get(uid)

    /** "Start over": forget where the card stopped. */
    fun clearPosition(uid: String) = app.positions.clear(uid)

    fun updateSettings(transform: (AppSettings) -> AppSettings) = app.settings.update(transform)

    /** The reason an operation failed, in words for a notice. */
    private fun errorText(e: Exception): String = e.message ?: app.getString(R.string.msg_something_went_wrong)

    // ---- .boop files

    private val _boopBusy = MutableStateFlow(false)
    /** True while a .boop is being packed or unpacked (songs can be big). */
    val boopBusy: StateFlow<Boolean> = _boopBusy.asStateFlow()

    /** Packs [card] into a .boop in the cache and hands it to [onReady] (on the main thread). */
    fun exportBoop(card: Card, onReady: (File) -> Unit) {
        if (_boopBusy.value) return
        _boopBusy.value = true
        _notices.tryEmit(Notice(app.getString(R.string.msg_boop_packing, card.displayName(app))))
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val dir = File(app.cacheDir, "boop-out").apply { deleteRecursively(); mkdirs() }
                    File(dir, BoopFile.fileNameFor(app, card)).also { BoopFile.export(app, card, it) }
                }
                onReady(file)
            } catch (e: Exception) {
                _notices.tryEmit(Notice(app.getString(R.string.msg_boop_make_failed, errorText(e)), error = true))
            } finally {
                _boopBusy.value = false
            }
        }
    }

    // ---- the speaker box

    private val _boxProgress = MutableStateFlow<Float?>(null)
    /** How far a card is on its way to the speaker box, 0..1; null = nothing is being sent. */
    val boxProgress: StateFlow<Float?> = _boxProgress.asStateFlow()

    /** The BoopBox speaker box this phone is paired with (see [BoxManager]). */
    val box: BoxManager get() = app.box

    fun openBoxRemote() = setScreen(Screen.BoxRemote)

    /** Starts [card] on the speaker box (the remote's card shelf). */
    fun playOnBox(card: Card) = app.box.playCard(card)

    /** What the box is playing, in the player screen's own terms; null = nothing (or the box is not in reach). */
    val boxNowPlaying: StateFlow<NowPlaying?> = combine(app.box.state, app.box.connected, app.box.sending, app.cards.cards, app.box.books) { state, connected, sending, cards, books ->
        if (state == null || !state.loaded || (!connected && sending == null)) null
        else {
            val card = cards.firstOrNull { it.uid.equals(state.playingUid, ignoreCase = true) } ?: Card(uid = state.playingUid)
            val chapter = card.chapters.getOrNull(state.index)?.takeIf { state.count == card.chapters.size }
            val title = card.playlist.getOrNull(state.index)?.title?.takeIf { it.isNotBlank() }
                ?: chapter?.title?.takeIf { it.isNotBlank() }
                ?: card.displayName(app)
            // The song's own picture, as on the phone: by the name the card keeps it under (a playlist's song by
            // its file, a chapter by where it starts; for a folder, the file the box's song was made from).
            val mark = books.marks.entries.firstOrNull { it.key.equals(card.uid, ignoreCase = true) }?.value?.getOrNull(state.index)
            val artKey = card.playlist.getOrNull(state.index)?.uri
                ?: chapter?.artKey
                ?: mark?.let { m -> m.mediaId.takeIf { it in card.trackArt } ?: "ch:${m.startMs}".takeIf { it in card.trackArt } }
            NowPlaying(
                card = card,
                title = title,
                artworkUrl = artKey?.let { card.trackArt[it] } ?: card.artworkUrl.takeIf { card.audiobook },
                isExternal = false,
                isPlaying = !state.paused,
                isLoading = state.waiting,
                positionMs = state.positionSec * 1000L,
                durationMs = state.durationSec * 1000L,
                trackSeed = if (artKey != null) card.uid + artKey else "${card.uid}#${state.index}",
                trackIndex = state.index,
                trackCount = state.count.coerceAtLeast(1)
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Copies [card]'s songs to the paired speaker box now (the box also asks for a card by itself when it is tapped on it). */
    fun sendToBox(card: Card) {
        if (_boxProgress.value != null) return
        _boxProgress.value = 0f
        _notices.tryEmit(Notice(app.getString(R.string.msg_box_sending, card.displayName(app))))
        viewModelScope.launch {
            val progress = launch { app.box.sending.collect { _boxProgress.value = it?.progress ?: 0f } }
            try {
                app.box.sendCard(card)  // says so itself when it is done
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.tryEmit(Notice(app.getString(R.string.msg_box_failed, errorText(e)), error = true))
            } finally {
                progress.cancel()
                _boxProgress.value = null
            }
        }
    }

    /**
     * The card's sticker as a picture to print, handed to [onReady] (on the main thread): the sticker as it stands
     * in the editor ([source] is what the card says about itself there), or the finished one that came with the
     * card. The .png carries its size, so printed at 100% it is as big as an NFC card (see [StickerPng]).
     */
    fun exportSticker(card: Card, source: StickerSource, onReady: (File) -> Unit) {
        if (_boopBusy.value) return
        _boopBusy.value = true
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.Default) {
                    val came = card.stickerIfThere()?.takeIf { card.sticker == null }?.let { Uri.parse(it).path }?.let { BitmapFactory.decodeFile(it) }
                    val sticker = came ?: StickerRenderer.render(app, source, card.sticker ?: StickerDesign()).bitmap
                    val dir = File(app.cacheDir, "boop-out").apply { deleteRecursively(); mkdirs() }
                    File(dir, BoopFile.fileNameFor(app, card).substringBeforeLast('.') + " sticker.png").also { it.writeBytes(StickerPng.encode(sticker)) }
                }
                onReady(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.tryEmit(Notice(app.getString(R.string.msg_sticker_failed, errorText(e)), error = true))
            } finally {
                _boopBusy.value = false
            }
        }
    }

    /**
     * Every card's sticker at once, handed to [onReady] (on the main thread) with its mime type: a .zip of
     * card-sized PNGs, or ([forPrint]) a PDF with the stickers laid out side by side on the page, ready to print
     * at 100% and cut out. Cards go in [cards]' order.
     */
    fun exportStickerPack(cards: List<Card>, forPrint: Boolean, onReady: (File, String) -> Unit) {
        if (_boopBusy.value || cards.isEmpty()) return
        _boopBusy.value = true
        _notices.tryEmit(Notice(app.resources.getQuantityString(R.plurals.msg_sticker_pack_making, cards.size, cards.size)))
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.Default) {
                    val pictures = StickerRenderer.coilPictures(app)
                    val dir = StickerPack.outDir(app)
                    val name = app.getString(R.string.sticker_pack_file_name)
                    // One sticker at a time: a whole shelf of them at full size would not fit in memory.
                    val next: suspend (Int) -> android.graphics.Bitmap? = { i ->
                        try {
                            StickerPack.stickerFor(app, cards[i], pictures)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (forPrint) {
                        val paper = StickerPack.paperFor(app.resources.configuration.locales[0])
                        File(dir, "$name.pdf").also { StickerPack.writePdf(it, paper, cards.size, next) }
                    } else {
                        File(dir, "$name.zip").also { StickerPack.writeZip(it, StickerPack.fileNames(app, cards), next) }
                    }
                }
                onReady(file, if (forPrint) StickerPack.MIME_PDF else StickerPack.MIME_ZIP)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.tryEmit(Notice(app.getString(R.string.msg_sticker_failed, errorText(e)), error = true))
            } finally {
                _boopBusy.value = false
            }
        }
    }

    /** Copies a .boop already packed by [exportBoop] to a place the grown-up picked. */
    fun saveBoopTo(file: File, target: Uri) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    app.contentResolver.openOutputStream(target)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                        ?: throw IllegalStateException(app.getString(R.string.msg_cant_write_there))
                }
                _notices.tryEmit(Notice(app.getString(R.string.msg_saved_file, file.name)))
            } catch (e: Exception) {
                _notices.tryEmit(Notice(app.getString(R.string.msg_save_failed, errorText(e)), error = true))
            }
        }
    }

    /**
     * A .boop someone shared was opened (from WhatsApp, email, Files… or "Load a .boop" in settings): unpack it
     * and show "hold a card to the phone" on the player, whatever the grown-up was doing.
     */
    fun receiveBoop(uri: Uri) {
        if (_boopBusy.value) return
        _boopBusy.value = true
        _receive.value = ReceiveState.Unpacking
        _writeState.value = WriteState.Idle
        _moveState.value = MoveState.Idle
        _editPrompt.value = null
        _replacePrompt.value = null
        _unknownCard.value = null
        setScreen(Screen.Player)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { BoopFile.load(app, uri, app.pending) }
                _receive.value = ReceiveState.Idle
            } catch (e: Exception) {
                _receive.value = ReceiveState.Failed(errorText(e))
            } finally {
                _boopBusy.value = false
            }
        }
    }

    /**
     * Songs, an audiobook (M4B / M4A…) or videos shared from another app: copied into the app and made into a
     * card that waits on the player for a tap, like a shared link.
     */
    fun receiveMedia(uris: List<Uri>) {
        if (uris.isEmpty() || _boopBusy.value) return
        _boopBusy.value = true
        _receive.value = ReceiveState.Unpacking
        _writeState.value = WriteState.Idle
        _moveState.value = MoveState.Idle
        _editPrompt.value = null
        _replacePrompt.value = null
        _unknownCard.value = null
        setScreen(Screen.Player)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { SharedMedia.load(app, uris, app.pending) }
                _receive.value = ReceiveState.Idle
            } catch (e: Exception) {
                _receive.value = ReceiveState.Failed(errorText(e))
            } finally {
                _boopBusy.value = false
            }
        }
    }

    // ---- whole-phone backup

    /** A backup being saved or put back: which, and how far in (0..100; null = can't tell). */
    data class BackupProgress(val restoring: Boolean, val percent: Int?)

    private val _backupProgress = MutableStateFlow<BackupProgress?>(null)
    /** Null while no backup is being saved or restored. */
    val backupProgress: StateFlow<BackupProgress?> = _backupProgress.asStateFlow()

    /** Feeds [_backupProgress], only when the whole percent changes (the copy reports every 64 KB). */
    private fun backupProgressTo(restoring: Boolean) = Backup.Progress { done, total ->
        val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else null
        val now = BackupProgress(restoring, percent)
        if (_backupProgress.value != now) _backupProgress.value = now
    }

    /** Writes every card, the settings, positions, Yoto sign-in and the library into [target]. */
    fun exportBackup(target: Uri) {
        if (_boopBusy.value) return
        _boopBusy.value = true
        _backupProgress.value = BackupProgress(restoring = false, percent = null)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    app.contentResolver.openOutputStream(target)?.use { Backup.export(app, it, backupProgressTo(restoring = false)) }
                        ?: throw IllegalStateException(app.getString(R.string.msg_cant_write_there))
                }
                _notices.tryEmit(Notice(app.getString(R.string.msg_backup_saved)))
            } catch (e: Exception) {
                _notices.tryEmit(Notice(app.getString(R.string.msg_backup_failed, errorText(e)), error = true))
            } finally {
                _backupProgress.value = null
                _boopBusy.value = false
            }
        }
    }

    /** Replaces this phone's cards and settings with a backup's, then reloads everything. */
    fun importBackup(uri: Uri) {
        if (_boopBusy.value) return
        _boopBusy.value = true
        _backupProgress.value = BackupProgress(restoring = true, percent = null)
        viewModelScope.launch {
            try {
                app.player.stop()
                val count = withContext(Dispatchers.IO) {
                    val size = Backup.sizeOf(app, uri.toString())
                    app.contentResolver.openInputStream(uri)?.use { Backup.import(app, it, size, backupProgressTo(restoring = true)) }
                        ?: throw IllegalStateException(app.getString(R.string.msg_cant_open_file))
                }
                app.cards.reload()
                app.settings.reload()
                app.positions.reload()
                app.player.yoto.reloadTokens()
                _notices.tryEmit(Notice(app.resources.getQuantityString(R.plurals.msg_restored_cards, count, count)))
            } catch (e: Exception) {
                _notices.tryEmit(Notice(app.getString(R.string.msg_restore_failed, errorText(e)), error = true))
            } finally {
                _backupProgress.value = null
                _boopBusy.value = false
            }
        }
    }
}
