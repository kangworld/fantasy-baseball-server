package com.kangworld.fantasybaseball.roster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.roster.exception.RosterAlreadyExistsException;
import com.kangworld.fantasybaseball.roster.exception.RosterVersionConflictException;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerRequest;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterSubmitRequest;
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;
import com.kangworld.rediscore.lock.RedisLock;
import com.kangworld.rediscore.lock.RedisLockManager;

@MySqlContainerIntegrationTest
class RosterConcurrentWriteIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 6, 8);

    @Autowired private RosterService rosterService;
    @Autowired private PlayerDao playerDao;
    @Autowired private PlayerProfilePointDao profileDao;

    @MockitoBean private Clock clock;
    @MockitoBean private KboScheduleFetchService schedules;
    @MockitoBean private RedisLockManager lockManager;

    private RosterLineups lineups;

    @BeforeEach
    void setUp() {
        lineups = new RosterLineups(playerDao, profileDao, DATE);
        given(clock.instant()).willReturn(Instant.parse("2026-06-08T03:00:00Z"));
        given(clock.getZone()).willReturn(ZoneId.of("Asia/Seoul"));
        given(schedules.fetchFresh(DATE)).willReturn(List.of());

        // Redis 잠금이 만료돼 두 요청이 모두 DB에 접근하는 상황을 재현한다.
        given(lockManager.acquire(eq("roster"), eq(3L), any())).willReturn(new RedisLock("roster", "test"));
    }

    /** 같은 회원이 같은 날 동시에 제출해도 한 명단만 저장하고 나머지 요청에는 재등록을 알린다. */
    @Test
    void submit은_동시_등록에서_한_명단만_저장한다() throws Exception {
        // given 두 요청이 모두 미등록 상태를 읽은 뒤 최신 일정을 요청할 때까지 기다린다.
        long memberId = 107;
        var original = lineups.prepare(8200);
        waitForBothSchedules();

        // when 두 스레드가 같은 명단을 각자의 트랜잭션에서 등록한다.
        runConcurrentWrites(() -> rosterService.submit(memberId, new RosterSubmitRequest(original)),
                () -> rosterService.submit(memberId, new RosterSubmitRequest(original)), RosterAlreadyExistsException.class);

        // then 등록 한 건의 초기 버전과 배치만 남는다.
        verify(schedules, times(2)).fetchFresh(DATE);
        var saved = rosterService.find(memberId, DATE);
        assertThat(saved.getVersion()).isZero();
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(original.stream().map(RosterPlayerRequest::getPlayerId).toList());
    }

    /** Redis 잠금이 만료돼 두 요청이 같은 버전을 읽더라도 한 번만 버전을 올리고 승자의 선수만 남긴다. */
    @Test
    void update는_동시에_같은_버전을_갱신할_때_한_요청만_반영한다() throws Exception {
        // given 두 기기가 같은 버전으로 검사를 통과한 뒤에만 일정을 돌려준다.
        long memberId = 108;
        var submitted = rosterService.submit(memberId, new RosterSubmitRequest(lineups.prepare(8300)));
        var first = lineups.prepare(8400);
        var second = lineups.prepare(8500);
        long version = submitted.getVersion();
        waitForBothSchedules();

        // when 서로 다른 선수 14명으로 교체한다.
        int winner = runConcurrentWrites(() -> rosterService.update(memberId, new RosterSubmitRequest(first, version)),
                () -> rosterService.update(memberId, new RosterSubmitRequest(second, version)), RosterVersionConflictException.class);

        // then 응답이 성공한 요청의 선수만 저장돼야 한다.
        verify(schedules, times(2)).fetchFresh(DATE);
        var expected = winner == 0 ? first : second;
        var saved = rosterService.find(memberId, DATE);
        assertThat(saved.getVersion()).isEqualTo(version + 1);
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(expected.stream().map(RosterPlayerRequest::getPlayerId).toList());
    }

    private void waitForBothSchedules() {
        // 수정 전에 명단을 등록하면서 조회한 일정은 경합에 참여한 두 요청에서 제외한다.
        clearInvocations(schedules);

        // 두 요청이 모두 명단과 버전을 읽은 뒤에야 MySQL에 쓰기를 시작할 수 있다.
        CyclicBarrier ready = new CyclicBarrier(2);
        given(schedules.fetchFresh(DATE)).willAnswer(invocation -> {
            ready.await(10, TimeUnit.SECONDS);

            return List.of();
        });
    }

    private int runConcurrentWrites(Callable<RosterResponse> first, Callable<RosterResponse> second,
            Class<? extends RuntimeException> expectedConflict) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            var writes = List.of(executor.submit(first), executor.submit(second));
            List<Integer> winners = new ArrayList<>();
            for (int index = 0; index < writes.size(); index++) {
                try {
                    assertThat(writes.get(index).get(20, TimeUnit.SECONDS)).isNotNull();
                    winners.add(index);
                } catch (ExecutionException failure) {
                    assertThat(failure.getCause()).isInstanceOf(expectedConflict);
                }
            }
            assertThat(winners).hasSize(1);

            return winners.get(0);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

}
