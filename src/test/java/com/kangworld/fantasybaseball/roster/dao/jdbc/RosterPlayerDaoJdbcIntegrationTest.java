package com.kangworld.fantasybaseball.roster.dao.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.roster.dao.RosterDao;
import com.kangworld.fantasybaseball.roster.dao.RosterPlayerDao;
import com.kangworld.fantasybaseball.roster.model.Roster;
import com.kangworld.fantasybaseball.roster.model.RosterPlayer;
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;

@MySqlContainerIntegrationTest
@Sql(statements = {
        "delete from roster_player",
        "delete from roster"
}, executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
class RosterPlayerDaoJdbcIntegrationTest {

    @Autowired
    private RosterDao rosterDao;

    @Autowired
    private RosterPlayerDao rosterPlayerDao;

    /** 다른 회원이나 다른 날의 선수가 섞이면 내 명단에 없는 선수의 기록까지 보인다. */
    @Test
    @Transactional
    void findPlayerIdsByMemberIdAndDateId는_회원과_날짜가_모두_일치하는_선수만_반환한다() {
        // given 같은 날 두 회원이 각각 명단을 제출했고 첫 회원은 다음 날 선수를 바꿨다.
        long rosterId = insertRoster(1L, 20260504);
        long otherMember = insertRoster(2L, 20260504);
        long nextDay = insertRoster(1L, 20260505);
        rosterPlayerDao.insertAll(List.of(
                buildPlayer(rosterId, PlayerPosition.DH, 1, 100L),
                buildPlayer(rosterId, PlayerPosition.P, 1, 200L),
                buildPlayer(otherMember, PlayerPosition.C, 1, 300L),
                buildPlayer(nextDay, PlayerPosition.P, 1, 400L)
        ));

        // when 첫 회원의 5월 4일 명단을 조회한다.
        Set<Long> playerIds = rosterPlayerDao.findPlayerIdsByMemberIdAndDateId(1L, 20260504);

        // then 해당 명단의 타자와 투수만 남는다.
        assertThat(playerIds).containsExactlyInAnyOrder(100L, 200L);
    }

    /** 선수가 없는 명단은 경기 기록 조회를 건너뛸 수 있도록 빈 집합으로 돌려준다. */
    @Test
    @Transactional
    void findPlayerIdsByMemberIdAndDateId는_등록한_선수가_없으면_빈_집합을_반환한다() {
        // given 명단은 있지만 배치한 선수가 없다.
        insertRoster(1L, 20260504);

        // when 회원과 날짜가 일치하는 명단을 조회한다.
        Set<Long> playerIds = rosterPlayerDao.findPlayerIdsByMemberIdAndDateId(1L, 20260504);

        // then 선수 ID가 없는 행을 0으로 읽지 않는다.
        assertThat(playerIds).isEmpty();
    }

    /** 투수처럼 여러 자리를 쓰는 포지션은 저장 순서와 관계없이 배치 순서대로 읽는다. */
    @Test
    void insertAll은_로스터_선수를_저장하고_포지션_순서로_조회한다() {
        // given
        long rosterId = insertRoster();
        rosterPlayerDao.insertAll(List.of(
                buildPlayer(rosterId, PlayerPosition.P, 2, 78548L),
                buildPlayer(rosterId, PlayerPosition.P, 1, 76290L),
                buildPlayer(rosterId, PlayerPosition.P, 3, 63492L)
        ));

        // when
        List<RosterPlayer> players = rosterPlayerDao.findByRosterId(rosterId);

        // then
        assertThat(players).extracting(RosterPlayer::getPositionOrder)
                .containsExactly(1, 2, 3);
        assertThat(players).extracting(RosterPlayer::getPlayerId)
                .containsExactly(76290L, 78548L, 63492L);
    }

    /** 여러 명단을 한 번에 읽을 때 요청하지 않은 명단의 선수는 제외한다. */
    @Test
    void findByRosterIds는_여러_로스터_선수를_한번에_조회한다() {
        // given
        long firstRosterId = insertRoster(1L);
        long secondRosterId = insertRoster(2L);
        long otherRosterId = insertRoster(3L);
        rosterPlayerDao.insertAll(List.of(
                buildPlayer(firstRosterId, PlayerPosition.DH, 1, 100L),
                buildPlayer(secondRosterId, PlayerPosition.C, 1, 200L),
                buildPlayer(otherRosterId, PlayerPosition.P, 1, 300L)
        ));

        // when
        List<RosterPlayer> players = rosterPlayerDao.findByRosterIds(Set.of(firstRosterId, secondRosterId));

        // then
        assertThat(players).extracting(RosterPlayer::getRosterId)
                .containsExactly(firstRosterId, secondRosterId);
        assertThat(players).extracting(RosterPlayer::getPlayerId)
                .containsExactly(100L, 200L);
    }

    /** 한 명단의 같은 자리에 서로 다른 선수를 넣으면 DB가 중복 저장을 거절한다. */
    @Test
    void insertAll은_같은_로스터에서_포지션_순서를_중복_저장할_수_없다() {
        // given
        long rosterId = insertRoster();
        List<RosterPlayer> players = List.of(
                buildPlayer(rosterId, PlayerPosition.P, 1, 76290L),
                buildPlayer(rosterId, PlayerPosition.P, 1, 78548L)
        );

        // when then
        assertThatThrownBy(() -> rosterPlayerDao.insertAll(players))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    /** 한 선수가 두 자리를 차지하지 않도록 포지션이 달라도 중복 저장을 거절한다. */
    @Test
    void insertAll은_같은_로스터에서_선수를_중복_저장할_수_없다() {
        // given
        long rosterId = insertRoster();
        List<RosterPlayer> players = List.of(
                buildPlayer(rosterId, PlayerPosition.DH, 1, 76290L),
                buildPlayer(rosterId, PlayerPosition.C, 1, 76290L)
        );

        // when then
        assertThatThrownBy(() -> rosterPlayerDao.insertAll(players))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private long insertRoster() {
        return insertRoster(1L);
    }

    private long insertRoster(long memberId) {
        return insertRoster(memberId, 20260504);
    }

    private long insertRoster(long memberId, int dateId) {
        LocalDateTime now = LocalDateTime.of(2026, 5, 4, 10, 0);

        return rosterDao.insert(Roster.builder()
                .memberId(memberId)
                .dateId(dateId)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    private RosterPlayer buildPlayer(
            long rosterId,
            PlayerPosition rosterPosition,
            int positionOrder,
            long playerId
    ) {
        LocalDateTime now = LocalDateTime.of(2026, 5, 4, 10, 0);

        return RosterPlayer.builder()
                .rosterId(rosterId)
                .rosterPosition(rosterPosition)
                .positionOrder(positionOrder)
                .playerId(playerId)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

}
