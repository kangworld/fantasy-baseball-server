package com.kangworld.fantasybaseball.roster.service.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonSetter;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class RosterSubmitRequest {

    @Valid
    @NotEmpty
    private List<@NotNull(message = "선수 정보가 비어 있습니다.") RosterPlayerRequest> players;

    @PositiveOrZero
    private Long version;

    public RosterSubmitRequest(List<RosterPlayerRequest> players) {
        this(players, null);
    }

    // 소수 부분을 버리거나 빈 문자열을 버전 생략으로 처리하면 충돌 검사를 우회할 수 있다.
    @JsonSetter("version")
    private void readVersion(String value) {
        version = value == null ? null : Long.valueOf(value.trim());
    }

}
