package ai.staygo.ui

import ai.staygo.core.ArrivalBasis
import ai.staygo.core.OutputSource
import ai.staygo.core.RouteState
import ai.staygo.core.Screen
import ai.staygo.core.StayGoUiState
import ai.staygo.core.VehicleLinkFailure
import ai.staygo.decision.Decision
import ai.staygo.decision.Emphasis
import ai.staygo.decision.Params
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The glanceable hero: one verdict word, a headline that is the answer, and at most one line of reason
 * (Pleos guide: grasp in 1–2 s, one message per line). Pure function of the state so the copy is unit-tested.
 *
 * The copy states what is, or what to do; it never describes what the app does. The headline carries what the
 * tiles cannot (how long, what to do next); the reason never repeats a tile. Terms follow the car's own screens:
 * "배터리" for the level in percent, "예비" for the reserve at the destination, "도착 배터리" for the arrival
 * estimate, "충전 전력" for power.
 */
object HeroPresenter {

    /** CHOICE: two options are offered with equal weight. WAIT: no verdict; [Hero.label] says why. */
    enum class Verdict { STAY, GO, CHOICE, WAIT }

    /** Tone of the chip under the reason. */
    enum class Tone { WARNING, NEUTRAL }

    data class Hero(
        val verdict: Verdict,
        /** True when the verdict is the app's recommendation, false for a soft lean. */
        val strong: Boolean,
        val headline: String,
        /** Blank when the headline says it all. */
        val reason: String,
        /** Something to act on or to keep in mind that fits nowhere else; null in the ordinary case. */
        val chip: String?,
        val chipTone: Tone,
        /** The one thing the driver can do about a blocked state; null otherwise. */
        val action: Action? = null,
        /** The word in the verdict pill. */
        val label: String = when (verdict) { Verdict.STAY -> "STAY"; Verdict.GO -> "GO"; Verdict.CHOICE -> "선택"; Verdict.WAIT -> "대기" },
    )

    enum class Action(val label: String) {
        GRANT_PERMISSION("권한 허용"),
        CONFIRM_CHARGING("충전 중으로 확인"),
    }

    enum class Trend { UP, FLAT, DOWN }

    /**
     * A battery level for the screen. Below zero the car would not arrive, so the number itself is not shown;
     * below [reserve] it is rounded down so that 14.6 % never reads as "15 %, below the 15 % reserve".
     */
    fun soc(value: Double, reserve: Double = Double.NEGATIVE_INFINITY): String = when {
        value < 0.0 -> "0% 미만"
        value < reserve -> "${floor(value).toInt()}%"
        else -> "${value.roundToInt()}%"
    }

    /**
     * Shortfall against the reserve in whole percent, taken from the arrival level as it is displayed, so the
     * two numbers on the screen always add up. [fallback] is the engine's figure when no arrival is shown.
     */
    fun shortfall(arrivalSoc: Double?, reserve: Int, fallback: Double? = null): String = when {
        // Below zero no arrival figure is shown, so the shortfall is stated against the whole reserve.
        arrivalSoc != null && arrivalSoc < 0.0 -> "$reserve% 넘게 부족"
        arrivalSoc != null -> "${(reserve - floor(arrivalSoc).toInt()).coerceAtLeast(1)}% 부족"
        else -> "${ceil(fallback ?: 0.0).toInt()}% 부족"
    }

    /** Waiting times are lower bounds, so they round up to whole minutes. */
    fun minutes(value: Double): Int = ceil(value).toInt().coerceAtLeast(1)

    private fun wait(label: String, headline: String, reason: String = " ", action: Action? = null) =
        Hero(Verdict.WAIT, false, headline, reason, null, Tone.NEUTRAL, action, label)

