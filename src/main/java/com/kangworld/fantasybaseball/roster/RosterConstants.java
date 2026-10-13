package com.kangworld.fantasybaseball.roster;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.roster.model.RosterPlayer;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class RosterConstants {

    public static final int COST_LIMIT = 40;

    // 설정 화면과 명단, 점수 상세에서 같은 순서로 포지션을 표시한다.
    public static final List<PlayerPosition> POSITIONS = List.of(
            PlayerPosition.P, PlayerPosition.C, PlayerPosition.B1, PlayerPosition.B2,
            PlayerPosition.B3, PlayerPosition.SS, PlayerPosition.LF, PlayerPosition.CF,
            PlayerPosition.RF, PlayerPosition.DH);

    public static final Map<PlayerPosition, Integer> POSITION_COUNTS = POSITIONS.stream()
            .collect(Collectors.toUnmodifiableMap(
                    Function.identity(),
                    position -> position == PlayerPosition.P ? 5 : 1));

    public static final Comparator<RosterPlayer> PLAYER_ORDER = Comparator
            .comparingInt((RosterPlayer player) -> {
                // 과거 명단에만 있는 포지션은 현재 사용하는 포지션 뒤에 표시한다.
                int index = POSITIONS.indexOf(player.getRosterPosition());

                return index < 0 ? POSITIONS.size() : index;
            })
            .thenComparingInt(RosterPlayer::getPositionOrder);

}
