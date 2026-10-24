package com.kangworld.fantasybaseball.point.dao;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerType;

public interface PlayerProfilePointDao {

    void deleteByDateId(int dateId);

    List<PlayerProfile> findByDateId(int dateId);

    List<PlayerProfile> findByDateIds(Set<Integer> dateIds);

    /** 해당 날짜의 프로필이 있는 활성 선수만 코스트 산정 대상에 포함한다. */
    Map<Long, PlayerType> findActivePlayerTypesByDateId(int dateId);

    void insertAll(List<PlayerProfile> profiles);

    void updateCostAll(int dateId, Map<Long, Integer> costByPlayerId);

}
