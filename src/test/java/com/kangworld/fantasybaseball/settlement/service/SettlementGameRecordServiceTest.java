package com.kangworld.fantasybaseball.settlement.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.github.benmanes.caffeine.cache.Ticker;
import com.kangworld.fantasybaseball.external.kbo.config.KboApiProperties;
import com.kangworld.fantasybaseball.external.kbo.fetcher.KboGameRecordFetcher;
import com.kangworld.fantasybaseball.external.kbo.fetcher.KboScheduleFetcher;
import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboGameRecordFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;

@SpringJUnitConfig({SettlementGameRecordService.class, KboScheduleFetchService.class, KboGameRecordFetchService.class})
class SettlementGameRecordServiceTest {

    private static final LocalDate GAME_DATE = LocalDate.of(2026, 5, 18);

    @Autowired
    private SettlementGameRecordService service;

    @Autowired
    private KboScheduleFetchService scheduleFetchService;

    @Autowired
    private KboGameRecordFetchService gameRecordFetchService;

    @MockitoBean
    private KboScheduleFetcher schedules;

    @MockitoBean
    private KboGameRecordFetcher records;

    @TestBean
    private KboApiProperties properties;

    @TestBean
    private Ticker ticker;

    /** 화면에 진행 중 기록이 남아 있어도 정산에는 새로 받은 종료 일정과 기록을 쓴다. */
    @Test
    void fetch는_화면_캐시가_유효해도_최신_일정과_기록으로_정산한다() {
        // given 화면에서 일정을 볼 때는 진행 중이었고 정산 시점에는 경기가 끝났다.
        LocalDate date = LocalDate.of(2026, 5, 19);
        var finished = record(KboGameStatus.FINISHED, true);
        given(schedules.fetch(date, date)).willReturn(List.of(game(KboGameStatus.PLAYING)))
                .willReturn(List.of(game(KboGameStatus.FINISHED)));
        given(records.fetch("game-1")).willReturn(record(KboGameStatus.PLAYING, true), finished);
        assertThat(scheduleFetchService.fetch(date)).extracting(KboScheduleGame::getStatus)
                .containsExactly(KboGameStatus.PLAYING);
        assertThat(gameRecordFetchService.fetch("game-1").getStatus()).isEqualTo(KboGameStatus.PLAYING);

        // when 일정과 기록 캐시가 만료되기 전에 정산을 요청한다.
        var result = service.fetch(date);

        // then 두 API를 각각 다시 호출하고 종료된 경기의 기록만 반환한다.
        assertThat(result).containsExactly(finished);
        verify(schedules, times(2)).fetch(date, date);
        verify(records, times(2)).fetch("game-1");
    }

    /** 경기가 없거나 모두 취소되면 기록 API를 부를 필요가 없다. */
    @Test
    void fetch는_경기가_없는_날과_전부_취소된_날에_빈_결과를_반환한다() {
        given(schedules.fetch(GAME_DATE, GAME_DATE))
                .willReturn(List.of()).willReturn(List.of(game(KboGameStatus.CANCELED)));

        assertThat(service.fetch(GAME_DATE)).isEmpty();
        assertThat(service.fetch(GAME_DATE)).isEmpty();
        verifyNoInteractions(records);
    }

    /** 취소 경기와 종료 경기가 섞여 있으면 종료된 경기만 정산한다. */
    @Test
    void fetch는_취소된_경기의_기록만_건너뛴다() {
        // given 취소된 경기 바로 뒤에 정산할 경기가 있다.
        var canceled = KboScheduleGame.builder().gameId("canceled").status(KboGameStatus.CANCELED).build();
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(canceled, game(KboGameStatus.FINISHED)));
        var finished = record(KboGameStatus.FINISHED, true);
        given(records.fetch("game-1")).willReturn(finished);

