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
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.point.dao.projection.PlayerCostCandidate;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class PlayerCostSettlementService {

    private static final int MIN_COST = 1;
    private static final int SCORING_DAYS = 15;
    private static final Set<Integer> COST_BUILD_DAYS = Set.of(1, 16);
    private static final List<CostPercent> COST_PERCENTS = List.of(
            new CostPercent(5, 3),
            new CostPercent(4, 8),
            new CostPercent(3, 15),
            new CostPercent(2, 25)
    );

    private final PlayerProfilePointDao playerProfilePointDao;

    @Transactional
    public void settle(LocalDate targetDate) {
        // 매월 1일과 16일에만 코스트를 다시 산정한다.
        if (!COST_BUILD_DAYS.contains(targetDate.getDayOfMonth()))
            return;

        // 정산일을 포함해 최근 15일 동안 얻은 점수를 합산한다.
        int dateId = DateIds.from(targetDate);
        int fromDateId = DateIds.from(targetDate.minusDays(SCORING_DAYS - 1));

        // 정산일에 프로필이 있는 활성 선수만 비용을 다시 정한다.
        List<PlayerCostCandidate> candidates = playerProfilePointDao.findCostCandidates(fromDateId, dateId);
        if (candidates.isEmpty())
            return;

        // 투수와 타자의 순위를 따로 매겨 같은 유형 안에서 비용을 정한다.
        Map<Long, Integer> costs = calculateCosts(candidates);

        // 일괄 갱신 중 예외가 발생하면 같은 정산일의 비용 변경을 모두 취소한다.
        playerProfilePointDao.updateCostAll(dateId, costs);
    }

    private Map<Long, Integer> calculateCosts(List<PlayerCostCandidate> candidates) {
        List<PlayerCostCandidate> pitchers = new ArrayList<>();
        List<PlayerCostCandidate> batters = new ArrayList<>();

        // 두 그룹의 비용을 합친 뒤에도 선수 ID 순으로 갱신한다.
        Map<Long, Integer> costs = new TreeMap<>();
        for (PlayerCostCandidate player : candidates) {
            // 합계가 0점이면 순위에 포함한다. 기록이 없으면 순위에서 빼고 비용을 1로 정한다.
            if (player.totalPoint() == null) {
                costs.put(player.playerId(), MIN_COST);
                continue;
            }

            switch (player.playerType()) {
                case PITCHER -> pitchers.add(player);
                case BATTER -> batters.add(player);
            }
        }

        // 최근 기록이 있는 투수 수를 기준으로 구간별 인원을 정한다.
        assignRankedCosts(pitchers, costs);

        // 타자의 구간별 인원은 타자 수만으로 계산한다.
        assignRankedCosts(batters, costs);

        return costs;
    }

    private void assignRankedCosts(List<PlayerCostCandidate> players, Map<Long, Integer> costs) {
        // 구간 경계에서 동점이면 선수 ID가 작은 선수에게 높은 비용을 배정한다.
        players.sort(Comparator.comparingInt(PlayerCostCandidate::totalPoint).reversed()
                .thenComparingLong(PlayerCostCandidate::playerId));

        int from = 0;
        for (CostPercent tier : COST_PERCENTS) {
            // 각 구간의 인원은 전체 순위 인원에 비율을 곱한 뒤 소수점 아래를 버린다.
            int count = (int) ((long) players.size() * tier.percent() / 100);
            int to = from + count;
            for (int index = from; index < to; index++)
                costs.put(players.get(index).playerId(), tier.cost());

            from = to;
        }

        // 비용 5부터 2까지 배정한 뒤 남은 선수의 비용은 모두 1이다.
        for (int index = from; index < players.size(); index++)
            costs.put(players.get(index).playerId(), MIN_COST);
    }

    private record CostPercent(int cost, int percent) {
    }

}
