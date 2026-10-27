package com.kangworld.fantasybaseball.roster.service.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import com.kangworld.fantasybaseball.player.model.PlayerSummary;
import com.kangworld.fantasybaseball.roster.RosterConstants;
import com.kangworld.fantasybaseball.roster.model.RosterPlayer;

import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class RosterResponse {

    private long rosterId;
    private long version;
    private LocalDate date;
    private List<RosterPlayerResponse> players;

    public static RosterResponse from(
            long rosterId,
            long version,
            LocalDate date,
            List<RosterPlayer> players,
            Map<Long, PlayerSummary> playersById) {
        // 등록·수정·조회 모두 포지션 표시 순서에 맞추고 같은 포지션에서는 순번을 따른다.
        List<RosterPlayerResponse> playerResponses = players.stream()
                .sorted(RosterConstants.PLAYER_ORDER)
                .map(player -> RosterPlayerResponse.from(player, playersById.get(player.getPlayerId())))
                .toList();

        return RosterResponse.builder()
                .rosterId(rosterId)
                .version(version)
                .date(date)
                .players(playerResponses)
                .build();
    }

}
