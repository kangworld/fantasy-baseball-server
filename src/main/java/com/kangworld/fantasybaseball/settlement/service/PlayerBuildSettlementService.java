package com.kangworld.fantasybaseball.settlement.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

        // 모든 경기의 선수 코드를 확인하고 선수마다 처음 출전한 경기의 기록만 남긴다.
        Map<Long, FirstAppearance> firstAppearances = collectFirstAppearances(gameRecords);
        if (firstAppearances.isEmpty())
            return;

        // 첫 출전 경기에서 투타를 겸한 선수만 시즌 프로필로 이름과 주 포지션을 확인한다.
        List<Player> players = buildPlayersWithRequiredProfiles(targetDate.getYear(), firstAppearances);

        // 외부 프로필 조회가 모두 끝나야 선수 일괄 저장을 시작한다.
        transactionExecutor.execute(() -> playerDao.upsertAll(players));
    }

    private Map<Long, FirstAppearance> collectFirstAppearances(List<KboGameRecord> gameRecords) {
        // 일정 순서대로 첫 출전을 기록하고 같은 경기에서는 타자를 투수보다 먼저 등록한다.
        Map<Long, FirstAppearance> firstAppearances = new LinkedHashMap<>();

        for (KboGameRecord game : gameRecords) {
            String gameId = game.getGameId();
            for (KboBatterRecord batter : game.getBatterRecords()) {
                // 앞 경기에 출전한 선수도 이번 경기의 코드가 잘못됐다면 정산을 중단한다.
                long playerId = playerGameRecordMapper.parsePlayerId(batter.getPlayerCode(), batter.getName());

                // 같은 타자가 여러 번 나와도 첫 출전 경기의 기록을 덮어쓰지 않는다.
                firstAppearances.putIfAbsent(playerId, new FirstAppearance(gameId, batter, null));
            }

            for (KboPitcherRecord pitcher : game.getPitcherRecords()) {
                // 타자와 같은 ID로 투구했는지 확인하려면 투수 코드도 숫자로 읽어야 한다.
                long playerId = playerGameRecordMapper.parsePlayerId(pitcher.getPlayerCode(), pitcher.getName());

                // 더블헤더의 다른 경기에서 나온 투구 기록은 첫 출전 때의 타격 기록과 합치지 않는다.
                FirstAppearance first = firstAppearances.get(playerId);
                if (first == null) {
                    firstAppearances.put(playerId, new FirstAppearance(gameId, null, pitcher));
                } else if (gameId.equals(first.gameId()) && first.pitcher() == null) {
                    firstAppearances.put(playerId, new FirstAppearance(gameId, first.batter(), pitcher));
                }
            }
        }

        return firstAppearances;
    }

    private List<Player> buildPlayersWithRequiredProfiles(int season, Map<Long, FirstAppearance> firstAppearances) {
        LocalDateTime now = fantasyTime.getDateTime();
        List<Player> players = new ArrayList<>(firstAppearances.size());
        for (Map.Entry<Long, FirstAppearance> entry : firstAppearances.entrySet()) {
            long playerId = entry.getKey();
            KboBatterRecord batter = entry.getValue().batter();
            KboPitcherRecord pitcher = entry.getValue().pitcher();

            if (batter != null && pitcher != null) {
                // 투타를 겸한 선수의 유형과 주 포지션은 해당 시즌의 프로필을 따른다.
                KboPlayerProfile profile = fetchPlayerProfile(season, playerId);

                // 프로필의 이름을 쓰되 소속 팀은 첫 타격 기록에서 가져온다.
                players.add(toPlayer(playerId, profile.getName(), profile.getType(), profile.getPosition(),
                        batter.getTeamCode(), now));
            } else if (batter != null) {
                // 타격 기록만 있어도 포지션이 투수라면 투수로 등록한다.
                PlayerType type = batter.getPosition() == PlayerPosition.P ? PlayerType.PITCHER : PlayerType.BATTER;

                // 타격 기록에 나온 이름과 수비 위치를 그대로 쓴다.
                players.add(toPlayer(playerId, batter.getName(), type, batter.getPosition(), batter.getTeamCode(), now));
            } else {
                // 투구 기록만 있으면 해당 경기의 소속 팀과 이름으로 투수를 등록한다.
                players.add(toPlayer(playerId, pitcher.getName(), PlayerType.PITCHER, PlayerPosition.P,
                        pitcher.getTeamCode(), now));
            }
        }

        return players;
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

    private record FirstAppearance(String gameId, KboBatterRecord batter, KboPitcherRecord pitcher) {
    }

}
