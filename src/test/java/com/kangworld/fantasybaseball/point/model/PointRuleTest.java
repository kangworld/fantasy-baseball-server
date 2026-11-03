package com.kangworld.fantasybaseball.point.model;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.kangworld.fantasybaseball.player.model.PlayerType;

class PointRuleTest {

    private static List<Arguments> mismatchedRules() {
        return List.of(
                Arguments.of(PlayerType.BATTER, PitcherPointRecordCode.PIT_OUT),
                Arguments.of(PlayerType.PITCHER, BatterPointRecordCode.BAT_HIT));
    }

    /** 타격 배점의 선수 유형과 기록 코드 중 하나만 어긋나도 안타 점수를 계산하지 않는다. */
    @ParameterizedTest
    @MethodSource("mismatchedRules")
    void 타자_기록에_유형이나_코드가_맞지_않는_배점을_거절한다(PlayerType type, PointRecordCode code) {
        // given DB를 거치지 않고 조합이 어긋난 배점을 직접 전달한다.
        var invalid = PointRule.builder().playerType(type).recordCode(code).point(2).active(true).build();
        var batter = BatterGameRecord.builder().hit(1).build();

        // when & then 잘못된 배점은 타격 점수를 계산하는 시점에 알린다.
        assertThatThrownBy(() -> invalid.pointsFor(batter))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("타자 기록에 적용할 수 없는 배점입니다.");
    }

    /** 투구 배점의 선수 유형과 기록 코드 중 하나만 어긋나도 아웃 점수를 계산하지 않는다. */
    @ParameterizedTest
    @MethodSource("mismatchedRules")
    void 투수_기록에_유형이나_코드가_맞지_않는_배점을_거절한다(PlayerType type, PointRecordCode code) {
        // given DB를 거치지 않고 조합이 어긋난 배점을 직접 전달한다.
        var invalid = PointRule.builder().playerType(type).recordCode(code).point(1).active(true).build();
        var pitcher = PitcherGameRecord.builder().outs(3).build();

        // when & then 잘못된 배점은 투구 점수를 계산하는 시점에 알린다.
        assertThatThrownBy(() -> invalid.pointsFor(pitcher))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("투수 기록에 적용할 수 없는 배점입니다.");
    }

}
