package com.kangworld.fantasybaseball.settlement.service;

import java.time.LocalDate;
import java.util.List;

import org.springframework.stereotype.Service;

import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboGameRecordFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class SettlementGameRecordService {

    private final KboScheduleFetchService scheduleFetchService;
    private final KboGameRecordFetchService gameRecordFetchService;

    public List<KboGameRecord> fetch(LocalDate gameDate) {
        // 화면 캐시에는 갱신 전 상태가 남을 수 있어 정산할 때마다 최신 일정을 조회한다.
        List<KboScheduleGame> schedule = scheduleFetchService.fetchFresh(gameDate);

        // 취소된 경기만 건너뛴다. 나머지 경기 중 하나라도 미확정이면 이날 정산을 중단한다.
        return schedule.stream()
                .filter(game -> game.getStatus() != KboGameStatus.CANCELED)
                .map(this::fetchConfirmedRecord)
                .toList();
    }

    private KboGameRecord fetchConfirmedRecord(KboScheduleGame game) {
        // 종료 또는 서스펜디드로 확정된 경기만 기록을 요청한다.
        KboGameStatus scheduleStatus = game.getStatus();
        if (scheduleStatus != KboGameStatus.FINISHED && scheduleStatus != KboGameStatus.SUSPENDED)
            throw new IllegalStateException("정산 대상 경기의 상태가 확정되지 않았습니다. gameId=" + game.getGameId());

        // 일정보다 늦게 확정되는 기록도 있어 경기별 기록 역시 캐시를 거치지 않는다.
        KboGameRecord record = gameRecordFetchService.fetchFresh(game.getGameId());

        // 기록 상태와 양 팀의 선수 자료가 모두 갖춰져야 점수를 정산할 수 있다.
        if (!isRecordStatusConfirmed(scheduleStatus, record.getStatus()) || !hasPlayerRecords(record))
            throw new IllegalStateException("정산 대상 경기의 기록이 아직 준비되지 않았습니다. gameId=" + game.getGameId());

        return record;
    }

    private boolean isRecordStatusConfirmed(KboGameStatus scheduleStatus, KboGameStatus recordStatus) {
        // 서스펜디드 기록은 일정도 서스펜디드일 때만 인정한다.
        return recordStatus == KboGameStatus.FINISHED
                || (scheduleStatus == KboGameStatus.SUSPENDED && recordStatus == KboGameStatus.SUSPENDED);
    }

    private boolean hasPlayerRecords(KboGameRecord record) {
        // 양 팀 자료가 있어도 합친 타자 또는 투수 목록이 비어 있으면 정산할 수 없다.
        return record.isCompleteBoxScore()
                && !record.getBatterRecords().isEmpty()
                && !record.getPitcherRecords().isEmpty();
    }

}
