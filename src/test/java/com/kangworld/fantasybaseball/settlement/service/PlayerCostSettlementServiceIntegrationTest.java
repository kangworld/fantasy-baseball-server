package com.kangworld.fantasybaseball.settlement.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerDailyPointDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.point.model.PlayerDailyPoint;
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;

@MySqlContainerIntegrationTest
class PlayerCostSettlementServiceIntegrationTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 1, 2, 0);

    @Autowired private PlayerCostSettlementService service;
    @Autowired private PlayerDao players;
    @Autowired private PlayerDailyPointDao points;
    @MockitoSpyBean private PlayerProfilePointDao profiles;

    /** 비활성 투수와 전날 프로필만 있는 타자는 점수가 높아도 당일 타자 순위에 영향을 주지 않는다. */
    @Test
    void 당일_프로필이_있는_활성_선수의_비용만_바꾼다() {
        // given 5번은 비활성 투수, 6번은 활성 투수, 7번은 전날에만 프로필이 있는 타자다.
        players.upsertAll(List.of(
                player(1, PlayerType.BATTER, PlayerStatus.ACTIVE), player(2, PlayerType.BATTER, PlayerStatus.ACTIVE),
                player(3, PlayerType.BATTER, PlayerStatus.ACTIVE), player(4, PlayerType.BATTER, PlayerStatus.ACTIVE),
                player(5, PlayerType.PITCHER, PlayerStatus.INACTIVE), player(6, PlayerType.PITCHER, PlayerStatus.ACTIVE),
                player(7, PlayerType.BATTER, PlayerStatus.ACTIVE)));
        profiles.insertAll(List.of(
                profile(20260831, 1, 3), profile(20260831, 7, 3),
                profile(20260901, 1, 4), profile(20260901, 2, 4), profile(20260901, 3, 4),
                profile(20260901, 4, 4), profile(20260901, 5, 5), profile(20260901, 6, 4)));
        points.upsertAll(List.of(point(1, 40), point(2, 30), point(3, 20), point(4, 10),
                point(5, 100), point(6, 90), point(7, 80)));

        // when 9월 1일의 선수 유형을 확인하고 비용을 정산한다.
        assertThat(profiles.findActivePlayerTypesByDateId(20260901)).isEqualTo(Map.of(
                1L, PlayerType.BATTER, 2L, PlayerType.BATTER, 3L, PlayerType.BATTER,
                4L, PlayerType.BATTER, 6L, PlayerType.PITCHER));
        service.settle(LocalDate.of(2026, 9, 1));

        // then 타자 1위는 1번이다. 5번의 비용과 모든 선수의 누적 기록, 생성·수정 시각, 전날 프로필은 그대로다.
        assertThat(profiles.findByDateId(20260901)).usingRecursiveComparison().isEqualTo(List.of(
                profile(20260901, 1, 2), profile(20260901, 2, 1), profile(20260901, 3, 1),
                profile(20260901, 4, 1), profile(20260901, 5, 5), profile(20260901, 6, 1)));
        assertThat(profiles.findByDateId(20260831)).usingRecursiveComparison().isEqualTo(List.of(
                profile(20260831, 1, 3), profile(20260831, 7, 3)));
    }

    /** 산정 대상을 읽을 때 시작한 트랜잭션은 일괄 갱신 실패 시 이미 바꾼 비용까지 되돌린다. */
    @Test
    void 두_선수_중_한_명의_비용만_바꾼_뒤_실패하면_기존_비용을_복구한다() {
        // given 기록이 없는 두 선수 중 11번의 비용을 1로 갱신한 직후 실패한다.
        players.upsertAll(List.of(player(11, PlayerType.BATTER, PlayerStatus.ACTIVE),
                player(12, PlayerType.BATTER, PlayerStatus.ACTIVE)));
        profiles.insertAll(List.of(profile(20260916, 11, 4), profile(20260916, 12, 3)));
        doAnswer(invocation -> {
            assertThat(isActualTransactionActive()).isTrue();
            return invocation.callRealMethod();
        }).when(profiles).findActivePlayerTypesByDateId(20260916);
        doAnswer(invocation -> {
            assertThat(isActualTransactionActive()).isTrue();
            Map<Long, Integer> costs = invocation.getArgument(1);
            profiles.updateCostAll(20260916, Map.of(11L, costs.get(11L)));
            assertThat(profiles.findByDateId(20260916)).extracting(PlayerProfile::getCost).containsExactly(1, 3);
            throw new IllegalStateException("비용 갱신 중단");
        }).when(profiles).updateCostAll(eq(20260916), argThat(costs -> costs.size() == 2));

        // when 첫 행을 쓴 뒤 발생한 예외가 정산 호출자에게 전달된다.
        assertThatThrownBy(() -> service.settle(LocalDate.of(2026, 9, 16)))
                .isInstanceOf(IllegalStateException.class).hasMessage("비용 갱신 중단");

        // then 트랜잭션이 끝난 뒤 두 선수 모두 기존 비용으로 조회된다.
        assertThat(profiles.findByDateId(20260916)).extracting(PlayerProfile::getCost).containsExactly(4, 3);
    }

    private Player player(long id, PlayerType type, PlayerStatus status) {
        return Player.builder().id(id).name("선수 " + id).teamCode("LG").type(type).status(status)
                .position(type == PlayerType.PITCHER ? PlayerPosition.P : PlayerPosition.C)
                .teamUpdatedAt(NOW).createdAt(NOW).updatedAt(NOW).build();
    }

    private PlayerProfile profile(int dateId, long playerId, int cost) {
        return PlayerProfile.builder().dateId(dateId).playerId(playerId).cost(cost)
                .point(21).avgPoint(7).pointGameCount(3)
                .createdAt(NOW.minusDays(1)).updatedAt(NOW).build();
    }

    private PlayerDailyPoint point(long playerId, int score) {
        return PlayerDailyPoint.builder().dateId(20260901).gameId("game-1").playerId(playerId).point(score)
                .createdAt(NOW).updatedAt(NOW).build();
    }
}
