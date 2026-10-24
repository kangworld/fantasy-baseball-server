package com.kangworld.fantasybaseball.settlement.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerDailyPointDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.point.model.PlayerDailyPoint;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class PlayerCostSettlementServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 5, 1, 2, 0);

    @Autowired private PlayerCostSettlementService service;
    @Autowired private PlayerDao players;
    @Autowired private PlayerProfilePointDao profiles;
    @Autowired private PlayerDailyPointDao points;

    /** 산정일 전후에는 최근 기록이 없는 선수도 기존 비용을 유지한다. */
    @ParameterizedTest
    @ValueSource(ints = {20260502, 20260515, 20260517, 20260531})
    void 매월_1일과_16일을_제외한_날에는_비용을_유지한다(int dateId) {
        // given 출전 기록이 없는 선수의 비용은 4다.
        insertGroup(dateId, PlayerType.BATTER, 1, 1);

        // when 비용 산정일이 아닌 날에 정산한다.
        service.settle(DateIds.toDate(dateId));

        // then 기록이 없어도 비용이 1로 내려가지 않는다.
        assertThat(profiles.findByDateId(dateId)).extracting(PlayerProfile::getCost).containsExactly(4);
    }

    /** 산정일을 포함한 15일의 양 끝은 합산하고 바로 전날과 다음 날은 제외한다. */
    @ParameterizedTest
    @CsvSource({"20260516, 20260502, 20260501, 20260517", "20260601, 20260518, 20260517, 20260602"})
    void 투수_네_명_중_최근_15일_합계가_가장_높은_한_명만_비용이_2다(
            int dateId, int firstDay, int before, int after) {
        // given 4번은 첫날과 마지막 날의 점수를 합쳐야 3번의 6점을 넘는다.
        insertGroup(dateId, PlayerType.PITCHER, 1, 4);
        int middle = DateIds.from(DateIds.toDate(dateId).minusDays(7));
        points.upsertAll(List.of(
                point(before, 1, 100), point(middle, 1, 1),
                point(after, 2, 100), point(middle, 2, 2),
                point(middle, 3, 6), point(firstDay, 4, 3), point(dateId, 4, 4)));

        // when 매월 1일과 16일에 비용을 다시 정한다.
        service.settle(DateIds.toDate(dateId));

        // then 투수가 네 명이면 비용 5, 4, 3 구간은 모두 비고 비용 2 구간에 한 명만 들어간다.
        assertThat(profiles.findByDateId(dateId)).extracting(PlayerProfile::getPlayerId, PlayerProfile::getCost)
                .containsExactly(tuple(1L, 1), tuple(2L, 1), tuple(3L, 1), tuple(4L, 2));
    }

    /** 투수와 타자 각각 100명에게 구간별 인원을 배정하고 경계에서 동점이면 작은 ID를 먼저 뽑는다. */
    @Test
    void 투수와_타자의_비용을_따로_정하고_공동_3위는_선수_ID로_순위를_가른다() {
        // given 모든 투수가 타자보다 점수가 높고 각 유형의 3위와 4위는 동점이다.
        insertRankedGroup(509, PlayerType.PITCHER, 1000);
        insertRankedGroup(1021, PlayerType.BATTER, 500);

        // when 두 유형의 비용을 한 번에 정산한다.
        service.settle(LocalDate.of(2026, 5, 16));

        // then 각 유형의 3위까지 비용 5를 받고 4위부터 비용 4를 받는다.
        List<PlayerProfile> result = profiles.findByDateId(20260516);
        assertThat(result).hasSize(200);
        assertTiers(result.subList(0, 100), 511L, 512L);
        assertTiers(result.subList(100, 200), 1023L, 1024L);
    }

    /** 합계가 0점인 선수도 순위에 넣고 기록이 없는 선수만 구간별 인원 계산에서 뺀다. */
    @Test
    void 합계_0점인_타자는_음수인_타자보다_앞서고_기록이_없으면_비용이_1이다() {
        // given 타자 8명 중 1번은 기록이 없고 8번은 두 경기 합계가 0점이다.
        insertGroup(20260601, PlayerType.BATTER, 1, 8);
        points.upsertAll(List.of(
                point(20260531, 8, 2), point(20260601, 8, -2),
                point(20260601, 7, -1), point(20260601, 6, -2), point(20260601, 5, -3),
                point(20260601, 4, -4), point(20260601, 3, -5), point(20260601, 2, -6)));

        // when 출전 기록이 있는 7명만 순위를 매긴다.
        service.settle(LocalDate.of(2026, 6, 1));

        // then 비용 3과 2는 각각 한 명만 받는다. 8명으로 계산하면 6번도 비용 2를 받는다.
        assertThat(profiles.findByDateId(20260601)).extracting(PlayerProfile::getPlayerId, PlayerProfile::getCost)
                .containsExactly(tuple(1L, 1), tuple(2L, 1), tuple(3L, 1), tuple(4L, 1),
                        tuple(5L, 1), tuple(6L, 1), tuple(7L, 2), tuple(8L, 3));
    }

    private void insertGroup(int dateId, PlayerType type, long firstId, int count) {
        PlayerPosition position = type == PlayerType.PITCHER ? PlayerPosition.P : PlayerPosition.C;
        List<Player> group = LongStream.range(firstId, firstId + count)
                .mapToObj(id -> Player.builder().id(id).name("선수 " + id).teamCode("LG")
                        .type(type).position(position).status(PlayerStatus.ACTIVE)
                        .teamUpdatedAt(NOW).createdAt(NOW).updatedAt(NOW).build())
                .toList();
        players.upsertAll(group);
        profiles.insertAll(group.stream()
                .map(player -> PlayerProfile.builder().dateId(dateId).playerId(player.getId()).cost(4)
                        .createdAt(NOW).updatedAt(NOW).build())
                .toList());
    }

    private void insertRankedGroup(long firstId, PlayerType type, int topScore) {
        insertGroup(20260516, type, firstId, 100);
        points.upsertAll(LongStream.range(0, 100)
                .mapToObj(index -> point(20260516, firstId + index, topScore - (index == 3 ? 2 : (int) index)))
                .toList());
    }

    private PlayerDailyPoint point(int dateId, long playerId, int score) {
        return PlayerDailyPoint.builder().dateId(dateId).gameId("game-" + dateId).playerId(playerId)
                .point(score).createdAt(NOW).updatedAt(NOW).build();
    }

    private void assertTiers(List<PlayerProfile> group, long third, long fourth) {
        assertThat(group.subList(2, 4)).extracting(PlayerProfile::getPlayerId, PlayerProfile::getCost)
                .containsExactly(tuple(third, 5), tuple(fourth, 4));
        List<Integer> costs = group.stream().map(PlayerProfile::getCost).toList();
        assertThat(costs.subList(0, 3)).containsOnly(5);
        assertThat(costs.subList(3, 11)).containsOnly(4);
        assertThat(costs.subList(11, 26)).containsOnly(3);
        assertThat(costs.subList(26, 51)).containsOnly(2);
        assertThat(costs.subList(51, 100)).containsOnly(1);
    }
}
