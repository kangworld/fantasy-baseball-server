package com.kangworld.fantasybaseball.roster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.roster.dao.RosterPlayerDao;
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
class RosterLockIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 6, 8);

    @Autowired private RosterService rosterService;
    @Autowired private PlayerDao playerDao;
    @Autowired private PlayerProfilePointDao profileDao;
    @Autowired private StringRedisTemplate redis;
    @Autowired private RedisPoolProperties redisProperties;
    @Autowired private PlatformTransactionManager transactions;

    @MockitoBean private Clock clock;
    @MockitoBean private KboScheduleFetchService schedules;
    @MockitoSpyBean private RedisLockManager lockManager;
    @MockitoSpyBean private RosterPlayerDao rosterPlayers;

    private RosterLineups lineups;

    @BeforeEach
    void setUp() {
        lineups = new RosterLineups(playerDao, profileDao, DATE);
        given(clock.instant()).willReturn(Instant.parse("2026-06-08T03:00:00Z"));
        given(clock.getZone()).willReturn(ZoneId.of("Asia/Seoul"));
        given(schedules.fetchFresh(DATE)).willReturn(List.of());
    }

    /** 회원 잠금을 다른 요청이 보유하는 동안 등록과 수정은 모두 거절하되 선점한 잠금은 건드리지 않는다. */
    @Test
    void 다른_요청이_선점한_Redis_잠금은_그대로_남는다() {
        // given 다른 요청이 같은 회원의 로스터 키를 먼저 잠갔다.
        long memberId = 106;
        var request = new RosterSubmitRequest(lineups.prepare(8100));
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

    /** 잠금이 만료된 뒤 다른 요청이 같은 키를 얻으면 이전 요청이 끝나도 새 소유자의 토큰은 남아야 한다. */
    @Test
    void submit은_커밋할_때_다른_요청이_다시_얻은_잠금을_해제하지_않는다() {
        // given 첫 요청이 일정을 조회하는 동안 잠금을 만료시키고 두 번째 요청이 같은 키를 얻는다.
        long memberId = 114;
        String key = rosterLockKey(memberId);
        var request = new RosterSubmitRequest(lineups.prepare(9200));
        var previous = new AtomicReference<String>();
        var successor = new AtomicReference<RedisLock>();
        given(schedules.fetchFresh(DATE)).willAnswer(invocation -> {
            String previousToken = redis.opsForValue().get(key);
            assertThat(previousToken).isNotBlank();
            previous.set(previousToken);
            assertThat(redis.expire(key, Duration.ZERO)).isTrue();

            // 새 소유자가 직접 해제할 때까지 잠금이 유지되도록 충분한 시간을 둔다.
            RedisLock next = lockManager.acquire("roster", 30L, memberId);
            successor.set(next);
            assertThat(next).isNotNull();
            assertThat(next.getKey()).isEqualTo(key);
            assertThat(previousToken.equals(next.getToken())).isFalse();

            return List.of();
        });

        try {
            // when 첫 요청을 커밋하면 만료된 잠금의 해제 콜백이 실행된다.
            var submitted = rosterService.submit(memberId, request);

            // then 커밋을 마친 후에도 두 번째 요청의 토큰이 그대로 남는다.
            assertThat(rosterService.find(memberId, DATE).getRosterId()).isEqualTo(submitted.getRosterId());
            RedisLock next = successor.get();
            assertThat(next).isNotNull();
            verify(lockManager).release(argThat(lock -> key.equals(lock.getKey())
                    && previous.get().equals(lock.getToken())));
            assertThat(next.getToken().equals(redis.opsForValue().get(key))).isTrue();
        } finally {
            RedisLock next = successor.get();
            if (next != null)
                assertThat(lockManager.release(next)).isTrue();
        }
    }

    /** 다른 요청이 잠금을 얻는 시점에는 등록한 명단과 버전을 새 연결에서 읽을 수 있어야 한다. */
    @Test
    void submit은_명단을_커밋한_뒤_회원의_Redis_잠금을_해제한다() {
        // given 일정 조회 중에 회원 잠금과 남은 시간을 확인하고 해제 직전의 저장 상태를 기록한다.
        long memberId = 109;
        var original = lineups.prepare(8600);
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
        var request = new RosterSubmitRequest(lineups.prepare(8700));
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
        List<RosterPlayerRequest> original = lineups.prepare(3000);
        List<RosterPlayerRequest> changed = lineups.prepare(4000);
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

}
