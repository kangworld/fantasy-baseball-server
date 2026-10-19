package com.kangworld.fantasybaseball.point.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.model.BatterGameRecord;
import com.kangworld.fantasybaseball.point.model.BatterPointRecordCode;
import com.kangworld.fantasybaseball.point.model.CalculatedPlayerPoint;
import com.kangworld.fantasybaseball.point.model.PointRule;
import com.kangworld.fantasybaseball.point.model.PitcherGameRecord;
import com.kangworld.fantasybaseball.point.model.PitcherPointRecordCode;
import com.kangworld.fantasybaseball.point.model.PointRecordCode;

@SpringJUnitConfig(PointCalculator.class)
class PointCalculatorTest {

    @Autowired
    private PointCalculator calculator;

    /** 타격 기록과 타석 결과에 흩어진 가점과 감점을 모두 합산한다. */
    @Test
    void 타자_명시필드와_문자열_기록을_포인트로_계산한다() {
        // given
        BatterGameRecord record = BatterGameRecord.builder()
                .gameId("20260506WOSS02026")
                .playerId(72443)
                .hit(3)
                .hr(1)
                .bb(1)
                .run(2)
                .rbi(4)
                .kk(1)
                .sb(1)
                .paResults(List.of("좌2", "우중3", "사구", "투희번", "중희비", "유병"))
                .cs(1)
                .runnerOut(1)
                .build();

        // when
        CalculatedPlayerPoint point = calculator.calculateBatter(record, batterRules());

        // then
        assertThat(point.point()).isEqualTo(29);
    }

    /** 단타에는 기본 점수만 주고 장타에는 종류별 추가 점수를 한 번만 더한다. */
    @ParameterizedTest
    @CsvSource({"좌안, 0, 2", "우중2, 0, 4", "좌중3, 0, 6", "중홈, 1, 8"})
    void 안타_한_개의_종류에_따라_장타_추가점을_더한다(String result, int homeRuns, int expected) {
        // given 홈런도 안타 수에 포함한다.
        var record = BatterGameRecord.builder().gameId("game").playerId(1L)
                .hit(1).hr(homeRuns).paResults(List.of(result)).build();

        // when 안타 2점에 2루타 2점, 3루타 4점 또는 홈런 6점을 더한다.
        var point = calculator.calculateBatter(record, batterRules());

        // then 장타가 단타로 처리되거나 안타 점수가 빠지면 안 된다.
        assertThat(point).isEqualTo(new CalculatedPlayerPoint("game", 1L, expected));
    }

    /** 투구 이닝과 승리, 탈삼진, QS+ 점수에서 피안타와 자책점 등 감점을 뺀다. */
    @Test
    void 투수_이닝_승패홀세_QS_부정기록을_포인트로_계산한다() {
        // given
        PitcherGameRecord record = PitcherGameRecord.builder()
                .gameId("20260506WOSS02026")
                .playerId(65320)
                .inn("7")
                .hit(3)
                .er(1)
                .bb(1)
                .bbhp(2)
                .kk(5)
                .hr(1)
                .wls("승")
                .wildPitch(1)
                .balk(1)
                .build();

        // when
        CalculatedPlayerPoint point = calculator.calculatePitcher(record, pitcherRules());

        // then
        assertThat(point.point()).isEqualTo(28);
    }

    /** 이닝의 분수는 아웃 수이므로 표기가 달라도 아웃 하나마다 같은 점수를 준다. */
    @ParameterizedTest
    @CsvSource({"0, 0", "0 ⅓, 1", "0 2/3, 2", "1, 3", "5 ⅔, 17", "6, 18", "6 1/3, 19", "6 2/3, 20", "7, 21"})
    void 이닝을_아웃_수로_바꿔_배점을_적용한다(String innings, int outs) {
        // given QS와 자책점의 영향을 제외하고 아웃당 1점만 적용한다.
        var record = PitcherGameRecord.builder().inn(innings).build();
        var rules = List.of(pitcherRule(PitcherPointRecordCode.PIT_OUT, 1));

        // when & then 정수 이닝과 남은 아웃 수를 합친다.
        assertThat(calculator.calculatePitcher(record, rules).point()).isEqualTo(outs);
    }

    /** 3자책점 이하면 18~20아웃은 QS, 21아웃부터는 QS+만 적용한다. */
    @ParameterizedTest
    @CsvSource({
            "5 ⅔, 3, 0", "6, 3, 4", "6 ⅓, 3, 4", "6 ⅔, 3, 4", "7, 3, 6", "7 ⅓, 3, 6",
            "6, 4, 0", "6 ⅔, 4, 0", "7, 4, 0"
    })
    void 아웃_수와_자책점에_따라_QS와_QS플러스를_구분한다(String innings, int earnedRuns, int expected) {
        // given 아웃당 배점과 자책점 감점 없이 QS 4점과 QS+ 6점만 비교한다.
        var record = PitcherGameRecord.builder().inn(innings).er(earnedRuns).build();
        var rules = List.of(pitcherRule(PitcherPointRecordCode.PIT_QS, 4), pitcherRule(PitcherPointRecordCode.PIT_QSP, 6));

        // when & then 두 조건을 동시에 적용하면 10점이 되므로 중복도 검출한다.
        assertThat(calculator.calculatePitcher(record, rules).point()).isEqualTo(expected);
    }

