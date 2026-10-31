package com.kangworld.fantasybaseball.settlement.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

        Set<String> gameIds = new HashSet<>();
        List<KboGameRecord> records = new ArrayList<>();
        for (KboScheduleGame game : schedule) {
            // 취소된 경기는 중복 검사와 기록 조회에서 모두 제외한다.
            KboGameStatus status = game.getStatus();
            if (status == KboGameStatus.CANCELED)
                continue;

            // 종료 또는 서스펜디드로 확정된 경기만 기록을 요청한다.
            String gameId = game.getGameId();
            if (status != KboGameStatus.FINISHED && status != KboGameStatus.SUSPENDED)
                throw new IllegalStateException("정산 대상 경기의 상태가 확정되지 않았습니다. gameId=" + gameId);

            // 더블헤더는 경기 ID가 다르다. 같은 ID를 다시 정산하면 점수가 중복된다.
            if (!gameIds.add(gameId))
                throw new IllegalStateException("정산 대상 경기 ID가 중복되었습니다. gameId=" + gameId);

            // 앞 경기의 기록이 미확정이면 다음 경기를 확인하기 전에 중단한다.
            records.add(fetchConfirmedRecord(gameId, status));
        }

        return Collections.unmodifiableList(records);
    }

    private KboGameRecord fetchConfirmedRecord(String gameId, KboGameStatus scheduleStatus) {
        // 일정보다 늦게 확정되는 기록도 있어 경기별 기록 역시 캐시를 거치지 않는다.
        KboGameRecord record = gameRecordFetchService.fetchFresh(gameId);

        // 기록 상태와 양 팀의 선수 자료가 모두 갖춰져야 점수를 정산할 수 있다.
        if (!isRecordStatusConfirmed(scheduleStatus, record.getStatus()) || !hasPlayerRecords(record))
            throw new IllegalStateException("정산 대상 경기의 기록이 아직 준비되지 않았습니다. gameId=" + gameId);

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
