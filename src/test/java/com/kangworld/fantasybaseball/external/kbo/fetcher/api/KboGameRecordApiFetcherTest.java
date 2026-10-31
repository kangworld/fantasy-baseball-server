package com.kangworld.fantasybaseball.external.kbo.fetcher.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatusMapper;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;

class KboGameRecordApiFetcherTest {

    /** 경기 기록에 ID가 없어도 요청한 경기와 양 팀의 선수 기록을 연결해야 한다. */
    @Test
    void fetch는_실제_record_응답을_내부_경기기록으로_변환한다() {
        KboGameRecord record = fetchRecord(KboResponseFixtures.json("game-record-20240421KTLT12024.json"));

        // record 응답의 gameInfo에는 gameId가 없으므로 요청 경로의 값을 내부 모델에 보존한다.
        assertThat(record.getGameId()).isEqualTo("20240421KTLT12024");
        assertThat(record.getStatus()).isEqualTo(KboGameStatus.FINISHED);
        assertThat(record.isCompleteBoxScore()).isTrue();
        assertThat(record.getBatterRecords())
                .extracting(batter -> batter.getTeamCode() + ":" + batter.getPlayerCode())
                .containsExactly("KT:50054", "KT:67006", "LT:50150");
        assertThat(record.getBatterRecords())
                .filteredOn(batter -> "50054".equals(batter.getPlayerCode()))
                .singleElement()
                .satisfies(batter -> {
                    assertThat(batter.getName()).isEqualTo("천성호");
                    assertThat(batter.getTeamCode()).isEqualTo("KT");
                    assertThat(batter.getPosition()).isEqualTo(PlayerPosition.B2);
                    assertThat(batter.getPaResults())
                            .containsExactly("우비", "우2", "삼진", "좌안", "우비");
                });
        assertThat(record.getBatterRecords())
                .filteredOn(batter -> "50150".equals(batter.getPlayerCode()))
                .singleElement()
                .satisfies(batter -> assertThat(batter.getPosition()).isEqualTo(PlayerPosition.B3));
        assertThat(record.getBatterRecords())
                .filteredOn(batter -> "67006".equals(batter.getPlayerCode()))
                .singleElement()
                .satisfies(batter -> {
                    assertThat(batter.getPos()).isEqualTo("교");
                    assertThat(batter.getPosition()).isEqualTo(PlayerPosition.DH);
                });
        assertThat(record.getPitcherRecords())
                .extracting(pitcher -> pitcher.getTeamCode() + ":" + pitcher.getPlayerCode())
                .containsExactly("KT:69032", "LT:53546");
        assertThat(record.getEtcRecords()).singleElement()
                .satisfies(etc -> assertThat(etc.getHow()).isEqualTo("홈런"));
    }

    /** 연장전의 타석이 2회보다 앞서지 않도록 이닝 번호를 숫자로 비교한다. */
    @Test
    void fetch는_빈_타석을_제외하고_2회부터_10회까지_이닝_순서로_정리한다() {
        // given 응답에 10회가 먼저 나오고 중간에 빈 값과 이닝 기록이 아닌 필드도 있다.
        String response = """
                {"result":{"recordData":{
                    "gameInfo":{"statusCode":"4","aCode":"KT","hCode":"LT"},
                    "battersBoxscore":{"away":[{
                        "playerCode":"50054","inn10":"좌안","inn7":"삼진","inn3":" ",
                        "inn4":null,"inn2":"우2","innTotal":"합계"
                    }],"home":[]},
                    "pitchersBoxscore":{"away":[],"home":[]}
                }}}
                """;

        // when 한 타자의 타석 결과를 읽는다.
        var record = fetchRecord(response);

        // then 실제 결과가 있는 2회, 7회, 10회만 차례로 남는다.
        assertThat(record.getBatterRecords()).singleElement()
                .satisfies(batter -> assertThat(batter.getPaResults()).containsExactly("우2", "삼진", "좌안"));
    }

    /** 다른 팀의 기록이 남아 있어도 한 팀의 타자나 투수 자료가 빠지면 정산할 수 없다. */
    @ParameterizedTest
    @MethodSource("missingTeamRecords")
    void fetch는_한_팀의_자료가_빠지면_기록이_불완전하다고_표시한다(
            String boxScore, String side, List<String> batters, List<String> pitchers) throws Exception {
        // given 실제 경기 응답에서 홈 또는 원정 한쪽의 자료만 뺀다.
        var response = new ObjectMapper().readTree(KboResponseFixtures.json("game-record-20240421KTLT12024.json"));
        ObjectNode scores = (ObjectNode) response.at("/result/recordData/" + boxScore);
        scores.remove(side);

        // when 남아 있는 기록은 화면에서 볼 수 있도록 변환한다.
        var result = fetchRecord(response.toString());

        // then 누락 여부와 별개로 남은 선수의 소속 팀과 순서는 바뀌지 않는다.
        assertThat(result.isCompleteBoxScore()).isFalse();
        assertThat(result.getBatterRecords()).extracting(batter -> batter.getTeamCode() + ":" + batter.getPlayerCode())
                .containsExactlyElementsOf(batters);
        assertThat(result.getPitcherRecords()).extracting(pitcher -> pitcher.getTeamCode() + ":" + pitcher.getPlayerCode())
                .containsExactlyElementsOf(pitchers);
    }