    /** 7이닝 무실점에는 아웃 21점과 QS+ 6점만 적용한다. */
    @Test
    void QS플러스는_QS와_중복_계산하지_않는다() {
        // given
        PitcherGameRecord record = PitcherGameRecord.builder()
                .gameId("game")
                .playerId(1)
                .inn("7")
                .er(0)
                .build();

        // when
        CalculatedPlayerPoint point = calculator.calculatePitcher(record, pitcherRules());

        // then
        assertThat(point.point()).isEqualTo(27);
    }

    private static List<Arguments> mismatchedRules() {
        return List.of(
                Arguments.of(PlayerType.BATTER, PitcherPointRecordCode.PIT_OUT),
                Arguments.of(PlayerType.PITCHER, BatterPointRecordCode.BAT_HIT));
    }

    /** 타격 배점의 선수 유형과 기록 코드 중 하나만 어긋나도 안타 점수를 계산하지 않는다. */
    @ParameterizedTest
    @MethodSource("mismatchedRules")
    void 타자_기록에_유형이나_코드가_맞지_않는_배점을_거절한다(PlayerType type, PointRecordCode code) {
        // given DB를 거치지 않고 조합이 어긋난 배점을 직접 전달한다.
        var invalid = rule(type, code, 2);
        var batter = BatterGameRecord.builder().hit(1).build();

        // when & then 잘못된 배점은 타격 점수를 계산하는 시점에 알린다.
        assertThatThrownBy(() -> calculator.calculateBatter(batter, List.of(invalid)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("타자 기록에 적용할 수 없는 배점입니다.");
    }

    /** 투구 배점의 선수 유형과 기록 코드 중 하나만 어긋나도 아웃 점수를 계산하지 않는다. */
    @ParameterizedTest
    @MethodSource("mismatchedRules")
    void 투수_기록에_유형이나_코드가_맞지_않는_배점을_거절한다(PlayerType type, PointRecordCode code) {
        // given DB를 거치지 않고 조합이 어긋난 배점을 직접 전달한다.
        var invalid = rule(type, code, 1);
        var pitcher = PitcherGameRecord.builder().inn("1").build();

        // when & then 잘못된 배점은 투구 점수를 계산하는 시점에 알린다.
        assertThatThrownBy(() -> calculator.calculatePitcher(pitcher, List.of(invalid)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("투수 기록에 적용할 수 없는 배점입니다.");
    }

    private List<PointRule> batterRules() {
        return List.of(
                batterRule(BatterPointRecordCode.BAT_HIT, 2),
                batterRule(BatterPointRecordCode.BAT_2B, 2),
                batterRule(BatterPointRecordCode.BAT_3B, 4),
                batterRule(BatterPointRecordCode.BAT_HR, 6),
                batterRule(BatterPointRecordCode.BAT_BB, 1),
                batterRule(BatterPointRecordCode.BAT_HBP, 1),
                batterRule(BatterPointRecordCode.BAT_RUN, 2),
                batterRule(BatterPointRecordCode.BAT_RBI, 2),
                batterRule(BatterPointRecordCode.BAT_SH, 1),
                batterRule(BatterPointRecordCode.BAT_SF, 1),
                batterRule(BatterPointRecordCode.BAT_SB, 3),
                batterRule(BatterPointRecordCode.BAT_CS, -2),
                batterRule(BatterPointRecordCode.BAT_RUNNER_OUT, -2),
                batterRule(BatterPointRecordCode.BAT_SO, -1),
                batterRule(BatterPointRecordCode.BAT_GDP, -3)
        );
    }

    private List<PointRule> pitcherRules() {
        return List.of(
                pitcherRule(PitcherPointRecordCode.PIT_OUT, 1),
                pitcherRule(PitcherPointRecordCode.PIT_SO, 2),
                pitcherRule(PitcherPointRecordCode.PIT_WIN, 5),
                pitcherRule(PitcherPointRecordCode.PIT_LOSS, -3),
                pitcherRule(PitcherPointRecordCode.PIT_HOLD, 4),
                pitcherRule(PitcherPointRecordCode.PIT_SAVE, 5),
                pitcherRule(PitcherPointRecordCode.PIT_QS, 4),
                pitcherRule(PitcherPointRecordCode.PIT_QSP, 6),
                pitcherRule(PitcherPointRecordCode.PIT_HIT, -1),
                pitcherRule(PitcherPointRecordCode.PIT_HR, -4),
                pitcherRule(PitcherPointRecordCode.PIT_BB, -1),
                pitcherRule(PitcherPointRecordCode.PIT_HBP, -1),
                pitcherRule(PitcherPointRecordCode.PIT_ER, -3),
                pitcherRule(PitcherPointRecordCode.PIT_WP, -1),
                pitcherRule(PitcherPointRecordCode.PIT_BK, -1)
        );
    }

    private PointRule batterRule(PointRecordCode recordCode, int point) {
        return rule(PlayerType.BATTER, recordCode, point);
    }

    private PointRule pitcherRule(PointRecordCode recordCode, int point) {
        return rule(PlayerType.PITCHER, recordCode, point);
    }

    private PointRule rule(PlayerType playerType, PointRecordCode recordCode, int point) {
        return PointRule.builder()
                .playerType(playerType)
                .recordCode(recordCode)
                .point(point)
                .active(true)
                .build();
    }

}
