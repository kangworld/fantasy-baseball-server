package com.kangworld.fantasybaseball.point.dao;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.point.dao.projection.PlayerCostCandidate;

public interface PlayerProfilePointDao {

    void deleteByDateId(int dateId);

    List<PlayerProfile> findByDateId(int dateId);

    List<PlayerProfile> findByDateIds(Set<Integer> dateIds);

    /** 정산일에 프로필이 있는 활성 선수별로 시작일부터 정산일까지의 점수를 합산한다. */
    List<PlayerCostCandidate> findCostCandidates(int fromDateId, int targetDateId);

    void insertAll(List<PlayerProfile> profiles);

    void updateCostAll(int dateId, Map<Long, Integer> costByPlayerId);

}
