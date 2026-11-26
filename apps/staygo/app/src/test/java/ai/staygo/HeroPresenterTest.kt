package ai.staygo

import ai.staygo.decision.Decision
import ai.staygo.decision.Emphasis
import ai.staygo.ui.HeroPresenter
import ai.staygo.ui.HeroPresenter.Trend
import ai.staygo.ui.HeroPresenter.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeroPresenterTest {

    /** The headline is the answer: how long. The reason adds up with the arrival figure; a lower bound rounds up. */
    @Test fun shortOfReserveSaysHowLongAndHowFarShort() {
        val d = Decision(2, Emphasis.STAY, Decision.State.SHORT_OF_RESERVE, deficitPct = 3.0, extraWaitMinutes = 1.4, powerRatio = 0.43)
        val h = HeroPresenter.present(d, arrivalSoc = 12.0, soc = 83)
        assertEquals(Verdict.STAY, h.verdict)
        assertTrue(h.strong)
        assertEquals("최소 2분 더 충전하세요", h.headline)
        assertEquals("지금 가면 도착 배터리 12% · 예비 15%에 3% 부족", h.reason)
        assertNull(h.chip)
    }

    /** The navigation's own figure includes the stop it planned; ours does not, and the wording says so. */
    @Test fun arrivalWithoutThePlannedStopIsWordedAsSuch() {
        val d = Decision(2, Emphasis.STAY, Decision.State.SHORT_OF_RESERVE, deficitPct = 7.0, extraWaitMinutes = 2.0)
        val h = HeroPresenter.present(d, arrivalSoc = 8.0, soc = 76, withoutStop = true)
        assertEquals("경유 충전 없이 가면 도착 배터리 8% · 예비 15%에 7% 부족", h.reason)
    }

    @Test fun latePhaseIsAStrongGoWithTheReasonTheTilesDoNotGive() {
        val d = Decision(4, Emphasis.GO, Decision.State.RESERVE_MET_POWER_LOW, powerRatio = 0.41)
        val h = HeroPresenter.present(d, arrivalSoc = 15.0, soc = 86)
        assertEquals(Verdict.GO, h.verdict)
        assertTrue(h.strong)
        assertEquals("지금 출발하세요", h.headline)
        assertEquals("충전 전력이 최대의 41%로 줄었습니다", h.reason)
        assertNull(h.chip)
    }

    @Test fun levelIsNeverRoundedUpToTheReserveOrShownBelowZero() {
        assertEquals("14%", HeroPresenter.soc(14.6, reserve = 15.0))
        assertEquals("15%", HeroPresenter.soc(15.4, reserve = 15.0))
        assertEquals("0% 미만", HeroPresenter.soc(-13.0, reserve = 15.0))
        assertEquals("15% 넘게 부족", HeroPresenter.shortfall(-13.0, 15))
        val d = Decision(2, Emphasis.STAY, Decision.State.SHORT_OF_RESERVE, deficitPct = 28.0)
        assertTrue(HeroPresenter.present(d, arrivalSoc = -13.0, soc = 59).reason.contains("0% 미만"))
    }

    @Test fun powerStillHighLeansStayAndSaysWhenToLeave() {
        val d = Decision(3, Emphasis.BOTH_STAY, Decision.State.RESERVE_MET_POWER_HIGH, powerRatio = 0.8)
        val h = HeroPresenter.present(d, 18.0, 80, slowdownKw = 115.0)
        assertEquals(Verdict.STAY, h.verdict)
        assertFalse(h.strong)
        assertEquals("115\u00A0kW 아래로 줄면 출발 권장", h.reason)
    }

    @Test fun chargingThatStoppedShortIsNotAGo() {
        val h = HeroPresenter.present(Decision(1, Emphasis.NONE, Decision.State.CHARGE_STOPPED_SHORT, deficitPct = 6.0), 9.0, 60)
        assertEquals(Verdict.WAIT, h.verdict)
        assertEquals("충전이 멈췄습니다", h.headline)
        assertEquals("지금 가면 도착 배터리 9% · 예비 15%에 6% 부족", h.reason)
        assertEquals("충전기를 확인하세요", h.chip)
        val unknown = HeroPresenter.present(Decision(1, Emphasis.NONE, Decision.State.CHARGE_FINISHED), null, 80)
        assertEquals(Verdict.WAIT, unknown.verdict)
    }

    @Test fun beforeChargingTheScreenSpeaksInFigures() {
        val idle = Decision(1, Emphasis.NONE, Decision.State.NOT_CHARGING)
        val short = HeroPresenter.present(idle, 11.0, 74)
        assertEquals(Verdict.WAIT, short.verdict)
        assertEquals("충전 전", short.label)
        assertEquals("충전기를 연결하세요", short.headline)
        assertEquals("지금 가면 도착 배터리 11% · 예비 15%에 4% 부족", short.reason)
        assertEquals("지금 가도 도착 배터리 20%", HeroPresenter.present(idle, 20.0, 74).reason)
        val none = HeroPresenter.present(Decision(null, Emphasis.NONE, Decision.State.NO_DESTINATION), null, 80)
        assertEquals("목적지 필요", none.label)
        assertFalse(none.strong)
    }

    @Test fun copyNeverNarratesTheApp() {
        // Pleos copy rule: one line <= 80 characters. House rule: state or instruction, never "the app judges".
        for (s in Decision.State.values()) {
            for (withoutStop in listOf(false, true)) {
                val h = HeroPresenter.present(
                    Decision(4, Emphasis.GO, s, deficitPct = 12.3, extraWaitMinutes = 10.5, powerRatio = 0.99), 100.0, 100,
                    withoutStop = withoutStop, slowdownKw = 115.0,
                )
                assertTrue("$s: ${h.reason}", h.reason.length <= 80)
                assertTrue("$s: ${h.headline}", h.headline.length <= 40)
                for (word in listOf("판단합니다", "안내합니다", "보여 줍니다", "SOC", "%p")) {
                    assertFalse("$s: $word", (h.headline + h.reason + (h.chip ?: "")).contains(word))
                }
            }
        }
    }

    @Test fun trendComparesWithTwentySecondsAgo() {
        val falling = (0..30).map { it * 1000L to 230.0 - it * 3 }
        assertEquals(Trend.DOWN, HeroPresenter.trend(falling))
        val flat = (0..30).map { it * 1000L to 95.0 }
        assertEquals(Trend.FLAT, HeroPresenter.trend(flat))
        assertNull(HeroPresenter.trend(listOf(0L to 100.0)))
    }
}
