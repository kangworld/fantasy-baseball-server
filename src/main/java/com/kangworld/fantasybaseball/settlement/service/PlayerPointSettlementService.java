package com.kangworld.fantasybaseball.settlement.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.common.time.FantasyTime;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerDailyPointDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.point.dao.PointRuleDao;
import com.kangworld.fantasybaseball.point.model.CalculatedPlayerPoint;
import com.kangworld.fantasybaseball.point.model.PlayerDailyPoint;
import com.kangworld.fantasybaseball.point.model.PointRule;
import com.kangworld.fantasybaseball.point.service.PlayerGameRecordMapper;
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
    private final PointCalculator pointCalculator;
    private final FantasyTime fantasyTime;
    private final SettlementTransactionExecutor transactionExecutor;

    public void settle(LocalDate settlementDate, LocalDate gameDate) {
        List<KboGameRecord> gameRecords = settlementGameRecordService.fetch(gameDate);

        // 외부 KBO 응답을 확정한 뒤 포인트와 프로필 DB 변경만 하나의 트랜잭션으로 묶는다.
        transactionExecutor.execute(() -> applyGameRecords(settlementDate, gameRecords));
    }

    private void applyGameRecords(LocalDate targetDate, List<KboGameRecord> gameRecords) {
        // 하루치 record API 결과를 선수 일간 포인트와 프로필 누적값으로 반영한다.
        int dateId = DateIds.from(targetDate);
        LocalDateTime now = fantasyTime.getDateTime();

        // 선수 코드를 모두 확인하고 점수를 계산한 뒤에만 기존 정산 내역을 지운다.
        List<PlayerDailyPoint> dailyPoints = calculateDailyPoints(dateId, gameRecords, now);

        // 재정산 때 이번 기록에 없는 선수의 점수도 남지 않도록 정산일 전체를 교체한다.
        playerDailyPointDao.deleteByDateId(dateId);

        // 프로필도 전날 누적값에서 다시 계산하므로 같은 날짜의 기존 값을 지운다.
        playerProfilePointDao.deleteByDateId(dateId);

        // 출전했지만 0점인 선수도 경기별 점수를 남긴다.
        playerDailyPointDao.upsertAll(dailyPoints);

        // 프로필에는 같은 날 출전한 모든 경기의 점수를 합산한다.
        updateProfiles(targetDate, dailyPoints, now);
    }

    private List<PlayerDailyPoint> calculateDailyPoints(
            int dateId,
            List<KboGameRecord> gameRecords,
            LocalDateTime now) {
        // 배점 룰은 한 번만 조회한다.
        Map<PlayerType, List<PointRule>> rulesByType = pointRuleDao.findAllActive().stream()
                .collect(Collectors.groupingBy(PointRule::getPlayerType));
        List<PointRule> batterRules = rulesByType.getOrDefault(PlayerType.BATTER, List.of());
        List<PointRule> pitcherRules = rulesByType.getOrDefault(PlayerType.PITCHER, List.of());

        Map<DailyPointKey, Integer> pointByKey = gameRecords.stream()
                .flatMap(gameRecord -> calculateGamePoints(gameRecord, batterRules, pitcherRules))
                .collect(Collectors.groupingBy(
                        point -> new DailyPointKey(point.gameId(), point.playerId()),
                        Collectors.summingInt(CalculatedPlayerPoint::point)
                ));

        return pointByKey.entrySet().stream()
                .map(entry -> {
                    DailyPointKey key = entry.getKey();

                    return PlayerDailyPoint.builder()
                            .dateId(dateId)
                            .gameId(key.gameId())
                            .playerId(key.playerId())
                            .point(entry.getValue())
                            .createdAt(now)
                            .updatedAt(now)
                            .build();
                })
                .toList();
    }

    private Stream<CalculatedPlayerPoint> calculateGamePoints(
            KboGameRecord gameRecord,
            List<PointRule> batterRules,
            List<PointRule> pitcherRules) {
        // 같은 선수의 타자/투수 점수는 이후 playerId 기준으로 합산한다.
        Stream<CalculatedPlayerPoint> batterPoints = playerGameRecordMapper.toBatterRecords(gameRecord).stream()
                .map(record -> pointCalculator.calculateBatter(record, batterRules));

        Stream<CalculatedPlayerPoint> pitcherPoints = playerGameRecordMapper.toPitcherRecords(gameRecord).stream()
                .map(record -> pointCalculator.calculatePitcher(record, pitcherRules));

        return Stream.concat(batterPoints, pitcherPoints);
    }

    private void updateProfiles(
            LocalDate targetDate,
            List<PlayerDailyPoint> dailyPoints,
            LocalDateTime now) {
        int dateId = DateIds.from(targetDate);
        int previousDateId = DateIds.from(targetDate.minusDays(1));

        // 합계가 0점이어도 선수 ID가 있으면 출전한 날로 센다.
        Map<Long, Integer> dailyPointByPlayerId = dailyPoints.stream()
                .collect(Collectors.groupingBy(
                        PlayerDailyPoint::getPlayerId,
                        Collectors.summingInt(PlayerDailyPoint::getPoint)
                ));

        // 경기일에 출전하지 않은 선수도 정산일 전날의 누적 점수와 비용을 유지한다.
        Map<Long, PlayerProfile> previousProfileByPlayerId = playerProfilePointDao.findByDateId(previousDateId)
                .stream()
                .collect(Collectors.toMap(PlayerProfile::getPlayerId, Function.identity()));

        // 전날 프로필이 없는 선수도 출전 기록이 있으면 새 프로필을 만든다.
        Set<Long> profileTargetPlayerIds = new HashSet<>(previousProfileByPlayerId.keySet());
        profileTargetPlayerIds.addAll(dailyPointByPlayerId.keySet());

        List<PlayerProfile> profiles = profileTargetPlayerIds.stream()
                .sorted(Comparator.naturalOrder())
                .map(playerId -> toProfile(
                        dateId,
                        playerId,
                        previousProfileByPlayerId.get(playerId),
                        dailyPointByPlayerId.containsKey(playerId),
                        dailyPointByPlayerId.getOrDefault(playerId, 0),
                        now))
                .toList();

        playerProfilePointDao.insertAll(profiles);
    }

    private PlayerProfile toProfile(
            int dateId,
            long playerId,
            PlayerProfile previous,
            boolean appeared,
            int dailyPoint,
            LocalDateTime now) {
        int previousPoint = previous == null ? 0 : previous.getPoint();
        int cumulativePoint = previousPoint + dailyPoint;
        // 실제 계산 대상 등장 횟수를 평균 분모로 사용한다.
        int previousPointGameCount = previous == null ? 0 : previous.getPointGameCount();
        int pointGameCount = previousPointGameCount + (appeared ? 1 : 0);

        return PlayerProfile.builder()
                .dateId(dateId)
                .playerId(playerId)
                .cost(previous == null ? NEW_PLAYER_COST : previous.getCost())
                .point(cumulativePoint)
                .avgPoint(pointGameCount == 0 ? 0 : cumulativePoint / pointGameCount)
                .pointGameCount(pointGameCount)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    private record DailyPointKey(String gameId, long playerId) {
    }

}
