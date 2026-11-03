package com.kangworld.fantasybaseball.player.model;

import java.time.LocalDateTime;

import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class PlayerProfile {

    private int dateId;
    private long playerId;
    private int cost;
    private int point;
    private int avgPoint;
    private int pointGameCount;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public PlayerProfile carryForward(int nextDateId, Integer dailyPoint, LocalDateTime now) {
        // 무출전일 때만 일일 점수가 없다. 합계가 0점이어도 출전한 날로 센다.
        boolean appeared = dailyPoint != null;
        int totalPoint = appeared ? point + dailyPoint : point;
        int daysPlayed = appeared ? pointGameCount + 1 : pointGameCount;

        // 하루에 여러 경기를 뛰어도 평균은 출전 일수로 계산한다.
        return PlayerProfile.builder()
                .dateId(nextDateId)
                .playerId(playerId)
                .cost(cost)
                .point(totalPoint)
                .avgPoint(daysPlayed == 0 ? 0 : totalPoint / daysPlayed)
                .pointGameCount(daysPlayed)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

}
