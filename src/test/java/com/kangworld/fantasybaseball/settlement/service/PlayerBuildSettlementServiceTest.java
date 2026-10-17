package com.kangworld.fantasybaseball.settlement.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.external.kbo.fetcher.KboPlayerProfileFetcher;
import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboPlayerProfile;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboGameRecordFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerSummary;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class PlayerBuildSettlementServiceTest {

    private static final LocalDate GAME_DATE = LocalDate.of(2026, 6, 2);
    private static final LocalDateTime NOW = GAME_DATE.plusDays(1).atTime(2, 0);

    @Autowired private PlayerBuildSettlementService service;
    @Autowired private PlayerDao players;
    @Autowired private PlayerProfilePointDao profiles;

    @MockitoBean private KboScheduleFetchService schedules;
    @MockitoBean private KboGameRecordFetchService records;
    @MockitoBean private KboPlayerProfileFetcher playerProfileFetcher;

    @BeforeEach
    void setUp() {
        given(schedules.fetchFresh(GAME_DATE)).willReturn(List.of(KboScheduleGame.builder()
                .gameId("game-2").status(KboGameStatus.FINISHED).build()));
    }

    /** 경기 기록의 타자와 투수 코드를 선수 ID로 저장해야 다음 날 활성 선수 목록에서 찾을 수 있다. */
    @Test
    void settle은_출전한_타자와_투수를_활성_선수로_등록한다() {
        // given 타자와 투수의 코드가 달라 별도 프로필 조회가 필요 없다.
        givenRecord(batter("76290", "김현수"), pitcher("63492", "김광현"));

        // when 종료된 경기에서 출전 선수를 등록한다.
        service.settle(GAME_DATE);

        // then 다음 날 프로필과 연결해 선수 ID별 이름, 유형과 포지션을 확인한다.
        profiles.insertAll(List.of(profile(76290L), profile(63492L)));
        assertThat(players.findSummariesByPlayerIds(20260603, Set.of(76290L, 63492L)))
                .extracting(PlayerSummary::getId, PlayerSummary::getName, PlayerSummary::getType, PlayerSummary::getPosition)
                .containsExactlyInAnyOrder(
                        tuple(76290L, "김현수", PlayerType.BATTER, PlayerPosition.DH),
                        tuple(63492L, "김광현", PlayerType.PITCHER, PlayerPosition.P));
        verifyNoInteractions(playerProfileFetcher);
    }

    /** 같은 선수가 투타 양쪽에 나오면 프로필의 주 포지션으로 한 명만 등록한다. */
    @Test
    void settle은_투타_기록이_모두_있는_선수는_프로필_API의_주_포지션으로_저장한다() {
        // given 투타 기록의 코드가 같고 프로필에는 2루수로 등록돼 있다.
        givenRecord(batter("78168", "강승호"), pitcher("78168", "강승호"));
        given(playerProfileFetcher.fetch(2026, 78168L)).willReturn(Optional.of(KboPlayerProfile.builder()
                .playerId(78168L).name("강승호").type(PlayerType.BATTER).position(PlayerPosition.B2).build()));

        // when 두 기록에서 선수 한 명을 식별한다.
        service.settle(GAME_DATE);

        // then 지명타자나 투수로 남지 않아야 한다.
        profiles.insertAll(List.of(profile(78168L)));
        assertThat(players.findSummariesByPlayerIds(20260603, Set.of(78168L))).singleElement()
                .extracting(PlayerSummary::getType, PlayerSummary::getPosition)
                .containsExactly(PlayerType.BATTER, PlayerPosition.B2);
    }

    /** 코드가 잘못된 선수가 한 명이라도 있으면 기존 선수의 정보도 덮어쓰지 않는다. */
    @ParameterizedTest
    @CsvSource({"'   ', 200, true", "100, , true", "abc, 200, false", "100, 20X, false"})
    void settle은_선수_코드_누락과_형식_오류를_구분하고_등록을_중단한다(
            String batterCode, String pitcherCode, boolean missing) {
        // given 100번은 이미 등록돼 있고 200번과 잘못된 코드가 가리킬 수 있는 0번은 미등록 상태다.
        players.upsertAll(List.of(Player.builder().id(100L).name("기존 선수").type(PlayerType.BATTER)
                .position(PlayerPosition.C).status(PlayerStatus.ACTIVE).teamCode("KT")
                .createdAt(NOW).updatedAt(NOW).teamUpdatedAt(NOW).build()));
        profiles.insertAll(List.of(profile(100L), profile(200L), profile(0L)));
        givenRecord(batter(batterCode, "새 이름"), pitcher(pitcherCode, "신규 선수"));

        // when 빈 코드는 누락으로 알리고 형식 오류에는 숫자 변환 실패 원인을 남긴다.
        var failure = assertThatThrownBy(() -> service.settle(GAME_DATE)).isInstanceOf(IllegalStateException.class);
        if (missing) {
            failure.hasMessage("KBO 선수 ID가 비어 있습니다.").hasNoCause();
        } else {
            failure.hasMessage("KBO 선수 ID 형식이 올바르지 않습니다.").hasCauseInstanceOf(NumberFormatException.class);
        }

        // then 활성 여부와 관계없이 기존 선수 한 명만 원래 이름과 포지션으로 남는다.
        verifyNoInteractions(playerProfileFetcher);
        assertThat(players.findSavedRosterSummaries(20260603, Set.of(0L, 100L, 200L)))
                .extracting(PlayerSummary::getId, PlayerSummary::getName, PlayerSummary::getPosition)
                .containsExactly(tuple(100L, "기존 선수", PlayerPosition.C));
    }

    private void givenRecord(KboBatterRecord batter, KboPitcherRecord pitcher) {
        given(records.fetchFresh("game-2")).willReturn(KboGameRecord.builder()
                .gameId("game-2").status(KboGameStatus.FINISHED).completeBoxScore(true)
                .batterRecords(List.of(batter)).pitcherRecords(List.of(pitcher)).build());
    }

    private PlayerProfile profile(long playerId) {
        return PlayerProfile.builder().dateId(20260603).playerId(playerId).cost(2)
                .createdAt(NOW).updatedAt(NOW).build();
    }

    private KboBatterRecord batter(String code, String name) {
        return KboBatterRecord.builder().playerCode(code).name(name).position(PlayerPosition.DH).teamCode("LG").build();
    }

    private KboPitcherRecord pitcher(String code, String name) {
        return KboPitcherRecord.builder().playerCode(code).name(name).position(PlayerPosition.P).teamCode("SSG").build();
    }

}
