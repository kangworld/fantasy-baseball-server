package com.kangworld.fantasybaseball.point.dao.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerDailyPointDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.point.dao.projection.PlayerCostCandidate;
import com.kangworld.fantasybaseball.point.model.PlayerDailyPoint;
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;

@MySqlContainerIntegrationTest
@Transactional
class PlayerProfilePointDaoJdbcIntegrationTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 5, 16, 2, 0);

    @Autowired private PlayerDao players;
    @Autowired private PlayerProfilePointDao profiles;
    @Autowired private PlayerDailyPointDao points;

    /** 정산일 프로필을 기준으로 집계해야 다른 날짜의 프로필 때문에 경기 점수가 중복되지 않는다. */
    @Test
    void findCostCandidates는_기간_양끝과_더블헤더를_포함해_활성_선수별로_점수를_합산한다() {
        // given 100번은 이틀 연속 프로필이 있고 300번은 전날에만 있다. 400번은 비활성 선수다.
        players.upsertAll(List.of(
                player(100, PlayerType.BATTER, PlayerStatus.ACTIVE),
                player(200, PlayerType.PITCHER, PlayerStatus.ACTIVE),
                player(300, PlayerType.BATTER, PlayerStatus.ACTIVE),
                player(400, PlayerType.PITCHER, PlayerStatus.INACTIVE)));
        profiles.insertAll(List.of(profile(20260515, 100), profile(20260516, 100), profile(20260516, 200),
                profile(20260515, 300), profile(20260516, 400)));
        points.upsertAll(List.of(
                point(20260501, "before", 100, 90),
                point(20260502, "game-1", 100, 10),
                point(20260503, "game-2", 100, 15),
                point(20260503, "game-2", 200, 20),
                point(20260516, "first", 200, 7),
                point(20260516, "second", 200, -3),
                point(20260516, "first", 300, 70),
                point(20260516, "first", 400, 80),
                point(20260517, "after", 100, 100)));

        // when 5월 2일부터 16일까지 15일을 조회한다.
        var candidates = profiles.findCostCandidates(20260502, 20260516);

        // then 100번은 10점과 15점만 합치고 200번은 20점에 더블헤더 두 경기 점수를 더한다.
        assertThat(candidates).containsExactlyInAnyOrder(
                new PlayerCostCandidate(100L, PlayerType.BATTER, 25),
                new PlayerCostCandidate(200L, PlayerType.PITCHER, 24));
    }

    /** 기록이 없는 선수만 합계가 null이어야 0점과 음수인 선수도 비용 순위에 포함된다. */
    @Test
    void findCostCandidates는_무출전과_합계_0점과_음수를_구분한다() {
        // given 101번은 무기록, 102번은 기간 밖에만 기록이 있다. 103번은 두 경기 합계가 0점이다.
        players.upsertAll(List.of(
                player(101, PlayerType.BATTER, PlayerStatus.ACTIVE),
                player(102, PlayerType.BATTER, PlayerStatus.ACTIVE),
                player(103, PlayerType.PITCHER, PlayerStatus.ACTIVE),
                player(104, PlayerType.PITCHER, PlayerStatus.ACTIVE)));
        profiles.insertAll(List.of(profile(20260516, 101), profile(20260516, 102),
                profile(20260516, 103), profile(20260516, 104)));
        points.upsertAll(List.of(point(20260501, "before", 102, 8),
                point(20260516, "first", 103, 5), point(20260516, "second", 103, -5),
                point(20260516, "second", 104, -1)));

        // when 당일 프로필이 있는 선수 네 명의 최근 점수를 조회한다.
        var candidates = profiles.findCostCandidates(20260502, 20260516);

        // then 합계가 없는 두 타자도 조회 결과에서 빠지지 않는다.
        assertThat(candidates).containsExactlyInAnyOrder(
                new PlayerCostCandidate(101L, PlayerType.BATTER, null),
                new PlayerCostCandidate(102L, PlayerType.BATTER, null),
                new PlayerCostCandidate(103L, PlayerType.PITCHER, 0),
                new PlayerCostCandidate(104L, PlayerType.PITCHER, -1));
    }

    private Player player(long id, PlayerType type, PlayerStatus status) {
        return Player.builder().id(id).name("선수 " + id).teamCode("LG").type(type).status(status)
                .position(type == PlayerType.PITCHER ? PlayerPosition.P : PlayerPosition.C)
                .teamUpdatedAt(NOW).createdAt(NOW).updatedAt(NOW).build();
    }

    private PlayerProfile profile(int dateId, long playerId) {
        return PlayerProfile.builder().dateId(dateId).playerId(playerId).cost(4)
                .createdAt(NOW).updatedAt(NOW).build();
    }

    private PlayerDailyPoint point(int dateId, String gameId, long playerId, int score) {
        return PlayerDailyPoint.builder().dateId(dateId).gameId(gameId).playerId(playerId).point(score)
                .createdAt(NOW).updatedAt(NOW).build();
    }

}
