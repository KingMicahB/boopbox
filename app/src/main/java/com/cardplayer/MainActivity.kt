package com.cardplayer

import android.Manifest
import android.app.ActivityManager
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.util.Rational
import android.view.KeyEvent
import com.cardplayer.playback.PlayerController
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import com.cardplayer.nfc.CardTag
import com.cardplayer.data.liftModeOrNull
import com.cardplayer.data.SharedMedia
import kotlin.concurrent.thread
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.cardplayer.diag.DiagLog
import com.cardplayer.nfc.NfcReader
import com.cardplayer.ui.AppRoot
import com.cardplayer.ui.theme.BoopBoxTheme
import com.cardplayer.util.FirstRun

class MainActivity : ComponentActivity(), PlayerController.ActivityHooks {

    private val viewModel: MainViewModel by viewModels()
    private var nfcReader: NfcReader? = null

    /**
     * When the app last came to the front, and whether a card has been seen since. A card that opened the app
     * (its launch link starts us like the home-screen icon, then reader mode finds it on the phone) is a play tap,
     * whatever grown-up screen was left open.
     */
    @Volatile
    private var resumedAt = 0L

    @Volatile
    private var cardSeenSinceResume = true

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        BoopBoxApp.get(this).player.mainTaskId = taskId
        BoopBoxApp.get(this).player.hooks = this

