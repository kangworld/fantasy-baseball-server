package com.kangworld.fantasybaseball.point.service;

import java.util.List;

import org.springframework.stereotype.Component;

import com.kangworld.fantasybaseball.point.model.BatterGameRecord;
import com.kangworld.fantasybaseball.point.model.CalculatedPlayerPoint;
import com.kangworld.fantasybaseball.point.model.PointRule;
import com.kangworld.fantasybaseball.point.model.PitcherGameRecord;

@Component
public class PointCalculator {

    public CalculatedPlayerPoint calculateBatter(
            BatterGameRecord record,
            List<PointRule> rules) {
        // 장타는 안타 점수에 해당 장타의 추가 점수를 더한다.
        int point = rules.stream()
                .mapToInt(rule -> rule.pointsFor(record))
                .sum();

        return new CalculatedPlayerPoint(record.getGameId(), record.getPlayerId(), point);
    }

    public CalculatedPlayerPoint calculatePitcher(
            PitcherGameRecord record,
            List<PointRule> rules) {
        // QS와 QS+의 중복 여부는 각 기록 코드가 아웃 수에 따라 판정한다.
        int point = rules.stream()
                .mapToInt(rule -> rule.pointsFor(record))
                .sum();

        return new CalculatedPlayerPoint(record.getGameId(), record.getPlayerId(), point);
    }

}
