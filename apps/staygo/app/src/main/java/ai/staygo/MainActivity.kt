package ai.staygo

import ai.staygo.core.ArrivalBasis
import ai.staygo.core.GoAvailability
import ai.staygo.core.RouteState
import ai.staygo.core.Screen
import ai.staygo.core.StayGoUiState
import ai.staygo.core.UiNotice
import ai.staygo.decision.ChargingStatus
import ai.staygo.ui.HeroPresenter
import ai.staygo.ui.PowerChart
import ai.staygo.ui.RouteStrip
import ai.staygo.ui.SocBar
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.text.TextUtils
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Renders [StayGoUiState] into the layout for the current window and forwards taps to [StayGoViewModel].
 * The activity keeps no app state: window size, orientation and day/night changes re-inflate the layout in
 * place and draw the same state again.
 *
 * The activity is declared distraction-optimized, so it must be safe at any moment of a drive. The layout
 * starts with the lock overlay visible, and it is removed only for a state the engine marks as parked with a
 * known restriction; while locked, nothing under the overlay can be reached by touch, focus or accessibility.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: StayGoViewModel by viewModels()
    private val main = Handler(Looper.getMainLooper())
    private var narrow = false
    private var compact = false
    private var toastHide: Runnable? = null
    private var lockUnknownNote: Runnable? = null
    private var blockedReason: String? = null
    private var inlineNotice: String? = null
    private var chipSlotFree = true
    private var heroAction: HeroPresenter.Action? = null
    private var infoShown = false
    /** The system no longer shows the permission dialog: the only way left is the app's settings page. */
    private var permissionDialogBlocked = false
    private var permissionRequests = 0

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val missing = missingPermissions()
        // "Blocked" needs evidence: the request came back refused, without a rationale to show, twice. One such
        // result can also be a dialog the driver closed without choosing.
        if (missing.isNotEmpty() && missing.none { shouldShowRequestPermissionRationale(it) }) {
            if (++permissionRequests >= 2) permissionDialogBlocked = true
        } else {
            permissionRequests = 0
        }
        viewModel.onPermissions(missing.isEmpty())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        SourceProvider.prepare(this)
        super.onCreate(savedInstanceState)
        inflate()
        // Missing permissions are explained on the screen first; the system dialog opens from its button.
        if (viewModel.permissionMode == PermissionMode.REQUEST) viewModel.onPermissions(missingPermissions().isEmpty())
        // Back hides the app instead of finishing it, so the charging session is still there on return.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (infoShown) showInfo(false) else moveTaskToBack(true)
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.notices.collect(::showNotice) }
            }
        }
    }

    /** Picks the layout for the current window (narrow/portrait vs wide) and day/night colors. */
    private fun inflate() {
        setContentView(R.layout.activity_main)
        // The fresh layout shows the default lock text again; the delayed "cannot confirm" note is re-armed.
        lockUnknownNote?.let { main.removeCallbacks(it) }
        lockUnknownNote = null
        tap(R.id.infoButton) { showInfo(true) }
        tap(R.id.infoClose) { showInfo(false) }
        // On a blocked screen the button cannot act; a tap answers with why.
        tap(R.id.goButton) { blockedReason?.let { showToast(it) } ?: viewModel.go() }
        tap(R.id.stepMinus) { viewModel.adjustTargetSoc(-STEP_PCT) }
        tap(R.id.stepPlus) { viewModel.adjustTargetSoc(STEP_PCT) }
        tap(R.id.reserveMinus) { viewModel.adjustReserveSoc(-STEP_PCT) }
        tap(R.id.reservePlus) { viewModel.adjustReserveSoc(STEP_PCT) }
        tap(R.id.clearHistory) { viewModel.clearChargingHistory() }
        tap(R.id.consentRevoke) { showInfo(false); viewModel.declineConsent() }
        tap(R.id.consentAccept) { viewModel.acceptConsent() }
        tap(R.id.consentDecline) { viewModel.declineConsent() }
        // The arrival tile shows the reserve it is judged against; tapping it opens the setting.
        tap(R.id.tileArrival) { showInfo(true) }
        tap(R.id.heroAction) {
            when (heroAction) {
                HeroPresenter.Action.GRANT_PERMISSION ->
                    if (permissionDialogBlocked) openPermissionSettings() else permissionLauncher.launch(missingPermissions().toTypedArray())
                HeroPresenter.Action.CONFIRM_CHARGING -> viewModel.confirmCharging()
                null -> Unit
            }
        }
        // Narrow windows (three tiles share the width) show no tile notes. Short narrow windows (e.g. Connect-W
        // wide window 1040x850dp) also drop the tile visuals and the route, and keep the reason to one line,
        // so the hero is never squeezed.
        val c = resources.configuration
        narrow = c.screenWidthDp < 1100
        compact = narrow && c.screenHeightDp < 1000
        show(R.id.topTitle, !narrow)
        listOf(R.id.socBar, R.id.powerChart, R.id.arrivalBar, R.id.routeStrip).forEach { show(it, !compact) }
        findViewById<TextView>(R.id.reasonText).maxLines = if (compact) 1 else 2
        show(R.id.infoOverlay, infoShown)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        inflate()
        render(viewModel.state.value)
    }

    override fun onStart() {
        super.onStart()
        // Returning from the permission settings with the permissions granted starts the vehicle link.
        if (viewModel.permissionMode == PermissionMode.REQUEST && missingPermissions().isEmpty()) viewModel.onPermissions(true)
        viewModel.setVisible(true)
    }

    override fun onStop() {
        // Not visible: the view model drops every listener until the screen is back.
        if (!isChangingConfigurations) viewModel.setVisible(false)
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun showInfo(on: Boolean) {
        infoShown = on
        show(R.id.infoOverlay, on)
    }

    private fun missingPermissions(): List<String> =
        VEHICLE_PERMISSIONS.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }

    /** The charger stopped while the arrival level is still below the reserve: never worded as a finished charge. */
    private fun StayGoUiState.stoppedShort() = decision.state == ai.staygo.decision.Decision.State.CHARGE_STOPPED_SHORT

    private fun StayGoUiState.usesTargetSoc() = screen == Screen.TARGET_SOC_NEEDED || arrival?.basis == ArrivalBasis.DRIVER_TARGET

    // ---- Rendering ----

    private fun render(s: StayGoUiState) {
        val locked = s.screen == Screen.DRIVING || s.screen == Screen.RESTRICTION_UNKNOWN
        renderLock(s, locked)
        // The data notice is modal as well: nothing under it is reachable by focus or accessibility.
        if (s.screen == Screen.CONSENT_REQUIRED) findViewById<ViewGroup>(R.id.content).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        val consent = s.screen == Screen.CONSENT_REQUIRED
        show(R.id.consentOverlay, consent)
        show(R.id.consentStatus, s.consentDeclined)
        if (consent) showInfo(false)

        val hero = HeroPresenter.present(s)
        blockedReason = if (s.screen.interactive) null else hero.headline
        renderTopBar(s)
        renderHero(s, hero)
        renderMetrics(s)
        renderGo(s)
        renderFooter(s)
        show(R.id.clearHistory, s.hasChargingHistory)
        // Narrow windows: a blocked screen has no numbers to show, and its hero needs the room for the action.
        if (narrow) (findViewById<View>(R.id.tileSoc).parent as View).visibility = if (s.screen.interactive) View.VISIBLE else View.GONE
    }

    /**
     * The lock covers everything while driving and while the driving state is unknown. Under it, the content
     * is also taken out of focus and accessibility traversal, and the toast and the settings sheet are closed.
     */
    private fun renderLock(s: StayGoUiState, locked: Boolean) {
        show(R.id.drivingOverlay, locked)
        val content = findViewById<ViewGroup>(R.id.content)
        content.importantForAccessibility =
            if (locked) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        content.descendantFocusability = if (locked) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (!locked) {
            lockUnknownNote?.let { main.removeCallbacks(it) }
            lockUnknownNote = null
            return
        }
        show(R.id.toast, false)
        showInfo(false)
        show(R.id.consentOverlay, false)
        if (s.screen == Screen.DRIVING) {
            lockUnknownNote?.let { main.removeCallbacks(it) }
            lockUnknownNote = null
            text(R.id.drivingTitle, getString(R.string.lock_driving))
            text(R.id.drivingSummary, "정차하면 다시 사용할 수 있습니다")
        } else if (lockUnknownNote == null) {
            text(R.id.drivingTitle, getString(R.string.lock_checking))
            text(R.id.drivingSummary, " ")
            // Still unknown after a few seconds: say so, and that the lock lifts by itself.
            lockUnknownNote = Runnable {
                if (viewModel.state.value.screen == Screen.RESTRICTION_UNKNOWN) {
                    text(R.id.drivingTitle, getString(R.string.lock_unknown))
                    text(R.id.drivingSummary, getString(R.string.lock_unknown_note))
                }
            }.also { main.postDelayed(it, 5_000L) }
        }
    }

    private fun renderTopBar(s: StayGoUiState) {
        val linked = s.vehicleLinkFailure == null && s.screen != Screen.CONSENT_REQUIRED
        (findViewById<View>(R.id.statusDot).background.mutate() as GradientDrawable).setColor(color(when {
            !linked -> R.color.sg_warn
            s.charging == ChargingStatus.CHARGING -> R.color.sg_stay
            s.stoppedShort() -> R.color.sg_warn
            s.charging == ChargingStatus.FINISHED -> R.color.sg_go
            else -> R.color.sg_text_3
        }))
        text(R.id.statusText, when {
            !linked -> "차량 연동 안 됨"
            s.charging == ChargingStatus.CHARGING -> "급속충전 중"
            s.stoppedShort() -> "충전 멈춤"
            s.charging == ChargingStatus.FINISHED -> "충전 종료"
            s.screen == Screen.CHARGING_UNCONFIRMED -> "충전 상태 읽기 실패"
            s.charging == ChargingStatus.UNKNOWN -> "확인 중"
            else -> "충전 전"
        })
        val d = s.destination
        // Narrow chip: the name alone, so no number is ever cut mid-digit; the distance needs the wide bar.
        text(R.id.destChip, when {
            d != null -> if (narrow) d.name else "${d.name} · ${(d.remainDistanceM / 1000.0).roundToInt()} km"
            !linked || !s.naviAvailable -> "목적지 미확인"
            else -> "목적지 없음"
        })
    }

    private fun renderHero(s: StayGoUiState, hero: HeroPresenter.Hero) {
        val pill = findViewById<TextView>(R.id.verdictPill)
        val (bg, fg) = when (hero.verdict) {
            HeroPresenter.Verdict.GO -> if (hero.strong) R.color.sg_go to R.color.sg_on_go else R.color.sg_card_high to R.color.sg_go_text
            HeroPresenter.Verdict.STAY -> R.color.sg_stay to R.color.sg_on_stay
            HeroPresenter.Verdict.CHOICE, HeroPresenter.Verdict.WAIT -> R.color.sg_card_high to R.color.sg_text_2
        }
        text(R.id.verdictPill, hero.label)
        setPill(pill, color(bg))
        pill.setTextColor(color(fg))
        text(R.id.headlineText, hero.headline)
        text(R.id.reasonText, hero.reason)
        val chip = findViewById<TextView>(R.id.heroChip)
        // Short windows: the chip gives way to the action or the stepper the driver needs.
        val chipSlot = !(narrow && (hero.action != null || s.usesTargetSoc()))
        chipSlotFree = chipSlot
        // Narrow windows have no free strip for a toast, so a notice takes the chip's place for a few seconds.
        val notice = inlineNotice.takeIf { chipSlot }
        show(R.id.heroChip, chipSlot && (hero.chip != null || notice != null))
        if (notice != null) {
            chip.text = notice
            setPill(chip, color(R.color.sg_toast))
            chip.setTextColor(color(R.color.sg_on_toast))
        } else if (hero.chip != null) {
            chip.text = hero.chip
            val (cbg, cfg) = if (hero.chipTone == HeroPresenter.Tone.WARNING) R.color.sg_warn to R.color.sg_on_warn else R.color.sg_card_high to R.color.sg_text
            setPill(chip, color(cbg))
            chip.setTextColor(color(cfg))
        }
        heroAction = hero.action
        show(R.id.heroAction, hero.action != null)
        hero.action?.let { text(R.id.heroAction, it.label) }

        // The target level replaces the navigation's estimate, so its stepper sits on the main screen. The
        // reserve is a preference and lives in the settings sheet (settings button or the arrival tile).
        val target = s.usesTargetSoc() && s.charging == ChargingStatus.CHARGING && hero.action == null
        show(R.id.stepRow, target)
        // The shortest window has room for the headline and the stepper, not for a reason line between them.
        show(R.id.reasonText, hero.reason.isNotBlank() && !(compact && target))
        text(R.id.stepLabel, s.manualTargetSoc?.let { "목표 배터리 $it%" } ?: "목표 배터리 설정")
        findViewById<View>(R.id.stepMinus).contentDescription = "목표 배터리 5% 낮추기"
        findViewById<View>(R.id.stepPlus).contentDescription = "목표 배터리 5% 높이기"
        text(R.id.reserveLabel, "${s.reserveSocPct}%")
        findViewById<RouteStrip>(R.id.routeStrip).nodes = route(s)
    }

    /**
     * The navigation route for the strip: here, the charging stop if the route has one, the destination. With
     * a stop the destination carries no figure: the app's own estimate is for driving on without that stop.
     */
    private fun route(s: StayGoUiState): List<RouteStrip.Node> {
        val soc = s.socPercent
        val d = s.destination
        if (!s.screen.interactive || soc == null || d == null) return emptyList()
        val here = RouteStrip.Node("현재", "$soc%")
        val via = s.route as? RouteState.ViaStop
        if (via != null) {
            val stop = RouteStrip.Node(HeroPresenter.shortStopName(via.stopName), via.arrivalSocPct?.let { "${it.roundToInt()}%" })
            return listOf(here, stop, RouteStrip.Node(d.name, null))
        }
        val reserve = s.reserveSocPct.toDouble()
        val a = s.arrival?.takeIf { it.basis != ArrivalBasis.DRIVER_TARGET }?.socPct
        return listOf(here, RouteStrip.Node(d.name, a?.let { HeroPresenter.soc(it, reserve) }, warn = a != null && a < reserve))
    }

    /** A tile note appears only when it says something the rest of the screen does not. */
    private fun note(id: Int, value: String?) {
        show(id, value != null && !narrow)
        if (value != null) text(id, value)
    }

    private fun renderMetrics(s: StayGoUiState) {
        val charging = s.charging == ChargingStatus.CHARGING
        text(R.id.socText, s.socPercent?.let { "$it%" } ?: "--%")
        findViewById<SocBar>(R.id.socBar).apply { socPercent = s.socPercent; this.charging = charging }
        note(R.id.socNote, s.socMismatch?.takeIf { s.screen.interactive }?.let { "전력량 기준 ${it.levelSoc.roundToInt()}% · 내비는 이 값을 씁니다" })

        val power = s.power
        text(R.id.powerText, power?.kw?.roundToInt()?.toString() ?: "--")
        val history = s.powerHistory.map { it.elapsedMs to it.kw }
        val trend = if (power != null) HeroPresenter.trend(history) else null
        val arrow = when (trend) { HeroPresenter.Trend.DOWN -> "↓"; HeroPresenter.Trend.UP -> "↑"; HeroPresenter.Trend.FLAT -> "→"; null -> "" }
        // Narrow tiles have no room for the arrow next to the number, so it joins the label; "추정" never
        // disappears either: a tag in wide windows, part of the label where there is no room for the tag.
        show(R.id.powerTrend, !narrow)
        text(R.id.powerTrend, arrow.ifEmpty { " " })
        val estimated = power?.estimated == true
        show(R.id.powerTag, !narrow && estimated)
        text(R.id.powerLabel, when {
            !narrow -> getString(R.string.label_power)
            else -> getString(if (estimated) R.string.label_power_estimated_short else R.string.label_power_short) + if (arrow.isNotEmpty()) " $arrow" else ""
        })
        note(R.id.powerNote, if (charging && power == null) "측정 중" else null)
        findViewById<PowerChart>(R.id.powerChart).update(if (charging) history else emptyList(), power?.sessionMaxKw, s.lateRatio)

        val a = s.arrival
        val target = a?.basis == ArrivalBasis.DRIVER_TARGET
        val reserve = s.reserveSocPct.toDouble()
        val withoutStop = a?.basis == ArrivalBasis.NAVI_ROUTE_ENERGY
        text(R.id.arrivalLabel, getString(if (withoutStop) R.string.label_arrival_without_stop else R.string.label_arrival))
        text(R.id.arrivalText, if (target) "--%" else a?.socPct?.let { HeroPresenter.soc(it, reserve) } ?: "--%")
        findViewById<SocBar>(R.id.arrivalBar).apply {
            socPercent = if (target) null else a?.socPct?.roundToInt()
            markerPercent = s.reserveSocPct
            fillColor = color(if (a?.reserveMet == true) R.color.sg_stay else R.color.sg_warn)
        }
        note(R.id.arrivalNote, if (s.screen.interactive && s.usesTargetSoc()) "목표 배터리 기준" else null)
        findViewById<View>(R.id.tileArrival).contentDescription =
            "도착 배터리 ${a?.socPct?.let { HeroPresenter.soc(it, reserve) } ?: "없음"}, 예비 ${s.reserveSocPct}%, 눌러서 예비 배터리 설정"
    }

    /** The one action. Filled when Go is the recommendation, plain when leaving is merely possible. */
    private fun renderGo(s: StayGoUiState) {
        val on = s.screen.interactive && (s.go == GoAvailability.DIRECT || s.go == GoAvailability.VIA_STOP)
        val primary = on && s.goEmphasized
        val via = s.route as? RouteState.ViaStop
        text(R.id.goTitle, when {
            !s.screen.interactive -> "지금 출발"
            s.go == GoAvailability.LOCKED_NO_DESTINATION -> "내비에 목적지 없음"
            s.go == GoAvailability.LOCKED_NAVI_UNAVAILABLE -> "내비 응답 없음"
            s.go == GoAvailability.VIA_STOP -> via?.let { "지금 출발 · ${HeroPresenter.shortStopName(it.stopName)} 경유" } ?: "지금 출발 · 충전 경유"
            else -> "지금 출발"
        })
        val button = findViewById<LinearLayout>(R.id.goButton)
        button.contentDescription = "지금 출발, 경로를 내비로 보내기" + when { !on -> ", 잠김"; primary -> ", 권장"; else -> "" }
        // The state is drawn every second; the button is restyled only when its look changes.
        val key = (if (primary) 1 else 0) + (if (on) 2 else 0)
        if (button.tag == key) return
        button.tag = key
        // Pleos basic (tonal) vs filled button; the ripple is the pressed feedback. A locked button is drawn
        // flat with its label in the tertiary text color, which still meets 4.5:1.
        val radius = resources.getDimension(R.dimen.btn_radius)
        val shape = GradientDrawable().apply {
            cornerRadius = radius
            setColor(color(if (primary) R.color.sg_go else R.color.sg_basic))
            if (!primary) setStroke(dp(2), color(R.color.sg_line))
        }
        val mask = GradientDrawable().apply { cornerRadius = radius; setColor(Color.WHITE) }
        button.background = RippleDrawable(ColorStateList.valueOf(color(R.color.sg_basic_pressed)), shape, mask)
        val label = color(when { primary -> R.color.sg_on_go; on -> R.color.sg_text; else -> R.color.sg_text_3 })
        findViewById<TextView>(R.id.goTitle).setTextColor(label)
        findViewById<ImageView>(R.id.goIcon).imageTintList = ColorStateList.valueOf(label)
    }

    /** The bay time limit, once it matters: from 10 minutes before it, or when charging has ended. */
    private fun renderFooter(s: StayGoUiState) {
        val o = s.occupancy
        val message = when {
            !s.screen.interactive || o == null || compact -> null
            o.warning -> "급속충전구역 주차 ${o.limitMinutes / 60}시간까지 ${(o.limitMinutes - o.minutesObserved).coerceAtLeast(0)}분 남았습니다"
            s.charging == ChargingStatus.FINISHED -> "급속충전구역 주차는 ${o.limitMinutes / 60}시간까지입니다"
            else -> null
        }
        show(R.id.footText, message != null)
        if (message != null) text(R.id.footText, message)
    }

    private fun setPill(view: View, fill: Int) {
        if (view.tag == fill) return
        view.tag = fill
        view.background = GradientDrawable().apply { cornerRadius = dp(999).toFloat(); setColor(fill) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    // ---- One-shot notices ----

    private fun showNotice(notice: UiNotice) {
        when (notice) {
            // The verdict and the filled button already say it; a second line of the same would be noise.
            is UiNotice.GoRecommended -> Unit
            is UiNotice.RouteSent -> showToast(
                if (notice.viaStopName == null) "목적지 경로를 내비에 전달했습니다" else "${HeroPresenter.shortStopName(notice.viaStopName)} 경유 경로를 내비에 전달했습니다",
                R.drawable.ic_navigate,
            )
            is UiNotice.RouteFailed -> showToast("경로를 전달하지 못했습니다 · 내비에서 직접 선택해 주세요")
            UiNotice.DestinationRequired -> showToast("내비에 목적지를 먼저 설정해 주세요")
            UiNotice.NaviUnavailable -> showToast("내비 응답이 없습니다 · 내비에서 직접 선택해 주세요")
            UiNotice.NotCharging -> showToast("급속충전 중에만 사용할 수 있습니다")
            UiNotice.HistoryCleared -> showToast("충전 기록을 지웠습니다")
        }
    }

    private fun showToast(message: String, icon: Int? = null) {
        toastHide?.let { main.removeCallbacks(it) }
        if (chipSlotFree) {
            inlineNotice = message
            render(viewModel.state.value)
            toastHide = Runnable { inlineNotice = null; render(viewModel.state.value) }.also { main.postDelayed(it, 4_000L) }
            return
        }
        val t = findViewById<TextView>(R.id.toast)
        // Pleos toasts sit at the bottom: inside the hero card, over its route line, never over the verdict,
        // the numbers or the buttons. A narrow window whose chip slot is taken shows it under the hero text.
        val root = t.parent as View
        val anchor = findViewById<View>(R.id.heroCard)
        val at = IntArray(2).also { anchor.getLocationInWindow(it) }
        val origin = IntArray(2).also { root.getLocationInWindow(it) }
        (t.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            bottomMargin = (root.height - (at[1] - origin[1] + anchor.height) + dp(24)).coerceAtLeast(dp(16))
            marginStart = at[0] - origin[0] + dp(24)
            leftMargin = marginStart
            marginEnd = dp(24)
        }
        t.maxWidth = (anchor.width - dp(48)).coerceAtLeast(dp(320))
        t.text = message
        t.setCompoundDrawablesRelativeWithIntrinsicBounds(icon ?: 0, 0, 0, 0)
        t.visibility = View.VISIBLE
        toastHide?.let { main.removeCallbacks(it) }
        toastHide = Runnable { findViewById<View>(R.id.toast).visibility = View.GONE }.also { main.postDelayed(it, 4_000L) }
    }

    private fun openPermissionSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } catch (e: ActivityNotFoundException) {
            showToast("차량 설정의 앱 권한에서 허용해 주세요")
        }
    }

    private fun tap(id: Int, action: () -> Unit) { findViewById<View>(id).setOnClickListener { action() } }
    private fun show(id: Int, visible: Boolean) { findViewById<View>(id).visibility = if (visible) View.VISIBLE else View.GONE }
    /** Setting an unchanged text would still lay the view out again, once a second for every label. */
    private fun text(id: Int, value: CharSequence) {
        val view = findViewById<TextView>(id)
        if (view.text?.toString() != value.toString()) view.text = value
    }
    private fun color(id: Int) = ContextCompat.getColor(this, id)

    companion object {
        private const val STEP_PCT = 5
        /** android.car.permission.CAR_ENERGY is the only runtime (dangerous) permission; the others are granted at install. */
        private val VEHICLE_PERMISSIONS = listOf(
            "pleos.car.permission.CAR_ENERGY",
            "android.car.permission.CAR_ENERGY",
            "android.car.permission.CAR_INFO",
        )
    }
}
