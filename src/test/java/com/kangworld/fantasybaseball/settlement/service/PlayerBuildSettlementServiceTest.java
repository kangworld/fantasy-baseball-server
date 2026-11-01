package com.kangworld.fantasybaseball.settlement.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
    @Autowired private PlayerProfilePointDao profiles;
    @MockitoSpyBean private PlayerDao players;
    @MockitoSpyBean private SettlementTransactionExecutor transactions;

    @MockitoBean private KboScheduleFetchService schedules;
    @MockitoBean private KboGameRecordFetchService records;
    @MockitoBean private KboPlayerProfileFetcher playerProfileFetcher;

    @BeforeEach
    void setUp() {
        given(schedules.fetchFresh(GAME_DATE)).willReturn(List.of(KboScheduleGame.builder()
                .gameId("game-2").status(KboGameStatus.FINISHED).build()));
    }

    /** 정산할 경기가 없는 날에는 출전 선수를 등록할 필요가 없으므로 저장 트랜잭션도 열지 않는다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void settle은_일정이_없거나_모두_취소되면_선수를_저장하지_않는다(boolean canceled) {
        // given 일정이 비었거나 유일한 경기가 취소됐다.
        var game = KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.CANCELED).build();
        given(schedules.fetchFresh(GAME_DATE)).willReturn(canceled ? List.of(game) : List.of());

        // when 경기일의 출전 선수를 확인한다.
        service.settle(GAME_DATE);

        // then 최신 일정만 읽고 기록·프로필 조회와 일괄 저장은 생략한다.
        verify(schedules).fetchFresh(GAME_DATE);
        verifyNoInteractions(records, playerProfileFetcher, transactions, players);
    }

    /** 외부 프로필을 기다리는 동안 DB 연결을 점유하지 않도록 선수 저장 시점에만 트랜잭션을 연다. */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void settle은_프로필을_트랜잭션_밖에서_조회하고_선수를_트랜잭션_안에서_저장한다() {
        // given 테스트가 트랜잭션을 먼저 열지 않은 상태에서 투타를 겸한 선수를 등록한다.
        givenRecord(batter("700", "타자"), pitcher("700", "투수"));
        given(playerProfileFetcher.fetch(2026, 700L)).willAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();

            return Optional.of(KboPlayerProfile.builder().playerId(700L).name("겸업 선수")
                    .type(PlayerType.PITCHER).position(PlayerPosition.P).build());
        });
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            Object result = invocation.callRealMethod();

            // 실제 저장을 확인한 뒤 테스트 데이터가 남지 않도록 서비스 트랜잭션을 롤백한다.
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();

            return result;
        }).when(players).upsertAll(any());

        // when 겸업 선수의 주 포지션을 확인한 뒤 저장한다.
        service.settle(GAME_DATE);

        // then 두 지점을 모두 거쳤고 저장 후 트랜잭션은 종료됐다.
        verify(playerProfileFetcher).fetch(2026, 700L);
        assertSingleBatch(700L);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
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

    /** 타자 명단에만 등장해도 수비 위치가 투수라면 투수로 등록한다. */
    @Test
    void settle은_타격_기록의_포지션이_투수면_프로필_조회_없이_투수로_등록한다() {
        // given 100번은 타격 기록에만 있고 투구 기록에는 200번만 있다.
        var batter = KboBatterRecord.builder().playerCode("100").name("대타")
                .position(PlayerPosition.P).teamCode("LG").build();
        givenRecord(batter, pitcher("200", "선발"));

        // when 투수 포지션으로 타석에 선 선수를 등록한다.
        service.settle(GAME_DATE);

        // then 투구 기록과 겹치지 않아 시즌 프로필은 필요 없다.
        verifyNoInteractions(playerProfileFetcher);
        profiles.insertAll(List.of(profile(100L)));
        assertThat(players.findSummariesByPlayerIds(20260603, Set.of(100L))).singleElement()
                .extracting(PlayerSummary::getType, PlayerSummary::getPosition)
                .containsExactly(PlayerType.PITCHER, PlayerPosition.P);
    }

    /** 한 경기 안에서 같은 선수의 기록이 반복돼도 처음 나온 이름으로 한 번만 저장한다. */
    @Test
    void settle은_같은_경기의_타자와_투수_중복을_각각_첫_기록으로_정리한다() {
        // given 두 번째 기록은 이름을 다르게 둬 마지막 기록을 쓰면 실패하도록 한다.
        given(records.fetchFresh("game-2")).willReturn(game("game-2",
                List.of(batter("100", "첫 타자"), batter("100", "다음 타자")),
                List.of(pitcher("200", "첫 투수"), pitcher("200", "다음 투수"))));

        // when 타자와 투수 명단 안의 중복을 각각 처리한다.
        service.settle(GAME_DATE);

        // then 일괄 저장 자체에 중복이 없는지와 실제로 남은 두 선수의 이름을 모두 확인한다.
        verifyNoInteractions(playerProfileFetcher);
        assertSingleBatch(100L, 200L);
        profiles.insertAll(List.of(profile(100L), profile(200L)));
        assertThat(players.findSummariesByPlayerIds(20260603, Set.of(100L, 200L)))
                .extracting(PlayerSummary::getId, PlayerSummary::getName)
                .containsExactlyInAnyOrder(tuple(100L, "첫 타자"), tuple(200L, "첫 투수"));
    }

    /** 같은 선수가 투타 양쪽에 나오면 프로필의 주 포지션으로 한 명만 등록한다. */
    @Test
    void settle은_투타_기록이_모두_있는_선수는_프로필_API의_주_포지션으로_저장한다() {
        // given 투타 기록의 코드가 같고 프로필에는 2루수로 등록돼 있다.
        givenRecord(batter("78168", "타자명"), pitcher("78168", "투수명"));
        given(playerProfileFetcher.fetch(2026, 78168L)).willReturn(Optional.of(KboPlayerProfile.builder()
                .playerId(78168L).name("강승호").type(PlayerType.BATTER).position(PlayerPosition.B2).build()));

        // when 두 기록에서 선수 한 명을 식별한다.
        service.settle(GAME_DATE);

        // then 이름과 포지션은 프로필에서, 소속 팀은 타격 기록에서 읽는다.
        verify(playerProfileFetcher).fetch(2026, 78168L);
        assertSingleBatch(78168L);
        profiles.insertAll(List.of(profile(78168L)));
        assertThat(players.findSummariesByPlayerIds(20260603, Set.of(78168L))).singleElement()
                .extracting(PlayerSummary::getName, PlayerSummary::getType, PlayerSummary::getPosition, PlayerSummary::getTeamCode)
                .containsExactly("강승호", PlayerType.BATTER, PlayerPosition.B2, "LG");
    }

    /** 첫 경기에서 등록 정보를 확정한 선수는 두 번째 경기에서 투타를 겸해도 프로필이 필요 없다. */
    @Test
    void settle은_첫_경기의_선수_정보를_유지하고_둘째_경기의_신규_선수만_추가한다() {
        // given 100번은 둘째 경기에서 투타를 겸하고 첫 경기 투수 200번은 타석에 선다. ID와 출전 순서는 다르다.
        givenDoubleheader(
                game("first", List.of(batter("400", "선두 타자"), batter("100", "첫 타자")),
                        List.of(pitcher("200", "첫 투수"))),
                game("second", List.of(batter("100", "두 번째 타자"), batter("200", "대타")),
                        List.of(pitcher("100", "구원"), pitcher("50", "새 투수"))));

        // when 더블헤더 두 경기를 함께 정산한다.
        service.settle(GAME_DATE);

        // then 두 경기에 걸쳐 타격과 투구 기록이 생긴 선수도 처음 출전한 경기의 정보를 쓴다.
        verifyNoInteractions(playerProfileFetcher);
        assertSingleBatch(400L, 100L, 200L, 50L);
        profiles.insertAll(List.of(profile(400L), profile(100L), profile(200L), profile(50L)));
        assertThat(players.findSummariesByPlayerIds(20260603, Set.of(400L, 100L, 200L, 50L)))
                .extracting(PlayerSummary::getId, PlayerSummary::getName, PlayerSummary::getType, PlayerSummary::getTeamCode)
                .containsExactlyInAnyOrder(tuple(400L, "선두 타자", PlayerType.BATTER, "LG"),
                        tuple(100L, "첫 타자", PlayerType.BATTER, "LG"),
                        tuple(200L, "첫 투수", PlayerType.PITCHER, "SSG"),
                        tuple(50L, "새 투수", PlayerType.PITCHER, "SSG"));
    }

    /** 두 경기 모두 투타 기록이 있는 선수는 한 번만 조회하고 둘째 경기에서 처음 나온 선수도 확인한다. */
    @Test
    void settle은_겸업_선수의_프로필을_한_번씩_확인한_뒤_일괄_저장한다() {
        // given 100번은 두 경기에서 투타를 겸하고 ID가 더 작은 30번은 둘째 경기에서 처음 출전한다.
        givenDoubleheader(
                game("first", List.of(batter("100", "타자")), List.of(pitcher("100", "투수"))),
                game("second", List.of(batter("100", "타자"), batter("30", "신규 타자")),
                        List.of(pitcher("100", "투수"), pitcher("30", "신규 투수"))));
        given(playerProfileFetcher.fetch(2026, 100L)).willReturn(Optional.of(KboPlayerProfile.builder()
                .playerId(100L).name("첫 선수").type(PlayerType.PITCHER).position(PlayerPosition.P).build()));
        given(playerProfileFetcher.fetch(2026, 30L)).willReturn(Optional.of(KboPlayerProfile.builder()
                .playerId(30L).name("새 선수").type(PlayerType.BATTER).position(PlayerPosition.SS).build()));

        // when 시즌 프로필로 두 선수의 등록 정보를 확인한다.
        service.settle(GAME_DATE);

        // then 첫 선수의 프로필을 다시 요청하지 않고 외부 조회가 모두 끝나야 저장을 시작한다.
        var order = inOrder(playerProfileFetcher, transactions);
        order.verify(playerProfileFetcher).fetch(2026, 100L);
        order.verify(playerProfileFetcher).fetch(2026, 30L);
        order.verify(transactions).execute(any());
        verifyNoMoreInteractions(playerProfileFetcher, transactions);
        assertSingleBatch(100L, 30L);
        profiles.insertAll(List.of(profile(100L), profile(30L)));
        assertThat(players.findSummariesByPlayerIds(20260603, Set.of(100L, 30L)))
                .extracting(PlayerSummary::getId, PlayerSummary::getName, PlayerSummary::getType, PlayerSummary::getPosition)
                .containsExactlyInAnyOrder(tuple(100L, "첫 선수", PlayerType.PITCHER, PlayerPosition.P),
                        tuple(30L, "새 선수", PlayerType.BATTER, PlayerPosition.SS));
    }

    /** 중복된 일정에서 얻은 선수 정보로 프로필을 조회하거나 기존 선수 정보를 바꾸지 않는다. */
    @Test
    void settle은_경기_ID가_중복되면_선수_등록을_시작하지_않는다() {
        // given 타격과 투구를 모두 한 선수가 있어 정상 일정이라면 프로필이 필요하다.
        given(schedules.fetchFresh(GAME_DATE)).willReturn(List.of(
                KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.FINISHED).build(),
                KboScheduleGame.builder().gameId("game-2").status(KboGameStatus.FINISHED).build()));
        givenRecord(batter("100", "타자"), pitcher("100", "투수"));

        // when 중복된 경기 ID를 확인한 시점에 등록을 중단한다.
        assertThatThrownBy(() -> service.settle(GAME_DATE)).isInstanceOf(IllegalStateException.class)
                .hasMessage("정산 대상 경기 ID가 중복되었습니다. gameId=game-2");

        // then 두 번째 경기 기록과 선수 프로필을 조회하지 않고 저장 트랜잭션도 시작하지 않는다.
        verify(records).fetchFresh("game-2");
        verifyNoInteractions(playerProfileFetcher, transactions, players);
    }

    /** 둘째 경기의 신규 겸업 선수에게 필요한 프로필이 없으면 첫 경기 선수도 저장하지 않는다. */
    @Test
    void settle은_필수_프로필이_없으면_저장_트랜잭션을_시작하지_않는다() {
        // given 첫 경기에는 일반 타자와 투수만 있고 둘째 경기에서 처음 나온 300번의 프로필은 없다.
        givenDoubleheader(
                game("first", List.of(batter("100", "타자")), List.of(pitcher("200", "투수"))),
                game("second", List.of(batter("300", "신규 타자")), List.of(pitcher("300", "신규 투수"))));
        given(playerProfileFetcher.fetch(2026, 300L)).willReturn(Optional.empty());

        // when 첫 경기 처리가 끝난 뒤 두 번째 경기에서 프로필 누락을 발견한다.
        assertThatThrownBy(() -> service.settle(GAME_DATE)).isInstanceOf(IllegalStateException.class)
                .hasMessage("투타 기록이 모두 존재하는 선수의 프로필을 조회하지 못했습니다. playerId=300");

        // then 300번만 조회했고 첫 경기 선수도 저장 단계에 넘기지 않았다.
        verify(playerProfileFetcher).fetch(2026, 300L);
        verifyNoMoreInteractions(playerProfileFetcher);
        verifyNoInteractions(transactions, players);
    }

    /** 첫 경기 겸업 선수의 프로필이 없어도 뒤 경기의 선수 코드 오류를 먼저 알려야 한다. */
    @Test
    void settle은_뒤_경기에서_잘못된_코드를_발견하면_앞_경기도_저장하지_않는다() {
        // given 첫 경기에서 투타를 겸한 100번의 프로필이 없고 둘째 경기의 마지막 투수 코드가 숫자가 아니다.
        givenDoubleheader(
                game("first", List.of(batter("100", "타자")), List.of(pitcher("100", "투수"), pitcher("200", "구원"))),
                game("second", List.of(batter("100", "타자")), List.of(pitcher("200", "투수"), pitcher("X", "구원"))));
        given(playerProfileFetcher.fetch(2026, 100L)).willReturn(Optional.empty());

        // when & then 형식 오류가 나면 일괄 저장도 프로필 조회도 시작하지 않는다.
        assertThatThrownBy(() -> service.settle(GAME_DATE)).isInstanceOf(IllegalStateException.class)
                .hasMessage("KBO 선수 ID 형식이 올바르지 않습니다.").hasCauseInstanceOf(NumberFormatException.class);
        verifyNoInteractions(transactions, players, playerProfileFetcher);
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
        verifyNoInteractions(playerProfileFetcher, transactions);
        assertThat(players.findSavedRosterSummaries(20260603, Set.of(0L, 100L, 200L)))
                .extracting(PlayerSummary::getId, PlayerSummary::getName, PlayerSummary::getPosition)
                .containsExactly(tuple(100L, "기존 선수", PlayerPosition.C));
    }

    private void givenRecord(KboBatterRecord batter, KboPitcherRecord pitcher) {
        given(records.fetchFresh("game-2")).willReturn(game("game-2", List.of(batter), List.of(pitcher)));
    }

    private void givenDoubleheader(KboGameRecord first, KboGameRecord second) {
        given(schedules.fetchFresh(GAME_DATE)).willReturn(List.of(
                KboScheduleGame.builder().gameId(first.getGameId()).status(KboGameStatus.FINISHED).build(),
                KboScheduleGame.builder().gameId(second.getGameId()).status(KboGameStatus.FINISHED).build()));
        given(records.fetchFresh(first.getGameId())).willReturn(first);
        given(records.fetchFresh(second.getGameId())).willReturn(second);
    }

    private KboGameRecord game(String id, List<KboBatterRecord> batters, List<KboPitcherRecord> pitchers) {
        return KboGameRecord.builder().gameId(id).status(KboGameStatus.FINISHED).completeBoxScore(true)
                .batterRecords(batters).pitcherRecords(pitchers).build();
    }

    private void assertSingleBatch(Long... expectedIds) {
        // DB에 남은 결과만으로는 일괄 저장 시점의 중복과 첫 출전 순서를 알 수 없다.
        ArgumentCaptor<List<Player>> batch = ArgumentCaptor.captor();
        verify(players).upsertAll(batch.capture());
        assertThat(batch.getValue()).extracting(Player::getId).containsExactly(expectedIds);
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
