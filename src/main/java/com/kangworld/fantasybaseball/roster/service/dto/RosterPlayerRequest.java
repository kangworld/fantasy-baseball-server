package com.kangworld.fantasybaseball.roster.service.dto;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class RosterPlayerRequest {

    @NotNull
    private PlayerPosition rosterPosition;

    @NotNull
    @Positive
    private Integer positionOrder;

    @NotNull
    @Positive
    private Long playerId;

    // 숫자를 enum 선언 순서로 해석하지 않도록 포지션 코드만 받는다.
    @JsonSetter("rosterPosition")
    private void readRosterPosition(String code) {
        rosterPosition = code == null ? null : PlayerPosition.valueOf(code.trim());
    }

    // 소수점을 버리면 요청과 다른 자리에 선수를 배치할 수 있다.
    @JsonSetter("positionOrder")
    private void readPositionOrder(String value) {
        positionOrder = value == null ? null : Integer.valueOf(value.trim());
    }

    // 선수 ID도 정수로 표기한 값만 허용한다.
    @JsonSetter("playerId")
    private void readPlayerId(String value) {
        playerId = value == null ? null : Long.valueOf(value.trim());
    }

}
