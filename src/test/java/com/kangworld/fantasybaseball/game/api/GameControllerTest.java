package com.kangworld.fantasybaseball.game.api;

import static com.kangworld.fantasybaseball.support.AuthTestCookies.accessTokenCookie;
import static com.kangworld.fantasybaseball.support.AuthTestCookies.trustedOrigin;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.kangworld.fantasybaseball.auth.token.JwtAccessTokenFactory;
import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboLiveGameState;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.model.KboTeamRank;
import com.kangworld.fantasybaseball.external.kbo.service.KboGameRecordFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboLiveGameStateFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.external.kbo.service.KboTeamRankFetchService;
import com.kangworld.fantasybaseball.game.service.GameService;
import com.kangworld.fantasybaseball.game.service.dto.PlayerRecordResponse;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GameControllerTest {

    private static final ZoneId SEOUL_ZONE_ID = ZoneId.of("Asia/Seoul");
    private static final LocalDate TODAY = LocalDate.of(2026, 4, 28);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtAccessTokenFactory jwtAccessTokenFactory;

    @Autowired
    private GameService gameService;

    @MockitoBean
    private KboScheduleFetchService scheduleFetchService;

    @MockitoBean
    private KboGameRecordFetchService gameRecordFetchService;

    @MockitoBean
    private KboLiveGameStateFetchService liveGameStateFetchService;

    @MockitoBean
    private KboTeamRankFetchService teamRankFetchService;

    @MockitoBean
    private Clock clock;

    @BeforeEach
    void setUpClock() {
        given(clock.instant()).willReturn(Instant.parse("2026-04-28T03:00:00Z"));
        given(clock.getZone()).willReturn(SEOUL_ZONE_ID);
    }

    /** 경기 일정은 로그인한 사용자만 조회할 수 있다. */
    @Test
    void schedule은_accessToken이_없으면_401을_반환한다() throws Exception {
        // when & then 액세스 토큰 없이 일정을 요청하면 401로 응답한다.
        mockMvc.perform(get("/api/games/schedule"))
                .andExpect(status().isUnauthorized());
    }

    /** 경기 시작 전부터 대진을 볼 수 있도록 일정에는 예정된 경기도 포함한다. */
    @Test
    void schedule은_날짜로_경기일정을_조회하고_상태별로_필터링하지_않는다() throws Exception {
        // given 4월 28일 두 경기 중 한 경기만 시작했다.
        LocalDate date = LocalDate.of(2026, 4, 28);
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        doReturn(List.of(
                buildScheduleGame("game-1", KboGameStatus.READY),
                buildScheduleGame("game-2", KboGameStatus.PLAYING)
        )).when(scheduleFetchService).fetch(date);

        // when & then 4월 28일 일정에 경기 전과 진행 중인 경기가 모두 나온다.
        mockMvc.perform(get("/api/games/schedule")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .param("date", "2026-04-28"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].gameId").value("game-1"))
                .andExpect(jsonPath("$.data[0].status").value("READY"))
                .andExpect(jsonPath("$.data[1].gameId").value("game-2"))
                .andExpect(jsonPath("$.data[1].status").value("PLAYING"))
                .andExpect(jsonPath("$.data[1].statusCode").value("STARTED"))
                .andExpect(jsonPath("$.data[1].statusInfo").value("3회말"))
                .andExpect(jsonPath("$.data[0].homeTeamCode").value("KT"))
                .andExpect(jsonPath("$.data[0].awayTeamCode").value("LG"));
    }

    /** KBO가 1회초로 알려 와도 경기 시작 전에는 이닝을 표시하지 않는다. */
    @Test
    void liveStates는_오늘_전체_경기의_실시간_상태를_반환한다() throws Exception {
        // given 첫 경기는 시작 전이고 두 번째 경기는 3회말이다.
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        doReturn(List.of(
                buildScheduleGame("game-1", KboGameStatus.READY),
                buildScheduleGame("game-2", KboGameStatus.PLAYING)
        )).when(scheduleFetchService).fetch(TODAY);
        doReturn(buildReadyLiveState("game-1")).when(liveGameStateFetchService).fetch("game-1");
        doReturn(buildLiveState("game-2")).when(liveGameStateFetchService).fetch("game-2");

        // when & then 두 경기의 상태를 모두 반환하되 진행 중인 경기에만 이닝을 표시한다.
        mockMvc.perform(get("/api/games/live-states")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].gameId").value("game-1"))
                .andExpect(jsonPath("$.data[0].statusInfo").value("경기전"))
                .andExpect(jsonPath("$.data[0].statusCode").value("READY"))
                .andExpect(jsonPath("$.data[0].inning").doesNotExist())
                .andExpect(jsonPath("$.data[0].topInning").doesNotExist())
                .andExpect(jsonPath("$.data[1].gameId").value("game-2"))
                .andExpect(jsonPath("$.data[1].status").value("PLAYING"))
                .andExpect(jsonPath("$.data[1].statusCode").value("STARTED"))
                .andExpect(jsonPath("$.data[1].inning").value(3))
                .andExpect(jsonPath("$.data[1].topInning").value(false))
                .andExpect(jsonPath("$.data[1].homeTeamScore").value(3))
                .andExpect(jsonPath("$.data[1].awayTeamScore").value(4));
    }

    /** 한 경기의 실시간 상태를 볼 때 회차와 초·말 구분이 중계 문구와 일치해야 한다. */
    @Test
    void liveState는_단일_경기의_실시간_상태를_반환한다() throws Exception {
        // given KBO가 game-2의 현재 이닝을 3회말로 알린다.
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        doReturn(buildLiveState("game-2")).when(liveGameStateFetchService).fetch("game-2");

        // when & then game-2의 응답에서 3회말은 inning이 3이고 topInning이 false다.
        mockMvc.perform(get("/api/games/game-2/live-state")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.gameId").value("game-2"))
                .andExpect(jsonPath("$.data.status").value("PLAYING"))
                .andExpect(jsonPath("$.data.statusCode").value("STARTED"))
                .andExpect(jsonPath("$.data.statusInfo").value("3회말"))
                .andExpect(jsonPath("$.data.inning").value(3))
                .andExpect(jsonPath("$.data.topInning").value(false));
    }

    /** 시즌 순위표에는 팀 성적과 다음 경기의 ID, 상대 팀 이름을 함께 표시한다. */
    @Test
    void teamRanks는_시즌으로_KBO_팀_순위표를_조회한다() throws Exception {
        // given 2026년 1위 팀은 KT이고 다음 상대는 LG다.
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        doReturn(List.of(buildTeamRank())).when(teamRankFetchService).fetch(2026);

        // when & then 2026년 순위표에서 KT의 순위와 승률, 다음 경기 정보를 확인한다.
        mockMvc.perform(get("/api/games/team-ranks")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .param("season", "2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[0].ranking").value(1))
                .andExpect(jsonPath("$.data[0].teamCode").value("KT"))
                .andExpect(jsonPath("$.data[0].teamName").value("KT"))
                .andExpect(jsonPath("$.data[0].winningRate").value(0.68))
                .andExpect(jsonPath("$.data[0].gameBehind").value(0.0))
                .andExpect(jsonPath("$.data[0].continuousGameResult").value("1승"))
                .andExpect(jsonPath("$.data[0].nextScheduleGameId").value("20260428LGKT02026"))
                .andExpect(jsonPath("$.data[0].opposingTeamName").value("LG"));
    }

    /** 시즌을 생략해도 판타지 기준일에 맞는 시즌의 순위표를 보여 준다. */
    @Test
    void teamRanks는_시즌이_없으면_판타지_기준일의_연도로_조회한다() throws Exception {
        // given 기준일은 2026년 4월 28일이고 2026년 순위에 KT가 있다.
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        doReturn(List.of(buildTeamRank())).when(teamRankFetchService).fetch(2026);

        // when & then 시즌을 지정하지 않아도 KT가 순위표에 나온다.
        mockMvc.perform(get("/api/games/team-ranks")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].teamCode").value("KT"));
    }

    /** 팀 순위표도 경기 일정과 마찬가지로 로그인한 사용자만 조회할 수 있다. */
    @Test
    void teamRanks는_accessToken이_없으면_401을_반환한다() throws Exception {
        // when & then 액세스 토큰 없이 팀 순위를 요청하면 401로 응답한다.
        mockMvc.perform(get("/api/games/team-ranks"))
                .andExpect(status().isUnauthorized());
    }

    /** 화면에서는 타자와 투수의 숫자 코드를 모두 선수 ID로 표시한다. */
    @ParameterizedTest
    @EnumSource(value = KboGameStatus.class, names = {"PLAYING", "FINISHED", "SUSPENDED"})
    void playerRecords는_당일_경기기록을_타자와_투수_단일_배열로_반환한다(KboGameStatus status) throws Exception {
        // given 경기 상태는 일정에서 확인하고 준비 중인 경기는 건너뛴다.
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        doReturn(List.of(
                buildScheduleGame("game-1", KboGameStatus.READY),
                buildScheduleGame("game-2", status)
        )).when(scheduleFetchService).fetch(TODAY);
        doReturn(buildGameRecord("78548", "63492")).when(gameRecordFetchService).fetch("game-2");

        // when & then 오늘의 선수 기록을 요청하면 두 번째 경기의 타자와 투수만 한 배열에 담긴다.
        mockMvc.perform(get("/api/player-records")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[0].gameId").value("game-2"))
                .andExpect(jsonPath("$.data[0].playerId").value(78548))
                .andExpect(jsonPath("$.data[0].playerType").value("BATTER"))
                .andExpect(jsonPath("$.data[0].pos").value("C"))
                .andExpect(jsonPath("$.data[0].ab").value(4))
                .andExpect(jsonPath("$.data[0].rbi").value(5))
                .andExpect(jsonPath("$.data[1].playerId").value(63492))
                .andExpect(jsonPath("$.data[1].playerType").value("PITCHER"))
                .andExpect(jsonPath("$.data[1].pos").value("P"))
                .andExpect(jsonPath("$.data[1].inn").value("6"))
                .andExpect(jsonPath("$.data[1].er").value(1));
        verify(scheduleFetchService).fetch(TODAY);
        verify(gameRecordFetchService).fetch("game-2");
        verifyNoMoreInteractions(scheduleFetchService, gameRecordFetchService);
    }

    /** 경기 전이거나 취소됐거나 상태를 모르는 경기의 기록은 요청하지 않는다. */
    @ParameterizedTest
    @EnumSource(value = KboGameStatus.class, names = {"READY", "CANCELED", "UNKNOWN"})
    void playerRecords는_표시할_경기가_없으면_빈_배열을_반환한다(KboGameStatus status) throws Exception {
        // given 오늘 일정에는 기록을 보여 줄 수 없는 경기만 있다.
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));
        given(scheduleFetchService.fetch(TODAY)).willReturn(List.of(buildScheduleGame("game-1", status)));

        // when & then 일정만 읽고 선수 기록 조회는 생략한다.
        mockMvc.perform(get("/api/player-records").cookie(cookie).with(trustedOrigin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());
        verify(scheduleFetchService).fetch(TODAY);
        verifyNoInteractions(gameRecordFetchService);
    }

    /** 내 선수 기록에는 같은 경기에 출전해도 내 명단에 없는 선수를 넣지 않는다. */
    @Test
    void 내_선수_조회는_전체_기록에서_요청한_선수만_반환한다() {
        // given 같은 경기에 출전한 두 선수 중 투수만 명단에 있다.
        given(scheduleFetchService.fetch(TODAY)).willReturn(List.of(buildScheduleGame("game-2", KboGameStatus.PLAYING)));
        given(gameRecordFetchService.fetch("game-2")).willReturn(buildGameRecord("78548", "63492"));

        // when 로스터 화면에서 투수 한 명의 기록을 요청한다.
        var records = gameService.findPlayerRecords(TODAY, Set.of(63492L));

        // then 타자 기록은 제외한다.
        assertThat(records).extracting(PlayerRecordResponse::getPlayerId).containsExactly(63492L);
    }

    /** 명단이 비어 있으면 화면에 보여 줄 기록이 없어 일정도 조회할 필요가 없다. */
    @Test
    void 내_선수_조회는_빈_명단이면_일정과_기록을_요청하지_않는다() {
        // when & then 선수 ID를 하나도 넘기지 않으면 외부 조회 없이 빈 목록을 반환한다.
        assertThat(gameService.findPlayerRecords(TODAY, Set.of())).isEmpty();
        verifyNoInteractions(scheduleFetchService, gameRecordFetchService);
    }

    /** 선수 코드를 읽지 못하면 명단에 있는 선수인지 판단할 수 없으므로 일부 기록만 반환하지 않는다. */
    @Test
    void 내_선수_조회는_잘못된_선수_코드가_있으면_실패한다() {
        // given 명단에 있는 타자의 기록 뒤에 숫자가 아닌 투수 코드가 나온다.
        given(scheduleFetchService.fetch(TODAY)).willReturn(List.of(buildScheduleGame("game-2", KboGameStatus.PLAYING)));
        given(gameRecordFetchService.fetch("game-2")).willReturn(buildGameRecord("78548", "bad"));

        // when & then 타자 한 명만 요청해도 투수 코드의 변환 오류를 숨기지 않는다.
        assertThatThrownBy(() -> gameService.findPlayerRecords(TODAY, Set.of(78548L)))
                .isExactlyInstanceOf(NumberFormatException.class);
    }

    /** 조회 DTO에서 선수 코드를 직접 읽다 실패하면 일부 선수만 응답하거나 정산 오류를 노출하지 않는다. */
    @ParameterizedTest
    @CsvSource({"'   ', 63492", "78548, '   '", "bad, 63492", "78548, bad"})
    void playerRecords는_선수_코드_변환에_실패하면_서버_오류를_반환한다(
            String batterCode, String pitcherCode) throws Exception {
        // given 진행 중인 경기에서 타자나 투수 한 명의 코드가 잘못됐다.
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        given(scheduleFetchService.fetch(TODAY)).willReturn(List.of(buildScheduleGame("game-2", KboGameStatus.PLAYING)));
        given(gameRecordFetchService.fetch("game-2")).willReturn(buildGameRecord(batterCode, pitcherCode));

        // when & then 숫자 변환 오류를 정산용 예외로 감싸지 않고 공통 서버 오류로 응답한다.
        mockMvc.perform(get("/api/player-records").cookie(accessTokenCookie(accessToken)).with(trustedOrigin()))
                .andExpect(status().isInternalServerError())
                .andExpect(result -> assertThat(result.getResolvedException()).isExactlyInstanceOf(NumberFormatException.class))
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("서버 오류가 발생했습니다."))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    private KboScheduleGame buildScheduleGame(String gameId, KboGameStatus status) {
        return KboScheduleGame.builder()
                .gameId(gameId)
                .startAt(LocalDateTime.of(2026, 4, 28, 18, 30))
                .status(status)
                .statusCode(status == KboGameStatus.PLAYING ? "STARTED" : "READY")
                .statusInfo(status == KboGameStatus.PLAYING ? "3회말" : "경기전")
                .homeTeamCode("KT")
                .homeTeamName("KT")
                .awayTeamCode("LG")
                .awayTeamName("LG")
                .build();
    }

    private KboGameRecord buildGameRecord(String batterCode, String pitcherCode) {
        return KboGameRecord.builder()
                .gameId("game-2")
                .status(KboGameStatus.PLAYING)
                .batterRecords(List.of(KboBatterRecord.builder()
                        .playerCode(batterCode)
                        .name("장성우")
                        .pos("C")
                        .ab(4)
                        .hit(3)
                        .rbi(5)
                        .run(3)
                        .bb(1)
                        .kk(0)
                        .hr(1)
                        .sb(0)
                        .build()))
                .pitcherRecords(List.of(KboPitcherRecord.builder()
                        .playerCode(pitcherCode)
                        .name("김광현")
                        .inn("6")
                        .hit(4)
                        .r(2)
                        .er(1)
                        .bb(1)
                        .kk(7)
                        .hr(0)
                        .bf(24)
                        .build()))
                .build();
    }

    private KboTeamRank buildTeamRank() {
        return KboTeamRank.builder()
                .ranking(1)
                .teamCode("KT")
                .teamName("KT")
                .teamShortName("KT")
                .gameCount(25)
                .winGameCount(17)
                .drawnGameCount(0)
                .loseGameCount(8)
                .winningRate(0.68)
                .gameBehind(0.0)
                .continuousGameResult("1승")
                .lastFiveGames("WWLLW")
                .nextScheduleGameId("20260428LGKT02026")
                .opposingTeamName("LG")
                .build();
    }

    private KboLiveGameState buildLiveState(String gameId) {
        return buildLiveState(gameId, KboGameStatus.PLAYING, "STARTED", "3회말", "3회말");
    }

    private KboLiveGameState buildReadyLiveState(String gameId) {
        return buildLiveState(gameId, KboGameStatus.READY, "READY", "경기전", "1회초");
    }

    private KboLiveGameState buildLiveState(
            String gameId,
            KboGameStatus status,
            String statusCode,
            String statusInfo,
            String currentInning) {
        return KboLiveGameState.builder()
                .gameId(gameId)
                .status(status)
                .statusCode(statusCode)
                .statusInfo(statusInfo)
                .currentInning(currentInning)
                .homeTeamScore(3)
                .awayTeamScore(4)
                .homeTeamCode("KT")
                .awayTeamCode("LG")
                .build();
    }

}
