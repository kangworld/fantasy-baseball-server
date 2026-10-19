package com.kangworld.fantasybaseball.point.model;

import com.kangworld.fantasybaseball.player.model.PlayerType;

import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class PointRule {

    private PlayerType playerType;
    private PointRecordCode recordCode;
    private int point;
    private String description;
    private boolean active;

    public int pointsFor(BatterGameRecord record) {
        // 타자 기록에는 선수 유형과 기록 코드가 모두 타자용인 배점만 적용한다.
        if (playerType != PlayerType.BATTER || !(recordCode instanceof BatterPointRecordCode code))
            throw new IllegalArgumentException("타자 기록에 적용할 수 없는 배점입니다.");

        return code.count(record) * point;
    }

    public int pointsFor(PitcherGameRecord record) {
        // 투수 기록에는 선수 유형과 기록 코드가 모두 투수용인 배점만 적용한다.
        if (playerType != PlayerType.PITCHER || !(recordCode instanceof PitcherPointRecordCode code))
            throw new IllegalArgumentException("투수 기록에 적용할 수 없는 배점입니다.");

        return code.count(record) * point;
    }

}
