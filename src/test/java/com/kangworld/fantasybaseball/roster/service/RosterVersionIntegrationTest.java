package com.kangworld.fantasybaseball.roster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboGameRecordFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.game.service.dto.PlayerRecordResponse;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.roster.dao.RosterDao;
import com.kangworld.fantasybaseball.roster.dao.RosterPlayerDao;
import com.kangworld.fantasybaseball.roster.exception.RosterAlreadyExistsException;
import com.kangworld.fantasybaseball.roster.exception.RosterValidationException;
import com.kangworld.fantasybaseball.roster.exception.RosterVersionConflictException;
import com.kangworld.fantasybaseball.roster.exception.RosterWriteConflictException;
import com.kangworld.fantasybaseball.roster.model.RosterPlayer;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerRequest;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterSubmitRequest;
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;
import com.kangworld.fantasybaseball.support.RedisContainerTestConfig;
import com.kangworld.rediscore.config.RedisPoolProperties;
import com.kangworld.rediscore.lock.RedisLock;
import com.kangworld.rediscore.lock.RedisLockManager;

@MySqlContainerIntegrationTest
@Import(RedisContainerTestConfig.class)
class RosterVersionIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 6, 8);
    private static final LocalDateTime NOW = DATE.atTime(12, 0);
    private static final long MEMBER_ID = 97;

    @Autowired private RosterService rosterService;
    @Autowired private PlayerDao playerDao;
    @Autowired private PlayerProfilePointDao profileDao;
    @Autowired private StringRedisTemplate redis;
    @Autowired private RedisPoolProperties redisProperties;
    @Autowired private PlatformTransactionManager transactions;

    @MockitoBean private Clock clock;
    @MockitoBean private KboScheduleFetchService schedules;
    @MockitoBean private KboGameRecordFetchService gameRecords;
    @MockitoSpyBean private RedisLockManager lockManager;
    @MockitoSpyBean private RosterDao rosters;
    @MockitoSpyBean private RosterPlayerDao rosterPlayers;

    @BeforeEach
    void setUp() {
        given(clock.instant()).willReturn(Instant.parse("2026-06-08T03:00:00Z"));
        given(clock.getZone()).willReturn(ZoneId.of("Asia/Seoul"));
        given(schedules.fetchFresh(DATE)).willReturn(List.of());
    }

    /** 회원 잠금을 다른 요청이 보유하는 동안 등록과 수정은 모두 거절하되 선점한 잠금은 건드리지 않는다. */
    @Test
    void 다른_요청이_선점한_Redis_잠금은_그대로_남는다() {
        // given 다른 요청이 같은 회원의 로스터 키를 먼저 잠갔다.
        long memberId = 106;
        var request = new RosterSubmitRequest(lineup(8100));
        RedisLock held = lockManager.acquire("roster", 3L, memberId);
        assertThat(held).isNotNull();
        try {
            // when 최초 등록과 수정 모두 같은 키를 사용한다.
            assertThatThrownBy(() -> rosterService.submit(memberId, request))
                    .isInstanceOf(RosterWriteConflictException.class);
            assertThatThrownBy(() -> rosterService.update(memberId, request))
                    .isInstanceOf(RosterWriteConflictException.class);

            // then 선점한 요청만 잠금을 해제할 수 있고 저장된 명단은 없다.
            verifyNoInteractions(schedules);
            assertThat(held.getKey()).isEqualTo(rosterLockKey(memberId));
            assertThat(redis.hasKey(held.getKey())).isTrue();
            assertThat(rosterService.find(memberId, DATE)).isNull();
        } finally {
            assertThat(lockManager.release(held)).isTrue();
        }
    }

    /** 같은 회원이 같은 날 동시에 제출해도 한 명단만 저장하고 나머지 요청에는 재등록을 알린다. */
    @Test
    void submit은_동시_등록에서_한_명단만_저장한다() throws Exception {
        // given 두 요청이 모두 미등록 상태를 읽은 뒤 실제 삽입 직전까지 기다린다.
        long memberId = 107;
        var original = lineup(8200);
        bypassRedisLock(memberId);
        CyclicBarrier ready = new CyclicBarrier(2);
        doAnswer(invocation -> {
            ready.await(10, TimeUnit.SECONDS);
            return invocation.callRealMethod();
        }).when(rosters).insert(any());

        // when 두 스레드가 같은 명단을 각자의 트랜잭션에서 등록한다.
        runConcurrentWrites(() -> rosterService.submit(memberId, new RosterSubmitRequest(original)),
                () -> rosterService.submit(memberId, new RosterSubmitRequest(original)), RosterAlreadyExistsException.class);

        // then 등록 한 건의 초기 버전과 배치만 남는다.
        var saved = rosterService.find(memberId, DATE);
        assertThat(saved.getVersion()).isZero();
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(original.stream().map(RosterPlayerRequest::getPlayerId).toList());
    }

    /** Redis 잠금이 만료돼 두 요청이 같은 버전을 읽더라도 한 번만 버전을 올리고 승자의 선수만 남긴다. */
    @Test
    void update는_동시에_같은_버전을_갱신할_때_한_요청만_반영한다() throws Exception {
        // given 두 기기 모두 버전 검사를 통과하고 MySQL 조건부 갱신 직전까지 도달한다.
        long memberId = 108;
        var submitted = rosterService.submit(memberId, new RosterSubmitRequest(lineup(8300)));
        var first = lineup(8400);
        var second = lineup(8500);
        long version = submitted.getVersion();
        bypassRedisLock(memberId);
        CyclicBarrier ready = new CyclicBarrier(2);
        doAnswer(invocation -> {
            ready.await(10, TimeUnit.SECONDS);
            return invocation.callRealMethod();
        }).when(rosters).advanceVersion(eq(submitted.getRosterId()), eq(version), any());

        // when 서로 다른 선수 14명으로 교체한다.
        int winner = runConcurrentWrites(() -> rosterService.update(memberId, new RosterSubmitRequest(first, version)),
                () -> rosterService.update(memberId, new RosterSubmitRequest(second, version)), RosterVersionConflictException.class);

        // then 응답이 성공한 요청의 선수만 저장돼야 한다.
        var expected = winner == 0 ? first : second;
        var saved = rosterService.find(memberId, DATE);
        assertThat(saved.getVersion()).isEqualTo(version + 1);
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(expected.stream().map(RosterPlayerRequest::getPlayerId).toList());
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

    private void bypassRedisLock(long memberId) {
        // DB 경합을 재현하거나 한 테스트 트랜잭션에서 여러 요청을 보낼 때만 잠금을 대체한다.
        RedisLock lock = new RedisLock("test-roster-" + memberId, "test");
        doReturn(lock).when(lockManager).acquire("roster", 3L, memberId);
        doReturn(true).when(lockManager).release(lock);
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
        var request = new RosterSubmitRequest(lineup(8900));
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
        bypassRedisLock(memberId);
        LocalDateTime createdAt = DATE.atTime(3, 0);
        ZoneId seoul = ZoneId.of("Asia/Seoul");
        given(clock.instant()).willReturn(createdAt.atZone(seoul).toInstant());
        var submitted = rosterService.submit(memberId, new RosterSubmitRequest(lineup(9000)));
        var request = new RosterSubmitRequest(lineup(9100), submitted.getVersion());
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
        bypassRedisLock(memberId);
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

    /** 다른 요청이 잠금을 얻는 시점에는 등록한 명단과 버전을 새 연결에서 읽을 수 있어야 한다. */
    @Test
    void submit은_명단을_커밋한_뒤_회원의_Redis_잠금을_해제한다() {
        // given 일정 조회 중에 회원 잠금과 남은 시간을 확인하고 해제 직전의 저장 상태를 기록한다.
        long memberId = 109;
        var original = lineup(8600);
        var atRelease = observeRelease(memberId, TransactionSynchronization.STATUS_COMMITTED);

        // when 최초 등록을 커밋한다.
        rosterService.submit(memberId, new RosterSubmitRequest(original));

        // then 잠금을 풀기 전에 다른 연결에서도 초기 버전과 선수 14명이 보인다.
        verify(lockManager).acquire("roster", 3L, memberId);
        assertThat(redis.hasKey(rosterLockKey(memberId))).isFalse();
        assertThat(atRelease).hasSize(1);
        assertThat(atRelease.get(0).getVersion()).isZero();
        assertThat(atRelease.get(0).getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(original.stream().map(RosterPlayerRequest::getPlayerId).toList());
    }

    /** 선수 배치에서 생긴 중복 오류를 회원의 당일 명단 재등록으로 잘못 알리지 않는다. */
    @Test
    void submit은_선수_배치_중복으로_실패하면_명단까지_되돌린다() {
        // given 명단과 첫 투수까지 저장한 뒤 같은 투수를 다시 넣는다.
        long memberId = 110;
        var request = new RosterSubmitRequest(lineup(8700));
        duplicateFirstPitcherOnInsert(8700L);

        // when 선수 배치의 제약 위반은 로스터 재등록 예외로 바꾸지 않는다.
        assertThatThrownBy(() -> rosterService.submit(memberId, request))
                .isInstanceOf(DuplicateKeyException.class);

        // then 명단이 남아 이후 등록을 막지 않아야 한다.
        assertThat(rosterService.find(memberId, DATE)).isNull();
    }

    /** 새 선수 한 명을 저장한 뒤 실패해도 이전 버전과 전체 명단을 복구한 다음 잠금을 풀어야 한다. */
    @Test
    void update는_교체_실패_시_버전과_선수를_복구한다() {
        // given 서비스 트랜잭션의 롤백을 확인하려고 최초 등록은 미리 커밋한다.
        long memberId = 98;
        List<RosterPlayerRequest> original = lineup(3000);
        List<RosterPlayerRequest> changed = lineup(4000);
        long version = rosterService.submit(memberId, new RosterSubmitRequest(original)).getVersion();
        var atRelease = observeRelease(memberId, TransactionSynchronization.STATUS_ROLLED_BACK);
        duplicateFirstPitcherOnInsert(4000L);

        // when 선수 배치 중복은 회원의 로스터 재등록 오류와 구분한다.
        assertThatThrownBy(() -> rosterService.update(memberId, new RosterSubmitRequest(changed, version)))
                .isInstanceOf(DuplicateKeyException.class);

        // then 롤백 직후 잠금을 풀 때는 원래 버전과 선수 14명이 모두 보여야 한다.
        verify(lockManager, times(2)).acquire("roster", 3L, memberId);
        assertThat(redis.hasKey(rosterLockKey(memberId))).isFalse();
        assertThat(atRelease).hasSize(1);
        assertThat(atRelease.get(0).getVersion()).isEqualTo(version);
        assertThat(atRelease.get(0).getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(original.stream().map(RosterPlayerRequest::getPlayerId).toList());
    }

    private void duplicateFirstPitcherOnInsert(long expectedPlayerId) {
        doAnswer(invocation -> {
            List<RosterPlayer> players = invocation.getArgument(0);

            // 첫 투수를 실제로 저장한 뒤 전체 명단을 다시 넣어 MySQL의 중복 제약에 걸리게 한다.
            rosterPlayers.insertAll(List.of(players.get(0)));
            assertThat(rosterPlayers.findByRosterId(players.get(0).getRosterId()))
                    .extracting(RosterPlayer::getPlayerId).containsExactly(expectedPlayerId);

            return invocation.callRealMethod();
        }).when(rosterPlayers).insertAll(argThat(players -> players.size() == 14));
    }

    private String rosterLockKey(long memberId) {
        return redisProperties.getNamespace() + "::roster-" + memberId;
    }

    private List<RosterResponse> observeRelease(long memberId, int expectedStatus) {
        String key = rosterLockKey(memberId);
        List<Integer> completions = new ArrayList<>();
        given(schedules.fetchFresh(DATE)).willAnswer(invocation -> {
            assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isBetween(1L, 3000L);
            // 서비스가 등록한 해제 콜백보다 먼저 실제 트랜잭션의 완료 상태를 기록한다.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public int getOrder() {
                    return Ordered.HIGHEST_PRECEDENCE;
                }

                @Override
                public void afterCompletion(int status) {
                    completions.add(status);
                }
            });

            return List.of();
        });

        TransactionTemplate reader = new TransactionTemplate(transactions);
        reader.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        List<RosterResponse> snapshots = new ArrayList<>();
        doAnswer(invocation -> {
            // 콜백에서 던진 예외는 Spring이 기록만 하므로 완료와 토큰 검증에 성공한 경우만 결과를 남긴다.
            var saved = reader.execute(status -> rosterService.find(memberId, DATE));
            boolean released = (boolean) invocation.callRealMethod();
            if (released && completions.equals(List.of(expectedStatus)))
                snapshots.add(saved);

            return released;
        }).when(lockManager).release(argThat(lock -> key.equals(lock.getKey())));

        return snapshots;
    }

    /** 조회 중 오전 3시가 지나도 명단과 기록의 날짜가 같아야 한다. 외부 응답을 기다리는 동안 DB 트랜잭션은 열어 두지 않는다. */
    @Test
    void findMyPlayerRecords는_오전_3시_직전에_선택한_명단의_날짜로_기록을_조회한다() {
        // given 전날 명단에는 8800번 투수와 8805번 타자가 있고 새날 명단은 아직 없다.
        long memberId = 111;
        rosterService.submit(memberId, new RosterSubmitRequest(lineup(8800)));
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

    /** 등록 뒤 비활성화된 선수도 기존 명단에는 남지만, 교체한 뒤 다시 영입할 수 없다. */
    @Test
    @Transactional
    void 비활성_선수는_조회와_교체가_가능하고_재등록은_거절한다() {
        // given 첫 번째 투수는 명단을 제출한 뒤 비활성화된다.
        long memberId = 103;
        bypassRedisLock(memberId);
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
        bypassRedisLock(memberId);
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
