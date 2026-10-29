package com.kangworld.fantasybaseball.roster.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.IntStream;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerRequest;

final class RosterLineups {

    private final PlayerDao playerDao;
    private final PlayerProfilePointDao profileDao;
    private final LocalDate date;
    private final LocalDateTime now;

    RosterLineups(PlayerDao playerDao, PlayerProfilePointDao profileDao, LocalDate date) {
        this.playerDao = playerDao;
        this.profileDao = profileDao;
        this.date = date;
        this.now = date.atTime(12, 0);
    }

    List<RosterPlayerRequest> prepare(long firstId) {
        List<PlayerPosition> positions = List.of(
                PlayerPosition.P, PlayerPosition.P, PlayerPosition.P, PlayerPosition.P, PlayerPosition.P,
                PlayerPosition.C, PlayerPosition.B1, PlayerPosition.B2, PlayerPosition.B3, PlayerPosition.SS,
                PlayerPosition.LF, PlayerPosition.CF, PlayerPosition.RF, PlayerPosition.DH);

        List<RosterPlayerRequest> requests = IntStream.range(0, positions.size()).mapToObj(index -> {
            PlayerPosition position = positions.get(index);
            boolean pitcher = position == PlayerPosition.P;

            return new RosterPlayerRequest(position, pitcher ? index + 1 : 1, firstId + index);
        }).toList();

        // 첫 ID부터 연속한 14명을 같은 팀의 활성 선수로 등록한다.
        playerDao.upsertAll(requests.stream().map(request -> player(request, PlayerStatus.ACTIVE)).toList());

        // 경기일 프로필은 모두 비용 1로 맞춰 명단의 총비용이 한도를 넘지 않게 한다.
        profileDao.insertAll(requests.stream().map(request -> PlayerProfile.builder()
                .dateId(DateIds.from(date)).playerId(request.getPlayerId()).cost(1)
                .createdAt(now).updatedAt(now).build()).toList());

        return requests;
    }

    Player player(RosterPlayerRequest request, PlayerStatus status) {
        PlayerPosition position = request.getRosterPosition();

        return Player.builder()
                .id(request.getPlayerId()).name("선수" + request.getPlayerId())
                .type(position == PlayerPosition.P ? PlayerType.PITCHER : PlayerType.BATTER)
                .position(position).teamCode("LG").status(status)
                .teamUpdatedAt(now).createdAt(now).updatedAt(now).build();
    }

}
