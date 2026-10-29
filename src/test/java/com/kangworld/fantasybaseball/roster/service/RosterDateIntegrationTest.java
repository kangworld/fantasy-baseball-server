package com.kangworld.fantasybaseball.roster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboGameRecordFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.game.service.dto.PlayerRecordResponse;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.roster.dao.RosterDao;
import com.kangworld.fantasybaseball.roster.dao.RosterPlayerDao;
import com.kangworld.fantasybaseball.roster.service.dto.RosterSubmitRequest;
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;
import com.kangworld.rediscore.lock.RedisLock;
import com.kangworld.rediscore.lock.RedisLockManager;

@MySqlContainerIntegrationTest
class RosterDateIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 6, 8);

    @Autowired private RosterService rosterService;
    @Autowired private PlayerDao playerDao;
    @Autowired private PlayerProfilePointDao profileDao;
    @Autowired private RosterDao rosters;
    @Autowired private RosterPlayerDao rosterPlayers;

    @MockitoBean private Clock clock;
    @MockitoBean private KboScheduleFetchService schedules;
    @MockitoBean private KboGameRecordFetchService gameRecords;
    @MockitoBean private RedisLockManager lockManager;

    private RosterLineups lineups;

    @BeforeEach
    void setUp() {
        lineups = new RosterLineups(playerDao, profileDao, DATE);
        given(clock.instant()).willReturn(Instant.parse("2026-06-08T03:00:00Z"));
        given(clock.getZone()).willReturn(ZoneId.of("Asia/Seoul"));
        given(schedules.fetchFresh(DATE)).willReturn(List.of());

        // 한 테스트 트랜잭션에서 같은 회원이 여러 번 저장할 수 있도록 Redis 잠금만 대체한다.
        given(lockManager.acquire(eq("roster"), eq(3L), any())).willReturn(new RedisLock("roster", "test"));
    }

    /** 오전 3시 직전의 등록 시각을 반올림하면 명단의 경기일과 저장 시각이 어긋난다. */
    @ParameterizedTest
    @CsvSource({
            "2026-06-09T02:59:59.900, 2026-06-09T02:59:59",
            "2026-06-08T03:00:00, 2026-06-08T03:00:00"
    })
    @Transactional
    void submit은_등록_시각으로_경기일과_선수_배치_시각을_정한다(LocalDateTime requestedAt, LocalDateTime storedAt) {
        // given 두 시각 모두 6월 8일 경기일에 속한다. 다시 시계를 읽으면 1초가 지난다.
        long memberId = 112;
        var request = new RosterSubmitRequest(lineups.prepare(8900));
        Instant start = requestedAt.atZone(ZoneId.of("Asia/Seoul")).toInstant();
        given(clock.instant()).willReturn(start, start.plusSeconds(1));

        // when 명단을 처음 제출한다.
        var submitted = rosterService.submit(memberId, request);

        // then 명단과 선수 14명의 생성·수정 시각이 같고 첫 버전은 0이다.
        assertThat(submitted.getDate()).isEqualTo(DATE);
        assertThat(submitted.getVersion()).isZero();
        verify(schedules).fetchFresh(DATE);
        assertSavedRoster(memberId, submitted.getRosterId(), 0, storedAt, storedAt);
    }

    /** 수정은 요청 시각에 해당하는 명단만 교체하고 최초 등록 시각은 보존한다. */
    @ParameterizedTest
    @CsvSource({
            "2026-06-09T02:59:59.900, 2026-06-09T02:59:59",
            "2026-06-08T03:00:00, 2026-06-08T03:00:00"
    })
    @Transactional
    void update는_수정_시각으로_경기일과_새_배치_시각을_정한다(LocalDateTime requestedAt, LocalDateTime storedAt) {
        // given 6월 8일 오전 3시에 제출했고 수정 요청 도중 시계를 다시 읽으면 1초가 지난다.
        long memberId = 113;
        LocalDateTime createdAt = DATE.atTime(3, 0);
        ZoneId seoul = ZoneId.of("Asia/Seoul");
        given(clock.instant()).willReturn(createdAt.atZone(seoul).toInstant());
        var submitted = rosterService.submit(memberId, new RosterSubmitRequest(lineups.prepare(9000)));
        var request = new RosterSubmitRequest(lineups.prepare(9100), submitted.getVersion());
        Instant start = requestedAt.atZone(seoul).toInstant();
        given(clock.instant()).willReturn(start, start.plusSeconds(1));

        // when 같은 경기일의 선수 14명을 모두 교체한다.
        var updated = rosterService.update(memberId, request);

        // then 명단 ID는 유지하고 버전과 새 배치 시각만 갱신한다.
        assertThat(updated.getDate()).isEqualTo(DATE);
        assertThat(updated.getRosterId()).isEqualTo(submitted.getRosterId());
        assertThat(updated.getVersion()).isOne();
        verify(schedules, times(2)).fetchFresh(DATE);
        assertSavedRoster(memberId, updated.getRosterId(), 1, createdAt, storedAt);
    }

    private void assertSavedRoster(
            long memberId, long rosterId, long version, LocalDateTime createdAt, LocalDateTime updatedAt) {
        // MySQL에서 다시 읽어 초 단위 TIMESTAMP에 저장된 값까지 확인한다.
        var roster = rosters.findByMemberIdAndDateId(memberId, 20260608).orElseThrow();
        assertThat(roster.getRosterId()).isEqualTo(rosterId);
        assertThat(roster.getVersion()).isEqualTo(version);
        assertThat(roster.getCreatedAt()).isEqualTo(createdAt);
        assertThat(roster.getUpdatedAt()).isEqualTo(updatedAt);

        // 선수 배치는 수정할 때마다 전부 새로 저장한다.
        assertThat(rosterPlayers.findByRosterId(rosterId)).hasSize(14).allSatisfy(player -> {
            assertThat(player.getCreatedAt()).isEqualTo(updatedAt);
            assertThat(player.getUpdatedAt()).isEqualTo(updatedAt);
        });
    }

    /** 조회 중 오전 3시가 지나도 명단과 기록의 날짜가 같아야 한다. 외부 응답을 기다리는 동안 DB 트랜잭션은 열어 두지 않는다. */
    @Test
    void findMyPlayerRecords는_오전_3시_직전에_선택한_명단의_날짜로_기록을_조회한다() {
        // given 전날 명단에는 8800번 투수와 8805번 타자가 있고 다음 날 명단은 아직 없다.
        long memberId = 111;
        rosterService.submit(memberId, new RosterSubmitRequest(lineups.prepare(8800)));
        Instant cutoff = DATE.plusDays(1).atTime(3, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant();
        given(clock.instant()).willReturn(cutoff.minusNanos(1), cutoff);
        given(schedules.fetch(DATE)).willAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return List.of(KboScheduleGame.builder().gameId("game-1").status(KboGameStatus.FINISHED).build());
        });
        given(gameRecords.fetch("game-1")).willAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return KboGameRecord.builder().gameId("game-1")
                    .batterRecords(List.of(KboBatterRecord.builder().playerCode("8805").build(),
                            KboBatterRecord.builder().playerCode("9999").build()))
                    .pitcherRecords(List.of(KboPitcherRecord.builder().playerCode("8800").build()))
                    .build();
        });

        // when 첫 요청은 오전 3시 직전에 시작하고 시계를 다시 읽는 순간부터는 3시 정각이다.
        var beforeCutoff = rosterService.findMyPlayerRecords(memberId);
        var atCutoff = rosterService.findMyPlayerRecords(memberId);

        // then 첫 요청에만 타자와 투수 순으로 기록을 돌려주고 명단에 없는 9999번은 제외한다.
        assertThat(beforeCutoff).extracting(PlayerRecordResponse::getPlayerId).containsExactly(8805L, 8800L);
        assertThat(atCutoff).isEmpty();
        verify(schedules).fetch(DATE);
        verify(gameRecords).fetch("game-1");
    }

}
