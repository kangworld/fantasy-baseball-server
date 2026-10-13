package com.kangworld.fantasybaseball.player.dao;

import java.util.List;
import java.util.Set;

import com.kangworld.fantasybaseball.player.model.PlayerSearchCondition;
import com.kangworld.fantasybaseball.player.model.PlayerSummary;
import com.kangworld.fantasybaseball.player.model.Player;

public interface PlayerDao {

    void upsertAll(List<Player> players);

    List<PlayerSummary> findSummaries(PlayerSearchCondition condition);

    /** 새로 편성할 수 있는 활성 선수의 당일 프로필을 조회한다. */
    List<PlayerSummary> findSummariesByPlayerIds(int dateId, Set<Long> playerIds);

    /** 이미 등록한 선수는 이후 비활성화돼도 해당 경기일의 명단에 남는다. */
    List<PlayerSummary> findSavedRosterSummaries(int dateId, Set<Long> playerIds);

}
