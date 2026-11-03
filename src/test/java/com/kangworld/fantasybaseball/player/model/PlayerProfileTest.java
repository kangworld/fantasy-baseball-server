package com.kangworld.fantasybaseball.player.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PlayerProfileTest {

    /** 출전이 없을 때만 일수를 유지한다. 일일 합계가 0이거나 음수여도 출전한 날은 평균에 반영한다. */
    @ParameterizedTest
    @CsvSource({
            "0, 0, , 0, 0, 0",
            "11, 2, , 11, 2, 5",
            "11, 2, 0, 11, 3, 3",
            "11, 2, 3, 14, 3, 4",
            "1, 1, -6, -5, 2, -2"
    })
    void carryForward는_출전한_날만_추가하고_새_누적_점수로_평균을_계산한다(
            int previousPoints, int previousDays, Integer dailyPoints, int points, int days, int average) {
        // given 일일 합계가 null인 선수는 경기에 출전하지 않았다.
        LocalDateTime now = LocalDateTime.of(2026, 5, 12, 2, 0);
        var previous = PlayerProfile.builder().dateId(20260511).playerId(100L).cost(7)
                .point(previousPoints).pointGameCount(previousDays)
                .avgPoint(previousDays == 0 ? 0 : previousPoints / previousDays)
                .createdAt(now.minusDays(1)).updatedAt(now.minusDays(1)).build();

        // when 하루치 점수를 다음 날 프로필에 반영한다.
        var next = previous.carryForward(20260512, dailyPoints, now);

        // then 비용과 선수 ID는 유지하고 새 프로필에 정산일과 계산 결과를 남긴다.
        assertThat(next.getDateId()).isEqualTo(20260512);
        assertThat(next.getPlayerId()).isEqualTo(100L);
        assertThat(next.getCost()).isEqualTo(7);
        assertThat(next.getPoint()).isEqualTo(points);
        assertThat(next.getPointGameCount()).isEqualTo(days);
        assertThat(next.getAvgPoint()).isEqualTo(average);
        assertThat(next.getCreatedAt()).isEqualTo(now);
        assertThat(next.getUpdatedAt()).isEqualTo(now);
        assertThat(previous.getDateId()).isEqualTo(20260511);
        assertThat(previous.getPoint()).isEqualTo(previousPoints);
        assertThat(previous.getPointGameCount()).isEqualTo(previousDays);
    }

}
