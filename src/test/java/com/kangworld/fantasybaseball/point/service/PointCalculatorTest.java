package com.kangworld.fantasybaseball.point.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.model.BatterGameRecord;
import com.kangworld.fantasybaseball.point.model.BatterPointRecordCode;
import com.kangworld.fantasybaseball.point.model.PitcherGameRecord;
import com.kangworld.fantasybaseball.point.model.PitcherPointRecordCode;
import com.kangworld.fantasybaseball.point.model.PointRecordCode;
import com.kangworld.fantasybaseball.point.model.PointRule;

class PointCalculatorTest {

    /** 투타 점수의 합계가 0이어도 출전한 선수이므로 경기 점수를 남긴다. */
    @Test
    void calculateGame은_같은_선수의_투타_점수만_합산하고_0점도_남긴다() {
        // given 100번은 삼진 두 번과 아웃 두 개를 기록했다. 200번은 타격만, 300번은 투구만 했다.
        var calculator = new PointCalculator(List.of(
                batterRule(BatterPointRecordCode.BAT_SO, -1),
                pitcherRule(PitcherPointRecordCode.PIT_OUT, 1)));
        var batters = List.of(BatterGameRecord.builder().playerId(100L).kk(2).build(),
                BatterGameRecord.builder().playerId(200L).kk(1).build());
        var pitchers = List.of(PitcherGameRecord.builder().playerId(100L).outs(2).build(),
                PitcherGameRecord.builder().playerId(300L).outs(3).build());

        // when 한 경기의 타격과 투구 기록에 각각 해당 배점을 적용한다.
        var points = calculator.calculateGame(batters, pitchers);

        // then 100번의 감점과 가점이 상쇄돼도 선수 세 명이 모두 남는다.
        assertThat(points).isEqualTo(Map.of(100L, 0, 200L, -1, 300L, 3));
    }

    /** 같은 유형의 출전 기록이 여러 건이면 마지막 점수로 덮어쓰지 않고 같은 선수끼리 합친다. */
    @Test
    void calculateGame은_같은_선수의_여러_타격과_투구_기록을_각각_더한다() {
        // given 100번은 두 타격 기록에서 총 3안타, 200번은 두 투구 기록에서 총 4아웃을 기록했다.
        var calculator = new PointCalculator(List.of(
                batterRule(BatterPointRecordCode.BAT_HIT, 2),
                pitcherRule(PitcherPointRecordCode.PIT_OUT, 1)));
        var batters = List.of(BatterGameRecord.builder().playerId(100L).hit(1).build(),
                BatterGameRecord.builder().playerId(100L).hit(2).build());
        var pitchers = List.of(PitcherGameRecord.builder().playerId(200L).outs(3).build(),
                PitcherGameRecord.builder().playerId(200L).outs(1).build());

        // when 기록 네 건을 한 경기의 점수로 합친다.
        var points = calculator.calculateGame(batters, pitchers);

        // then 안타당 2점과 아웃당 1점을 모든 기록에 적용한다.
        assertThat(points).isEqualTo(Map.of(100L, 6, 200L, 4));
    }

    /** 활성 배점이 없다는 이유로 출전 선수를 무출전으로 처리하지 않는다. */
    @Test
    void calculateGame은_배점이_없으면_타자와_투수에게_모두_0점을_기록한다() {
        // given 안타와 아웃 기록은 있지만 적용할 배점이 없다.
        var calculator = new PointCalculator(List.of());
        var batter = BatterGameRecord.builder().playerId(100L).hit(2).build();
        var pitcher = PitcherGameRecord.builder().playerId(200L).outs(3).build();

        // when 출전 선수의 점수를 계산한다.
        var points = calculator.calculateGame(List.of(batter), List.of(pitcher));

        // then 타자와 투수가 각각 0점으로 남는다.
        assertThat(points).isEqualTo(Map.of(100L, 0, 200L, 0));
    }

    /** 더블헤더 두 경기에는 같은 배점을 쓰지만 첫 경기의 점수나 출전 선수가 다음 경기로 넘어가면 안 된다. */
    @Test
    void calculateGame은_경기마다_점수를_새로_계산한다() {
        // given 타격 배점만 있고 100번은 두 경기, 200번은 첫 경기만 뛴다.
        var calculator = new PointCalculator(List.of(batterRule(BatterPointRecordCode.BAT_HIT, 2)));
        var first = BatterGameRecord.builder().playerId(100L).hit(2).build();
        var second = BatterGameRecord.builder().playerId(100L).hit(1).build();
        var pitcher = PitcherGameRecord.builder().playerId(200L).outs(3).build();

        // when 같은 계산기로 두 경기를 차례로 정산한다.
        var firstPoints = calculator.calculateGame(List.of(first), List.of(pitcher));
        var secondPoints = calculator.calculateGame(List.of(second), List.of());

        // then 첫 경기에는 투수의 0점도 남고 둘째 경기에는 안타 한 개만 반영한다.
        assertThat(firstPoints).isEqualTo(Map.of(100L, 4, 200L, 0));
        assertThat(secondPoints).isEqualTo(Map.of(100L, 2));
    }