    private static Stream<Arguments> missingTeamRecords() {
        var allBatters = List.of("KT:50054", "KT:67006", "LT:50150");
        var allPitchers = List.of("KT:69032", "LT:53546");

        return Stream.of(
                Arguments.of("battersBoxscore", "away", List.of("LT:50150"), allPitchers),
                Arguments.of("battersBoxscore", "home", List.of("KT:50054", "KT:67006"), allPitchers),
                Arguments.of("pitchersBoxscore", "away", allBatters, List.of("LT:53546")),
                Arguments.of("pitchersBoxscore", "home", allBatters, List.of("KT:69032")));
    }

    /** 타격이나 투구 자료가 통째로 누락돼도 다른 기록은 화면에 표시하되 정산은 막아야 한다. */
    @ParameterizedTest
    @ValueSource(strings = {"battersBoxscore", "pitchersBoxscore"})
    void fetch는_한_종류의_박스스코어가_없으면_나머지_기록만_반환한다(String boxScore) throws Exception {
        // given 타격과 투구 중 한쪽 자료를 양 팀 모두 생략했다.
        var response = new ObjectMapper().readTree(KboResponseFixtures.json("game-record-20240421KTLT12024.json"));
        ((ObjectNode) response.at("/result/recordData")).remove(boxScore);

        // when 남아 있는 박스스코어를 읽는다.
        var result = fetchRecord(response.toString());

        // then 빠진 자료는 빈 목록으로 돌려주되 양 팀의 자료가 갖춰졌다고 보지 않는다.
        assertThat(result.isCompleteBoxScore()).isFalse();
        assertThat(result.getBatterRecords()).hasSize(boxScore.equals("battersBoxscore") ? 0 : 3);
        assertThat(result.getPitcherRecords()).hasSize(boxScore.equals("pitchersBoxscore") ? 0 : 2);
    }

    /** 양 팀이 빈 목록을 보냈다면 자료는 도착했고 출전 기록이 있는지는 정산 단계에서 판단한다. */
    @ParameterizedTest
    @ValueSource(strings = {"battersBoxscore", "pitchersBoxscore"})
    void fetch는_양_팀의_빈_목록을_자료_누락과_구분한다(String boxScore) throws Exception {
        // given 타자 또는 투수 목록을 홈과 원정 모두 비운다.
        var response = new ObjectMapper().readTree(KboResponseFixtures.json("game-record-20240421KTLT12024.json"));
        ObjectNode scores = (ObjectNode) response.at("/result/recordData/" + boxScore);
        scores.putArray("away");
        scores.putArray("home");

        // when & then 두 팀 자료가 모두 도착했으므로 빈 목록도 그대로 전달한다.
        var result = fetchRecord(response.toString());
        assertThat(result.isCompleteBoxScore()).isTrue();
        assertThat(result.getBatterRecords()).hasSize(boxScore.equals("battersBoxscore") ? 0 : 3);
        assertThat(result.getPitcherRecords()).hasSize(boxScore.equals("pitchersBoxscore") ? 0 : 2);
    }

    /** 선수명이 없어도 코드와 포지션은 선수 식별과 편성에 쓰인다. */
    @Test
    void fetch는_record_선수명이_null이어도_나머지_필드를_변환한다() {
        String response = KboResponseFixtures.json("game-record-20240421KTLT12024.json")
                .replace("\"name\": \"안치영\"", "\"name\": null");

        KboGameRecord record = fetchRecord(response);

        assertThat(record.getBatterRecords())
                .filteredOn(batter -> "67006".equals(batter.getPlayerCode()))
                .singleElement()
                .satisfies(batter -> {
                    assertThat(batter.getName()).isNull();
                    assertThat(batter.getPosition()).isEqualTo(PlayerPosition.DH);
                });
    }

    private KboGameRecord fetchRecord(String response) {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://example.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KboGameRecordApiFetcher fetcher = new KboGameRecordApiFetcher(builder.build(), new KboGameStatusMapper());
        server.expect(requestTo("https://example.test/schedule/games/20240421KTLT12024/record"))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));

        KboGameRecord record = fetcher.fetch("20240421KTLT12024");
        server.verify();

        return record;
    }

}
