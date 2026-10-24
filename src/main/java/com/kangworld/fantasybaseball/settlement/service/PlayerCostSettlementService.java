package com.kangworld.fantasybaseball.settlement.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerDailyPointDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class PlayerCostSettlementService {

    private static final int NO_RECENT_RECORD_COST = 1;
    private static final int SCORING_DAYS = 15;
    private static final Set<Integer> COST_BUILD_DAYS = Set.of(1, 16);
    private static final List<CostPercent> COST_PERCENTS = List.of(
            new CostPercent(5, 3),
            new CostPercent(4, 8),
            new CostPercent(3, 15),
            new CostPercent(2, 25),
            new CostPercent(1, 100)
    );

    private final PlayerDailyPointDao playerDailyPointDao;
    private final PlayerProfilePointDao playerProfilePointDao;

    @Transactional
    public void settle(LocalDate targetDate) {
        // 매월 1일과 16일에만 코스트를 다시 산정한다.
        if (!COST_BUILD_DAYS.contains(targetDate.getDayOfMonth()))
            return;

        // 정산일에 프로필이 있는 활성 선수만 순위에 넣고 나머지 선수의 비용은 유지한다.
        int dateId = DateIds.from(targetDate);
        Map<Long, PlayerType> activePlayers = playerProfilePointDao.findActivePlayerTypesByDateId(dateId);
        if (activePlayers.isEmpty())
            return;

        // 정산일을 포함해 최근 15일 동안 얻은 점수를 선수별로 합산한다.
        int fromDateId = DateIds.from(targetDate.minusDays(SCORING_DAYS - 1));
        Map<Long, Integer> points = playerDailyPointDao.findTotalPointByPlayerIdsBetweenDateIds(
                fromDateId, dateId, activePlayers.keySet());

        // 투수와 타자의 순위를 따로 매겨 같은 유형 안에서 비용을 정한다.
        Map<Long, Integer> costs = calculateCosts(activePlayers, points);

        // 일괄 갱신 중 예외가 발생하면 같은 정산일의 비용 변경을 모두 취소한다.
        playerProfilePointDao.updateCostAll(dateId, costs);
    }

    private Map<Long, Integer> calculateCosts(Map<Long, PlayerType> activePlayers, Map<Long, Integer> points) {
        List<PlayerPoint> pitchers = new ArrayList<>();
        List<PlayerPoint> batters = new ArrayList<>();

        // 두 그룹의 비용을 합친 뒤에도 선수 ID 순으로 갱신한다.
        Map<Long, Integer> costs = new TreeMap<>();
        for (var player : activePlayers.entrySet()) {
            long playerId = player.getKey();
            Integer point = points.get(playerId);

            // 합계가 0점이면 순위에 포함한다. 기록이 없으면 순위에서 빼고 비용을 1로 정한다.
            if (point == null) {
                costs.put(playerId, NO_RECENT_RECORD_COST);
                continue;
            }

            switch (player.getValue()) {
                case PITCHER -> pitchers.add(new PlayerPoint(playerId, point));
                case BATTER -> batters.add(new PlayerPoint(playerId, point));
            }
        }

        // 최근 기록이 있는 투수 수를 기준으로 구간별 인원을 정한다.
        assignRankedCosts(pitchers, costs);

        // 타자의 구간별 인원은 타자 수만으로 계산한다.
        assignRankedCosts(batters, costs);

        return costs;
    }

    private void assignRankedCosts(List<PlayerPoint> players, Map<Long, Integer> costs) {
        // 구간 경계에서 동점이면 선수 ID가 작은 선수에게 높은 비용을 배정한다.
        players.sort(Comparator.comparingInt(PlayerPoint::point).reversed().thenComparingLong(PlayerPoint::playerId));

        int from = 0;
        for (CostPercent tier : COST_PERCENTS) {
            // 구간별 인원은 소수점 아래를 버린다. 마지막 구간은 남은 선수만 채운다.
            int count = (int) ((long) players.size() * tier.percent() / 100);
            int to = from + Math.min(count, players.size() - from);
            for (int index = from; index < to; index++)
                costs.put(players.get(index).playerId(), tier.cost());

            from = to;
        }
    }

    private record CostPercent(int cost, int percent) {
    }

    private record PlayerPoint(long playerId, int point) {
    }

}