        // when & then 취소 경기는 기록 요청도 생략한다.
        assertThat(service.fetch(GAME_DATE)).containsExactly(finished);
        verify(records, never()).fetch("canceled");
    }

    /** 취소 일정이 같은 ID의 확정 경기 앞뒤에 있어도 확정 경기만 한 번 정산한다. */
    @Test
    void fetch는_취소_일정을_경기_ID_중복_검사에서_제외한다() {
        // given 취소된 두 일정과 종료된 한 일정에 같은 ID가 들어왔다.
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(
                game(KboGameStatus.CANCELED), game(KboGameStatus.FINISHED), game(KboGameStatus.CANCELED)));
        var finished = record(KboGameStatus.FINISHED, true);
        given(records.fetch("game-1")).willReturn(finished);

        // when 종료 일정의 기록을 조회한다.
        var result = service.fetch(GAME_DATE);

        // then 취소된 일정 때문에 정산을 중단하거나 기록을 다시 조회하지 않는다.
        assertThat(result).containsExactly(finished);
        verify(records).fetch("game-1");
    }

    /** 같은 두 팀이 하루에 두 번 만나도 경기 ID가 다르면 각각의 기록을 일정 순서대로 정산한다. */
    @Test
    void fetch는_더블헤더의_두_경기를_일정_순서대로_반환한다() {
        // given 두 경기의 원정팀과 홈팀은 같고 경기 ID만 다르다.
        var first = KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.FINISHED)
                .awayTeamCode("KT").homeTeamCode("LT").build();
        var second = KboScheduleGame.builder().gameId("game-1").status(KboGameStatus.FINISHED)
                .awayTeamCode("KT").homeTeamCode("LT").build();
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(first, second));
        given(records.fetch("game-2")).willReturn(record("game-2", KboGameStatus.FINISHED, true));
        given(records.fetch("game-1")).willReturn(record(KboGameStatus.FINISHED, true));

        // when 두 경기의 기록을 모은다.
        var result = service.fetch(GAME_DATE);

        // then ID로 다시 정렬하거나 한 경기로 합치지 않는다.
        assertThat(result).extracting(KboGameRecord::getGameId).containsExactly("game-2", "game-1");
        verify(records).fetch("game-2");
        verify(records).fetch("game-1");
    }

    /** 중간에 다른 경기가 끼어도 같은 경기 ID가 다시 나오면 점수 중복을 막기 위해 정산을 중단한다. */
    @Test
    void fetch는_중복된_경기와_이후_경기의_기록을_요청하지_않는다() {
        // given 첫 경기의 ID가 세 번째 일정에 다른 상태로 다시 나타났다.
        var second = KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.FINISHED).build();
        var last = KboScheduleGame.builder().gameId("game-3").status(KboGameStatus.FINISHED).build();
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(
                game(KboGameStatus.FINISHED), second, game(KboGameStatus.SUSPENDED), last));
        given(records.fetch("game-1")).willReturn(record(KboGameStatus.FINISHED, true));
        given(records.fetch("game-2")).willReturn(record("game-2", KboGameStatus.FINISHED, true));

        // when 세 번째 일정에서 중복된 ID를 알린다.
        assertThatThrownBy(() -> service.fetch(GAME_DATE)).isInstanceOf(IllegalStateException.class)
                .hasMessage("정산 대상 경기 ID가 중복되었습니다. gameId=game-1");

        // then 앞 두 경기만 한 번씩 조회한다.
        verify(records).fetch("game-1");
        verify(records).fetch("game-2");
        verifyNoMoreInteractions(records);
    }

    /** 첫 경기의 기록이 불완전하면 뒤의 중복 오류가 앞 경기의 실패 원인을 가리지 않아야 한다. */
    @Test
    void fetch는_중복된_일정보다_앞선_기록_누락을_먼저_알린다() {
        // given 일정에는 같은 ID가 두 번 나오고 첫 조회부터 양 팀 자료가 갖춰지지 않았다.
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(
                game(KboGameStatus.FINISHED), game(KboGameStatus.FINISHED)));
        given(records.fetch("game-1")).willReturn(record(KboGameStatus.FINISHED, false));

        // when & then 첫 경기의 미확정 오류로 중단하고 다음 일정은 처리하지 않는다.
        assertThatThrownBy(() -> service.fetch(GAME_DATE)).isInstanceOf(IllegalStateException.class)
                .hasMessage("정산 대상 경기의 기록이 아직 준비되지 않았습니다. gameId=game-1");
        verify(records).fetch("game-1");
    }

    /** 정산할 수 없는 상태의 경기는 기록을 요청하기 전에 차단해야 한다. */
    @ParameterizedTest
    @EnumSource(value = KboGameStatus.class, names = {"READY", "PLAYING", "UNKNOWN"})
    void fetch는_정산이_가능한_상태가_될_때까지_실패한다(KboGameStatus status) {
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(game(status)));

        assertThatThrownBy(() -> service.fetch(GAME_DATE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("상태가 확정되지 않았습니다");
        verifyNoInteractions(records);
    }

    /** 앞 경기의 기록이 확정돼도 다음 경기가 진행 중이면 하루치 결과를 일부만 반환하지 않는다. */
    @Test
    void fetch는_종료_경기_뒤에_진행_중인_경기가_있으면_전체_정산을_중단한다() {
        // given 첫 경기는 종료됐지만 두 번째 경기는 진행 중이다.
        var playing = KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.PLAYING).build();
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(game(KboGameStatus.FINISHED), playing));
        given(records.fetch("game-1")).willReturn(record(KboGameStatus.FINISHED, true));

        // when & then 첫 경기의 결과만으로 정산하지 않고 두 번째 경기의 ID를 알린다.
        assertThatThrownBy(() -> service.fetch(GAME_DATE)).isInstanceOf(IllegalStateException.class)
                .hasMessage("정산 대상 경기의 상태가 확정되지 않았습니다. gameId=game-2");
        verify(records, never()).fetch("game-2");
    }

    /** 일정에서 종료된 경기라도 박스스코어가 불완전하면 정산할 수 없다. */
    @Test
    void 종료_일정이라도_기록이_불완전하면_실패한다() {
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(game(KboGameStatus.FINISHED)));
        given(records.fetch("game-1")).willReturn(record(KboGameStatus.FINISHED, false));

        assertThatThrownBy(() -> service.fetch(GAME_DATE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("기록이 아직 준비되지 않았습니다");
    }

    /** 양 팀의 자료가 있어도 타자나 투수 중 한쪽의 출전 기록이 없으면 정산할 수 없다. */
    @ParameterizedTest
    @CsvSource({"true, false", "false, true"})
    void fetch는_타자나_투수_목록이_비면_정산을_중단한다(boolean emptyBatters, boolean emptyPitchers) {
        // given 타자와 투수 중 한쪽만 비어 있고 경기 상태와 양 팀 자료는 모두 정상이다.
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(game(KboGameStatus.FINISHED)));
        KboGameRecord complete = record(KboGameStatus.FINISHED, true);
        given(records.fetch("game-1")).willReturn(KboGameRecord.builder()
                .gameId("game-1").status(KboGameStatus.FINISHED).completeBoxScore(true)
                .batterRecords(emptyBatters ? List.of() : complete.getBatterRecords())
                .pitcherRecords(emptyPitchers ? List.of() : complete.getPitcherRecords()).build());

        // when & then 어느 한쪽이라도 누락되면 점수 계산에 넘기지 않는다.
        assertThatThrownBy(() -> service.fetch(GAME_DATE)).isInstanceOf(IllegalStateException.class)
                .hasMessage("정산 대상 경기의 기록이 아직 준비되지 않았습니다. gameId=game-1");
    }

    /** 종료 기록은 두 일정에서 모두 정산하고 서스펜디드 기록은 같은 상태의 일정에서만 정산한다. */
    @ParameterizedTest
    @CsvSource({"FINISHED, FINISHED", "SUSPENDED, FINISHED", "SUSPENDED, SUSPENDED"})
    void 정산_대상_경기의_완전한_기록을_반환한다(KboGameStatus scheduleStatus, KboGameStatus recordStatus) {
        KboGameRecord record = record(recordStatus, true);
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(game(scheduleStatus)));
        given(records.fetch("game-1")).willReturn(record);

        assertThat(service.fetch(GAME_DATE)).containsExactly(record);
    }

    /** 일정이 먼저 확정돼도 기록이 정산 조건에 맞지 않으면 이날 정산을 중단한다. */
    @ParameterizedTest
    @CsvSource({
            "FINISHED, READY", "FINISHED, PLAYING", "FINISHED, SUSPENDED", "FINISHED, CANCELED", "FINISHED, UNKNOWN",
            "SUSPENDED, READY", "SUSPENDED, PLAYING", "SUSPENDED, CANCELED", "SUSPENDED, UNKNOWN"
    })
    void fetch는_정산할_수_없는_기록을_거절한다(KboGameStatus scheduleStatus, KboGameStatus recordStatus) {
        given(schedules.fetch(GAME_DATE, GAME_DATE)).willReturn(List.of(game(scheduleStatus)));
        given(records.fetch("game-1")).willReturn(record(recordStatus, true));

        assertThatThrownBy(() -> service.fetch(GAME_DATE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("기록이 아직 준비되지 않았습니다");
    }

    static KboApiProperties properties() {
        return new KboApiProperties(null, null, Duration.ofMinutes(10), Duration.ofSeconds(30), null, null);
    }

    static Ticker ticker() {
        return Ticker.disabledTicker();
    }

    private KboScheduleGame game(KboGameStatus status) {
        return KboScheduleGame.builder().gameId("game-1").status(status).build();
    }

    private KboGameRecord record(KboGameStatus status, boolean completeBoxScore) {
        return record("game-1", status, completeBoxScore);
    }

    private KboGameRecord record(String gameId, KboGameStatus status, boolean completeBoxScore) {
        return KboGameRecord.builder()
                .gameId(gameId)
                .status(status)
                .completeBoxScore(completeBoxScore)
                .batterRecords(List.of(KboBatterRecord.builder().playerCode("100").build()))
                .pitcherRecords(List.of(KboPitcherRecord.builder().playerCode("200").build()))
                .build();
    }
}
