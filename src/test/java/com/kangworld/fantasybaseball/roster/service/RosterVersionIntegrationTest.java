package com.kangworld.fantasybaseball.roster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.roster.exception.RosterValidationException;
import com.kangworld.fantasybaseball.roster.exception.RosterVersionConflictException;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerRequest;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterSubmitRequest;
import com.kangworld.fantasybaseball.support.MySqlContainerIntegrationTest;
import com.kangworld.fantasybaseball.support.RedisContainerTestConfig;
import com.kangworld.rediscore.config.RedisPoolProperties;

@MySqlContainerIntegrationTest
@Import(RedisContainerTestConfig.class)
class RosterVersionIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 6, 8);

    @Autowired private RosterService rosterService;
    @Autowired private PlayerDao playerDao;
    @Autowired private PlayerProfilePointDao profileDao;
    @Autowired private StringRedisTemplate redis;
    @Autowired private RedisPoolProperties redisProperties;

    @MockitoBean private Clock clock;
    @MockitoBean private KboScheduleFetchService schedules;

    private RosterLineups lineups;

    @BeforeEach
    void setUp() {
        lineups = new RosterLineups(playerDao, profileDao, DATE);
        given(clock.instant()).willReturn(Instant.parse("2026-06-08T03:00:00Z"));
        given(clock.getZone()).willReturn(ZoneId.of("Asia/Seoul"));
        given(schedules.fetchFresh(DATE)).willReturn(List.of());
    }

    /** 같은 회원이 연달아 수정하려면 커밋과 버전 충돌에 따른 롤백 모두 잠금을 풀어야 한다. */
    @Test
    void update는_같은_버전으로_요청하면_먼저_저장한_명단만_유지한다() {
        // given 두 기기가 같은 버전을 열어 둔다. 일정을 읽을 때마다 같은 회원의 잠금이 있어야 한다.
        long memberId = 97;
        String key = redisProperties.getNamespace() + "::roster-" + memberId;
        given(schedules.fetchFresh(DATE)).willAnswer(invocation -> {
            assertThat(redis.hasKey(key)).isTrue();

            return List.of();
        });
        List<RosterPlayerRequest> original = lineups.prepare(1000);
        List<RosterPlayerRequest> changed = lineups.prepare(2000);
        rosterService.submit(memberId, new RosterSubmitRequest(original));
        assertThat(redis.hasKey(key)).isFalse();
        long version = rosterService.find(memberId, DATE).getVersion();

        // when 첫 기기가 저장한 뒤 다른 기기가 이전 버전으로 수정을 시도한다.
        var winning = rosterService.update(memberId, new RosterSubmitRequest(changed, version));
        assertThat(redis.hasKey(key)).isFalse();
        assertThatThrownBy(() -> rosterService.update(memberId, new RosterSubmitRequest(original, version)))
                .isInstanceOf(RosterVersionConflictException.class);

        // then 먼저 저장한 선수들이 남아 있고 최신 버전으로 다시 수정할 수 있다.
        assertThat(redis.hasKey(key)).isFalse();
        var saved = rosterService.find(memberId, DATE);
        assertThat(saved.getVersion()).isEqualTo(winning.getVersion());
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(changed.stream().map(RosterPlayerRequest::getPlayerId).toList());

        assertThat(rosterService.update(memberId, new RosterSubmitRequest(original, saved.getVersion())).getVersion())
                .isEqualTo(version + 2);
        assertThat(redis.hasKey(key)).isFalse();
        verify(schedules, times(3)).fetchFresh(DATE);
    }

    /** 버전을 보내지 않는 기기도 직전 수정까지 반영한 버전으로 명단을 교체할 수 있다. */
    @Test
    void update는_버전을_생략하면_저장된_버전을_한_번만_올리고_명단을_교체한다() {
        // given 최초 버전 0을 고정해서 쓰면 통과하지 못하도록 한 차례 수정한다.
        long memberId = 105;
        var original = lineups.prepare(7100);
        var replacements = lineups.prepare(7200);
        var submitted = rosterService.submit(memberId, new RosterSubmitRequest(original));
        var previous = rosterService.update(memberId, new RosterSubmitRequest(replacements, submitted.getVersion()));

        // when 버전을 생략한 채 원래 선수들로 되돌린다.
        var updated = rosterService.update(memberId, new RosterSubmitRequest(original));

        // then 직전 버전에서 한 단계만 올라가고 원래 명단이 남는다.
        var saved = rosterService.find(memberId, DATE);
        assertThat(updated.getVersion()).isEqualTo(previous.getVersion() + 1);
        assertThat(saved.getVersion()).isEqualTo(previous.getVersion() + 1);
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactlyElementsOf(original.stream().map(RosterPlayerRequest::getPlayerId).toList());
    }

    /** 등록 뒤 비활성화된 선수도 기존 명단에는 남지만, 교체한 뒤 다시 영입할 수 없다. */
    @Test
    void 비활성_선수는_조회와_교체가_가능하고_재등록은_거절한다() {
        // given 첫 번째 투수는 명단을 제출한 뒤 비활성화된다.
        long memberId = 103;
        List<RosterPlayerRequest> original = lineups.prepare(5100);
        List<RosterPlayerRequest> replacements = lineups.prepare(5200);
        rosterService.submit(memberId, new RosterSubmitRequest(original));
        playerDao.upsertAll(List.of(lineups.player(original.get(0), PlayerStatus.INACTIVE)));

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
    void 저장한_명단의_프로필이_누락되면_조회와_교체를_중단한다() {
        // given 날짜별 프로필을 교체하므로 다른 테스트와 경기일을 분리하고 첫 투수 한 명만 누락시킨다.
        long memberId = 104;
        LocalDate date = DATE.plusDays(1);
        given(clock.instant()).willReturn(date.atTime(12, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant());
        given(schedules.fetchFresh(date)).willReturn(List.of());
        var nextDay = new RosterLineups(playerDao, profileDao, date);
        var saved = rosterService.submit(memberId, new RosterSubmitRequest(nextDay.prepare(6100)));
        var replacements = new RosterSubmitRequest(nextDay.prepare(6200), saved.getVersion());
        int dateId = DateIds.from(date);
        List<PlayerProfile> remaining = profileDao.findByDateId(dateId).stream()
                .filter(profile -> profile.getPlayerId() != 6100L)
                .toList();
        profileDao.deleteByDateId(dateId);
        profileDao.insertAll(remaining);

        // when & then 일부 선수만 조회하거나 잠금 대상이 불분명한 명단을 교체하지 않는다.
        assertThatThrownBy(() -> rosterService.find(memberId, date))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("저장된 로스터의 선수 정보를 확인할 수 없습니다.");
        assertThatThrownBy(() -> rosterService.update(memberId, replacements))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("저장된 로스터의 선수 정보를 확인할 수 없습니다.");
    }

}
