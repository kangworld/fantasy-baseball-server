package com.kangworld.fantasybaseball.game.service.impl;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.kangworld.fantasybaseball.common.time.FantasyTime;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboGameRecordFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboLiveGameStateFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboTeamRankFetchService;
import com.kangworld.fantasybaseball.game.service.GameService;
import com.kangworld.fantasybaseball.game.service.dto.GameLiveStateResponse;
import com.kangworld.fantasybaseball.game.service.dto.GameScheduleResponse;
import com.kangworld.fantasybaseball.game.service.dto.KboTeamRankResponse;
import com.kangworld.fantasybaseball.game.service.dto.PlayerRecordResponse;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class GameServiceImpl implements GameService {

    private final KboScheduleFetchService scheduleFetchService;
    private final KboGameRecordFetchService gameRecordFetchService;
    private final KboLiveGameStateFetchService liveGameStateFetchService;
    private final KboTeamRankFetchService teamRankFetchService;
    private final FantasyTime fantasyTime;

    @Override
    public List<GameScheduleResponse> findSchedule(LocalDate date) {
        LocalDate targetDate = date == null ? fantasyTime.now() : date;

        return scheduleFetchService.fetch(targetDate).stream()
                .map(GameScheduleResponse::from)
                .toList();
    }

    @Override
    public List<GameLiveStateResponse> findLiveStates() {
        // 실시간 상태 화면은 진행 중 경기만이 아니라 오늘 일정의 취소/종료/예정 상태도 보여준다.
        return scheduleFetchService.fetch(fantasyTime.now()).stream()
                .map(KboScheduleGame::getGameId)
                .map(this::findLiveState)
                .toList();
    }

    @Override
    public GameLiveStateResponse findLiveState(String gameId) {
        return GameLiveStateResponse.from(liveGameStateFetchService.fetch(gameId));
    }

    @Override
    public List<KboTeamRankResponse> findTeamRanks(Integer season) {
        int targetSeason = season == null ? fantasyTime.now().getYear() : season;

        return teamRankFetchService.fetch(targetSeason).stream()
                .map(KboTeamRankResponse::from)
                .toList();
    }

    @Override
    public List<PlayerRecordResponse> findTodayPlayerRecords() {
        return streamPlayerRecords(fantasyTime.now()).toList();
    }

    @Override
    public List<PlayerRecordResponse> findPlayerRecords(LocalDate date, Set<Long> playerIds) {
        if (playerIds.isEmpty())
            return List.of();

        // 경기별로 타자와 투수가 나온 순서를 유지하면서 명단에 있는 선수만 남긴다.
        return streamPlayerRecords(date)
                .filter(record -> playerIds.contains(record.getPlayerId()))
                .toList();
    }

    private Stream<PlayerRecordResponse> streamPlayerRecords(LocalDate date) {
        // 화면에서는 캐시가 갱신되는 동안 직전 일정과 기록을 보여 줄 수 있다.
        List<KboScheduleGame> schedule = scheduleFetchService.fetch(date);

        // 종료·서스펜디드 경기와 함께 진행 중인 경기의 선수 기록도 보여 준다.
        return schedule.stream()
                .filter(this::canShowPlayerRecords)
                .map(KboScheduleGame::getGameId)
                .map(gameRecordFetchService::fetch)
                .flatMap(this::toPlayerRecords);
    }

    private boolean canShowPlayerRecords(KboScheduleGame game) {
        KboGameStatus status = game.getStatus();

        return status == KboGameStatus.PLAYING || status == KboGameStatus.FINISHED || status == KboGameStatus.SUSPENDED;
    }

    private Stream<PlayerRecordResponse> toPlayerRecords(KboGameRecord gameRecord) {
        Stream<PlayerRecordResponse> batters = gameRecord.getBatterRecords().stream()
                .map(record -> PlayerRecordResponse.fromBatter(gameRecord.getGameId(), record));

        Stream<PlayerRecordResponse> pitchers = gameRecord.getPitcherRecords().stream()
                .map(record -> PlayerRecordResponse.fromPitcher(gameRecord.getGameId(), record));

        return Stream.concat(batters, pitchers);
    }

}
