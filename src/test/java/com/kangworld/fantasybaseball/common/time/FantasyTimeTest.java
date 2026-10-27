package com.kangworld.fantasybaseball.common.time;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FantasyTimeTest {

    private static final ZoneId SEOUL_ZONE_ID = ZoneId.of("Asia/Seoul");

    /** 요청 처리 중 날짜가 바뀌어도 경기일은 요청 당시 시각으로 정한다. */
    @ParameterizedTest
    @CsvSource({
            "2026-05-09T02:59:59.999999999, 2026-05-08",
            "2026-05-09T03:00:00, 2026-05-09"
    })
    void dateAt은_요청_시각이_오전_3시_이상이면_당일을_반환한다(LocalDateTime requestedAt, LocalDate expected) {
        // given 현재 시계는 두 요청보다 하루 이상 앞서 있다.
        FantasyTime fantasyTime = new FantasyTime(fixedClock("2026-05-10T03:00:00Z"));

        // when 요청 시각을 기준으로 경기일을 구한다.
        LocalDate date = fantasyTime.dateAt(requestedAt);

        // then 현재 날짜와 관계없이 오전 3시 정각부터 경기일이 바뀐다.
        assertThat(date).isEqualTo(expected);
    }

    /** 오전 3시 직전까지는 전날 경기 기록과 명단을 보여 준다. */
    @Test
    void now는_03시_전이면_전날을_반환한다() {
        FantasyTime fantasyTime = new FantasyTime(fixedClock("2026-05-08T17:59:59.999999999Z"));

        LocalDate currentDate = fantasyTime.now();

        assertThat(currentDate).isEqualTo(LocalDate.of(2026, 5, 8));
    }

    /** 실제 날짜를 쓰는 곳에는 오전 3시 이전에도 달력상 오늘을 전달한다. */
    @Test
    void rawNow는_03시_전이어도_실제_현재_날짜를_반환한다() {
        FantasyTime fantasyTime = new FantasyTime(fixedClock("2026-05-08T17:59:00Z"));

        LocalDate currentDate = fantasyTime.rawNow();

        assertThat(currentDate).isEqualTo(LocalDate.of(2026, 5, 9));
    }

    /** 오전 3시 정각에 전날 명단을 조회하지 않도록 당일로 전환한다. */
    @Test
    void now는_03시부터_당일을_반환한다() {
        FantasyTime fantasyTime = new FantasyTime(fixedClock("2026-05-08T18:00:00Z"));

        LocalDate currentDate = fantasyTime.now();

        assertThat(currentDate).isEqualTo(LocalDate.of(2026, 5, 9));
    }

    /** 기록을 저장할 때는 오전 3시 전이라도 실제 서울 시각을 사용한다. */
    @Test
    void getDateTime은_주입된_clock의_현재_시각을_반환한다() {
        FantasyTime fantasyTime = new FantasyTime(fixedClock("2026-05-08T17:00:00Z"));

        LocalDateTime dateTime = fantasyTime.getDateTime();

        assertThat(dateTime).isEqualTo(LocalDateTime.of(2026, 5, 9, 2, 0));
    }

    /** 절대 시각을 읽을 때는 경기일에 맞춰 하루를 빼지 않는다. */
    @Test
    void getInstant는_주입된_clock의_instant를_반환한다() {
        FantasyTime fantasyTime = new FantasyTime(fixedClock("2026-05-08T17:00:00Z"));

        Instant instant = fantasyTime.getInstant();

        assertThat(instant).isEqualTo(Instant.parse("2026-05-08T17:00:00Z"));
    }

    private Clock fixedClock(String instant) {
        return Clock.fixed(Instant.parse(instant), SEOUL_ZONE_ID);
    }

}
