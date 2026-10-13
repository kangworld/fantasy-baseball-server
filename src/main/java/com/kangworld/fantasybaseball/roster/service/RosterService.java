package com.kangworld.fantasybaseball.roster.service;

import java.time.LocalDate;
import java.util.List;

import com.kangworld.fantasybaseball.game.service.dto.PlayerRecordResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterSubmitRequest;

public interface RosterService {

    /** 오늘의 명단을 처음 등록한다. 이미 제출했거나 경기가 시작된 선수를 포함하면 거절한다. */
    RosterResponse submit(long memberId, RosterSubmitRequest request);

    /**
     * 오늘의 명단 전체를 교체한다. 새 선수는 활성 상태여야 하며 경기가 시작된 선수는 유지해야 한다.
     * 버전을 생략하면 현재 버전을 사용한다. 버전이 다르면 교체하지 않는다.
     */
    RosterResponse update(long memberId, RosterSubmitRequest request);

    /** 경기일에 등록한 명단을 조회한다. 미제출이면 null을 반환한다. */
    RosterResponse find(long memberId, LocalDate date);

    /** 오늘 명단에 속한 선수의 경기 기록을 조회한다. 미제출이면 빈 목록을 반환한다. */
    List<PlayerRecordResponse> findMyPlayerRecords(long memberId);

}
