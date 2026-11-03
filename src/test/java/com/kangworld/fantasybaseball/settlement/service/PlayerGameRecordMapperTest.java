package com.kangworld.fantasybaseball.settlement.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboEtcRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.point.model.BatterGameRecord;
import com.kangworld.fantasybaseball.point.model.PitcherGameRecord;

@SpringJUnitConfig(PlayerGameRecordMapper.class)
class PlayerGameRecordMapperTest {

    @Autowired
    private PlayerGameRecordMapper mapper;

    /** 아웃당 점수와 QS 판정은 KBO의 이닝 표기를 같은 아웃 수로 해석해야 한다. */
    @ParameterizedTest
    @CsvSource({
            ", 0", "'', 0", "'  ', 0", "0, 0", "0 ⅓, 1", "0 2/3, 2", "1, 3", "5 ⅔, 17",
            "6, 18", "6 1/3, 19", "6 ⅓, 19", "6 2/3, 20", "6 ⅔, 20", "7, 21", "7 ⅓, 22"
    })
    void toPitcherRecords는_이닝을_정산용_아웃_수로_환산한다(String innings, int outs) {
        // given 정수 이닝과 분수 표기를 조합하고 이닝이 없는 경우도 포함한다.
        var pitcher = KboPitcherRecord.builder().playerCode("200").inn(innings).build();
        var game = KboGameRecord.builder().pitcherRecords(List.of(pitcher)).build();

        // when KBO 투수 기록을 정산용 기록으로 바꾼다.
        var records = mapper.toPitcherRecords(game);

        // then 정수 이닝마다 3아웃을 세고 남은 아웃을 더한다.
        assertThat(records).extracting(PitcherGameRecord::getPlayerId, PitcherGameRecord::getOuts)
                .containsExactly(tuple(200L, outs));
    }

    /** 같은 선수가 여러 번 도루에 실패해도 주루사나 다른 선수의 기록과 섞지 않는다. */
    @Test
    void toBatterRecords는_선수별로_도루자와_주루사_횟수를_따로_센다() {
        // given 김주자의 도루자 세 번은 두 줄에 나뉘어 있고 이주자의 기록도 함께 나온다.
        var game = KboGameRecord.builder()
                .batterRecords(List.of(batter("100", "김주자"), batter("101", "이주자")))
                .etcRecords(List.of(
                        entry("도루자", "김주자(1회) 이주자(3회) 김주자(5회)"),
                        entry("도루자", "김주자(7회)"),
                        entry("주루사", "김주자(9회)"),
                        entry("도루", "김주자(2회) 이주자(6회)"),
                        entry("주루사", null),
                        entry("도루자", " ")))
                .build();

        // when 타자별로 기타 기록을 합산한다.
        var batters = mapper.toBatterRecords(game);

        // then 도루에 성공한 횟수는 도루자에 포함하지 않는다.
        assertThat(batters).extracting(BatterGameRecord::getPlayerId, BatterGameRecord::getCs,
                        BatterGameRecord::getRunnerOut)
                .containsExactly(tuple(100L, 3, 1), tuple(101L, 1, 0));
    }

    /** 한 줄에 폭투가 여러 번 나와도 투수마다 해당 횟수를 모두 반영하고 보크와 구분한다. */
    @Test
    void toPitcherRecords는_선수별로_폭투와_보크_횟수를_따로_센다() {
        // given 선발은 폭투 두 번과 보크 한 번, 구원은 보크 두 번을 기록했다.
        var game = KboGameRecord.builder()
                .pitcherRecords(List.of(pitcher("200", "최선발"), pitcher("201", "박구원")))
                .etcRecords(List.of(
                        entry("폭투", "최선발(1회) 최선발(2회)"),
                        entry("보크", "최선발(4회) 박구원(7회)"),
                        entry("보크", "박구원(8회)"),
                        entry("실책", "최선발(3회) 박구원(9회)")))
                .build();

        // when 투수별로 기타 기록을 합산한다.
        var pitchers = mapper.toPitcherRecords(game);

        // then 다른 투수의 기록이나 실책은 폭투와 보크에 포함하지 않는다.
        assertThat(pitchers).extracting(PitcherGameRecord::getPlayerId, PitcherGameRecord::getWildPitch,
                        PitcherGameRecord::getBalk)
                .containsExactly(tuple(200L, 2, 1), tuple(201L, 0, 2));
    }

    /** 기타 기록이 없어도 타격과 투구 기록은 남기고 기타 항목만 0회로 처리한다. */
    @ParameterizedTest
    @NullAndEmptySource
    void 기타_기록이_없으면_네_항목을_모두_0회로_집계한다(List<KboEtcRecord> entries) {
        // given 타자와 투수가 한 명씩 출전했지만 경기의 기타 기록은 없다.
        var game = KboGameRecord.builder()
                .batterRecords(List.of(batter("100", "김주자")))
                .pitcherRecords(List.of(pitcher("200", "최선발")))
                .etcRecords(entries).build();

        // when & then 두 선수의 기록은 각각 한 건씩 반환한다.
        assertNoExtraCounts(game);
    }

    /** 선수 이름이 비어 있으면 기록 사이의 공백을 해당 선수의 이름으로 세지 않는다. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void 이름이_없는_선수에게는_기타_기록을_배정하지_않는다(String name) {
        // given 선수 코드는 유효하지만 이름이 없고 기타 기록에는 공백이 들어 있다.
        var game = KboGameRecord.builder()
                .batterRecords(List.of(batter("100", name)))
                .pitcherRecords(List.of(pitcher("200", name)))
                .etcRecords(List.of(entry("도루자", "김주자 (1회)"), entry("주루사", "김주자 (3회)"),
                        entry("폭투", "최선발 (1회)"), entry("보크", "최선발 (3회)")))
                .build();

        // when & then 이름으로 식별할 수 없는 두 선수의 기타 기록은 모두 0회다.
        assertNoExtraCounts(game);
    }

    private void assertNoExtraCounts(KboGameRecord game) {
        assertThat(mapper.toBatterRecords(game)).extracting(BatterGameRecord::getPlayerId,
                        BatterGameRecord::getCs, BatterGameRecord::getRunnerOut)
                .containsExactly(tuple(100L, 0, 0));
        assertThat(mapper.toPitcherRecords(game)).extracting(PitcherGameRecord::getPlayerId,
                        PitcherGameRecord::getWildPitch, PitcherGameRecord::getBalk)
                .containsExactly(tuple(200L, 0, 0));
    }

    private KboBatterRecord batter(String code, String name) {
        return KboBatterRecord.builder().playerCode(code).name(name).build();
    }

    private KboPitcherRecord pitcher(String code, String name) {
        return KboPitcherRecord.builder().playerCode(code).name(name).build();
    }

    private KboEtcRecord entry(String how, String result) {
        return KboEtcRecord.builder().how(how).result(result).build();
    }

}
