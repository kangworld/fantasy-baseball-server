package com.kangworld.fantasybaseball.roster.service.impl;

import static com.kangworld.fantasybaseball.player.model.PlayerPosition.B1;
import static com.kangworld.fantasybaseball.player.model.PlayerPosition.B2;
import static com.kangworld.fantasybaseball.player.model.PlayerPosition.B3;
import static com.kangworld.fantasybaseball.player.model.PlayerPosition.C;
import static com.kangworld.fantasybaseball.player.model.PlayerPosition.CF;
import static com.kangworld.fantasybaseball.player.model.PlayerPosition.DH;
import static com.kangworld.fantasybaseball.player.model.PlayerPosition.LF;
import static com.kangworld.fantasybaseball.player.model.PlayerPosition.P;
import static com.kangworld.fantasybaseball.player.model.PlayerPosition.RF;
import static com.kangworld.fantasybaseball.player.model.PlayerPosition.SS;
import static com.kangworld.fantasybaseball.player.model.PlayerType.BATTER;
import static com.kangworld.fantasybaseball.player.model.PlayerType.PITCHER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.fantasybaseball.roster.exception.RosterValidationException;
import com.kangworld.fantasybaseball.roster.exception.RosterVersionConflictException;
import com.kangworld.fantasybaseball.roster.service.RosterService;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerRequest;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPlayerResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterSubmitRequest;
import com.kangworld.rediscore.lock.RedisLock;
import com.kangworld.rediscore.lock.RedisLockManager;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class RosterServiceImplTest {

    private static final long MEMBER_ID = 71L;
    private static final LocalDate DATE = LocalDate.of(2026, 5, 8);
    private static final LocalDateTime NOW = DATE.atTime(12, 0);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Autowired
    private RosterService rosterService;

    @Autowired
    private PlayerDao playerDao;

    @Autowired
    private PlayerProfilePointDao profileDao;

    @MockitoBean
    private Clock clock;

    @MockitoBean
    private RedisLockManager redisLockManager;

    @MockitoBean
    private KboScheduleFetchService scheduleFetchService;

    @BeforeEach
    void setUp() {
        given(clock.instant()).willReturn(NOW.atZone(SEOUL).toInstant());
        given(clock.getZone()).willReturn(SEOUL);
        given(redisLockManager.acquire(eq("roster"), eq(3L), any()))
                .willReturn(new RedisLock("roster-" + MEMBER_ID, "token"));
        given(scheduleFetchService.fetchFresh(DATE)).willReturn(List.of());
    }

    /** 같은 칸에 두 선수를 넣으면 어느 선수를 출전시킬지 정할 수 없다. */
    @Test
    void submit은_같은_칸에_두_선수를_등록할_수_없다() {
        // given 서로 다른 투수 두 명이 모두 첫 번째 칸을 차지한다.
        List<RosterPlayerRequest> players = List.of(
                new RosterPlayerRequest(P, 1, 1L),
                new RosterPlayerRequest(P, 1, 2L));

        // when & then 선수 정보 없이도 중복된 칸을 식별한다.
        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players)))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 포지션 순서는 중복될 수 없습니다.");
    }

    /** 같은 선수는 포지션이 달라도 한 번만 등록할 수 있다. */
    @Test
    void submit은_서로_다른_칸에도_같은_선수를_등록할_수_없다() {
        // given 포지션이 다르면 같은 순번이라도 서로 다른 칸이다.
        List<RosterPlayerRequest> players = List.of(
                new RosterPlayerRequest(C, 1, 6L),
                new RosterPlayerRequest(DH, 1, 6L));

        // when & then 칸이 아닌 선수 중복으로 거절한다.
        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players)))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("같은 선수는 중복 등록할 수 없습니다.");
    }

    /** 명단 전체의 자리 중복을 확인한 뒤에 선수 중복을 알려야 한다. */
    @Test
    void submit은_칸과_선수가_모두_중복되면_칸_오류를_먼저_알린다() {
        // 두 번째 항목에서 선수가 먼저 겹쳐도 세 번째 항목의 자리 중복이 우선이다.
        RosterSubmitRequest request = new RosterSubmitRequest(List.of(
                new RosterPlayerRequest(P, 1, 1L),
                new RosterPlayerRequest(P, 2, 1L),
                new RosterPlayerRequest(P, 1, 2L)));

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, request))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 포지션 순서는 중복될 수 없습니다.");
    }

    /** 비용 한도인 40을 허용해야 마지막 한 점까지 쓸 수 있다. */
    @Test
    void submit은_총비용이_40이면_명단을_등록한다() {
        // given 지명타자를 제외한 13명의 비용은 각각 3이다.
        int otherPlayerCost = 3;
        int designatedHitterCost = 1;
        insertLineupWithCosts(otherPlayerCost, designatedHitterCost);

        // when 비용 한도를 모두 쓴 명단을 제출한다.
        RosterResponse saved = rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup()));

        // then 응답에 담긴 선수들의 비용 합계도 40이다.
        assertThat(saved.getPlayers()).hasSize(14);
        assertThat(saved.getPlayers().stream().mapToInt(player -> player.getCost()).sum()).isEqualTo(40);
    }

    /** 지명타자의 비용만 1 올려도 한도를 넘으므로 명단을 등록할 수 없다. */
    @Test
    void submit은_총비용이_41이면_거절한다() {
        // given 13명의 비용 합계 39에 지명타자 비용 2를 더한다.
        int otherPlayerCost = 3;
        int designatedHitterCost = 2;
        insertLineupWithCosts(otherPlayerCost, designatedHitterCost);

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 비용 제한을 초과했습니다.");
    }

    /** 합계가 int 범위를 넘어 음수로 바뀌면 비용 한도를 초과한 명단이 등록될 수 있다. */
    @Test
    void submit은_비용_합계가_int_최댓값을_넘어도_거절한다() {
        // given 지명타자 한 명의 비용이 이미 int 최댓값이고 나머지 13명의 비용은 각각 1이다.
        insertLineupWithCosts(1, Integer.MAX_VALUE);

        // when & then 비용 검사에서 거절하므로 일정 조회와 명단 저장을 건너뛴다.
        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 비용 제한을 초과했습니다.");
        verifyNoInteractions(scheduleFetchService);
        assertThat(rosterService.find(MEMBER_ID, DATE)).isNull();
    }

    /** 비용 한도를 지켜도 투수 한 자리가 비면 명단을 등록할 수 없다. */
    @Test
    void submit은_다섯_번째_투수가_없으면_거절한다() {
        insertStandardLineup();
        List<RosterPlayerRequest> players = lineup();
        players.removeIf(player -> player.getRosterPosition() == P && player.getPositionOrder() == 5);

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players)))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 포지션 구성이 올바르지 않습니다.");
    }

    /** 인원이 맞아도 순번이 포지션별 정원을 벗어나면 없는 자리에 선수가 배정된다. */
    @ParameterizedTest
    @CsvSource({"P, 0", "P, 6", "C, 2"})
    void submit은_포지션별_순번_범위를_벗어나면_거절한다(PlayerPosition position, int order) {
        insertStandardLineup();
        List<RosterPlayerRequest> players = lineup();
        players.replaceAll(player -> player.getRosterPosition() == position && player.getPositionOrder() == 1
                ? new RosterPlayerRequest(position, order, player.getPlayerId()) : player);

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players)))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 포지션 순서가 올바르지 않습니다.");
    }

    /** 배치 오류가 두 개면 요청에서 먼저 나온 선수의 오류를 알려야 한다. */
    @Test
    void submit은_순번_오류보다_앞에_있는_지명타자_유형_오류를_먼저_알린다() {
        // given 지명타자에 투수를 넣고 포수에게는 없는 순번을 지정한다.
        insertPlayersWithDh(PITCHER, P);
        List<RosterPlayerRequest> players = lineup();
        players.replaceAll(player -> player.getRosterPosition() == C
                ? new RosterPlayerRequest(C, 2, player.getPlayerId()) : player);
        // 명단의 마지막에 있던 지명타자를 맨 먼저 제출한다.
        Collections.reverse(players);

        // when & then 표시 순서상 포수가 앞서도 요청의 첫 오류는 지명타자다.
        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players)))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 포지션에 등록할 수 없는 선수 유형입니다.");
    }

    /** 지명타자는 원래 수비 위치가 포수인 타자도 맡을 수 있다. */
    @Test
    void submit은_포수를_지명타자로_허용한다() {
        insertPlayersWithDh(BATTER, C);

        RosterResponse saved = rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup()));

        assertThat(saved.getPlayers()).filteredOn(player -> player.getRosterPosition() == DH)
                .singleElement().satisfies(player -> assertThat(player.getPositionCode()).isEqualTo(C));
    }

    /** 수비 위치가 투수여도 선수 유형이 타자라면 투수로 등록할 수 없다. */
    @Test
    void submit은_타자를_투수로_등록하면_선수_유형_오류를_알린다() {
        // given 첫 번째 투수의 수비 위치는 그대로 두고 선수 유형만 타자로 바꾼다.
        insertPlayersWithDh(BATTER, C);
        List<RosterPlayerRequest> players = lineup();
        RosterPlayerRequest firstPitcher = players.stream()
                .filter(player -> player.getRosterPosition() == P && player.getPositionOrder() == 1)
                .findFirst().orElseThrow();
        playerDao.upsertAll(List.of(player(firstPitcher.getPlayerId(), BATTER, P)));

        // when & then
        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players)))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 포지션에 등록할 수 없는 선수 유형입니다.");
    }

    /** 투수를 지명타자로 등록해 투수 정원을 우회할 수 없다. */
    @Test
    void submit은_투수를_지명타자로_등록하면_선수_유형_오류를_알린다() {
        insertPlayersWithDh(PITCHER, P);

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 포지션에 등록할 수 없는 선수 유형입니다.");
    }

    /** 선수 유형만 타자이고 수비 위치가 투수라면 지명타자로 쓸 수 없다. */
    @Test
    void submit은_포지션이_투수인_타자를_지명타자로_등록하면_거절한다() {
        insertPlayersWithDh(BATTER, P);

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 포지션에 등록할 수 없는 선수 포지션입니다.");
    }

    /** 이미 제출한 회원에게도 잘못된 요청의 중복 사유를 먼저 알려야 한다. */
    @Test
    void submit은_기존_명단이_있어도_자리_중복을_먼저_알린다() {
        insertStandardLineup();
        rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup()));
        List<RosterPlayerRequest> players = lineup();
        players.add(new RosterPlayerRequest(P, 1, 99L));

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players)))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 포지션 순서는 중복될 수 없습니다.");

        // 정상 제출 때 한 번만 조회하고 중복 요청에서는 일정을 조회하지 않는다.
        verify(scheduleFetchService).fetchFresh(DATE);
    }

    /** 경기일 프로필 없이 선수만 등록돼 있으면 비용 계산 전에 거절한다. */
    @Test
    void submit은_당일_프로필이_없는_선수를_거절한다() {
        insertStandardLineup();
        playerDao.upsertAll(List.of(player(99L, BATTER, DH)));
        List<RosterPlayerRequest> players = lineup();
        players.replaceAll(slot -> slot.getRosterPosition() == DH ? new RosterPlayerRequest(DH, 1, 99L) : slot);

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players)))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("선수 정보가 올바르지 않습니다.");
        verifyNoInteractions(scheduleFetchService);
        assertThat(rosterService.find(MEMBER_ID, DATE)).isNull();
    }

    /** 비용과 정원이 모두 잘못되면 비용 오류가 우선이며 경기 일정은 필요 없다. */
    @Test
    void submit은_정원_미달보다_비용_초과를_먼저_알린다() {
        // given 지명타자를 뺀 13명의 비용이 각각 4이므로 합계는 52다.
        insertLineupWithCosts(4, 1);
        List<RosterPlayerRequest> players = lineup();
        players.removeIf(slot -> slot.getRosterPosition() == DH);

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players)))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("로스터 비용 제한을 초과했습니다.");
        verifyNoInteractions(scheduleFetchService);
        assertThat(rosterService.find(MEMBER_ID, DATE)).isNull();
    }

    /** 버전이 다르면 새 선수의 프로필 누락보다 버전 충돌을 먼저 알려야 한다. */
    @Test
    void update는_버전이_다르면_새_명단을_검증하지_않는다() {
        // given 등록된 버전과 다른 버전으로 프로필이 없는 선수를 보낸다.
        insertStandardLineup();
        var saved = rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup()));
        List<RosterPlayerRequest> players = lineup();
        players.replaceAll(slot -> slot.getRosterPosition() == DH ? new RosterPlayerRequest(DH, 1, 99L) : slot);
        var request = new RosterSubmitRequest(players, saved.getVersion() + 1);

        assertThatThrownBy(() -> rosterService.update(MEMBER_ID, request))
                .isInstanceOf(RosterVersionConflictException.class);

        // 최초 등록 이후 추가 일정 조회나 버전 변경이 없어야 한다.
        verify(scheduleFetchService).fetchFresh(DATE);
        assertThat(rosterService.find(MEMBER_ID, DATE).getVersion()).isEqualTo(saved.getVersion());
    }

    /** 입력 순서가 달라도 등록·수정·조회는 투수 순번부터 지명타자까지 같은 순서로 보여 준다. */
    @Test
    void 명단을_거꾸로_보내도_등록과_수정과_조회_순서가_같다() {
        insertStandardLineup();
        List<RosterPlayerRequest> players = lineup();
        // 선수 ID순으로 정렬해도 투수 순번과 다른 결과가 나오도록 두 투수를 맞바꾼다.
        players.set(0, new RosterPlayerRequest(P, 1, 2L));
        players.set(1, new RosterPlayerRequest(P, 2, 1L));
        Collections.reverse(players);

        var submitted = rosterService.submit(MEMBER_ID, new RosterSubmitRequest(players));
        var updated = rosterService.update(MEMBER_ID, new RosterSubmitRequest(players, submitted.getVersion()));
        var saved = rosterService.find(MEMBER_ID, DATE);

        for (RosterResponse response : List.of(submitted, updated, saved)) {
            assertThat(response.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                    .containsExactly(2L, 1L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L, 14L);
        }
    }

    /** 이미 출전한 선수가 비활성화돼도 기존 명단을 유지하는 수정은 허용한다. */
    @Test
    void update는_이미_출전한_비활성_선수를_유지할_수_있다() {
        var submitted = submitThenDeactivateFirstPitcher();

        var updated = rosterService.update(MEMBER_ID, new RosterSubmitRequest(lineup(), submitted.getVersion()));

        assertThat(updated.getPlayers()).extracting(RosterPlayerResponse::getPlayerId).contains(1L);
        assertThat(updated.getVersion()).isEqualTo(submitted.getVersion() + 1);
        verify(scheduleFetchService, times(2)).fetchFresh(DATE);
    }

    /** 교체 선수가 경기 전이어도 이미 출전한 비활성 선수를 명단에서 뺄 수 없다. */
    @Test
    void update는_이미_출전한_비활성_선수의_교체를_거절한다() {
        // given LG는 경기를 시작했고 교체할 투수의 팀은 아직 경기 전이다.
        var submitted = submitThenDeactivateFirstPitcher();
        playerDao.upsertAll(List.of(player(99L, PITCHER, P, PlayerStatus.ACTIVE, "SS")));
        profileDao.insertAll(List.of(PlayerProfile.builder().dateId(DateIds.from(DATE)).playerId(99L)
                .cost(3).createdAt(NOW).updatedAt(NOW).build()));
        List<RosterPlayerRequest> players = lineup();
        players.replaceAll(slot -> slot.getPlayerId() == 1L ? new RosterPlayerRequest(P, 1, 99L) : slot);

        // when & then 기존 투수의 잠금이 풀리지 않고 원래 버전이 남는다.
        assertThatThrownBy(() -> rosterService.update(MEMBER_ID, new RosterSubmitRequest(players, submitted.getVersion())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("이미 시작한 경기의 선수는 변경할 수 없습니다.");
        var saved = rosterService.find(MEMBER_ID, DATE);
        assertThat(saved.getVersion()).isEqualTo(submitted.getVersion());
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId).contains(1L).doesNotContain(99L);
    }

    /** 새 선수의 경기만 시작해도 교체할 수 없다. 일정 응답을 기다리는 사이에 시작한 경기도 포함한다. */
    @ParameterizedTest
    @CsvSource({"PLAYING", "READY"})
    void update는_새로_넣을_선수만_잠겨도_기존_명단과_버전을_유지한다(KboGameStatus status) {
        // given 기존 선수는 모두 LG 소속이고 교체할 투수만 SS 소속이다.
        insertStandardLineup();
        var submitted = rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup()));
        playerDao.upsertAll(List.of(player(99L, PITCHER, P, PlayerStatus.ACTIVE, "SS")));
        profileDao.insertAll(List.of(PlayerProfile.builder().dateId(DateIds.from(DATE)).playerId(99L)
                .cost(3).createdAt(NOW).updatedAt(NOW).build()));

        // 진행 중이면 예정 시각보다 일찍 잠근다. 준비 중인 경기는 응답을 받은 순간에 시작한다.
        LocalDateTime responseAt = NOW.plusNanos(500_000_000);
        LocalDateTime startAt = status == KboGameStatus.PLAYING ? NOW.plusMinutes(1) : responseAt;
        given(scheduleFetchService.fetchFresh(DATE)).willAnswer(invocation -> {
            given(clock.instant()).willReturn(responseAt.atZone(SEOUL).toInstant());
            return List.of(KboScheduleGame.builder()
                    .gameId("game-2").homeTeamCode("SS").awayTeamCode("KT")
                    .status(status).startAt(startAt).build());
        });
        List<RosterPlayerRequest> players = lineup();
        players.replaceAll(slot -> slot.getPlayerId() == 1L ? new RosterPlayerRequest(P, 1, 99L) : slot);

        // when 기존 명단의 잠금 대상만 확인하면 이 요청이 통과한다.
        assertThatThrownBy(() -> rosterService.update(MEMBER_ID, new RosterSubmitRequest(players, submitted.getVersion())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("이미 시작한 경기의 선수는 변경할 수 없습니다.");

        // then 수정에는 최신 일정 한 번만 필요하고 첫 투수와 버전이 그대로 남는다.
        verify(scheduleFetchService, times(2)).fetchFresh(DATE);
        var saved = rosterService.find(MEMBER_ID, DATE);
        assertThat(saved.getVersion()).isEqualTo(submitted.getVersion());
        assertThat(saved.getPlayers()).extracting(RosterPlayerResponse::getPlayerId)
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L, 14L);
    }

    /** 비활성 선수는 경기일 프로필이 남아 있어도 처음 등록할 수 없다. */
    @Test
    void submit은_비활성_선수를_거절한다() {
        insertStandardLineup();
        playerDao.upsertAll(List.of(player(1L, PITCHER, P, PlayerStatus.INACTIVE, "LG")));

        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("선수 정보가 올바르지 않습니다.");
        verifyNoInteractions(scheduleFetchService);
    }

    /** 예정 시각이 지났거나 경기 상태가 시작을 나타내면 해당 팀의 선수를 영입할 수 없다. */
    @ParameterizedTest
    @CsvSource({"READY, 0", "CANCELED, -1", "CANCELED, 0", "SUSPENDED, 1", "SUSPENDED, ", "FINISHED, ", "PLAYING, "})
    void submit은_시작_시각이나_경기_상태로_잠긴_선수를_거절한다(KboGameStatus status, Integer minutes) {
        // given 예정 시각을 제공하지 않은 경기는 경기 상태만으로 판단한다.
        insertStandardLineup();
        givenSchedule(status, minutes == null ? null : NOW.plusMinutes(minutes));

        // when & then 시작한 팀 선수가 한 명이라도 있으면 명단을 저장하지 않는다.
        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("이미 시작한 경기의 선수는 변경할 수 없습니다.");
        assertThat(rosterService.find(MEMBER_ID, DATE)).isNull();
    }

    /** 경기 시작을 알리는 상태나 예정 시각이 없으면 선수를 미리 잠그지 않는다. */
    @Test
    void submit은_시작_시각이_없는_준비_상태에서_등록을_허용한다() {
        // given 일정은 있지만 시작 시각이 정해지지 않았다.
        insertStandardLineup();
        givenSchedule(KboGameStatus.READY, null);

        // when 일정에 포함된 LG 선수들로 명단을 제출한다.
        var saved = rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup()));

        // then 경기 시작 전이므로 명단 전체를 등록한다.
        assertThat(saved.getPlayers()).hasSize(14);
    }

    /** 일정을 기다리는 사이 경기가 시작되면 요청 시각이 빨라도 선수를 등록할 수 없다. */
    @Test
    void submit은_일정_응답이_경기_시작_정각에_도착하면_등록을_거절한다() {
        // given 저장 시각과 달리 시작 여부는 초 미만까지 비교한다.
        insertStandardLineup();
        LocalDateTime startAt = NOW.plusNanos(500_000_000);
        var game = KboScheduleGame.builder().gameId("game-1").homeTeamCode("LG").awayTeamCode("KT")
                .status(KboGameStatus.READY).startAt(startAt).build();

        // 조회 전에는 시작까지 0.5초가 남았고 일정을 받는 순간 정각이 된다.
        given(scheduleFetchService.fetchFresh(DATE)).willAnswer(invocation -> {
            given(clock.instant()).willReturn(startAt.atZone(SEOUL).toInstant());
            return List.of(game);
        });

        // when & then 요청 시각에는 열려 있던 자리도 응답 시각에 잠기면 저장하지 않는다.
        assertThatThrownBy(() -> rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup())))
                .isInstanceOf(RosterValidationException.class)
                .hasMessage("이미 시작한 경기의 선수는 변경할 수 없습니다.");
        assertThat(rosterService.find(MEMBER_ID, DATE)).isNull();
    }

    /** 준비 중이거나 취소된 경기라도 시작 예정 시각을 초 단위로 잘라 선수를 미리 잠그지 않는다. */
    @ParameterizedTest
    @CsvSource({"READY", "CANCELED"})
    void submit은_경기_시작_직전까지_허용한다(KboGameStatus status) {
        // given 시작 시각까지 1나노초 남아 있다.
        insertStandardLineup();
        givenSchedule(status, NOW.plusNanos(1));

        // when 해당 팀 선수들로 명단을 제출한다.
        var saved = rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup()));

        // then 같은 초에 시작하는 경기라도 아직 시작 시각 전이므로 모두 등록한다.
        assertThat(saved.getPlayers()).hasSize(14);
    }

    private RosterResponse submitThenDeactivateFirstPitcher() {
        insertStandardLineup();
        var saved = rosterService.submit(MEMBER_ID, new RosterSubmitRequest(lineup()));
        playerDao.upsertAll(List.of(player(1L, PITCHER, P, PlayerStatus.INACTIVE, "LG")));
        givenSchedule(KboGameStatus.PLAYING, NOW);

        return saved;
    }

    private void givenSchedule(KboGameStatus status, LocalDateTime startAt) {
        given(scheduleFetchService.fetchFresh(DATE)).willReturn(List.of(KboScheduleGame.builder()
                .gameId("game-1").homeTeamCode("LG").awayTeamCode("KT")
                .status(status).startAt(startAt).build()));
    }

    private List<RosterPlayerRequest> lineup() {
        List<RosterPlayerRequest> players = new ArrayList<>();
        for (int order = 1; order <= 5; order++)
            players.add(new RosterPlayerRequest(P, order, (long) order));

        long id = 6;
        for (PlayerPosition position : List.of(C, B1, B2, B3, SS, LF, CF, RF, DH))
            players.add(new RosterPlayerRequest(position, 1, id++));

        return players;
    }

    private void insertStandardLineup() {
        insertLineupWithCosts(3, 1);
    }

    private void insertLineupWithCosts(int otherCost, int dhCost) {
        insertPlayers(otherCost, dhCost, BATTER, DH);
    }

    private void insertPlayersWithDh(PlayerType dhType, PlayerPosition dhPosition) {
        insertPlayers(3, 1, dhType, dhPosition);
    }

    private void insertPlayers(int otherCost, int dhCost, PlayerType dhType, PlayerPosition dhPosition) {
        List<Player> players = new ArrayList<>();
        List<PlayerProfile> profiles = new ArrayList<>();
        for (RosterPlayerRequest slot : lineup()) {
            long id = slot.getPlayerId();
            PlayerPosition position = slot.getRosterPosition();
            boolean designatedHitter = position == DH;
            PlayerType type = position == P ? PITCHER : BATTER;
            players.add(player(id, designatedHitter ? dhType : type, designatedHitter ? dhPosition : position));
            profiles.add(PlayerProfile.builder()
                    .dateId(DateIds.from(DATE)).playerId(id)
                    .cost(designatedHitter ? dhCost : otherCost)
                    .createdAt(NOW).updatedAt(NOW).build());
        }

        playerDao.upsertAll(players);
        profileDao.insertAll(profiles);
    }

    private Player player(long id, PlayerType type, PlayerPosition position) {
        return player(id, type, position, PlayerStatus.ACTIVE, "LG");
    }

    private Player player(long id, PlayerType type, PlayerPosition position, PlayerStatus status, String teamCode) {
        return Player.builder()
                .id(id).name("선수" + id).teamCode(teamCode)
                .position(position).type(type)
                .status(status).teamUpdatedAt(NOW)
                .createdAt(NOW).updatedAt(NOW).build();
    }

}
