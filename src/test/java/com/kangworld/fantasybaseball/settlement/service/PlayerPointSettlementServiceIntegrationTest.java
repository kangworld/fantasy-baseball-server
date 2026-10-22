package com.kangworld.fantasybaseball.settlement.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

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
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;

@MySqlContainerIntegrationTest
class PlayerPointSettlementServiceIntegrationTest {

    private static final LocalDate GAME_DATE = LocalDate.of(2026, 9, 23);
    private static final LocalDate SETTLEMENT_DATE = GAME_DATE.plusDays(1);
    private static final LocalDateTime NOW = SETTLEMENT_DATE.atTime(2, 0);
    private static final Set<Long> PLAYER_IDS = Set.of(100L, 200L, 999L);

    @Autowired private PlayerPointSettlementService service;
    @Autowired private PlayerDailyPointDao points;
    @MockitoSpyBean private PlayerProfilePointDao profiles;
    @MockitoBean private KboScheduleFetchService schedules;
    @MockitoBean private KboGameRecordFetchService records;

    /** 프로필 저장 도중 실패하면 기존 결과를 복구하고 재실행해도 하루치만 반영한다. */
    @Test
    void 프로필을_일부_저장한_뒤_실패하면_경기_점수와_프로필을_함께_롤백한다() {
        // given 이전 정산에만 있던 999번 선수의 기록을 더블헤더 결과로 교체한다.
        profiles.insertAll(List.of(profile(20260923, 100L, 12, 2), profile(20260924, 999L, 9, 1)));
        points.upsertAll(List.of(PlayerDailyPoint.builder().dateId(20260924).gameId("old").playerId(999L)
                .point(9).createdAt(NOW).updatedAt(NOW).build()));
        given(schedules.fetchFresh(GAME_DATE)).willAnswer(invocation -> {
            assertThat(isActualTransactionActive()).isFalse();
            return List.of(
                    KboScheduleGame.builder().gameId("game-1").status(KboGameStatus.FINISHED).build(),
                    KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.FINISHED).build());
        });
        givenRecord("game-1", 2);
        givenRecord("game-2", 1);
        duplicateFirstProfileOnce();

        // when 첫 프로필을 저장한 뒤 같은 키로 다시 삽입한다.
        assertThatThrownBy(() -> service.settle(SETTLEMENT_DATE, GAME_DATE))
                .isInstanceOf(DuplicateKeyException.class);

        // then 새 점수와 프로필은 사라지고 삭제했던 999번의 두 행이 모두 남는다.
        assertThat(points.findGamePointsByPlayerIds(20260924, PLAYER_IDS))
                .containsExactly(new PlayerGamePoint(999L, "old", 9));
        assertThat(profiles.findByDateId(20260924))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint,
                        PlayerProfile::getPointGameCount, PlayerProfile::getAvgPoint, PlayerProfile::getCost)
                .containsExactly(tuple(999L, 9, 1, 9, 8));

        // when & then 복구 후 같은 날짜를 두 번 정산해도 점수와 출전 일수는 한 번만 늘어난다.
        service.settle(SETTLEMENT_DATE, GAME_DATE);
        assertCommittedSettlement();
        service.settle(SETTLEMENT_DATE, GAME_DATE);
        assertCommittedSettlement();
    }

    private void givenRecord(String gameId, int hits) {
        given(records.fetchFresh(gameId)).willAnswer(invocation -> {
            assertThat(isActualTransactionActive()).isFalse();
            return KboGameRecord.builder()
                    .gameId(gameId).status(KboGameStatus.FINISHED).completeBoxScore(true)
                    .batterRecords(List.of(KboBatterRecord.builder().playerCode("100").ab(2).hit(hits).build()))
                    .pitcherRecords(List.of(KboPitcherRecord.builder().playerCode("200").inn("0").build()))
                    .build();
        });
    }

    private void duplicateFirstProfileOnce() {
        doAnswer(invocation -> {
            // 두 종류의 기존 행을 삭제하고 새 경기 점수를 쓴 뒤에만 중복 키 오류를 일으킨다.
            assertThat(isActualTransactionActive()).isTrue();
            assertThat(profiles.findByDateId(20260924)).isEmpty();
            assertGamePoints();

            List<PlayerProfile> replacements = invocation.getArgument(0);
            profiles.insertAll(List.of(replacements.get(0)));
            assertThat(profiles.findByDateId(20260924)).extracting(PlayerProfile::getPlayerId).containsExactly(100L);
            return invocation.callRealMethod();
        }).doCallRealMethod().when(profiles).insertAll(argThat(rows -> rows.size() == 2));
    }

    private void assertCommittedSettlement() {
        assertGamePoints();
        assertThat(profiles.findByDateId(20260924))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint,
                        PlayerProfile::getPointGameCount, PlayerProfile::getAvgPoint, PlayerProfile::getCost)
                .containsExactlyInAnyOrder(tuple(100L, 18, 3, 6, 8), tuple(200L, 0, 1, 0, 2));
        assertThat(profiles.findByDateId(20260923))
                .extracting(PlayerProfile::getPlayerId, PlayerProfile::getPoint, PlayerProfile::getPointGameCount)
                .containsExactly(tuple(100L, 12, 2));
    }

    private void assertGamePoints() {
        assertThat(points.findGamePointsByPlayerIds(20260924, PLAYER_IDS))
                .containsExactlyInAnyOrder(
                        new PlayerGamePoint(100L, "game-1", 4), new PlayerGamePoint(100L, "game-2", 2),
                        new PlayerGamePoint(200L, "game-1", 0), new PlayerGamePoint(200L, "game-2", 0));
    }

    private PlayerProfile profile(int dateId, long playerId, int point, int days) {
        return PlayerProfile.builder().dateId(dateId).playerId(playerId).cost(8)
                .point(point).pointGameCount(days).avgPoint(point / days)
                .createdAt(NOW).updatedAt(NOW).build();
    }
}
