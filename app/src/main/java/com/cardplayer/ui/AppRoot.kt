package com.cardplayer.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import com.cardplayer.R
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.cardplayer.ui.settings.SettingsLock
import com.cardplayer.ui.tour.LocalTourRegistry
import com.cardplayer.ui.tour.Guides
import com.cardplayer.ui.tour.TourActions
import com.cardplayer.ui.tour.TourOverlay
import com.cardplayer.ui.tour.TourPlace
import com.cardplayer.ui.tour.TourPrefs
import com.cardplayer.ui.tour.TourRegistry
import com.cardplayer.ui.tour.TourSignal
import com.cardplayer.util.FirstRun
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cardplayer.MainViewModel
import com.cardplayer.Screen
import com.cardplayer.ui.settings.CardEditorScreen
import com.cardplayer.ui.settings.SettingsScreen

@Composable
fun AppRoot(
    viewModel: MainViewModel,
    setImmersive: (Boolean) -> Unit,
    setKeepScreenOn: (Boolean) -> Unit,
    setChildLock: (Boolean) -> Unit
) {
    val screen by viewModel.screen.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val isPlayer = screen == Screen.Player
    val pending by viewModel.pendingCards.collectAsStateWithLifecycle()
    val receive by viewModel.receive.collectAsStateWithLifecycle()
    val replacePrompt by viewModel.replacePrompt.collectAsStateWithLifecycle()
    val nfc by viewModel.nfc.collectAsStateWithLifecycle()

    LaunchedEffect(isPlayer) { setImmersive(isPlayer) }
    LaunchedEffect(isPlayer, settings.keepScreenOn) { setKeepScreenOn(isPlayer && settings.keepScreenOn) }
    // Child lock: pin the app whenever the toddler screen is showing and the lock is on.
    // Turning the setting off unpins; the grown-up screens stay pinned (the gear still works).
    LaunchedEffect(isPlayer, settings.childLock) {
        if (settings.childLock) {
            if (isPlayer) setChildLock(true)
        } else {
            setChildLock(false)
        }
    }

    BackHandler(enabled = !isPlayer) { viewModel.back() }
    val saveable = rememberSaveableStateHolder()
    // Back on the player: the next trip into settings starts at its home page again.
    LaunchedEffect(isPlayer) { if (isPlayer) saveable.removeState("settings") }

    // First launch: walk through every permission before anything else. Cards shared meanwhile wait behind it.
    val context = LocalContext.current
    var setupDone by rememberSaveable { mutableStateOf(FirstRun.permissionsDone(context)) }
    if (!setupDone) {
        PermissionSetupScreen(nfc = nfc) {
            FirstRun.markPermissionsDone(context)
            setupDone = true
        }
        return
    }

    val tourRegistry = remember { TourRegistry() }
    val tour = viewModel.tour
    val running by tour.running.collectAsStateWithLifecycle()
    val cards by viewModel.cards.collectAsStateWithLifecycle()
    tourRegistry.active = running?.step?.target

    // First launch, nothing set up yet: "New to BoopBox?", which offers the first-card guide or the way to the guides
    // in Help. The only guide that ever starts by itself, and only once; every other guide is started from Help.
    LaunchedEffect(Unit) {
        if (!TourPrefs.firstRunOffered(context)) {
            TourPrefs.setFirstRunOffered(context)
            // Someone already using BoopBox before the guides existed doesn't need the welcome.
            if (cards.isEmpty() && tour.running.value == null) tour.start(Guides.FIND)
        }
    }
    // The screen changing is what "open settings", "tap a card" and the like wait for.
    LaunchedEffect(screen) {
        tour.signal(
            when (screen) {
                Screen.Settings -> TourSignal.SETTINGS
                is Screen.Editor -> TourSignal.EDITOR
                else -> TourSignal.PLAYER
            }
        )
    }
    // A card made here or shared from another app is waiting for an NFC card.
    val firstWaiting = pending.firstOrNull()
    LaunchedEffect(firstWaiting) {
        if (firstWaiting != null && (viewModel.isDraftPending(firstWaiting) || viewModel.isLinkPending(firstWaiting))) tour.signal(TourSignal.PENDING)
    }
    // A step that was skipped to (or gone back to) may live on another screen: go there.
    val step = running?.step
    LaunchedEffect(step?.id, running?.guide?.id) {
        when (step?.place) {
            TourPlace.Player -> if (screen != Screen.Player && screen !is Screen.Editor) viewModel.goToPlayer()
            TourPlace.SettingsHome, is TourPlace.Section ->
                if (screen == Screen.Player && !SettingsLock.isLocked(settings)) viewModel.openSettings()
            TourPlace.Editor -> if (screen !is Screen.Editor) {
                val card = cards.maxByOrNull { it.lastPlayedAt } ?: cards.firstOrNull()
                if (card != null) viewModel.openEditor(card.uid)
            }
            else -> Unit
        }
    }

    CompositionLocalProvider(LocalTourRegistry provides tourRegistry) {
    Box(Modifier.fillMaxSize()) {
        when (val s = screen) {
            Screen.Player -> Box {
                PlayerScreen(viewModel)
                // A card pushed from the computer or shared as a .boop is waiting: its own screen, on top of the player.
                pending.firstOrNull()?.let { card ->
                    PendingCardScreen(
                        card = card,
                        position = pending.indexOf(card) + 1,
                        total = pending.size,
                        shared = viewModel.isSharedPending(card),
                        fromLink = viewModel.isLinkPending(card),
                        made = viewModel.isDraftPending(card),
                        pixelArt = settings.pixelArt,
                        replace = replacePrompt,
                        onReplace = { viewModel.replaceWithPending(it) },
                        onKeep = { viewModel.dismissReplacePrompt() },
                        onSaveForLater = { viewModel.savePendingForLater(card) },
                        onRemove = { viewModel.discardPending(card) }
                    )
                }
                // A shared .boop being unpacked (or one that couldn't be opened): on top of everything.
                ReceivingOverlay(receive, onDismiss = { viewModel.dismissReceiveError() })
            }
            // Held across screens so coming back from the editor lands in the same section (and scroll spot), not settings home.
            Screen.Settings -> saveable.SaveableStateProvider("settings") { SettingsScreen(viewModel) }
            // Keyed so editing a different card (e.g. after a move) starts the editor's state afresh.
            is Screen.Editor -> key(s.uid) { CardEditorScreen(viewModel, s.uid) }
            // The same player screen, with every touch going to the speaker box.
            Screen.BoxRemote -> PlayerScreen(viewModel, remote = true)
        }

        running?.let { r ->
            TourOverlay(
                running = r,
                total = tour.total(r),
                registry = tourRegistry,
                actions = TourActions(
                    next = { tour.next() },
                    skip = { tour.skip() },
                    back = { tour.previous() },
                    skipPart = { tour.skipPart() },
                    // Closed half way: say where it can be found again.
                    end = {
                        tour.finish()
                        Toast.makeText(context, R.string.tour_closed, Toast.LENGTH_LONG).show()
                    },
                    choose = { tour.choose(it) },
                    getPlus = {
                        tour.finish()
                        viewModel.showPaywall(r.guide.plusReason)
                    }
                )
            )
        }
    }
    }

    // "BoopBox Plus": opened by the card limit or a Plus setting, over whichever screen is showing.
    val paywall by viewModel.paywall.collectAsStateWithLifecycle()
    val plusPrice by viewModel.plusPrice.collectAsStateWithLifecycle()
    paywall?.let { PlusDialog(reason = it, price = plusPrice, onDismiss = { viewModel.dismissPaywall() }) }

}
