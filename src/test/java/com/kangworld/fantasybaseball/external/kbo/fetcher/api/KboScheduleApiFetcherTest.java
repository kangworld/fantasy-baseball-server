package com.kangworld.fantasybaseball.external.kbo.fetcher.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatusMapper;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;

class KboScheduleApiFetcherTest {

    /** 빈 일정 목록은 휴식일로 본다. 응답에 일정 목록이 아예 없으면 정상 휴식일로 처리할 수 없다. */
    @Test
    void fetch는_빈_일정과_누락된_일정을_구분한다() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://example.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KboScheduleApiFetcher fetcher = new KboScheduleApiFetcher(builder.build(), new KboGameStatusMapper());
        LocalDate date = LocalDate.of(2026, 5, 18);
        server.expect(request -> assertThat(request.getURI().getPath()).isEqualTo("/schedule/games"))
                .andRespond(withSuccess("{\"result\":{\"games\":[]}}", MediaType.APPLICATION_JSON));
        server.expect(request -> assertThat(request.getURI().getPath()).isEqualTo("/schedule/games"))
                .andRespond(withSuccess("{\"result\":{}}", MediaType.APPLICATION_JSON));

        assertThat(fetcher.fetch(date, date)).isEmpty();
        assertThatThrownBy(() -> fetcher.fetch(date, date)).isInstanceOf(IllegalStateException.class);
        server.verify();
    }

    private static List<Arguments> invalidGames() {
        String missingTime = """
                {"categoryId":"kbo","gameId":"game-2","homeTeamCode":"LG","awayTeamCode":"KT"}
                """;
        String invalidTime = """
                {"categoryId":"kbo","gameId":"game-2","homeTeamCode":"LG","awayTeamCode":"KT","gameDateTime":"invalid"}
                """;

        return List.of(
                Arguments.of("null", IllegalStateException.class),
                Arguments.of(missingTime, IllegalStateException.class),
                Arguments.of(invalidTime, DateTimeParseException.class));
    }

    /** 일부 경기만 읽으면 잠가야 할 팀이 빠질 수 있어 일정 전체를 거절한다. */
    @ParameterizedTest
    @MethodSource("invalidGames")
    void fetch는_경기_항목이_비었거나_시작_시각을_읽지_못하면_실패한다(
            String invalidGame, Class<? extends RuntimeException> error) {
        // given 정상 경기 뒤에 잘못된 항목이 하나 더 있다.
        RestClient.Builder builder = RestClient.builder().baseUrl("https://example.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KboScheduleApiFetcher fetcher = new KboScheduleApiFetcher(builder.build(), new KboGameStatusMapper());
        LocalDate date = LocalDate.of(2026, 5, 18);
        String response = """
                {"result":{"games":[
                    {"categoryId":"kbo","gameId":"game-1","homeTeamCode":"HH","awayTeamCode":"SS",
                     "gameDateTime":"2026-05-18T18:30:00"},
                    %s
                ]}}
                """.formatted(invalidGame);
        server.expect(request -> assertThat(request.getURI().getPath()).isEqualTo("/schedule/games"))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));

        // when & then 로스터가 일정 장애로 처리할 수 있는 예외를 전달한다.
        assertThatThrownBy(() -> fetcher.fetch(date, date)).isInstanceOf(error);
        server.verify();
    }

    /** 같은 두 팀의 경기라도 더블헤더의 시작 시각은 경기별로 구분해야 한다. */
    @Test
    void fetch는_실제_일정_응답에서_더블헤더_두_경기의_gameId와_시작시각을_보존한다() {
        RestClient.Builder builder = RestClient.builder()
                .baseUrl("https://example.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KboScheduleApiFetcher fetcher = new KboScheduleApiFetcher(builder.build(), new KboGameStatusMapper());

        server.expect(request -> {
            String query = request.getURI().getQuery();
            assertThat(query).contains("fromDate=2024-04-21");
            assertThat(query).contains("toDate=2024-04-21");
        }).andRespond(withSuccess(
                KboResponseFixtures.json("schedule-20240421-doubleheader.json"),
                MediaType.APPLICATION_JSON
        ));

        List<KboScheduleGame> games = fetcher.fetch(
                LocalDate.of(2024, 4, 21),
                LocalDate.of(2024, 4, 21)
        );

        assertThat(games).hasSize(3).allSatisfy(game ->
                assertThat(game.getStatus()).isEqualTo(KboGameStatus.FINISHED));
        assertThat(games)
                .filteredOn(game -> "KT".equals(game.getAwayTeamCode()) && "LT".equals(game.getHomeTeamCode()))
                .extracting(KboScheduleGame::getGameId)
                .containsExactly("20240421KTLT12024", "20240421KTLT22024");
        assertThat(games)
                .filteredOn(game -> "KT".equals(game.getAwayTeamCode()) && "LT".equals(game.getHomeTeamCode()))
                .extracting(KboScheduleGame::getStartAt)
                .containsExactly(
                        LocalDateTime.of(2024, 4, 21, 14, 0),
                        LocalDateTime.of(2024, 4, 21, 17, 49)
                );
        server.verify();
    }

}