    /** 타격 기록과 타석 결과에 흩어진 가점과 감점을 모두 합산한다. */
    @Test
    void 타격_기록과_타석_결과의_가점과_감점을_합산한다() {
        // given 3안타에 2루타와 3루타, 홈런이 하나씩 포함돼 있다.
        var calculator = new PointCalculator(batterRules());
        BatterGameRecord record = BatterGameRecord.builder()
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

        // when 타석 결과에만 나오는 기록도 배점에 포함한다.
        var points = calculator.calculateGame(List.of(record), List.of());

        // then 가점 37점에서 도루자, 주루사, 삼진, 병살타로 8점을 뺀다.
        assertThat(points).isEqualTo(Map.of(72443L, 29));
    }

    /** 단타에는 기본 점수만 주고 장타에는 종류별 추가 점수를 한 번만 더한다. */
    @ParameterizedTest
    @CsvSource({"좌안, 0, 2", "우중2, 0, 4", "좌중3, 0, 6", "중홈, 1, 8"})
    void 안타_한_개의_종류에_따라_장타_추가점을_더한다(String result, int homeRuns, int expected) {
        // given 홈런도 안타 수에 포함한다.
        var calculator = new PointCalculator(batterRules());
        var record = BatterGameRecord.builder().playerId(1L)
                .hit(1).hr(homeRuns).paResults(List.of(result)).build();

        // when 안타 2점에 2루타 2점, 3루타 4점 또는 홈런 6점을 더한다.
        var points = calculator.calculateGame(List.of(record), List.of());

        // then 장타가 단타로 처리되거나 안타 점수가 빠지면 안 된다.
        assertThat(points).isEqualTo(Map.of(1L, expected));
    }

    /** 투구 이닝과 승리, 탈삼진, QS+ 점수에서 피안타와 자책점 등 감점을 뺀다. */
    @Test
    void calculateGame은_7이닝_1자책으로_승리한_투수의_가점과_감점을_합산한다() {
        // given 7이닝 1자책으로 승리한 투수에게 피홈런과 폭투, 보크도 있다.
        var calculator = new PointCalculator(pitcherRules());
        PitcherGameRecord record = PitcherGameRecord.builder()
                .playerId(65320)
                .outs(21)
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

        // when 투구 기록의 가점과 감점을 모두 적용한다.
        var points = calculator.calculateGame(List.of(), List.of(record));

        // then 아웃과 탈삼진, 승리, QS+로 얻은 42점에서 14점을 뺀다.
        assertThat(points).isEqualTo(Map.of(65320L, 28));
    }

    /** 아웃 수에 따른 기본 점수와 별개로 승리, 패전, 홀드, 세이브 중 해당하는 결과만 반영한다. */
    @ParameterizedTest
    @CsvSource({"승, 5", "패, -3", "홀, 4", "세, 6", "'', 0", ", 0"})
    void 투수의_승패홀세에_해당하는_배점만_적용한다(String result, int expected) {
        // given 승리와 세이브를 뒤바꿔도 구분할 수 있도록 네 항목의 배점을 모두 다르게 둔다.
        var calculator = new PointCalculator(List.of(
                pitcherRule(PitcherPointRecordCode.PIT_WIN, 5),
                pitcherRule(PitcherPointRecordCode.PIT_LOSS, -3),
                pitcherRule(PitcherPointRecordCode.PIT_HOLD, 4),
                pitcherRule(PitcherPointRecordCode.PIT_SAVE, 6)));
        var pitcher = PitcherGameRecord.builder().playerId(1L).wls(result).build();

        // when & then 결과가 없으면 0점을 남긴다.
        assertThat(calculator.calculateGame(List.of(), List.of(pitcher))).isEqualTo(Map.of(1L, expected));
    }

    /** 3자책점 이하면 18~20아웃은 QS, 21아웃부터는 QS+만 적용한다. */
    @ParameterizedTest
    @CsvSource({
            "17, 3, 0", "18, 3, 4", "19, 3, 4", "20, 3, 4", "21, 3, 6", "22, 3, 6",
            "18, 4, 0", "20, 4, 0", "21, 4, 0"
    })
    void 아웃_수와_자책점에_따라_QS와_QS플러스를_구분한다(int outs, int earnedRuns, int expected) {
        // given 아웃당 배점과 자책점 감점 없이 QS 4점과 QS+ 6점만 비교한다.
        var record = PitcherGameRecord.builder().playerId(1L).outs(outs).er(earnedRuns).build();
        var calculator = new PointCalculator(List.of(
                pitcherRule(PitcherPointRecordCode.PIT_QS, 4), pitcherRule(PitcherPointRecordCode.PIT_QSP, 6)));

        // when & then 두 조건을 동시에 적용하면 10점이 되므로 중복도 검출한다.
        assertThat(calculator.calculateGame(List.of(), List.of(record))).isEqualTo(Map.of(1L, expected));
    }

    /** 7이닝 무실점에는 아웃 21점과 QS+ 6점만 적용한다. */
    @Test
    void QS플러스는_QS와_중복_계산하지_않는다() {
        // given 21아웃은 QS+가 시작되는 경계다.
        var calculator = new PointCalculator(pitcherRules());
        var pitcher = PitcherGameRecord.builder().playerId(1L).outs(21).er(0).build();

        // when & then 일반 QS 가점 4점은 더하지 않는다.
        assertThat(calculator.calculateGame(List.of(), List.of(pitcher))).isEqualTo(Map.of(1L, 27));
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
