package com.kangworld.fantasybaseball.roster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.roster.dao.RosterPlayerDao;
import com.kangworld.fantasybaseball.roster.exception.RosterValidationException;
import com.kangworld.fantasybaseball.roster.exception.RosterVersionConflictException;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerRequest;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterSubmitRequest;
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;
import com.kangworld.rediscore.lock.RedisLock;
import com.kangworld.rediscore.lock.RedisLockManager;

@MySqlContainerIntegrationTest
class RosterVersionIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 6, 8);
    private static final LocalDateTime NOW = DATE.atTime(12, 0);
    private static final long MEMBER_ID = 97;

    @Autowired private RosterService rosterService;
    @Autowired private PlayerDao playerDao;
    @Autowired private PlayerProfilePointDao profileDao;

    @MockitoBean private Clock clock;
    @MockitoBean private KboScheduleFetchService schedules;
    @MockitoBean private RedisLockManager lockManager;
    @MockitoSpyBean private RosterPlayerDao rosterPlayers;

    @BeforeEach
    void setUp() {
        given(clock.instant()).willReturn(Instant.parse("2026-06-08T03:00:00Z"));
        given(clock.getZone()).willReturn(ZoneId.of("Asia/Seoul"));
        given(schedules.fetchFresh(DATE)).willReturn(List.of());
        given(lockManager.acquire(eq("roster"), eq(3L), any())).willReturn(new RedisLock("test-roster", "token"));
    }

    /** 같은 버전을 가진 두 기기가 수정해도 먼저 저장한 라인업만 남아야 한다. */
    @Test
    void update는_같은_버전으로_요청하면_먼저_저장한_명단만_유지한다() {
        // given 두 기기가 같은 버전을 열어 둔다.
        List<RosterPlayerRequest> original = lineup(1000);
        List<RosterPlayerRequest> changed = lineup(2000);
        rosterService.submit(MEMBER_ID, new RosterSubmitRequest(original));
        long version = rosterService.find(MEMBER_ID, DATE).getVersion();

        // when 첫 기기가 저장한 뒤 다른 기기가 이전 버전으로 수정을 시도한다.
        var winning = rosterService.update(MEMBER_ID, new RosterSubmitRequest(changed, version));
        assertThatThrownBy(() -> rosterService.update(MEMBER_ID, new RosterSubmitRequest(original, version)))
                .isInstanceOf(RosterVersionConflictException.class);

        // then 먼저 저장한 선수들이 남아 있고 최신 버전으로 다시 수정할 수 있다.
        var saved = rosterService.find(MEMBER_ID, DATE);
        assertThat(saved.getVersion()).isEqualTo(winning.getVersion());
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(changed.stream().map(RosterPlayerRequest::getPlayerId).toList());

        assertThat(rosterService.update(MEMBER_ID, new RosterSubmitRequest(original, saved.getVersion())).getVersion())
                .isEqualTo(version + 2);
    }

    /** 버전을 보내지 않는 기기도 직전 수정까지 반영한 버전으로 명단을 교체할 수 있다. */
    @Test
    @Transactional
    void update는_버전을_생략하면_저장된_버전을_한_번만_올리고_명단을_교체한다() {
        // 최초 버전 0을 고정해서 쓰면 통과하지 못하도록 한 차례 수정한다.
        long memberId = 105;
        var original = lineup(7100);
        var replacements = lineup(7200);
        var submitted = rosterService.submit(memberId, new RosterSubmitRequest(original));
        var previous = rosterService.update(memberId, new RosterSubmitRequest(replacements, submitted.getVersion()));

        var updated = rosterService.update(memberId, new RosterSubmitRequest(original));

        var saved = rosterService.find(memberId, DATE);
        assertThat(updated.getVersion()).isEqualTo(previous.getVersion() + 1);
        assertThat(saved.getVersion()).isEqualTo(previous.getVersion() + 1);
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(original.stream().map(RosterPlayerRequest::getPlayerId).toList());
    }

    /** 선수 목록 저장에 실패하면 앞서 바꾼 버전과 기존 로스터 삭제도 되돌려야 한다. */
    @Test
    void update는_교체_실패_시_버전과_선수를_복구한다() {
        // given 서비스 트랜잭션의 롤백을 확인하려고 최초 등록은 미리 커밋한다.
        long memberId = 98;
        List<RosterPlayerRequest> original = lineup(3000);
        List<RosterPlayerRequest> changed = lineup(4000);
        long version = rosterService.submit(memberId, new RosterSubmitRequest(original)).getVersion();
        doThrow(new IllegalStateException("lineup insert failed")).when(rosterPlayers).insertAll(anyList());

        // when 기존 선수 삭제 후 새 명단을 저장할 때 실패한다.
        assertThatThrownBy(() -> rosterService.update(memberId, new RosterSubmitRequest(changed, version)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("lineup insert failed");

        // then 새 트랜잭션에서 원래 버전과 선수 14명이 모두 보여야 한다.
        var saved = rosterService.find(memberId, DATE);
        assertThat(saved.getVersion()).isEqualTo(version);
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(original.stream().map(RosterPlayerRequest::getPlayerId).toList());
    }

    /** 등록 뒤 비활성화된 선수도 기존 명단에는 남지만, 교체한 뒤 다시 영입할 수 없다. */
    @Test
    @Transactional
    void 비활성_선수는_조회와_교체가_가능하고_재등록은_거절한다() {
        // given 첫 번째 투수는 명단을 제출한 뒤 비활성화된다.
        long memberId = 103;
        List<RosterPlayerRequest> original = lineup(5100);
        List<RosterPlayerRequest> replacements = lineup(5200);
        rosterService.submit(memberId, new RosterSubmitRequest(original));
        playerDao.upsertAll(List.of(player(original.get(0), PlayerStatus.INACTIVE)));

        // when 기존 명단을 조회하고 경기 전에 교체한다.
        var saved = rosterService.find(memberId, DATE);
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId).contains(5100L);
        var changed = rosterService.update(memberId, new RosterSubmitRequest(replacements, saved.getVersion()));

        // then 비활성 선수를 다시 영입하려는 요청은 새 명단과 버전에 영향을 주지 않는다.
        assertThatThrownBy(() -> rosterService.update(memberId, new RosterSubmitRequest(original, changed.getVersion())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("선수 정보가 올바르지 않습니다.");
        var current = rosterService.find(memberId, DATE);
        assertThat(current.getVersion()).isEqualTo(saved.getVersion() + 1);
        assertThat(current.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(replacements.stream().map(RosterPlayerRequest::getPlayerId).toList());
    }

    /** 저장된 선수의 프로필이 사라지면 일부 선수만 보여 주거나 잠금을 무시해서는 안 된다. */
    @Test
    @Transactional
    void 저장한_명단의_프로필이_누락되면_조회와_교체를_중단한다() {
        // given 당일 프로필 중 기존 명단의 첫 투수 한 명만 누락시킨다.
        long memberId = 104;
        var saved = rosterService.submit(memberId, new RosterSubmitRequest(lineup(6100)));
        var replacements = new RosterSubmitRequest(lineup(6200), saved.getVersion());
        int dateId = DateIds.from(DATE);
        List<PlayerProfile> remaining = profileDao.findByDateId(dateId).stream()
                .filter(profile -> profile.getPlayerId() != 6100L)
                .toList();
        profileDao.deleteByDateId(dateId);
        profileDao.insertAll(remaining);

        // when & then 일부 선수만 조회하거나 잠금 대상이 불분명한 명단을 교체하지 않는다.
        assertThatThrownBy(() -> rosterService.find(memberId, DATE))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("저장된 로스터의 선수 정보를 확인할 수 없습니다.");
        assertThatThrownBy(() -> rosterService.update(memberId, replacements))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("저장된 로스터의 선수 정보를 확인할 수 없습니다.");
    }

    private List<RosterPlayerRequest> lineup(long firstId) {
        List<PlayerPosition> positions = List.of(
                PlayerPosition.P, PlayerPosition.P, PlayerPosition.P, PlayerPosition.P, PlayerPosition.P,
                PlayerPosition.C, PlayerPosition.B1, PlayerPosition.B2, PlayerPosition.B3, PlayerPosition.SS,
                PlayerPosition.LF, PlayerPosition.CF, PlayerPosition.RF, PlayerPosition.DH);

        List<RosterPlayerRequest> requests = IntStream.range(0, positions.size()).mapToObj(index -> {
            PlayerPosition position = positions.get(index);
            boolean pitcher = position == PlayerPosition.P;

            return new RosterPlayerRequest(position, pitcher ? index + 1 : 1, firstId + index);
        }).toList();

        playerDao.upsertAll(requests.stream().map(request -> player(request, PlayerStatus.ACTIVE)).toList());
        profileDao.insertAll(requests.stream().map(request -> PlayerProfile.builder()
                .dateId(DateIds.from(DATE)).playerId(request.getPlayerId()).cost(1)
                .createdAt(NOW).updatedAt(NOW).build()).toList());

        return requests;
    }

    private Player player(RosterPlayerRequest request, PlayerStatus status) {
        PlayerPosition position = request.getRosterPosition();

        return Player.builder()
                .id(request.getPlayerId()).name("선수" + request.getPlayerId())
                .type(position == PlayerPosition.P ? PlayerType.PITCHER : PlayerType.BATTER)
                .position(position).teamCode("LG").status(status)
                .teamUpdatedAt(NOW).createdAt(NOW).updatedAt(NOW).build();
    }

}
