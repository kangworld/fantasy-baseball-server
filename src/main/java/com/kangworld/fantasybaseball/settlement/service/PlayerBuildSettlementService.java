package com.kangworld.fantasybaseball.settlement.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.kangworld.fantasybaseball.common.time.FantasyTime;
import com.kangworld.fantasybaseball.external.kbo.fetcher.KboPlayerProfileFetcher;
import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboPlayerProfile;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.service.PlayerGameRecordMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class PlayerBuildSettlementService {

    private final SettlementGameRecordService settlementGameRecordService;
    private final PlayerGameRecordMapper playerGameRecordMapper;
    private final KboPlayerProfileFetcher playerProfileFetcher;
    private final PlayerDao playerDao;
    private final FantasyTime fantasyTime;
    private final SettlementTransactionExecutor transactionExecutor;

    public void settle(LocalDate targetDate) {
        // 정산할 경기의 기록이 모두 확정된 뒤에 출전 선수를 고른다.
        List<KboGameRecord> gameRecords = settlementGameRecordService.fetch(targetDate);

        // 처음 출전한 경기에서 투타 기록이 모두 있는 선수는 시즌 프로필로 등록 정보를 확인한다.
        List<Player> players = buildAppearedPlayers(targetDate.getYear(), gameRecords);

        // 외부 프로필 조회가 모두 끝나야 선수 일괄 저장을 시작한다.
        transactionExecutor.execute(() -> playerDao.upsertAll(players));
    }

    private List<Player> buildAppearedPlayers(int season, List<KboGameRecord> gameRecords) {
        LocalDateTime now = fantasyTime.getDateTime();
        Set<Long> appearedIds = new HashSet<>();
        List<Player> players = new ArrayList<>();

        for (KboGameRecord game : gameRecords) {
            // 앞 경기에 출전한 선수도 이번 경기의 타자 코드를 확인하고 첫 타격 기록을 남긴다.
            Map<Long, KboBatterRecord> batters = firstBatterRecords(game.getBatterRecords());

            // 같은 경기에서 투구도 했는지 확인하려면 투수 코드까지 먼저 읽어야 한다.
            Map<Long, KboPitcherRecord> pitchers = firstPitcherRecords(game.getPitcherRecords());

            for (var entry : batters.entrySet()) {
                long playerId = entry.getKey();

                // 더블헤더에서도 처음 출전한 경기의 등록 정보를 유지한다.
                if (!appearedIds.add(playerId))
                    continue;

                boolean pitched = pitchers.containsKey(playerId);

                // 같은 경기에서 투구도 했다면 KBO 프로필을 조회해 선수 유형을 정한다.
                players.add(buildPlayerFromBattingRecord(season, playerId, entry.getValue(), pitched, now));
            }

            // 앞 경기에 나왔거나 이번 경기에서 타격도 한 선수는 이미 등록 대상에 포함됐다.
            for (var entry : pitchers.entrySet()) {
                long playerId = entry.getKey();
                if (!appearedIds.add(playerId))
                    continue;

                KboPitcherRecord pitcher = entry.getValue();
                players.add(toPlayer(playerId, pitcher.getName(), PlayerType.PITCHER, PlayerPosition.P,
                        pitcher.getTeamCode(), now));
            }
        }

        return players;
    }

    private Map<Long, KboBatterRecord> firstBatterRecords(List<KboBatterRecord> records) {
        Map<Long, KboBatterRecord> batters = new LinkedHashMap<>();
        for (KboBatterRecord record : records) {
            long playerId = playerGameRecordMapper.parsePlayerId(record.getPlayerCode(), record.getName());
            batters.putIfAbsent(playerId, record);
        }

        return batters;
    }

    private Map<Long, KboPitcherRecord> firstPitcherRecords(List<KboPitcherRecord> records) {
        Map<Long, KboPitcherRecord> pitchers = new LinkedHashMap<>();
        for (KboPitcherRecord record : records) {
            long playerId = playerGameRecordMapper.parsePlayerId(record.getPlayerCode(), record.getName());
            pitchers.putIfAbsent(playerId, record);
        }

        return pitchers;
    }

    private Player buildPlayerFromBattingRecord(
            int season, long playerId, KboBatterRecord batter, boolean pitched, LocalDateTime now) {
        if (pitched) {
            // 이름과 주 포지션은 프로필에서, 소속 팀은 타격 기록에서 가져온다.
            KboPlayerProfile profile = fetchPlayerProfile(season, playerId);

            return toPlayer(playerId, profile.getName(), profile.getType(), profile.getPosition(),
                    batter.getTeamCode(), now);
        }

        // 타격 기록만 있어도 포지션이 투수라면 투수로 등록한다.
        PlayerType type = batter.getPosition() == PlayerPosition.P ? PlayerType.PITCHER : PlayerType.BATTER;

        return toPlayer(playerId, batter.getName(), type, batter.getPosition(), batter.getTeamCode(), now);
    }

    private KboPlayerProfile fetchPlayerProfile(int season, long playerId) {
        return playerProfileFetcher.fetch(season, playerId)
                .orElseThrow(() -> {
                    log.warn("KBO dual record player profile is missing. season={}, playerId={}", season, playerId);

                    return new IllegalStateException("투타 기록이 모두 존재하는 선수의 프로필을 조회하지 못했습니다. playerId=" + playerId);
                });
    }

    private Player toPlayer(long playerId, String name, PlayerType type, PlayerPosition position,
            String teamCode, LocalDateTime now) {
        return Player.builder()
                .id(playerId)
                .name(name)
                .type(type)
                .position(position)
                .teamCode(teamCode)
                .status(PlayerStatus.ACTIVE)
                .teamUpdatedAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

}