        nfcReader = NfcReader(
            activity = this,
            onTag = { uid, tag -> handleTag(uid, tag, ndefFromIntent = null) },
            onTagRemoved = { uid -> runOnUiThread { viewModel.onCardRemoved(uid) } },
            wantRemovalEvents = { uid ->
                val card = viewModel.cardRepo.get(uid)
                val s = viewModel.settings.value
                (card?.removedMode(s) ?: liftModeOrNull(s.cardRemovedOverride) ?: s.cardRemovedMode) != "nothing"
            }
        )

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            BoopBoxTheme(themeMode = settings.themeMode) {
                AppRoot(
                    viewModel = viewModel,
                    setImmersive = ::applyImmersive,
                    setKeepScreenOn = ::setKeepScreenOn,
                    setChildLock = ::setChildLock
                )
                // The speaker box could not use the Wi-Fi here: ask for its password, wherever the app is.
                com.cardplayer.ui.settings.BoxWifiPopup(BoopBoxApp.get(this@MainActivity).box)
            }
        }

        // Pairing with a speaker box: the phone can only answer the box's reader like a card while it is not
        // reading cards itself.
        lifecycleScope.launch {
            BoopBoxApp.get(this@MainActivity).box.pairing.collect { pairing ->
                if (pairing) nfcReader?.disable() else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) nfcReader?.enable()
            }
        }

        handleNfcIntent(intent)
        // Only on a real launch: a recreated activity would unpack the same .boop a second time.
        if (savedInstanceState == null) {
            handleBoopIntent(intent)
            handleDebugIntent(intent)
        }
        requestNotificationPermissionIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNfcIntent(intent)
        handleBoopIntent(intent)
        handleDebugIntent(intent)
    }

    /**
     * Test builds only, for screenshots (adb can't tap on every phone):
     * `adb shell am start -n <package>/com.cardplayer.MainActivity --es debug_settings LOOK --ei debug_scroll 4`
     * opens that settings section (HOME = the section tiles, ADD = those with the "Add a card" sheet up) scrolled to that row;
     * `--es debug_editor NEW` opens the editor for a new card, as "Add a card" does;
     * `--es debug_editor <card uid> --ei debug_scroll 900` opens that card's editor, scrolled that many pixels down;
     * with `--es debug_art_link <link>` its picture finder opens too, on "Paste a link" with that link in.
     * The Play build ignores both.
     */
    private fun handleDebugIntent(intent: Intent?) {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        // `--es debug_box_pair C7D8,<secret hex>,B4:BF:E9:DD:C7:DA` pairs with a speaker box as a tap on it would;
        // `--es debug_box_send <card uid>` sends that card to it; `--es debug_box_say next` (play, pause, prev, stop).
        intent?.getStringExtra("debug_box_pair")?.split(',')?.takeIf { it.size == 3 }?.let { (id, secret, address) ->
            intent.removeExtra("debug_box_pair")
            BoopBoxApp.get(this).box.onPaired(com.cardplayer.device.PairedBox(id, secret, address))
        }
        intent?.getStringExtra("debug_box_send")?.let { uid ->
            intent.removeExtra("debug_box_send")
            viewModel.cardRepo.get(uid)?.let { viewModel.sendToBox(it) }
        }
        intent?.getStringExtra("debug_box_say")?.let { what ->
            intent.removeExtra("debug_box_say")
            val box = BoopBoxApp.get(this).box
            when (what) {
                "next" -> box.next()
                "prev" -> box.previous()
                "stop" -> box.stop()
                else -> box.playPause()
            }
        }
        intent?.getStringExtra("debug_editor")?.let { uid ->
            val px = intent.getIntExtra("debug_scroll", 0)
            intent.removeExtra("debug_editor")
            viewModel.debugOpenEditor(uid, px)
            intent.getStringExtra("debug_art_link")?.let { link ->
                intent.removeExtra("debug_art_link")
                viewModel.debugOpenArtLink(link)
            }
            return
        }
        val section = intent?.getStringExtra("debug_settings") ?: return
        val row = intent.getIntExtra("debug_scroll", 0)
        // Once only: the intent stays with the activity, and would ask again after a rotation.
        intent.removeExtra("debug_settings")
        viewModel.debugOpenSettings(section, row)
    }

    /** NFC switched on or off while we are on screen (quick-settings tile): keep the banner honest. */
    private val nfcStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = publishNfcState()
    }

    private fun publishNfcState() {
        val reader = nfcReader
        viewModel.setNfcState(
            when {
                reader == null || !reader.isAvailable -> NfcState.MISSING
                !reader.isEnabled -> NfcState.OFF
                else -> NfcState.ON
            }
        )
    }

    /**
     * The phone's volume keys obey the volume limit too. On the toddler screen they are always ours
     * (it draws its own volume bars, and the system slider must not pop up over it); on the grown-up
     * screens only while a limit is set.
     */
    private fun ownsVolumeKeys(): Boolean =
        viewModel.screen.value == Screen.Player || BoopBoxApp.get(this).player.volumeCapActive()

    private fun isVolumeKey(keyCode: Int) =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isVolumeKey(keyCode) && ownsVolumeKeys()) {
            val player = BoopBoxApp.get(this).player
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) player.volumeUp() else player.volumeDown()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        // Swallow the release too, or the system volume panel still shows for it.
        if (isVolumeKey(keyCode) && ownsVolumeKeys()) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        resumedAt = SystemClock.elapsedRealtime()
        cardSeenSinceResume = false
        DiagLog.log("APP", "in front")
        if (!BoopBoxApp.get(this).box.pairing.value) nfcReader?.enable()
        BoopBoxApp.get(this).box.retry()
        publishNfcState()
        ContextCompat.registerReceiver(
            this,
            nfcStateReceiver,
            IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )
        BoopBoxApp.get(this).player.applyVolumeCap()
        thread { BoopBoxApp.get(this).pending.importInbox() }
        // Keep podcast cards current: re-fetch feeds and download the newest episodes (throttled).
        BoopBoxApp.get(this).let {
            it.player.podcastCache.refreshAllAsync(it.cards.cards.value, it.settings.value.podcastAutoDownload)
            it.player.refreshYotoAsync(it.cards.cards.value)
            it.player.youtubeCache.refreshAllAsync(it.cards.cards.value, it.settings.value.youtubeAutoCache)
        }
    }

    override fun onPause() {
        DiagLog.log("APP", "in background")
        nfcReader?.disable()
        try {
            unregisterReceiver(nfcStateReceiver)
        } catch (_: Exception) {
        }
        super.onPause()
    }

    override fun onDestroy() {
        val player = BoopBoxApp.get(this).player
        if (player.hooks === this) player.hooks = null
        super.onDestroy()
    }

    /**
     * Child lock = Android screen pinning. Home, Back and Recents stop working until unpinned.
     * Android asks the user to confirm the first pin; unpinning from inside the app is silent.
     */
    override fun setChildLock(on: Boolean) {
        try {
            val am = getSystemService(ActivityManager::class.java)
            val pinned = am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
            if (on && !pinned) startLockTask()
            if (!on && pinned) stopLockTask()
        } catch (_: Exception) {
        }
    }

    override fun isChildLocked(): Boolean = try {
        getSystemService(ActivityManager::class.java).lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    } catch (_: Exception) {
        false
    }

    /** Shrink to a PiP bubble so Android still counts us as visible while another app opens. */
    override fun enterPip(): Boolean = try {
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(1, 1))
            .build()
        enterPictureInPictureMode(params)
    } catch (_: Exception) {
        false
    }

    /** A card tapped while the app was closed launches us with the tag in the intent. */
    private fun handleNfcIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action != NfcAdapter.ACTION_TECH_DISCOVERED &&
            action != NfcAdapter.ACTION_TAG_DISCOVERED &&
            action != NfcAdapter.ACTION_NDEF_DISCOVERED
        ) return
        @Suppress("DEPRECATION")
        val tag: Tag? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        } else {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        }
        val uid = tag?.let { NfcReader.uidOf(it) } ?: return
        DiagLog.log("NFC", "tap $uid from outside the app ($action)")
        @Suppress("DEPRECATION")
        val ndef: NdefMessage? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)?.firstOrNull()
        } else {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)?.firstOrNull() as? NdefMessage
        }
        thread {
            handleTag(uid, tag, ndefFromIntent = ndef)
            nfcReader?.watch(uid, tag)
        }
    }

    /**
     * Runs on a background thread (tag I/O is slow). Either writes a pending card onto the tag,
     * or reads any shared card data off it, then hands the tap to the view model.
     */
    private fun handleTag(uid: String, tag: Tag, ndefFromIntent: NdefMessage?) {
        val pending = viewModel.pendingWriteCard()
        if (pending != null) {
            val result = CardTag.write(this, tag, pending)
            runOnUiThread { viewModel.onWriteResult(pending, result) }
            return
        }
        // Only bother reading the tag's data when we don't already know this card.
        val isNew = viewModel.cardRepo.get(uid) == null
        val message = if (!isNew) null else (ndefFromIntent ?: CardTag.readMessage(tag))
        // A BoopBox-shared card, or a real Yoto card (plays from the yoto.io link on its tag).
        val shared = CardTag.decode(message, uid) ?: CardTag.yotoCard(message, uid)
        val openedApp = !cardSeenSinceResume && SystemClock.elapsedRealtime() - resumedAt < LAUNCH_TAP_WINDOW_MS
        cardSeenSinceResume = true
        runOnUiThread { viewModel.onCardTapped(uid, shared, openedApp) }
        // Self-healing, after the tap is handed over so playback doesn't wait on it: a blank card gets the BoopBox
        // launch link, and a card whose link names an old package (or none) is fixed, so a tap opens the app from anywhere.
        // Once per card per run of the app: touching the tag on every tap makes some phones (Xiaomi) lose a card that
        // is still lying there, which stops playback as if it had been lifted. A fresh run checks again, so a tag
        // wiped or rewritten since is still put right.
        if (uid in checkedThisRun) return
        val current = if (isNew) message else (ndefFromIntent ?: CardTag.readMessage(tag))
        val wrote = CardTag.heal(tag, current)
        // Done with this card if it was written, or read fine and needs nothing (right link, someone else's tag, too
        // small). A blank or unreadable tag that couldn't be written is tried again next tap.
        if (wrote || (current != null && current.records.any { it.tnf != NdefRecord.TNF_EMPTY })) checkedThisRun += uid
    }

    /**
     * A .boop file opened from another app (WhatsApp, email, Files, a link…) or shared to BoopBox:
     * unpack it and ask for a card. The `boopbox://` link from the Yoto sign-in page is not one.
     */
    private fun handleBoopIntent(intent: Intent?) {
        // A link shared as text (YouTube, Spotify, Audible…). The share text often wraps it in a sentence.
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val link = Regex("""(https?://|spotify:)\S+""").find(text)?.value?.trimEnd('.', ',', ')', '"', '\'')
            when {
                link == null -> viewModel.noLinkShared()
                Uri.parse(link).path?.endsWith(".boop") == true -> viewModel.receiveBoop(Uri.parse(link))
                else -> viewModel.receiveLink(link)
            }
            return
        }
        // Songs, an audiobook or videos shared from Files, WhatsApp, Drive…: they become a new card.
        val streams: List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        if (streams.isNotEmpty() && streams.all { SharedMedia.isMedia(this, it, intent?.type) }) {
            viewModel.receiveMedia(streams)
            return
        }
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme in setOf("content", "file", "http", "https") }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> streams.firstOrNull()
            else -> null
        }
        if (uri != null) viewModel.receiveBoop(uri)
    }

    private fun requestNotificationPermissionIfNeeded() {
        // On the first launch the permission setup screen asks for it, along with everything else.
        if (!FirstRun.permissionsDone(this)) return
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun applyImmersive(immersive: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (immersive) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun setKeepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private companion object {
        /** Cards whose tag [CardTag.heal] has checked since the app process started (outlives the activity). */
        val checkedThisRun: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** A card seen this soon after the app comes to the front is the card that opened it. */
        const val LAUNCH_TAP_WINDOW_MS = 4000L
    }
}