    /** Hero for the whole screen state: blocked states first, then the Stay/Go decision. */
    fun present(s: StayGoUiState): Hero = when (s.screen) {
        Screen.RESTRICTION_UNKNOWN, Screen.DRIVING -> wait("잠김", "주행 중에는 조작할 수 없습니다")
        Screen.CONSENT_REQUIRED -> wait("동의 필요", "정보 이용 안내를 확인해 주세요")
        Screen.VEHICLE_LINK_UNAVAILABLE -> when (s.vehicleLinkFailure) {
            VehicleLinkFailure.PERMISSION_DENIED ->
                wait("권한 필요", "차량 정보 권한이 필요합니다", "배터리와 충전 상태 확인에 사용합니다", Action.GRANT_PERMISSION)
            VehicleLinkFailure.SOC_UNSUPPORTED -> wait("사용 불가", "이 차량에서는 사용할 수 없습니다", "차량이 배터리 잔량을 제공하지 않습니다")
            else -> wait("연결 안 됨", "차량과 연결할 수 없습니다", "연결을 다시 시도하고 있습니다")
        }
        Screen.CONNECTING -> wait("확인 중", "차량 정보 확인 중")
        Screen.CHARGING_UNCONFIRMED ->
            wait("확인 필요", "충전 상태를 확인할 수 없습니다", "급속충전 중이면 아래 버튼을 누르세요", Action.CONFIRM_CHARGING)
        Screen.TARGET_SOC_NEEDED -> wait("입력 필요", "목표 배터리를 설정하세요", "내비 도착 배터리가 없어 목표를 기준으로 합니다")
        else -> {
            val a = s.arrival
            val via = s.route as? RouteState.ViaStop
            val gain = via?.comparison?.gainMinutes ?: 0.0
            when {
                a?.basis == ArrivalBasis.DRIVER_TARGET -> presentTarget(s)
                s.decision.rule == 5 && via != null && gain > 0.0 -> presentFasterStop(s, via, gain)
                else -> present(
                    s.decision, a?.socPct, s.socPercent, Params(reserveSocPct = s.reserveSocPct.toDouble()),
                    withoutStop = a?.basis == ArrivalBasis.NAVI_ROUTE_ENERGY,
                    slowdownKw = s.power?.takeIf { it.sessionMaxTrusted }?.sessionMaxKw?.let { it * s.lateRatio },
                )
            }
        }
    }

    /**
     * Hero for a decision. [withoutStop] marks an arrival level computed for driving on without the charging
     * stop the navigation planned; the wording must say so, because the navigation's own figure includes it.
     */
    fun present(
        d: Decision, arrivalSoc: Double?, soc: Int?, params: Params = Params(), withoutStop: Boolean = false, slowdownKw: Double? = null,
    ): Hero {
        val reserveValue = params.reserveSocPct
        val reserve = reserveValue.roundToInt()
        val a = arrivalSoc?.let { soc(it, reserveValue) } ?: "--%"
        val ratio = d.powerRatio?.let { (it * 100).roundToInt() }
        val leaving = if (withoutStop) "경유 충전 없이 가면" else "지금 가면"
        // The one sentence a shortfall needs: where the car would arrive and how far that is from the reserve.
        val short = "$leaving 도착 배터리 $a · 예비 $reserve%에 ${shortfall(arrivalSoc, reserve, d.deficitPct)}"
        return when (d.state) {
            Decision.State.NOT_CHARGING -> wait(
                "충전 전", "충전기를 연결하세요",
                when {
                    arrivalSoc == null -> "급속충전 중에 사용할 수 있습니다"
                    arrivalSoc >= reserveValue -> "지금 가도 도착 배터리 $a"
                    else -> short
                },
            )
            Decision.State.NO_DESTINATION -> wait("목적지 필요", "내비에 목적지를 설정하세요")
            Decision.State.WAITING_NAVI -> wait("확인 중", "도착 배터리 확인 중")
            Decision.State.CHARGE_FINISHED ->
                if (d.emphasis == Emphasis.GO) {
                    Hero(Verdict.GO, true, "충전이 끝났습니다", "지금 출발하면 도착 배터리 $a", null, Tone.NEUTRAL)
                } else {
                    wait("충전 종료", "충전이 끝났습니다", "내비에서 경로를 확인하세요")
                }
            Decision.State.CHARGE_STOPPED_SHORT ->
                Hero(Verdict.WAIT, false, "충전이 멈췄습니다", short, "충전기를 확인하세요", Tone.WARNING, label = "충전 멈춤")
            Decision.State.SHORT_OF_RESERVE -> Hero(
                Verdict.STAY, true,
                d.extraWaitMinutes?.let { "최소 ${minutes(it)}분 더 충전하세요" } ?: "조금 더 충전하세요",
                short, null, Tone.NEUTRAL,
            )
            Decision.State.RESERVE_MET_POWER_HIGH -> Hero(
                Verdict.STAY, false, "아직 빠르게 충전 중",
                if (slowdownKw != null) "${slowdownKw.roundToInt()}\u00A0kW 아래로 줄면 출발 권장" else "지금 출발해도 예비 $reserve%는 남습니다",
                null, Tone.NEUTRAL,
            )
            Decision.State.RESERVE_MET_POWER_LOW -> Hero(
                Verdict.GO, true, "지금 출발하세요", "충전 전력이 최대의 ${ratio ?: "--"}%로 줄었습니다", null, Tone.NEUTRAL,
            )
            Decision.State.RESERVE_MET_SOC_FALLBACK_HIGH -> Hero(
                Verdict.GO, true, "지금 출발하세요", "배터리 ${soc ?: "--"}% · 충전이 느려지는 구간입니다", null, Tone.NEUTRAL,
            )
            Decision.State.RESERVE_MET_SOC_FALLBACK_LOW -> Hero(Verdict.STAY, false, "아직 빠르게 충전되는 구간", " ", null, Tone.NEUTRAL)
        }.let { if (d.emphasis == Emphasis.NONE) it.copy(strong = false) else it }
    }

