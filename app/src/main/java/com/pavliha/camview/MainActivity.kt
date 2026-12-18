package com.pavliha.camview

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity(), SurfaceHolder.Callback, StreamSession.Callback {

    private class Action(val label: String, val perform: () -> Unit)

    private sealed interface Screen {
        data class Busy(val title: String, val detail: String = "") : Screen
        class Message(
            val icon: Int,
            val title: String,
            val body: String,
            val primary: Action,
            val secondary: Action? = null,
            val searching: Boolean = false,
        ) : Screen
        data class Password(val error: String? = null) : Screen
        data object Live : Screen
    }

    private sealed interface Setup {
        data object NeedPermission : Setup
        data class TetherFailed(val reason: String) : Setup
        data class Unsupported(val adapter: Tethering.Adapter) : Setup
    }

    private fun <T : View> view(id: Int) = lazy(LazyThreadSafetyMode.NONE) { findViewById<T>(id) }

    private val root: FrameLayout by view(R.id.root)
    private val video: SurfaceView by view(R.id.video)
    private val appTitle: View by view(R.id.appTitle)
    private val livePill: View by view(R.id.livePill)
    private val recPill: View by view(R.id.recPill)
    private val recDot: View by view(R.id.recDot)
    private val recText: TextView by view(R.id.recText)
    private val settingsButton: View by view(R.id.settingsButton)
    private val stats: TextView by view(R.id.stats)
    private val busyPanel: View by view(R.id.busyPanel)
    private val busyTitle: TextView by view(R.id.busyTitle)
    private val busyDetail: TextView by view(R.id.busyDetail)
    private val controls: LinearLayout by view(R.id.controls)
    private val thumbSlot: View by view(R.id.thumbSlot)
    private val controlsSpacer: View by view(R.id.controlsSpacer)
    private val lastRecordingView: ImageView by view(R.id.lastRecording)
    private val recordButton: ImageButton by view(R.id.recordButton)
    private val noticeView: TextView by view(R.id.notice)
    private val messageCard: View by view(R.id.messageCard)
    private val messageIcon: ImageView by view(R.id.messageIcon)
    private val messageTitle: TextView by view(R.id.messageTitle)
    private val messageBody: TextView by view(R.id.messageBody)
    private val searchingRow: View by view(R.id.searchingRow)
    private val messagePrimary: Button by view(R.id.messagePrimary)
    private val messageSecondary: Button by view(R.id.messageSecondary)
    private val passwordCard: View by view(R.id.passwordCard)
    private val passwordTitle: TextView by view(R.id.passwordTitle)
    private val passwordSubtitle: TextView by view(R.id.passwordSubtitle)
    private val password: EditText by view(R.id.password)
    private val passwordEye: ImageButton by view(R.id.passwordEye)
    private val passwordError: TextView by view(R.id.passwordError)
    private val sheetScrim: View by view(R.id.sheetScrim)
    private val settingsSheet: View by view(R.id.settingsSheet)
    private val host: EditText by view(R.id.host)
    private val hostError: View by view(R.id.hostError)
    private val path: EditText by view(R.id.path)
    private val user: EditText by view(R.id.user)
    private val disconnectButton: View by view(R.id.disconnectButton)

    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("camview", MODE_PRIVATE) }
    private val pulse by lazy {
        ObjectAnimator.ofFloat(recDot, View.ALPHA, 1f, 0.2f).apply {
            duration = 700
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
        }
    }

    private var screen: Screen = Screen.Busy(SEARCH_TITLE)
    private var surface: Surface? = null
    private var session: StreamSession? = null
    private var camera: OnvifDiscovery.Camera? = null
    private var lastRecording: Uri? = null
    private var wantPlay = false
    private var autoEnabled = true
    private var resumed = false
    private var searching = false
    private var emptySearches = 0
    private var failures = 0
    private var chromeShown = true
    private var videoW = 0
    private var videoH = 0
    private var lastBytes = 0L
    private var lastFrames = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        host.setText(prefs.getString("host", ""))
        path.setText(prefs.getString("path", "/stream0"))
        user.setText(prefs.getString("user", "admin"))
        password.setText(prefs.getString("pass", ""))
        lastRecordingView.clipToOutline = true
        layoutControls()

        video.holder.addCallback(this)
        root.setOnClickListener { toggleChrome() }
        video.setOnClickListener { toggleChrome() }
        settingsButton.setOnClickListener { openSettings() }
        sheetScrim.setOnClickListener { closeSettings() }
        findViewById<View>(R.id.settingsClose).setOnClickListener { closeSettings() }
        recordButton.setOnClickListener { toggleRecording() }
        lastRecordingView.setOnClickListener { lastRecording?.let(::openVideo) }
        passwordEye.setOnClickListener { togglePasswordShown() }
        findViewById<View>(R.id.passwordConnect).setOnClickListener { submitPassword() }
        findViewById<View>(R.id.passwordSettings).setOnClickListener { openSettings() }
        findViewById<View>(R.id.findButton).setOnClickListener { hideSettings(); findCameras() }
        findViewById<View>(R.id.connectButton).setOnClickListener { submitSettings() }
        disconnectButton.setOnClickListener { hideSettings(); disconnect() }
        password.setOnEditorActionListener { _, id, event -> submitOnEnter(id, event, ::submitPassword) }
        user.setOnEditorActionListener { _, id, event -> submitOnEnter(id, event, ::submitSettings) }
        password.addTextChangedListener(afterEdit { showPasswordError(null) })
        host.addTextChangedListener(afterEdit { showHostError(false) })

        registerReceiver(stopRecordingReceiver, IntentFilter(RecordingService.ACTION_STOP_RECORDING), RECEIVER_NOT_EXPORTED)
        show(screen)
        ui.post(statsTick)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        autoEnabled = true
        if (session == null) autoConnect()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (autoEnabled && session == null && !wantPlay) autoConnect()
    }

    override fun onPause() {
        resumed = false
        ui.removeCallbacks(retrySearch)
        super.onPause()
    }

    override fun onDestroy() {
        unregisterReceiver(stopRecordingReceiver)
        stopSession()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        layoutControls()
        root.post { layoutVideo() }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (settingsOpen()) closeSettings() else super.onBackPressed()
    }

    private val retrySearch = Runnable { autoConnect() }

    private fun findCameras() {
        stopSession()
        autoEnabled = true
        emptySearches = 0
        autoConnect(force = true)
    }

    private fun autoConnect(force: Boolean = false) {
        if (searching || settingsOpen()) return
        if (!force && (!autoEnabled || !resumed || session != null || wantPlay)) return
        searching = true
        if (emptySearches < DIAGNOSE_AFTER) show(Screen.Busy(SEARCH_TITLE, "Searching the network"))
        Thread {
            val setup = prepareNetwork()
            val cams = if (setup == null) runCatching { OnvifDiscovery.probe(this) }.getOrDefault(emptyList()) else emptyList()
            val diagnosis = if (setup == null && cams.isEmpty()) diagnose() else null
            runOnUiThread { finishSearch(cams, setup, diagnosis) }
        }.start()
    }

    private fun prepareNetwork(): Setup? = when {
        !Tethering.hasEthernetAdapter(this) || Tethering.ethernetReady() -> null
        !Tethering.canControl(this) -> Setup.NeedPermission
        else -> {
            busyDetail("Turning on Ethernet tethering")
            val error = Tethering.start(this)
            Log.i(TAG, "startTethering result: ${error ?: "ok"}")
            when {
                error != null -> Setup.TetherFailed(error)
                Tethering.awaitAddress() -> null
                else -> noAddress()
            }
        }
    }

    private fun noAddress(): Setup =
        Tethering.usbAdapter(this)
            ?.takeIf { !Tethering.hasNetworkInterface() }
            ?.let(Setup::Unsupported)
            ?: Setup.TetherFailed("Tethering is on, but the adapter got no address.")

    private fun unsupported(adapter: Tethering.Adapter) = Screen.Message(
        R.drawable.ic_usb,
        "This adapter won't work on this phone",
        "It uses a ${adapter.chip} chip (${adapter.id}), and this phone has no driver for it. " +
            "Use an adapter with an ASIX AX88179 or AX88772 chip, or a Realtek RTL8152.",
        Action("Try again") { findCameras() },
    )

    private fun diagnose(): Screen.Message {
        val address = Tethering.wiredAddress()
        return when {
            !Tethering.hasEthernetAdapter(this) -> Screen.Message(
                R.drawable.ic_usb,
                "No camera found",
                "Plug the USB Ethernet adapter into the phone and the camera cable into the adapter. Using Wi-Fi? Put the phone on the camera's network.",
                enterAddress,
                searching = true,
            )
            address == null -> Screen.Message(
                R.drawable.ic_ethernet,
                "The adapter has no network",
                "Check that Ethernet tethering is on. If Android doesn't offer it, this phone can't drive the adapter. A Realtek RTL8152 adapter works.",
                enterAddress,
                Action("Tethering") { openTetherSettings() },
                searching = true,
            )
            else -> Screen.Message(
                R.drawable.ic_videocam_off,
                "The camera isn't answering",
                "The cable network is up ($address) but no camera replied. Check that the camera has power and its cable is plugged in.",
                enterAddress,
                searching = true,
            )
        }
    }

    private val enterAddress = Action("Enter address") { openSettings() }

    private val permissionScreen = Screen.Message(
        R.drawable.ic_usb,
        "Turn on tethering automatically?",
        "CamView can switch on Ethernet tethering each time you plug in the adapter. Android asks you to allow \"Modify system settings\" for that.",
        Action("Allow") { startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))) },
        Action("Do it myself") { openTetherSettings() },
    )

    private fun tetherFailed(reason: String) = Screen.Message(
        R.drawable.ic_ethernet,
        "Couldn't turn on tethering",
        "Switch on Ethernet tethering, then come back. If Android doesn't offer it, this phone can't drive the adapter.\n\n$reason",
        Action("Open settings") { openTetherSettings() },
        Action("Try again") { findCameras() },
    )

    private fun finishSearch(cams: List<OnvifDiscovery.Camera>, setup: Setup?, diagnosis: Screen.Message?) {
        searching = false
        if (settingsOpen() || session != null || wantPlay) return
        val saved = host.text.toString().trim()
        when {
            setup is Setup.NeedPermission -> show(permissionScreen)
            setup is Setup.TetherFailed -> show(tetherFailed(setup.reason))
            setup is Setup.Unsupported -> show(unsupported(setup.adapter))
            cams.isEmpty() -> {
                emptySearches++
                show(diagnosis?.takeIf { emptySearches >= DIAGNOSE_AFTER } ?: Screen.Busy(SEARCH_TITLE, "No camera yet. Still looking"))
                if (autoEnabled && resumed) ui.postDelayed(retrySearch, 3000)
            }
            cams.size > 1 && cams.none { it.host == saved } -> chooseCamera(cams)
            else -> useCamera(cams.firstOrNull { it.host == saved } ?: cams.first())
        }
    }

    private fun chooseCamera(cams: List<OnvifDiscovery.Camera>) {
        AlertDialog.Builder(this)
            .setTitle("Choose a camera")
            .setItems(cams.map { listOfNotNull(it.model, it.host).joinToString("  ·  ") }.toTypedArray()) { _, i -> useCamera(cams[i]) }
            .setNegativeButton("Enter address") { _, _ -> openSettings() }
            .setCancelable(false)
            .show()
    }

    private fun useCamera(cam: OnvifDiscovery.Camera) {
        camera = cam
        emptySearches = 0
        host.setText(cam.host)
        if (password.text.isEmpty()) show(Screen.Password()) else startPlayback()
    }

    private fun startPlayback() {
        if (host.text.isBlank()) return openSettings()
        prefs.edit()
            .putString("host", host.text.toString().trim())
            .putString("path", path.text.toString().trim())
            .putString("user", user.text.toString())
            .putString("pass", password.text.toString())
            .apply()
        hideKeyboard()
        ui.removeCallbacks(retrySearch)
        finishRecording()
        wantPlay = true
        failures = 0
        show(Screen.Busy("Connecting", host.text.toString().trim()))
        connect()
    }

    private fun connect() {
        val out = surface ?: return
        session?.stop()
        session = StreamSession(this, out, buildUrl(), user.text.toString(), password.text.toString(), this).also { it.start() }
        lastBytes = 0
        lastFrames = 0
    }

    private fun stopSession() {
        wantPlay = false
        ui.removeCallbacks(reconnect)
        finishRecording()
        session?.stop()
        session = null
    }

    private fun disconnect() {
        autoEnabled = false
        stopSession()
        show(
            Screen.Message(
                R.drawable.ic_videocam_off,
                "Disconnected",
                "Live view is off until you connect again.",
                Action("Connect") { autoEnabled = true; startPlayback() },
            ),
        )
    }

    private fun buildUrl(): String {
        val h = host.text.toString().trim()
        if (h.startsWith("rtsp://", ignoreCase = true)) return h
        val p = path.text.toString().trim().ifEmpty { "/stream0" }
        val hostPort = if (h.contains(':')) h else "$h:554"
        return "rtsp://$hostPort" + (if (p.startsWith("/")) p else "/$p")
    }

    private val reconnect = Runnable {
        if (!wantPlay || session != null) return@Runnable
        if (failures >= 3 && autoEnabled) {
            wantPlay = false
            autoConnect()
        } else {
            connect()
        }
    }

    private fun submitPassword() {
        if (password.text.isEmpty()) return showPasswordError("Enter the camera's password.")
        startPlayback()
    }

    private fun showPasswordError(error: String?) {
        passwordError.text = error.orEmpty()
        passwordError.show(error != null)
        password.isActivated = error != null
    }

    private fun togglePasswordShown() {
        val shown = password.transformationMethod == null
        password.transformationMethod = if (shown) PasswordTransformationMethod.getInstance() else null
        password.setSelection(password.text.length)
        passwordEye.setImageResource(if (shown) R.drawable.ic_visibility else R.drawable.ic_visibility_off)
        passwordEye.contentDescription = if (shown) "Show password" else "Hide password"
    }

    private fun settingsOpen() = settingsSheet.visibility == View.VISIBLE

    private fun openSettings() {
        ui.removeCallbacks(retrySearch)
        disconnectButton.show(wantPlay)
        sheetScrim.show(true)
        settingsSheet.show(true)
    }

    private fun hideSettings() {
        hideKeyboard()
        sheetScrim.show(false)
        settingsSheet.show(false)
    }

    private fun closeSettings() {
        hideSettings()
        if (isSearchScreen()) autoConnect()
    }

    private fun isSearchScreen() = screen.let { it is Screen.Busy && !wantPlay || it is Screen.Message && it.searching }

    private fun submitSettings() {
        if (host.text.isBlank()) {
            showHostError(true)
            host.requestFocus()
            return
        }
        hideSettings()
        autoEnabled = true
        camera = camera?.takeIf { it.host == host.text.toString().trim() }
        if (password.text.isEmpty()) show(Screen.Password()) else startPlayback()
    }

    private fun showHostError(on: Boolean) {
        host.isActivated = on
        hostError.show(on)
    }

    private fun toggleRecording() {
        val s = session ?: return
        if (s.isRecording) finishRecording() else startRecording(s)
        renderRecording()
    }

    private fun startRecording(s: StreamSession) {
        askForPermissions()
        s.startRecording()
        postRecordingNotification(s)
    }

    private fun postRecordingNotification(s: StreamSession) =
        RecordingService.start(this, camera?.model ?: host.text.toString().trim(), System.currentTimeMillis() - s.recordingSeconds * 1000)

    private fun finishRecording(lost: Boolean = false) {
        val s = session?.takeIf { it.isRecording } ?: return
        RecordingService.stop(this)
        val saved = s.stopRecording()
        when {
            saved != null -> onSaved(saved, if (lost) "Connection lost. Recording saved" else "Saved to Movies/CamView")
            lost -> notice("Connection lost before recording started")
        }
    }

    private fun onSaved(video: Uri, message: String) {
        lastRecording = video
        showThumbnail(video)
        if (resumed) notice(message) else RecordingService.notifySaved(this, video, message)
    }

    private fun showThumbnail(video: Uri) {
        lastRecordingView.scaleType = ImageView.ScaleType.CENTER
        lastRecordingView.setImageResource(R.drawable.ic_movie)
        lastRecordingView.show(true)
        Thread {
            val thumb = runCatching { contentResolver.loadThumbnail(video, Size(192, 192), null) }.getOrNull()
            runOnUiThread {
                thumb?.let {
                    lastRecordingView.scaleType = ImageView.ScaleType.CENTER_CROP
                    lastRecordingView.setImageBitmap(it)
                }
            }
        }.start()
    }

    private fun openVideo(video: Uri) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(video, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { notice("No app on this phone can play the video") }
    }

    private fun askForPermissions() {
        val wanted = listOfNotNull(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 },
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 0)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.none { it == PackageManager.PERMISSION_GRANTED }) return
        session?.takeIf { it.isRecording }?.let(::postRecordingNotification)
    }

    private val stopRecordingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            finishRecording()
            renderRecording()
        }
    }

    override fun onVideoSize(width: Int, height: Int) = runOnUiThread {
        failures = 0
        videoW = width
        videoH = height
        layoutVideo()
        show(Screen.Live)
    }

    override fun onFailed(e: Exception) = runOnUiThread {
        val failed = session ?: return@runOnUiThread
        finishRecording(lost = true)
        failed.stop()
        session = null
        if (e is RtspClient.AuthException) {
            wantPlay = false
            ui.removeCallbacks(reconnect)
            show(Screen.Password("The camera rejected this password."))
        } else {
            failures++
            show(Screen.Busy("Reconnecting", e.message ?: "Connection lost"))
            if (wantPlay) ui.postDelayed(reconnect, 1500)
        }
    }

    override fun onRecordingFailed(e: Exception) = runOnUiThread {
        RecordingService.stop(this)
        renderRecording()
        notice("Recording failed: ${e.message}")
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        val s = session
        when {
            s != null -> s.setSurface(holder.surface)
            wantPlay -> {
                show(Screen.Busy("Connecting", host.text.toString().trim()))
                connect()
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surface = null
        val s = session ?: return
        if (s.isRecording) {
            s.setSurface(null)
        } else {
            s.stop()
            session = null
        }
    }

    private fun show(next: Screen) {
        screen = next
        busyPanel.show(next is Screen.Busy)
        messageCard.show(next is Screen.Message)
        passwordCard.show(next is Screen.Password)
        when (next) {
            is Screen.Busy -> renderBusy(next)
            is Screen.Message -> renderMessage(next)
            is Screen.Password -> renderPassword(next)
            Screen.Live -> Unit
        }
        renderChrome()
    }

    private fun busyDetail(detail: String) = runOnUiThread {
        (screen as? Screen.Busy)?.let { show(it.copy(detail = detail)) }
    }

    private fun renderBusy(busy: Screen.Busy) {
        busyTitle.text = busy.title
        busyDetail.text = busy.detail
        busyDetail.show(busy.detail.isNotEmpty())
    }

    private fun renderMessage(m: Screen.Message) {
        messageIcon.setImageResource(m.icon)
        messageTitle.text = m.title
        messageBody.text = m.body
        searchingRow.show(m.searching)
        messagePrimary.text = m.primary.label
        messagePrimary.setOnClickListener { m.primary.perform() }
        messageSecondary.show(m.secondary != null)
        m.secondary?.let { a ->
            messageSecondary.text = a.label
            messageSecondary.setOnClickListener { a.perform() }
        }
    }

    private fun renderPassword(p: Screen.Password) {
        passwordTitle.text = camera?.let { "${it.model ?: "Camera"} found" } ?: "Camera password"
        passwordSubtitle.text = "User ${user.text.toString().ifBlank { "admin" }} at ${host.text.toString().trim()}"
        showPasswordError(p.error)
        password.requestFocus()
        if (p.error != null) password.selectAll()
        password.postDelayed({ getSystemService(InputMethodManager::class.java)?.showSoftInput(password, InputMethodManager.SHOW_IMPLICIT) }, 150)
    }

    private fun renderChrome() {
        val live = screen == Screen.Live
        appTitle.show(!live)
        livePill.show(live)
        stats.show(live && chromeShown)
        controls.show(live && chromeShown)
        settingsButton.show(!live || chromeShown)
    }

    private fun toggleChrome() {
        chromeShown = !chromeShown
        renderChrome()
    }

    private fun renderRecording() {
        val s = session
        val recording = s?.isRecording == true
        val seconds = s?.recordingSeconds ?: 0
        recPill.show(recording)
        recText.text = "REC %02d:%02d".format(seconds / 60, seconds % 60)
        recordButton.setImageResource(if (recording) R.drawable.record_active else R.drawable.record_idle)
        recordButton.contentDescription = if (recording) "Stop recording" else "Record"
        if (recording && !pulse.isStarted) pulse.start()
        if (!recording && pulse.isStarted) {
            pulse.cancel()
            recDot.alpha = 1f
        }
    }

    private val statsTick = object : Runnable {
        override fun run() {
            session?.takeIf { it.codec != null }?.let(::renderStats)
            renderRecording()
            ui.postDelayed(this, 1000)
        }
    }

    private fun renderStats(s: StreamSession) {
        val bytes = s.bytes.get()
        val frames = s.framesRendered.get()
        stats.text = listOfNotNull(
            s.codec?.label,
            "${s.width}×${s.height}".takeIf { s.width > 0 },
            "${frames - lastFrames} fps",
            "${(bytes - lastBytes) * 8 / 1000} kbit/s",
            "%.0f ms".format(s.decodeLatencyMs).takeIf { s.decodeLatencyMs > 0 },
            "normal decoder".takeIf { !s.lowLatency },
        ).joinToString(" · ")
        lastBytes = bytes
        lastFrames = frames
    }

    private val hideNotice = Runnable {
        noticeView.animate().alpha(0f).withEndAction { noticeView.show(false) }
    }

    private fun notice(text: String) {
        noticeView.animate().cancel()
        noticeView.text = text
        noticeView.alpha = 0f
        noticeView.show(true)
        noticeView.animate().alpha(1f)
        ui.removeCallbacks(hideNotice)
        ui.postDelayed(hideNotice, 3500)
    }

    private fun layoutControls() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val (first, last) = if (landscape) controlsSpacer to thumbSlot else thumbSlot to controlsSpacer
        val record = recordButton
        val slot = if (landscape) {
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, 0, 1f)
        } else {
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        controls.removeAllViews()
        controls.orientation = if (landscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        controls.gravity = Gravity.CENTER
        controls.addView(first, slot)
        controls.addView(record)
        controls.addView(last, LinearLayout.LayoutParams(slot))
        controls.layoutParams = if (landscape) {
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END)
        } else {
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }
        controls.setBackgroundResource(if (landscape) R.drawable.bg_scrim_end else R.drawable.bg_scrim_bottom)
        if (landscape) controls.setPadding(dp(48), dp(20), dp(28), dp(20)) else controls.setPadding(0, dp(48), 0, dp(32))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun layoutVideo() {
        if (videoW <= 0 || videoH <= 0 || root.width <= 0 || root.height <= 0) return
        val scale = minOf(root.width.toFloat() / videoW, root.height.toFloat() / videoH)
        video.layoutParams = FrameLayout.LayoutParams((videoW * scale).toInt(), (videoH * scale).toInt(), Gravity.CENTER)
    }

    private fun openTetherSettings() = startActivity(Intent("android.settings.TETHER_SETTINGS"))

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
        currentFocus?.clearFocus()
    }

    private fun submitOnEnter(actionId: Int, event: KeyEvent?, submit: () -> Unit): Boolean {
        val imeAction = actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE
        val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER
        if (imeAction || enter && event?.action == KeyEvent.ACTION_DOWN) submit()
        return imeAction || enter
    }

    private fun afterEdit(action: () -> Unit) = object : TextWatcher {
        override fun afterTextChanged(s: Editable?) = action()
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
    }

    private fun View.show(on: Boolean) {
        visibility = if (on) View.VISIBLE else View.GONE
    }

    companion object {
        private const val TAG = "CamView"
        private const val SEARCH_TITLE = "Looking for your camera"
        private const val DIAGNOSE_AFTER = 3
    }
}
