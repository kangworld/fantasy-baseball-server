package com.kangworld.fantasybaseball.roster.service.dto;

import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerSummary;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.roster.model.RosterPlayer;

import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class RosterPlayerResponse {

    private PlayerPosition rosterPosition;
    private int positionOrder;
    private long playerId;
    private String playerName;
    private PlayerType playerType;
    private PlayerPosition positionCode;
    private int cost;
    private int point;
    private int avgPoint;
    private String imgPath;

    static RosterPlayerResponse from(RosterPlayer player, PlayerSummary summary) {
        return RosterPlayerResponse.builder()
                .rosterPosition(player.getRosterPosition())
                .positionOrder(player.getPositionOrder())
                .playerId(summary.getId())
                .playerName(summary.getName())
                .playerType(summary.getType())
                .positionCode(summary.getPosition())
                .cost(summary.getCost())
                .point(summary.getPoint())
                .avgPoint(summary.getAvgPoint())
                .imgPath(summary.getImgPath())
                .build();
    }

}
