package com.kangworld.fantasybaseball.common.time;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class FantasyTime {

    private static final LocalTime DAY_CUTOFF_TIME = LocalTime.of(3, 0);

    private final Clock clock;

    public LocalDate now() {
        return dateAt(getDateTime());
    }

    public LocalDate dateAt(LocalDateTime dateTime) {
        // 오전 3시 전에는 화면과 명단 제출 모두 전날을 기준으로 삼는다.
        if (dateTime.toLocalTime().isBefore(DAY_CUTOFF_TIME))
            return dateTime.toLocalDate().minusDays(1);

        return dateTime.toLocalDate();
    }

    public LocalDate rawNow() {
        return getDateTime().toLocalDate();
    }

    public LocalDateTime getDateTime() {
        return LocalDateTime.now(clock);
    }

    public Instant getInstant() {
        return clock.instant();
    }

}
