package com.kangworld.fantasybaseball.settlement.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboGameRecordFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.point.dao.PlayerDailyPointDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.point.model.PlayerDailyPoint;
import com.kangworld.fantasybaseball.point.model.PlayerGamePoint;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class PlayerPointSettlementServiceTest {

    private static final LocalDate GAME_DATE = LocalDate.of(2026, 5, 11);
    private static final LocalDate SETTLEMENT_DATE = LocalDate.of(2026, 5, 12);
    private static final LocalDateTime NOW = SETTLEMENT_DATE.atTime(2, 0);

    @Autowired private PlayerPointSettlementService service;
    @Autowired private PlayerDailyPointDao dailyPoints;
    @Autowired private PlayerProfilePointDao profiles;

    @MockitoBean private KboScheduleFetchService schedules;
    @MockitoBean private KboGameRecordFetchService records;

    @BeforeEach
    void setUp() {
        given(schedules.fetchFresh(GAME_DATE)).willReturn(List.of(KboScheduleGame.builder()
                .gameId("game-2").status(KboGameStatus.FINISHED).build()));
    }

    /** 기록 조회에 실패한 날에는 이전 정산에서 저장한 점수와 프로필을 유지한다. */
    @Test
    void 경기_기록_조회가_실패하면_점수와_프로필을_쓰지_않는다() {
        // given 이전 정산은 성공했고 이번에는 KBO 기록이 누락됐다.
        insertPreviousSettlement();
        given(records.fetchFresh("game-2")).willThrow(new IllegalStateException("기록 누락"));

        // when & then 재정산을 중단하고 기존 결과를 그대로 둔다.
        assertThatThrownBy(() -> service.settle(SETTLEMENT_DATE, GAME_DATE))
                .isInstanceOf(IllegalStateException.class).hasMessage("기록 누락");
        assertPreviousSettlementUnchanged();
    }

    /** 이미 정산한 날짜에 중복된 일정이 들어와도 기존 경기 점수와 누적 프로필을 덮어쓰지 않는다. */
    @Test
    void settle은_같은_경기가_두_번_있으면_기존_점수와_프로필을_유지한다() {
        // given 100번 선수의 기존 점수는 9점이고 이번 기록에는 2안타가 있다.
        insertPreviousSettlement();
        given(schedules.fetchFresh(GAME_DATE)).willReturn(List.of(
                KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.FINISHED).build(),
                KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.FINISHED).build()));
        givenRecord(batter("100", 2), pitcher("200", "1"));

        // when 같은 경기의 점수를 두 번 반영하기 전에 중단한다.
        assertThatThrownBy(() -> service.settle(SETTLEMENT_DATE, GAME_DATE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("정산 대상 경기 ID가 중복되었습니다. gameId=game-2");

        // then 기록은 한 번만 읽고 이전 결과를 그대로 둔다.
        verify(records).fetchFresh("game-2");
        assertPreviousSettlementUnchanged();
    }

    /** 경기 취소 후 다시 정산하면 그 경기의 점수와 신규 출전을 지우고 전날 프로필만 이월한다. */
    @Test
    void settle은_취소된_경기의_점수와_출전_일수를_재정산에서_제외한다() {
        // given 100번은 전날까지 2일간 12점을 얻었고 200번은 이날 처음 출전했다.
        profiles.insertAll(List.of(profile(20260511, 100L, 12, 2)));
        givenRecord(batter("100", 2), pitcher("200", "1"));
        service.settle(SETTLEMENT_DATE, GAME_DATE);
        var playerIds = Set.of(100L, 200L);
        assertThat(dailyPoints.findGamePointsByPlayerIds(20260512, playerIds)).containsExactlyInAnyOrder(
                new PlayerGamePoint(100L, "game-2", 4), new PlayerGamePoint(200L, "game-2", 3));
        assertThat(profiles.findByDateId(20260512))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint,
                        PlayerProfile::getPointGameCount, PlayerProfile::getAvgPoint)
                .containsExactlyInAnyOrder(tuple(100L, 16, 3, 5), tuple(200L, 3, 1, 3));

        // when 최신 일정에서 유일한 경기가 취소돼 같은 날을 다시 정산한다.
        given(schedules.fetchFresh(GAME_DATE)).willReturn(List.of(KboScheduleGame.builder()
                .gameId("game-2").status(KboGameStatus.CANCELED).build()));
        service.settle(SETTLEMENT_DATE, GAME_DATE);

        // then 기록은 다시 조회하지 않는다. 100번만 남고 평균은 5점에서 전날의 6점으로 돌아간다.
        verify(records).fetchFresh("game-2");
        assertThat(dailyPoints.findGamePointsByPlayerIds(20260512, playerIds)).isEmpty();
        assertThat(profiles.findByDateId(20260512))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint, PlayerProfile::getPointGameCount,
                        PlayerProfile::getAvgPoint, PlayerProfile::getCost)
                .containsExactly(tuple(100L, 12, 2, 6, 10));
    }

    /** 투타 양쪽에 나온 선수는 같은 경기에서 얻은 점수를 합치고 출전 횟수는 한 번만 늘린다. */
    @Test
    void settle은_같은_선수의_타격_4점과_투구_3점을_합산한다() {
        // given 전날까지 두 번 출전해 10점을 얻은 선수가 2안타를 치고 1이닝을 던졌다.
        profiles.insertAll(List.of(profile(20260511, 100L, 10, 2)));
        givenRecord(batter("100", 2), pitcher("100", "1"));

        // when 실제 배점표에 따라 안타당 2점과 아웃당 1점을 더한다.
        service.settle(SETTLEMENT_DATE, GAME_DATE);

        // then 경기 점수는 7점이고 누적 점수 17점을 출전 3회로 나누면 평균은 5점이다.
        assertThat(dailyPoints.findGamePointsByPlayerIds(20260512, Set.of(100L)))
                .containsExactly(new PlayerGamePoint(100L, "game-2", 7));
        assertThat(profiles.findByDateId(20260512))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint,
                        PlayerProfile::getPointGameCount, PlayerProfile::getAvgPoint)
                .containsExactly(tuple(100L, 17, 3, 5));
    }

    /** 더블헤더는 경기별로 점수를 남기고 두 경기 합계가 0점이어도 출전 일수를 하루 늘린다. */
    @Test
    void 더블헤더의_투타_점수는_경기별로_합치고_출전은_하루만_센다() {
        // given 100번은 두 경기 모두 투타로 출전했고 200번은 첫 경기에서 1안타, 두 번째 경기에서 2삼진을 기록했다.
        profiles.insertAll(List.of(profile(20260511, 100L, 18, 2), profile(20260511, 200L, 30, 2)));
        given(schedules.fetchFresh(GAME_DATE)).willReturn(List.of(
                KboScheduleGame.builder().gameId("game-1").status(KboGameStatus.FINISHED).build(),
                KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.FINISHED).build()));
        given(records.fetchFresh("game-1")).willReturn(KboGameRecord.builder()
                .gameId("game-1").status(KboGameStatus.FINISHED).completeBoxScore(true)
                .batterRecords(List.of(batter("100", 2), batter("200", 1)))
                .pitcherRecords(List.of(pitcher("100", "1"))).build());
        given(records.fetchFresh("game-2")).willReturn(KboGameRecord.builder()
                .gameId("game-2").status(KboGameStatus.FINISHED).completeBoxScore(true)
                .batterRecords(List.of(batter("100", 1), KboBatterRecord.builder().playerCode("200").ab(2).kk(2).build()))
                .pitcherRecords(List.of(pitcher("100", "1"))).build());

        // when 같은 날 열린 두 경기를 정산한다.
        service.settle(SETTLEMENT_DATE, GAME_DATE);

        // then 100번은 12점, 200번은 0점을 더하고 둘 다 누적 점수를 출전 일수 3일로 나눈다.
        assertThat(dailyPoints.findGamePointsByPlayerIds(20260512, Set.of(100L, 200L)))
                .containsExactlyInAnyOrder(
                        new PlayerGamePoint(100L, "game-1", 7), new PlayerGamePoint(100L, "game-2", 5),
                        new PlayerGamePoint(200L, "game-1", 2), new PlayerGamePoint(200L, "game-2", -2));
        assertThat(profiles.findByDateId(20260512))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint,
                        PlayerProfile::getPointGameCount, PlayerProfile::getAvgPoint)
                .containsExactlyInAnyOrder(tuple(100L, 30, 3, 10), tuple(200L, 30, 3, 10));
    }

    /** 같은 경기에서도 장타 추가점은 타자에게, QS+와 자책점 감점은 투수에게만 반영한다. */
    @Test
    void settle은_2루타와_QS플러스를_선수별로_정산한다() {
        // given 타자는 2루타 한 개를 쳤고 투수는 7이닝에 3자책점을 기록했다.
        var batter = KboBatterRecord.builder().playerCode("100").ab(1).hit(1).paResults(List.of("우중2")).build();
        var pitcher = KboPitcherRecord.builder().playerCode("200").inn("7").er(3).build();
        givenRecord(batter, pitcher);

        // when DB에서 읽은 활성 규칙으로 두 선수의 점수를 계산한다.
        service.settle(SETTLEMENT_DATE, GAME_DATE);

        // then 타자는 안타 2점과 추가 2점, 투수는 아웃 21점과 QS+ 6점에서 자책점 9점을 뺀다.
        assertThat(dailyPoints.findGamePointsByPlayerIds(20260512, Set.of(100L, 200L)))
                .containsExactlyInAnyOrder(new PlayerGamePoint(100L, "game-2", 4), new PlayerGamePoint(200L, "game-2", 18));
    }

    /** 활성 배점이 없어도 경기별로 0점을 저장하고 기존 타자와 신규 투수의 출전 일수를 늘린다. */
    @Test
    @Sql("/sql/disable-point-rules.sql")
    void 활성_배점이_없으면_타자와_투수_모두_0점으로_출전을_기록한다() {
        // given 기본 배점으로는 2안타를 친 타자가 4점, 1이닝을 던진 투수가 3점을 얻는다.
        profiles.insertAll(List.of(profile(20260511, 100L, 12, 2)));
        givenRecord(batter("100", 2), pitcher("200", "1"));

        // when 모든 배점을 비활성화한 상태에서 경기를 정산한다.
        service.settle(SETTLEMENT_DATE, GAME_DATE);

        // then 타자의 평균은 6점에서 4점으로 내려가고 처음 출전한 투수의 평균은 0점이다.
        assertThat(dailyPoints.findGamePointsByPlayerIds(20260512, Set.of(100L, 200L)))
                .containsExactlyInAnyOrder(new PlayerGamePoint(100L, "game-2", 0), new PlayerGamePoint(200L, "game-2", 0));
        assertThat(profiles.findByDateId(20260512))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint,
                        PlayerProfile::getPointGameCount, PlayerProfile::getAvgPoint)
                .containsExactlyInAnyOrder(tuple(100L, 12, 3, 4), tuple(200L, 0, 1, 0));
    }

    /** 출전한 선수는 0점이어도 평균 계산에 포함하고 무출전 선수는 전날까지의 평균을 유지한다. */
    @Test
    void settle은_출전_0점과_무출전을_구분하고_신규_선수의_첫_출전도_센다() {
        // given 기존 선수 100번은 무안타, 200번은 무출전이고 신규 투수 300번은 아웃을 잡지 못했다.
        profiles.insertAll(List.of(profile(20260511, 100L, 30, 3), profile(20260511, 200L, 30, 3)));
        givenRecord(batter("100", 0), pitcher("300", "0"));

        // when 출전한 두 선수 모두 0점으로 정산한다.
        service.settle(SETTLEMENT_DATE, GAME_DATE);

        // then 무출전 선수의 경기 점수는 없고 신규 선수의 첫 프로필 비용은 2다.
        assertThat(dailyPoints.findGamePointsByPlayerIds(20260512, Set.of(100L, 200L, 300L)))
                .containsExactlyInAnyOrder(new PlayerGamePoint(100L, "game-2", 0), new PlayerGamePoint(300L, "game-2", 0));
        assertThat(profiles.findByDateId(20260512))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint, PlayerProfile::getPointGameCount,
                        PlayerProfile::getAvgPoint, PlayerProfile::getCost)
                .containsExactlyInAnyOrder(tuple(100L, 30, 4, 7, 10), tuple(200L, 30, 3, 10, 10), tuple(300L, 0, 1, 0, 2));
    }

    /** 선수 코드를 읽을 수 없으면 ID 0으로 점수를 쓰거나 기존 정산 내역을 삭제해서는 안 된다. */
    @ParameterizedTest
    @CsvSource({", 200, true", "100, '   ', true", "1A, 200, false", "100, 9223372036854775808, false"})
    void settle은_첫_변환에서_코드_누락과_형식_오류를_구분하고_기존_정산을_유지한다(
            String batterCode, String pitcherCode, boolean missing) {
        // given 기존 결과가 있는 날짜에 잘못된 타자 또는 투수 코드가 들어왔다.
        insertPreviousSettlement();
        givenRecord(batter(batterCode, 2), pitcher(pitcherCode, "1"));

        // when 빈 코드는 누락으로 알리고 형식 오류에는 숫자 변환 실패 원인을 남긴다.
        var failure = assertThatThrownBy(() -> service.settle(SETTLEMENT_DATE, GAME_DATE))
                .isInstanceOf(IllegalStateException.class);
        if (missing) {
            failure.hasMessage("KBO 선수 ID가 비어 있습니다.").hasNoCause();
        } else {
            failure.hasMessage("KBO 선수 ID 형식이 올바르지 않습니다.").hasCauseInstanceOf(NumberFormatException.class);
        }

        // then 같은 트랜잭션에서 읽어 롤백 전에 기존 점수나 프로필을 지운 경우도 검출한다.
        assertPreviousSettlementUnchanged();
    }

    private void insertPreviousSettlement() {
        dailyPoints.upsertAll(List.of(PlayerDailyPoint.builder().dateId(20260512).gameId("game-2")
                .playerId(100L).point(9).createdAt(NOW).updatedAt(NOW).build()));
        profiles.insertAll(List.of(profile(20260512, 100L, 18, 3)));
    }

    private void assertPreviousSettlementUnchanged() {
        assertThat(dailyPoints.findGamePointsByPlayerIds(20260512, Set.of(0L, 100L, 200L)))
                .containsExactly(new PlayerGamePoint(100L, "game-2", 9));
        assertThat(profiles.findByDateId(20260512))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint, PlayerProfile::getPointGameCount,
                        PlayerProfile::getAvgPoint, PlayerProfile::getCost)
                .containsExactly(tuple(100L, 18, 3, 6, 10));
    }

    private void givenRecord(KboBatterRecord batter, KboPitcherRecord pitcher) {
        given(records.fetchFresh("game-2")).willReturn(KboGameRecord.builder()
                .gameId("game-2").status(KboGameStatus.FINISHED).completeBoxScore(true)
                .batterRecords(List.of(batter)).pitcherRecords(List.of(pitcher)).build());
    }

    private KboBatterRecord batter(String code, int hits) {
        return KboBatterRecord.builder().playerCode(code).name("타자").ab(2).hit(hits).build();
    }

    private KboPitcherRecord pitcher(String code, String innings) {
        return KboPitcherRecord.builder().playerCode(code).name("투수").inn(innings).build();
    }

    private PlayerProfile profile(int dateId, long playerId, int point, int pointGameCount) {
        return PlayerProfile.builder()
                .dateId(dateId).playerId(playerId).cost(10)
                .point(point).avgPoint(point / pointGameCount).pointGameCount(pointGameCount)
                .createdAt(NOW).updatedAt(NOW).build();
    }

}