    /**
     * Rule 5: filling the deficit at the stop the navigation planned is faster than staying. Both options are
     * offered with equal weight, and always with what is unknown: the stop's queue and faults.
     */
    private fun presentFasterStop(s: StayGoUiState, via: RouteState.ViaStop, gainMinutes: Double): Hero {
        val source = when {
            via.outputSource == OutputSource.SNAPSHOT -> " (${via.snapshotAsOf ?: "이전"} 자료)"
            via.comparison?.expectedPowerEstimated == true -> " (추정)"
            else -> ""
        }
        val here = s.decision.extraWaitMinutes?.let { "여기서는 최소 ${minutes(it)}분 · " } ?: ""
        return Hero(
            Verdict.CHOICE, false,
            "경유하면 약 ${gainMinutes.roundToInt()}분 빠릅니다",
            "$here${shortStopName(via.stopName)} ${via.maxPowerKw?.roundToInt() ?: "--"}\u00A0kW ${via.chargerCount ?: "--"}기$source",
            "대기·고장은 알 수 없습니다", Tone.NEUTRAL,
        )
    }

    /** POI names arrive as "청도새마을휴게소(부산방향) 전기차충전소"; the screen shows the rest area only. */
    fun shortStopName(poi: String) = poi.replace("전기차충전소", "").replace(Regex("\\(.*?\\)"), "").trim()

    /** The navigation gives no arrival estimate: the verdict compares the current level with the driver's target. */
    private fun presentTarget(s: StayGoUiState): Hero {
        val a = s.arrival
        val levels = "배터리 ${s.socPercent ?: "--"}% · 목표 ${s.manualTargetSoc ?: "--"}%"
        return when {
            a?.reserveMet == true && s.decision.emphasis == Emphasis.GO ->
                Hero(Verdict.GO, true, "목표에 도달했습니다", levels, null, Tone.NEUTRAL)
            a?.reserveMet == true -> Hero(Verdict.STAY, false, "목표 도달 · 아직 빠르게 충전 중", levels, null, Tone.NEUTRAL)
            else -> Hero(
                Verdict.STAY, s.decision.emphasis != Emphasis.NONE,
                a?.extraWaitMinutes?.let { "최소 ${minutes(it)}분 더 충전하세요" } ?: "목표까지 더 충전하세요",
                levels, null, Tone.NEUTRAL,
            )
        }
    }

    /**
     * Power trend over the last [windowMs]: compares the newest sample with the oldest one in the window.
     * Changes under [tolerance] (relative) read as flat.
     */
    fun trend(samples: List<Pair<Long, Double>>, windowMs: Long = 20_000L, tolerance: Double = 0.05): Trend? {
        if (samples.size < 2) return null
        val (tNow, pNow) = samples.last()
        val past = samples.firstOrNull { tNow - it.first <= windowMs } ?: return null
        if (past === samples.last() || past.second <= 0.0) return null
        val change = (pNow - past.second) / past.second
        return when {
            change > tolerance -> Trend.UP
            change < -tolerance -> Trend.DOWN
            else -> Trend.FLAT
        }
    }
}
