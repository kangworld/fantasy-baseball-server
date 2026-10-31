package com.kangworld.fantasybaseball.external.kbo.fetcher.api;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.kangworld.fantasybaseball.external.kbo.fetcher.KboGameRecordFetcher;
import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboEtcRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatusMapper;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class KboGameRecordApiFetcher implements KboGameRecordFetcher {

    private static final Pattern INNING_RESULT_FIELD_PATTERN = Pattern.compile("inn\\d+");

    private final RestClient kboRestClient;
    private final KboGameStatusMapper gameStatusMapper;

    public KboGameRecordApiFetcher(
            @Qualifier("kboRestClient") RestClient kboRestClient,
            KboGameStatusMapper gameStatusMapper) {
        this.kboRestClient = kboRestClient;
        this.gameStatusMapper = gameStatusMapper;
    }

    @Override
    public KboGameRecord fetch(String gameId) {
        // 경기 ID로 양 팀의 타격·투구 기록을 함께 조회한다.
        GameRecordResponse response = kboRestClient.get()
                .uri("/schedule/games/{gameId}/record", gameId)
                .retrieve()
                .body(GameRecordResponse.class);

        if (response == null || response.result == null || response.result.recordData == null
                || response.result.recordData.gameInfo == null) {
            log.warn("KBO game record data is empty. gameId={}", gameId);

            return KboGameRecord.builder()
                    .gameId(gameId)
                    .status(KboGameStatus.UNKNOWN)
                    .batterRecords(List.of())
                    .pitcherRecords(List.of())
                    .etcRecords(List.of())
                    .build();
        }

        RecordDataResponse recordData = response.result.recordData;
        if (recordData.battersBoxscore == null)
            log.warn("KBO batter boxscore is empty. gameId={}", gameId);
        if (recordData.pitchersBoxscore == null)
            log.warn("KBO pitcher boxscore is empty. gameId={}", gameId);

        // 타자의 소속 팀과 수비 위치는 신규 선수 등록에 쓰인다.
        List<KboBatterRecord> batters = toPlayerRecords(
                recordData.battersBoxscore, recordData.gameInfo, this::toBatterRecord);

        // 타격과 투구를 모두 한 선수도 투구 기록을 따로 남긴다.
        List<KboPitcherRecord> pitchers = toPlayerRecords(
                recordData.pitchersBoxscore, recordData.gameInfo, this::toPitcherRecord);

        // 응답의 gameInfo에는 경기 ID가 없어 요청할 때 쓴 ID를 보존한다.
        return KboGameRecord.builder()
                .gameId(gameId)
                .status(gameStatusMapper.map(recordData.gameInfo.statusCode, false, false))
                .completeBoxScore(hasBoxScoreForBothTeams(recordData))
                .batterRecords(batters)
                .pitcherRecords(pitchers)
                .etcRecords(toEtcRecords(recordData.etcRecords))
                .build();
    }

    private boolean hasBoxScoreForBothTeams(RecordDataResponse recordData) {
        // 빈 목록도 응답에 포함된 자료다. 타자와 투수 기록이 실제로 있는지는 정산할 때 확인한다.
        return recordData.battersBoxscore != null && recordData.pitchersBoxscore != null
                && recordData.battersBoxscore.away != null && recordData.battersBoxscore.home != null
                && recordData.pitchersBoxscore.away != null && recordData.pitchersBoxscore.home != null;
    }

    private <T, R> List<R> toPlayerRecords(
            BoxScoreResponse<T> boxScore, GameInfoResponse gameInfo, BiFunction<T, String, R> toRecord) {
        if (boxScore == null)
            return List.of();

        // 원정팀의 기록이 없어도 홈팀 기록을 화면에 보여 줄 수 있다.
        Stream<R> away = Stream.ofNullable(boxScore.away).flatMap(List::stream)
                .map(record -> toRecord.apply(record, gameInfo.aCode));

        // 두 팀의 기록을 합치기 전에 홈팀 선수에게 홈팀 코드를 붙인다.
        Stream<R> home = Stream.ofNullable(boxScore.home).flatMap(List::stream)
                .map(record -> toRecord.apply(record, gameInfo.hCode));

        // 화면과 정산 모두 원정팀 기록을 홈팀 기록보다 먼저 읽는다.
        return Stream.concat(away, home).toList();
    }

    private KboBatterRecord toBatterRecord(BatterRecordResponse batter, String teamCode) {
        return KboBatterRecord.builder()
                .playerCode(batter.playerCode)
                .name(batter.name)
                .teamCode(teamCode)
                .pos(batter.pos)
                .position(toPlayerPosition(batter.pos))
                .ab(batter.ab)
                .hit(batter.hit)
                .rbi(batter.rbi)
                .run(batter.run)
                .bb(batter.bb)
                .kk(batter.kk)
                .hr(batter.hr)
                .sb(batter.sb)
                .paResults(batter.paResults())
                .build();
    }

    private PlayerPosition toPlayerPosition(String value) {
        if (value == null || value.isBlank())
            return PlayerPosition.DH;

        // 네이버 record의 pos는 "주중"처럼 교체 역할과 최종 수비 위치가 붙을 수 있어 마지막 글자를 기준으로 해석한다.
        String trimmed = value.trim();
        String last = trimmed.substring(trimmed.length() - 1);

        return switch (last) {
            case "투" -> PlayerPosition.P;
            case "포" -> PlayerPosition.C;
            case "一" -> PlayerPosition.B1;
            case "二" -> PlayerPosition.B2;
            case "三" -> PlayerPosition.B3;
            case "유" -> PlayerPosition.SS;
            case "좌" -> PlayerPosition.LF;
            case "중" -> PlayerPosition.CF;
            case "우" -> PlayerPosition.RF;
            case "지" -> PlayerPosition.DH;
            default -> PlayerPosition.DH;
        };
    }

    private KboPitcherRecord toPitcherRecord(PitcherRecordResponse pitcher, String teamCode) {
        return KboPitcherRecord.builder()
                .playerCode(pitcher.playerCode)
                .name(pitcher.name)
                .teamCode(teamCode)
                .position(PlayerPosition.P)
                .inn(pitcher.inn)
                .hit(pitcher.hit)
                .r(pitcher.r)
                .er(pitcher.er)
                .bb(pitcher.bb)
                .bbhp(pitcher.bbhp)
                .kk(pitcher.kk)
                .hr(pitcher.hr)
                .bf(pitcher.bf)
                .wls(pitcher.wls)
                .build();
    }

    private List<KboEtcRecord> toEtcRecords(List<EtcRecordResponse> records) {
        // 도루자나 폭투처럼 선수별 박스스코어에 없는 기록도 정산에 쓴다.
        if (records == null)
            return List.of();

        return records.stream()
                .map(record -> KboEtcRecord.builder()
                        .how(record.how)
                        .result(record.result)
                        .build())
                .toList();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    private static class GameRecordResponse {
        private GameRecordResult result;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    private static class GameRecordResult {
        private RecordDataResponse recordData;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    private static class RecordDataResponse {
        private GameInfoResponse gameInfo;
        private List<EtcRecordResponse> etcRecords;
        private BoxScoreResponse<BatterRecordResponse> battersBoxscore;
        private BoxScoreResponse<PitcherRecordResponse> pitchersBoxscore;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    private static class GameInfoResponse {
        private String statusCode;
        @JsonProperty("aCode")
        private String aCode;
        @JsonProperty("hCode")
        private String hCode;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    private static class BoxScoreResponse<T> {
        private List<T> away;
        private List<T> home;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    private static class BatterRecordResponse {
        private String playerCode;
        private String name;
        private String pos;
        private int ab;
        private int hit;
        private int rbi;
        private int run;
        private int bb;
        private int kk;
        private int hr;
        private int sb;
        private final Map<Integer, String> inningResultByNumber = new TreeMap<>();

        @JsonAnySetter
        public void setDynamicField(String fieldName, Object value) {
            // inn2가 inn10보다 앞서도록 이닝 번호를 숫자로 저장한다.
            if (!INNING_RESULT_FIELD_PATTERN.matcher(fieldName).matches() || value == null)
                return;

            String result = value.toString();
            if (result.isBlank())
                return;

            inningResultByNumber.put(Integer.parseInt(fieldName.substring(3)), result);
        }

        private List<String> paResults() {
            return List.copyOf(inningResultByNumber.values());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    private static class PitcherRecordResponse {
        @JsonProperty("pcode")
        private String playerCode;
        private String name;
        private String inn;
        private int hit;
        private int r;
        private int er;
        private int bb;
        private int bbhp;
        private int kk;
        private int hr;
        private int bf;
        private String wls;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    private static class EtcRecordResponse {
        private String how;
        private String result;
    }

}
