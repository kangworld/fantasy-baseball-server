package com.kangworld.fantasybaseball.point.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.kangworld.fantasybaseball.point.model.BatterGameRecord;
import com.kangworld.fantasybaseball.point.model.PitcherGameRecord;
import com.kangworld.fantasybaseball.point.model.PointRule;

public class PointCalculator {

    private final List<PointRule> batterRules = new ArrayList<>();
    private final List<PointRule> pitcherRules = new ArrayList<>();

    public PointCalculator(List<PointRule> activeRules) {
        // 한 번의 정산에서 모든 경기에 같은 타자·투수 배점을 적용한다.
        for (PointRule rule : activeRules) {
            switch (rule.getPlayerType()) {
                case BATTER -> batterRules.add(rule);
                case PITCHER -> pitcherRules.add(rule);
            }
        }
    }

    public Map<Long, Integer> calculateGame(List<BatterGameRecord> batters, List<PitcherGameRecord> pitchers) {
        Map<Long, Integer> pointsByPlayer = new HashMap<>();

        // 타격 배점이 없어도 타석에 선 선수는 0점으로 남긴다.
        for (BatterGameRecord batter : batters) {
            int points = batterRules.stream().mapToInt(rule -> rule.pointsFor(batter)).sum();
            pointsByPlayer.merge(batter.getPlayerId(), points, Integer::sum);
        }

        // 같은 경기에서 타격도 한 투수는 앞서 계산한 타격 점수에 투구 점수를 더한다.
        for (PitcherGameRecord pitcher : pitchers) {
            int points = pitcherRules.stream().mapToInt(rule -> rule.pointsFor(pitcher)).sum();
            pointsByPlayer.merge(pitcher.getPlayerId(), points, Integer::sum);
        }

        return pointsByPlayer;
    }

}
