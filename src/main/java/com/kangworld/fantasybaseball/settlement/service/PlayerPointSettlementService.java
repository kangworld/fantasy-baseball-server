package com.kangworld.fantasybaseball.settlement.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.common.time.FantasyTime;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.point.dao.PlayerDailyPointDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.point.dao.PointRuleDao;
import com.kangworld.fantasybaseball.point.model.BatterGameRecord;
import com.kangworld.fantasybaseball.point.model.PitcherGameRecord;
import com.kangworld.fantasybaseball.point.model.PlayerDailyPoint;
import com.kangworld.fantasybaseball.point.service.PointCalculator;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class PlayerPointSettlementService {

    private static final int NEW_PLAYER_COST = 2;

    private final SettlementGameRecordService settlementGameRecordService;
    private final PointRuleDao pointRuleDao;
    private final PlayerDailyPointDao playerDailyPointDao;
    private final PlayerProfilePointDao playerProfilePointDao;
    private final PlayerGameRecordMapper playerGameRecordMapper;
    private final FantasyTime fantasyTime;
    private final SettlementTransactionExecutor transactionExecutor;

    public void settle(LocalDate settlementDate, LocalDate gameDate) {
        // KBO 일정과 경기 기록을 모두 확인한 뒤에 DB 트랜잭션을 시작한다.
        List<KboGameRecord> gameRecords = settlementGameRecordService.fetch(gameDate);

        // 같은 트랜잭션에서 배점과 전날 프로필을 읽고 정산일의 점수와 프로필을 함께 교체한다.
        transactionExecutor.execute(() -> {
            int dateId = DateIds.from(settlementDate);
            int previousDateId = DateIds.from(settlementDate.minusDays(1));
            LocalDateTime now = fantasyTime.getDateTime();

            // 한 경기에서 같은 선수가 얻은 타격 점수와 투구 점수를 합친다.
            List<PlayerDailyPoint> gamePoints = calculatePointsByGame(dateId, gameRecords, now);

            // 프로필에는 더블헤더 두 경기의 점수를 더해 하루치로 반영한다.
            Map<Long, Integer> dailyTotals = sumPointsByPlayer(gamePoints);

            // 재실행해도 점수가 중복되지 않도록 정산일 전날의 누적값에서 시작한다.
            List<PlayerProfile> previousProfiles = playerProfilePointDao.findByDateId(previousDateId);

            // 무출전 선수의 기존 프로필을 유지하고 처음 출전한 선수의 프로필을 추가한다.
            List<PlayerProfile> profiles = buildProfiles(dateId, previousProfiles, dailyTotals, now);

            // 계산이 모두 끝나기 전에는 이전 정산 결과를 지우지 않는다.
            replaceSettlement(dateId, gamePoints, profiles);
        });
    }

    private List<PlayerDailyPoint> calculatePointsByGame(
            int dateId,
            List<KboGameRecord> gameRecords,
            LocalDateTime now) {
        // 하루 동안 치른 모든 경기에 같은 배점을 쓰도록 활성 규칙을 한 번만 읽는다.
        PointCalculator calculator = new PointCalculator(pointRuleDao.findAllActive());

        List<PlayerDailyPoint> gamePoints = new ArrayList<>();
        for (KboGameRecord game : gameRecords) {
            // 투수가 타석에 섰다면 그 타격 기록도 타자 배점으로 계산한다.
            List<BatterGameRecord> batters = playerGameRecordMapper.toBatterRecords(game);

            // 투구 이닝은 아웃당 점수와 QS 판정에 쓸 아웃 수로 바꾼다.
            List<PitcherGameRecord> pitchers = playerGameRecordMapper.toPitcherRecords(game);

            // 한 경기에서 투타를 겸한 선수의 점수는 한 건으로 합친다.
            Map<Long, Integer> pointsByPlayer = calculator.calculateGame(batters, pitchers);

            // 더블헤더는 같은 선수라도 경기 ID가 다르므로 별도 행으로 저장한다.
            pointsByPlayer.forEach((playerId, point) ->
                    gamePoints.add(toGamePoint(dateId, game.getGameId(), playerId, point, now)));
        }

        return gamePoints;
    }

    private PlayerDailyPoint toGamePoint(int dateId, String gameId, long playerId, int point, LocalDateTime now) {
        return PlayerDailyPoint.builder()
                .dateId(dateId)
                .gameId(gameId)
                .playerId(playerId)
                .point(point)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    private Map<Long, Integer> sumPointsByPlayer(List<PlayerDailyPoint> gamePoints) {
        // 합계가 0점이어도 출전한 선수의 ID는 남긴다.
        return gamePoints.stream()
                .collect(Collectors.toMap(PlayerDailyPoint::getPlayerId, PlayerDailyPoint::getPoint, Integer::sum));
    }

    private List<PlayerProfile> buildProfiles(
            int dateId, List<PlayerProfile> previousProfiles, Map<Long, Integer> dailyTotals, LocalDateTime now) {
        List<PlayerProfile> profiles = new ArrayList<>();
        Set<Long> newPlayerIds = new HashSet<>(dailyTotals.keySet());

        // 전날 프로필이 있는 선수는 신규 등록 대상에서 뺀다.
        for (PlayerProfile previous : previousProfiles) {
            long playerId = previous.getPlayerId();
            newPlayerIds.remove(playerId);

            // 출전하지 않은 선수도 전날의 비용과 누적 기록을 이어받는다.
            profiles.add(previous.carryForward(dateId, dailyTotals.get(playerId), now));
        }

        // 출전 선수 중 전날 프로필이 없던 선수만 초기 비용으로 등록한다.
        for (long playerId : newPlayerIds)
            profiles.add(createFirstProfile(dateId, playerId, dailyTotals.get(playerId), now));

        // 신규 선수까지 포함해 선수 ID 순으로 일괄 저장한다.
        profiles.sort(Comparator.comparingLong(PlayerProfile::getPlayerId));

        return profiles;
    }

    private PlayerProfile createFirstProfile(int dateId, long playerId, int dailyPoint, LocalDateTime now) {
        // 첫 출전일에는 하루 합계가 누적 점수이자 평균 점수다.
        return PlayerProfile.builder()
                .dateId(dateId)
                .playerId(playerId)
                .cost(NEW_PLAYER_COST)
                .point(dailyPoint)
                .avgPoint(dailyPoint)
                .pointGameCount(1)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    private void replaceSettlement(int dateId, List<PlayerDailyPoint> gamePoints, List<PlayerProfile> profiles) {
        // 재정산에서 빠진 경기의 점수도 남지 않도록 정산일 전체를 교체한다.
        playerDailyPointDao.deleteByDateId(dateId);

        // 기존 프로필은 같은 날짜와 선수 ID로 다시 등록하기 전에 지운다.
        playerProfilePointDao.deleteByDateId(dateId);

        // 경기별 점수는 출전한 선수가 0점을 받아도 저장한다.
        playerDailyPointDao.upsertAll(gamePoints);

        // 프로필 저장이 실패하면 앞서 교체한 점수도 함께 복구한다.
        playerProfilePointDao.insertAll(profiles);
    }

}
