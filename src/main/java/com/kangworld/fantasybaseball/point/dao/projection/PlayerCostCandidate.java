package com.kangworld.fantasybaseball.point.dao.projection;

import com.kangworld.fantasybaseball.player.model.PlayerType;

/** 집계 기간에 출전 기록이 없으면 totalPoint는 null이다. */
public record PlayerCostCandidate(long playerId, PlayerType playerType, Integer totalPoint) {
}
