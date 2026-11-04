package com.kangworld.fantasybaseball.point.dao.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.point.dao.PlayerDailyPointDao;
import com.kangworld.fantasybaseball.point.model.PlayerDailyPoint;
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;

@MySqlContainerIntegrationTest
@Transactional
class PlayerDailyPointDaoJdbcIntegrationTest {

    @Autowired
    private PlayerDailyPointDao playerDailyPointDao;

    /** 같은 경기의 점수가 정정되면 이전 점수를 교체하고 다른 선수의 기록은 별도로 남긴다. */
    @Test
    void upsertAll은_동일_날짜_경기_선수의_일간_포인트를_갱신한다() {
        // given 72443번의 점수만 10점에서 15점으로 정정한다.
        PlayerDailyPoint first = point(20260506, "game-1", 72443, 10);
        PlayerDailyPoint updated = point(20260506, "game-1", 72443, 15);
        PlayerDailyPoint pitcher = point(20260506, "game-1", 65320, 20);

        // when 정정한 점수와 다른 선수의 점수를 함께 저장한다.
        playerDailyPointDao.upsertAll(List.of(first));
        playerDailyPointDao.upsertAll(List.of(updated, pitcher));

        // then 두 선수의 최신 점수만 남고 출전하지 않은 1번은 조회되지 않는다.
        Map<Long, Integer> pointByPlayerId = playerDailyPointDao.findPointByPlayerIds(
                20260506,
                Set.of(72443L, 65320L, 1L)
        );

        assertThat(pointByPlayerId).isEqualTo(Map.of(72443L, 15, 65320L, 20));
    }

    private PlayerDailyPoint point(int dateId, String gameId, long playerId, int point) {
        LocalDateTime now = LocalDateTime.of(2026, 5, 6, 23, 0);

        return PlayerDailyPoint.builder()
                .dateId(dateId)
                .gameId(gameId)
                .playerId(playerId)
                .point(point)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

}
