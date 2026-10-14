package com.kangworld.fantasybaseball.external.kbo.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.github.benmanes.caffeine.cache.Ticker;
import com.kangworld.fantasybaseball.external.kbo.config.KboApiProperties;
import com.kangworld.fantasybaseball.external.kbo.fetcher.KboScheduleFetcher;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;

@SpringJUnitConfig(KboScheduleFetchService.class)
class KboScheduleFetchServiceTest {

    @Autowired
    private KboScheduleFetchService service;

    @MockitoBean
    private KboScheduleFetcher fetcher;

    @TestBean
    private KboApiProperties properties;

    @TestBean
    private Ticker ticker;

    /** 캐시가 유효하면 같은 날의 일정을 다시 표시할 때 외부 요청을 생략한다. */
    @Test
    void 같은_날짜를_반복_조회하면_캐시를_재사용한다() {
        // given 화면에서 아직 시작하지 않은 경기를 조회한다.
        LocalDate date = LocalDate.of(2026, 4, 28);
        var game = buildGame(date, KboGameStatus.READY);
        given(fetcher.fetch(date, date)).willReturn(List.of(game));

        // when 캐시가 만료되기 전에 다시 조회한다.
        service.fetch(date);
        var cached = service.fetch(date);

        // then 첫 요청의 일정을 그대로 쓴다.
        assertThat(cached).containsExactly(game);
        verify(fetcher).fetch(date, date);
    }

    /** 화면에 경기 전 일정이 남아 있어도 로스터를 저장할 때마다 최신 경기 상태를 확인한다. */
    @Test
    void fetchFresh는_화면_캐시가_있어도_매번_새_일정을_조회한다() {
        // given 화면에서 일정을 본 뒤 경기 상태가 진행 중에서 종료로 바뀐다.
        LocalDate date = LocalDate.of(2026, 4, 29);
        given(fetcher.fetch(date, date))
                .willReturn(List.of(buildGame(date, KboGameStatus.READY)))
                .willReturn(List.of(buildGame(date, KboGameStatus.PLAYING)))
                .willReturn(List.of(buildGame(date, KboGameStatus.FINISHED)));
        assertThat(service.fetch(date)).extracting(KboScheduleGame::getStatus).containsExactly(KboGameStatus.READY);

        // when 같은 날짜의 명단을 제출하고 수정한다.
        var first = service.fetchFresh(date);
        var second = service.fetchFresh(date);

        // then 두 요청 모두 캐시 만료를 기다리지 않고 외부에서 읽은 상태를 반환한다.
        assertThat(first).extracting(KboScheduleGame::getStatus).containsExactly(KboGameStatus.PLAYING);
        assertThat(second).extracting(KboScheduleGame::getStatus).containsExactly(KboGameStatus.FINISHED);
        verify(fetcher, times(3)).fetch(date, date);
    }

    static KboApiProperties properties() {
        return new KboApiProperties(
                null,
                null,
                Duration.ofMinutes(10),
                Duration.ofSeconds(30),
                Duration.ofSeconds(15),
                null
        );
    }

    static Ticker ticker() {
        return Ticker.disabledTicker();
    }

    private KboScheduleGame buildGame(LocalDate date, KboGameStatus status) {
        return KboScheduleGame.builder()
                .gameId("game-1")
                .startAt(date.atTime(14, 0))
                .status(status)
                .build();
    }

}
