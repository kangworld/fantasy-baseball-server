package com.kangworld.fantasybaseball.roster.api;

import static com.kangworld.fantasybaseball.support.AuthTestCookies.accessTokenCookie;
import static com.kangworld.fantasybaseball.support.AuthTestCookies.trustedOrigin;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.util.RawValue;
import com.kangworld.fantasybaseball.auth.token.JwtAccessTokenFactory;
import com.kangworld.fantasybaseball.common.date.DateIds;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameStatus;
import com.kangworld.fantasybaseball.external.kbo.model.KboScheduleGame;
import com.kangworld.fantasybaseball.external.kbo.service.KboScheduleFetchService;
import com.kangworld.fantasybaseball.game.service.GameService;
import com.kangworld.fantasybaseball.game.service.dto.PlayerRecordResponse;
import com.kangworld.fantasybaseball.player.dao.PlayerDao;
import com.kangworld.fantasybaseball.player.model.Player;
import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerProfile;
import com.kangworld.fantasybaseball.player.model.PlayerStatus;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PlayerProfilePointDao;
import com.kangworld.rediscore.lock.RedisLock;
import com.kangworld.rediscore.lock.RedisLockManager;

import jakarta.servlet.http.Cookie;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class RosterControllerTest {

    private static final int FIRST_PITCHER = 0;
    private static final int CATCHER = 5;
    private static final int DESIGNATED_HITTER = 13;
    private static final ZoneId SEOUL_ZONE_ID = ZoneId.of("Asia/Seoul");
    private static final LocalDate ROSTER_DATE = LocalDate.of(2026, 5, 4);
    private static final LocalDateTime ROSTER_NOW = LocalDateTime.of(2026, 5, 4, 12, 0);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PlayerDao playerDao;

    @Autowired
    private PlayerProfilePointDao playerProfilePointDao;

    @Autowired
    private JwtAccessTokenFactory jwtAccessTokenFactory;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private RedisLockManager redisLockManager;

    @MockitoBean
    private Clock clock;

    @MockitoBean
    private GameService gameService;

    @MockitoBean
    private KboScheduleFetchService scheduleFetchService;

    @BeforeEach
    void setUp() {
        // 이전 테스트의 트랜잭션이 Mockito 초기화 뒤에 끝나면 잠금 해제 기록이 남는다.
        clearInvocations(redisLockManager);
        given(clock.instant()).willReturn(Instant.parse("2026-05-04T03:00:00Z"));
        given(clock.getZone()).willReturn(SEOUL_ZONE_ID);
        given(redisLockManager.acquire(eq("roster"), eq(3L), any()))
                .willReturn(new RedisLock("fantasy-baseball::roster-1", "token"));
        given(scheduleFetchService.fetchFresh(ROSTER_DATE)).willReturn(List.of());
    }

    /** 인증 정보가 없는 요청에는 회원의 로스터를 노출하지 않는다. */
    @Test
    void rosters_me는_accessToken이_없으면_401을_반환한다() throws Exception {
        // given
        String requestBody = objectMapper.writeValueAsString(rosterRequest(defaultPlayerIds()));

        // when then
        mockMvc.perform(post("/api/rosters/me")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.status").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("로그인이 필요합니다."))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    /** 다른 요청이 잠금을 잡고 있으면 등록과 수정 모두 잠시 뒤 다시 요청하도록 안내한다. */
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT"})
    void rosters_me는_같은_회원의_저장이_진행_중이면_409를_반환한다(String method) throws Exception {
        // given 명단 유무를 확인하기 전에 회원 잠금을 얻지 못한다.
        given(redisLockManager.acquire("roster", 3L, 1L)).willReturn(null);
        Cookie cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));
        var request = method.equals("POST") ? post("/api/rosters/me") : put("/api/rosters/me");

        // when & then 버전 충돌과 구분해 재시도를 안내하고 외부 일정 조회는 생략한다.
        mockMvc.perform(request.cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(defaultPlayerIds(), 0)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("다른 요청에서 로스터를 저장하고 있습니다. 잠시 뒤 다시 시도해 주세요."))
                .andExpect(jsonPath("$.data").doesNotExist());
        verifyNoInteractions(scheduleFetchService);
    }

    /** Redis에 연결하지 못한 경우에는 다른 요청이 명단을 쓰고 있다고 단정할 수 없다. */
    @Test
    void rosters_me는_Redis_연결_실패를_서버_오류로_알린다() throws Exception {
        // given 잠금을 얻는 단계에서 연결이 끊긴다.
        given(redisLockManager.acquire("roster", 3L, 1L)).willThrow(new RedisConnectionFailureException("연결 실패"));
        Cookie cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));

        // when & then 내부 접속 오류를 노출하지 않고 저장을 중단한다.
        mockMvc.perform(post("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(defaultPlayerIds(), 0)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("서버 오류가 발생했습니다."))
                .andExpect(jsonPath("$.data").doesNotExist());
        verifyNoInteractions(scheduleFetchService);
    }

    /** 허용하지 않은 출처에서 보낸 요청은 쿠키가 있어도 거절한다. */
    @Test
    void rosters_me는_허용되지_않은_referer이면_403을_반환한다() throws Exception {
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        String requestBody = objectMapper.writeValueAsString(rosterRequest(defaultPlayerIds()));

        mockMvc.perform(post("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken))
                        .header(HttpHeaders.REFERER, "https://evil.example.com/rosters")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(jsonPath("$.message").value("허용되지 않은 요청 출처입니다."));
    }

    /** 화면에서 제출 가능한 명단을 구성하도록 비용 한도와 포지션별 정원을 제공한다. */
    @Test
    void rosters_config는_라인업_보드_구성에_필요한_로스터_규칙을_반환한다() throws Exception {
        // when then
        mockMvc.perform(get("/api/rosters/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.slotCount").doesNotExist())
                .andExpect(jsonPath("$.data.costLimit").value(40))
                .andExpect(jsonPath("$.data.positions.length()").value(10))
                .andExpect(jsonPath("$.data.positions[*].rosterPosition",
                        contains("P", "C", "B1", "B2", "B3", "SS", "LF", "CF", "RF", "DH")))
                .andExpect(jsonPath("$.data.positions[*].count",
                        contains(5, 1, 1, 1, 1, 1, 1, 1, 1, 1)));
    }

    private static List<String> malformedBodies() {
        return List.of(
                "{\"players\":null}",
                "{\"players\":[]}",
                "{\"players\":[null]}",
                "{\"players\":[{}]}",
                "{\"players\":[{\"rosterPosition\":\"P\",\"positionOrder\":0,\"playerId\":1}]}",
                "{\"players\":[{\"rosterPosition\":\"P\",\"positionOrder\":1,\"playerId\":0}]}",
                "{\"version\":-1,\"players\":[{\"rosterPosition\":\"P\",\"positionOrder\":1,\"playerId\":1}]}",
                "{\"players\":[{\"rosterPosition\":\"INVALID\",\"positionOrder\":1,\"playerId\":1}]}",
                "{\"players\":[");
    }

    /** 등록할 명단이 비었거나 요청값이 잘못되면 회원 잠금을 잡기 전에 거절한다. */
    @ParameterizedTest
    @MethodSource("malformedBodies")
    void rosters_me는_잘못된_등록_요청을_편성_검사_전에_거절한다(String body) throws Exception {
        assertMalformedBodyRejected(post("/api/rosters/me"), body);
    }

    /** 수정할 명단이 없어도 요청 본문에 오류가 있으면 404보다 400을 먼저 반환한다. */
    @ParameterizedTest
    @MethodSource("malformedBodies")
    void rosters_me는_잘못된_수정_요청을_명단_조회_전에_거절한다(String body) throws Exception {
        assertMalformedBodyRejected(put("/api/rosters/me"), body);
    }

    private void assertMalformedBodyRejected(MockHttpServletRequestBuilder request, String body) throws Exception {
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));
        mockMvc.perform(request.cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.message", not(containsString("INVALID"))))
                .andExpect(jsonPath("$.data").doesNotExist());
        verifyNoInteractions(redisLockManager, scheduleFetchService);
    }

    private static List<Arguments> invalidRosterFields() {
        return List.of(
                Arguments.of("rosterPosition", "0"),
                Arguments.of("rosterPosition", "\"0\""),
                Arguments.of("positionOrder", "1.9"),
                Arguments.of("positionOrder", "1e0"),
                Arguments.of("positionOrder", "2147483648"),
                Arguments.of("playerId", "106.9"),
                Arguments.of("playerId", "106e0"),
                Arguments.of("playerId", "9223372036854775808"),
                Arguments.of("version", "0.9"),
                Arguments.of("version", "0e0"),
                Arguments.of("version", "9223372036854775808"),
                Arguments.of("version", "\"\""),
                Arguments.of("version", "\"   \""));
    }

    /** 포지션이나 정수 표기가 잘못된 등록 요청은 선수나 자리를 임의로 바꾸지 않고 거절한다. */
    @ParameterizedTest
    @MethodSource("invalidRosterFields")
    void rosters_me는_표기가_잘못된_등록_요청을_잠금_전에_거절한다(String field, String value) throws Exception {
        insertRosterPlayers(defaultPlayerIds());
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));
        String body = requestWithRawField(field, value);

        mockMvc.perform(post("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("요청 본문의 형식이 올바르지 않습니다."))
                .andExpect(jsonPath("$.data").doesNotExist());
        verifyNoInteractions(redisLockManager, scheduleFetchService);
    }

    /** 잘못된 값을 자동으로 변환해 수정하면 기존 선수 14명이 모두 바뀔 수 있다. */
    @ParameterizedTest
    @MethodSource("invalidRosterFields")
    void rosters_me는_표기가_잘못된_수정을_잠금_전에_거절하고_명단과_버전을_유지한다(
            String field, String value) throws Exception {
        insertRosterPlayers(defaultPlayerIds());
        var cookie = registerReplacementLineup();
        String body = requestWithRawField(field, value);
        clearInvocations(redisLockManager, scheduleFetchService);

        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("요청 본문의 형식이 올바르지 않습니다."))
                .andExpect(jsonPath("$.data").doesNotExist());

        verifyNoInteractions(redisLockManager, scheduleFetchService);
        assertReplacementLineupUnchanged(cookie);
    }

    private String requestWithRawField(String field, String value) {
        ObjectNode body = objectMapper.valueToTree(rosterRequest(defaultPlayerIds()));
        body.put("version", 0);
        // 지수 표기와 문자열 따옴표를 보존하려고 한 필드만 원문 그대로 넣는다.
        ObjectNode target = field.equals("version") ? body : (ObjectNode) body.path("players").get(CATCHER);
        target.putRawValue(field, new RawValue(value));

        return body.toString();
    }

    private Cookie registerReplacementLineup() throws Exception {
        insertRosterPlayers(replacementPlayerIds());
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));
        mockMvc.perform(post("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(replacementPlayerIds(), 0)))
                .andExpect(status().isCreated());

        return cookie;
    }

    private void assertReplacementLineupUnchanged(Cookie cookie) throws Exception {
        mockMvc.perform(get("/api/rosters/me").cookie(cookie).param("date", ROSTER_DATE.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(0))
                .andExpect(jsonPath("$.data.players[*].playerId", contains(
                        201, 202, 203, 204, 205, 206, 207, 208, 209, 210, 211, 212, 213, 214)));
    }

    /** 정수 문자열의 앞뒤 공백은 허용하되 문자열로 보낸 버전도 충돌 검사에 써야 한다. */
    @Test
    void rosters_me는_공백이_있는_정수_문자열을_읽고_이전_버전의_수정을_거절한다() throws Exception {
        // given 첫 투수의 순번과 ID를 문자열로 보낸다.
        insertRosterPlayers(defaultPlayerIds());
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));
        ObjectNode body = objectMapper.valueToTree(rosterRequest(defaultPlayerIds()));
        ObjectNode firstPitcher = (ObjectNode) body.path("players").get(FIRST_PITCHER);
        firstPitcher.put("positionOrder", " 1 ").put("playerId", " 101 ");
        body.put("version", " 0 ");

        // when 등록과 첫 수정에는 버전 0을 쓸 수 있다.
        mockMvc.perform(post("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.players[0].playerId").value(101))
                .andExpect(jsonPath("$.data.players[0].positionOrder").value(1));
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1));

        // then 같은 요청을 다시 보내면 이미 쓴 버전이므로 거절한다.
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isConflict());
    }

    /** 버전을 생략하거나 null로 보내는 구버전 클라이언트도 최초 수정 이후 계속 저장할 수 있다. */
    @Test
    void rosters_me는_버전을_생략하거나_null로_보내면_저장된_버전을_이어_쓴다() throws Exception {
        // given 최초 저장 버전은 0이다.
        insertRosterPlayers(defaultPlayerIds());
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));
        ObjectNode body = objectMapper.valueToTree(rosterRequest(defaultPlayerIds()));
        body.putNull("version");
        mockMvc.perform(post("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.version").value(0));

        // when 첫 수정으로 버전을 1까지 올린다.
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(defaultPlayerIds(), 0)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1));

        // then null과 생략 모두 최신 버전을 기준으로 한 번씩 갱신한다.
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(2));
        body.remove("version");
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(3));
    }

    /** 유효한 명단을 제출하면 경기일과 14명의 배치가 응답에 담긴다. */
    @Test
    void rosters_me는_로스터를_제출한다() throws Exception {
        // given
        insertRosterPlayers(defaultPlayerIds());
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        String requestBody = objectMapper.writeValueAsString(rosterRequest(defaultPlayerIds()));

        // when then
        mockMvc.perform(post("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value(201))
                .andExpect(jsonPath("$.message").value("로스터 제출이 완료되었습니다."))
                .andExpect(jsonPath("$.data.date").value(ROSTER_DATE.toString()))
                .andExpect(jsonPath("$.data.players.length()").value(14))
                .andExpect(jsonPath("$.data.players[0].rosterPosition").value("P"))
                .andExpect(jsonPath("$.data.players[0].positionOrder").value(1))
                .andExpect(jsonPath("$.data.players[0].playerId").value(101));
    }

    /** 제출한 명단을 같은 날짜로 다시 조회했을 때 선수 배치가 유지돼야 한다. */
    @Test
    void rosters_me는_제출한_로스터를_조회한다() throws Exception {
        // given
        insertRosterPlayers(defaultPlayerIds());
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        String requestBody = objectMapper.writeValueAsString(rosterRequest(defaultPlayerIds()));
        mockMvc.perform(post("/api/rosters/me")
                .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody));

        // when then
        mockMvc.perform(get("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .param("date", ROSTER_DATE.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.date").value(ROSTER_DATE.toString()))
                .andExpect(jsonPath("$.data.players.length()").value(14));
    }

    /** 조회 날짜를 해석할 수 없으면 입력값을 응답에 넣지 않고 400을 반환한다. */
    @ParameterizedTest
    @ValueSource(strings = {"invalid-date", "2026-02-29"})
    void rosters_me는_잘못된_조회_날짜를_노출하지_않고_거절한다(String date) throws Exception {
        // given 인증을 통과한 회원이 형식에 맞지 않거나 달력에 없는 날짜를 보낸다.
        Cookie cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));

        // when
        var result = mockMvc.perform(get("/api/rosters/me").cookie(cookie).param("date", date));

        // then 오류 응답 어디에도 원래 입력값이 남지 않아야 한다.
        result.andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.status").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("요청값의 형식이 올바르지 않습니다."))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(content().string(not(containsString(date))));
    }

    /** 미제출 상태를 빈 명단과 구분할 수 있도록 로스터를 null로 반환한다. */
    @Test
    void rosters_me는_로스터가_없으면_data_null을_반환한다() throws Exception {
        // given
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");

        // when then
        mockMvc.perform(get("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .param("date", ROSTER_DATE.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    /** 내 선수 기록을 조회할 때는 제출한 명단의 선수 ID로 조회 범위를 한정한다. */
    @Test
    void rosters_me_playerRecords는_제출_로스터_선수들의_기록을_반환한다() throws Exception {
        // given 오늘 명단을 제출하고 같은 날짜와 선수 14명으로 조회할 때만 경기 기록을 돌려준다.
        List<Long> playerIds = defaultPlayerIds();
        insertRosterPlayers(playerIds);
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        String requestBody = objectMapper.writeValueAsString(rosterRequest(playerIds));
        mockMvc.perform(post("/api/rosters/me")
                .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
                .andExpect(status().isCreated());
        given(gameService.findPlayerRecords(ROSTER_DATE, Set.copyOf(playerIds)))
                .willReturn(List.of(buildPlayerRecord(101L)));

        // when & then 경기에 출전한 선수 한 명만 응답에 담는다.
        mockMvc.perform(get("/api/rosters/me/player-records")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].playerId").value(101))
                .andExpect(jsonPath("$.data[0].playerType").value("BATTER"));
    }

    /** 명단이 없으면 외부 기록을 조회하지 않고 빈 목록을 반환한다. */
    @Test
    void rosters_me_playerRecords는_제출_로스터가_없으면_빈_배열을_반환한다() throws Exception {
        // given
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");

        // when then
        mockMvc.perform(get("/api/rosters/me/player-records")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(0));

        verifyNoInteractions(gameService);
    }

    /** 새 명단으로 교체하면 이전 선수가 남아 있지 않아야 한다. */
    @Test
    void rosters_me는_기존_로스터를_전체_교체한다() throws Exception {
        // given
        List<Long> firstPlayerIds = defaultPlayerIds();
        List<Long> secondPlayerIds = replacementPlayerIds();
        insertRosterPlayers(firstPlayerIds);
        insertRosterPlayers(secondPlayerIds);

        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        mockMvc.perform(post("/api/rosters/me")
                .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(rosterRequest(firstPlayerIds))));

        // when then
        mockMvc.perform(put("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(rosterRequest(secondPlayerIds))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("로스터 수정이 완료되었습니다."))
                .andExpect(jsonPath("$.data.players[0].playerId").value(201));
    }

    /** 오래된 버전으로 저장하면 409를 반환하고 먼저 저장한 로스터를 보존한다. */
    @Test
    void rosters_me는_오래된_버전의_수정을_거절하고_먼저_저장한_명단을_유지한다() throws Exception {
        List<Long> original = defaultPlayerIds();
        List<Long> changed = replacementPlayerIds();
        insertRosterPlayers(original);
        insertRosterPlayers(changed);
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));

        mockMvc.perform(post("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(rosterRequest(original))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.version").value(0));

        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(changed, 0)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1));

        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(original, 0)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("로스터가 이미 수정되었습니다. 최신 로스터를 다시 조회해 주세요."));

        mockMvc.perform(get("/api/rosters/me").cookie(cookie).param("date", ROSTER_DATE.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.players[0].playerId").value(201));

        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(original, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(2));
    }

    /** 아직 명단을 제출하지 않았더라도 중복 선수 오류가 명단 조회보다 우선한다. */
    @Test
    void rosters_me는_수정할_명단이_없어도_선수_중복을_먼저_알린다() throws Exception {
        // given 등록된 명단 없이 같은 선수를 투수와 지명타자 자리에 넣는다.
        List<Long> players = defaultPlayerIds();
        players.set(DESIGNATED_HITTER, players.get(FIRST_PITCHER));
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));

        // when & then 명단을 찾을 수 없다는 응답 대신 중복 사유를 돌려준다.
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(players, 0)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("같은 선수는 중복 등록할 수 없습니다."));

        verifyNoInteractions(scheduleFetchService);
    }

    /** 포지션이 맞지 않는 수정 요청은 거절하고 기존 명단과 버전을 보존한다. */
    @Test
    void rosters_me는_포지션이_잘못된_수정을_거절하고_명단과_버전을_유지한다() throws Exception {
        // given 정상 명단을 등록한 뒤 포수와 지명타자의 자리를 바꾼다.
        List<Long> players = defaultPlayerIds();
        insertRosterPlayers(players);
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));
        mockMvc.perform(post("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(players, 0)))
                .andExpect(status().isCreated());

        List<Long> changed = new ArrayList<>(players);
        Collections.swap(changed, CATCHER, DESIGNATED_HITTER);

        // when 지명타자를 포수 자리에 넣으면 편성 오류가 발생한다.
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(changed, 0)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("로스터 포지션에 등록할 수 없는 선수 포지션입니다."));

        // then 재조회하면 처음 등록한 두 선수가 제자리에 있어야 한다.
        mockMvc.perform(get("/api/rosters/me").cookie(cookie).param("date", ROSTER_DATE.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(0))
                .andExpect(jsonPath("$.data.players[%d].playerId", CATCHER)
                        .value(players.get(CATCHER).intValue()))
                .andExpect(jsonPath("$.data.players[%d].playerId", DESIGNATED_HITTER)
                        .value(players.get(DESIGNATED_HITTER).intValue()));
    }

    private String versionedRequest(List<Long> playerIds, long version) throws Exception {
        Map<String, Object> request = new HashMap<>(rosterRequest(playerIds));
        request.put("version", version);

        return objectMapper.writeValueAsString(request);
    }

    /** 한 선수가 두 자리를 차지하면 포지션 검사보다 선수 중복 오류가 우선이다. */
    @Test
    void rosters_me는_중복_선수를_거절한다() throws Exception {
        // given
        insertRosterPlayers(defaultPlayerIds());
        List<Long> playerIds = defaultPlayerIds();
        playerIds.set(DESIGNATED_HITTER, playerIds.get(FIRST_PITCHER));

        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        String requestBody = objectMapper.writeValueAsString(rosterRequest(playerIds));

        // when then
        mockMvc.perform(post("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.status").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("같은 선수는 중복 등록할 수 없습니다."))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    /** 당일 선수 비용의 합이 한도를 넘으면 명단을 등록할 수 없다. */
    @Test
    void rosters_me는_비용_제한을_초과하면_거절한다() throws Exception {
        // given
        insertRosterPlayers(defaultPlayerIds(), 3);

        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        String requestBody = objectMapper.writeValueAsString(rosterRequest(defaultPlayerIds()));

        // when then
        mockMvc.perform(post("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("로스터 비용 제한을 초과했습니다."));
    }

    /** 포수와 투수의 자리를 바꿔 보내도 선수 유형 검사를 우회할 수 없다. */
    @Test
    void rosters_me는_라인업_칸에_맞지_않는_선수를_거절한다() throws Exception {
        // given
        insertRosterPlayers(defaultPlayerIds());
        List<Long> playerIds = defaultPlayerIds();
        Collections.swap(playerIds, FIRST_PITCHER, CATCHER);

        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        String requestBody = objectMapper.writeValueAsString(rosterRequest(playerIds));

        // when then
        mockMvc.perform(post("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("로스터 포지션에 등록할 수 없는 선수 유형입니다."));
    }

    /** 이미 명단을 냈다면 새 선수의 당일 프로필이 없어도 중복 제출을 먼저 알린다. */
    @Test
    void rosters_me는_새_선수의_프로필_오류보다_재등록_충돌을_먼저_알린다() throws Exception {
        var cookie = registerReplacementLineup();
        playerDao.upsertAll(rosterPlayers(defaultPlayerIds()));
        clearInvocations(scheduleFetchService);

        mockMvc.perform(post("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(defaultPlayerIds(), 0)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("이미 제출된 로스터가 있습니다."));

        verifyNoInteractions(scheduleFetchService);
        assertReplacementLineupUnchanged(cookie);
    }

    /** 등록 전에 수정하면 선수 프로필을 확인하기 전에 수정할 명단이 없다고 알려야 한다. */
    @Test
    void rosters_me는_선수의_프로필_오류보다_수정할_명단이_없음을_먼저_알린다() throws Exception {
        playerDao.upsertAll(rosterPlayers(defaultPlayerIds()));
        var cookie = accessTokenCookie(jwtAccessTokenFactory.create(1L, "USER"));

        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(defaultPlayerIds(), 0)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("수정할 로스터가 없습니다."));

        verifyNoInteractions(scheduleFetchService);
        mockMvc.perform(get("/api/rosters/me").cookie(cookie).param("date", ROSTER_DATE.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    private static List<RuntimeException> scheduleFailures() {
        return List.of(
                new IllegalStateException("일정 누락"),
                new DateTimeParseException("시작 시각 오류", "invalid", 0),
                new RestClientException("일정 조회 실패"));
    }

    /** 일정을 확인할 수 없으면 잠긴 선수를 교체할 위험이 있어 기존 명단과 버전을 유지한다. */
    @ParameterizedTest
    @MethodSource("scheduleFailures")
    void rosters_me는_수정할_때_일정_조회에_실패하면_503을_반환하고_기존_명단을_유지한다(
            RuntimeException failure) throws Exception {
        // given 최초 등록에 성공한 뒤 수정할 때만 일정 조회가 실패한다.
        insertRosterPlayers(defaultPlayerIds());
        var cookie = registerReplacementLineup();
        given(scheduleFetchService.fetchFresh(ROSTER_DATE)).willThrow(failure);

        // when & then 명단 전체를 교체해도 일정 장애의 세부 내용은 응답에 넣지 않는다.
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(defaultPlayerIds(), 0)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.message").value("경기 일정을 확인할 수 없습니다. 잠시 뒤 다시 시도해 주세요."));

        assertReplacementLineupUnchanged(cookie);
    }

    /** 일정 조회에 실패하면 로스터 제출을 거절하고, 로스터가 저장되지 않아야 한다. */
    @Test
    void rosters_me는_일정_조회에_실패하면_제출을_저장하지_않는다() throws Exception {
        insertRosterPlayers(defaultPlayerIds());
        given(scheduleFetchService.fetchFresh(ROSTER_DATE)).willThrow(new IllegalStateException("일정 누락"));
        String token = jwtAccessTokenFactory.create(1L, "USER");
        String body = objectMapper.writeValueAsString(rosterRequest(defaultPlayerIds()));

        mockMvc.perform(post("/api/rosters/me")
                        .cookie(accessTokenCookie(token)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isServiceUnavailable());
        mockMvc.perform(get("/api/rosters/me")
                        .cookie(accessTokenCookie(token)).param("date", ROSTER_DATE.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    /** 더블헤더 첫 경기가 예정보다 일찍 시작하면 해당 팀 선수를 추가할 수 없다. */
    @Test
    void rosters_me는_더블헤더_첫_경기가_예정보다_먼저_시작하면_제출을_막는다() throws Exception {
        insertRosterPlayers(defaultPlayerIds());
        given(scheduleFetchService.fetchFresh(ROSTER_DATE)).willReturn(List.of(
                scheduleGame("game-1", ROSTER_NOW.plusMinutes(10), "LG", "HH", KboGameStatus.PLAYING),
                scheduleGame("game-2", ROSTER_NOW.plusHours(3), "LG", "HH", KboGameStatus.READY)
        ));
        String token = jwtAccessTokenFactory.create(1L, "USER");

        mockMvc.perform(post("/api/rosters/me")
                        .cookie(accessTokenCookie(token)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(rosterRequest(defaultPlayerIds()))))
                .andExpect(status().isBadRequest());
    }

    /** 로스터 제출은 예정 시각이 바뀐 최신 일정을 기준으로 판단한다. */
    @Test
    void rosters_me는_갱신된_시작_시각을_기준으로_제출을_판단한다() throws Exception {
        insertRosterPlayers(defaultPlayerIds());
        given(scheduleFetchService.fetch(ROSTER_DATE)).willReturn(List.of(
                scheduleGame("game-1", ROSTER_NOW.plusHours(2), "LG", "HH", KboGameStatus.READY)
        ));
        given(scheduleFetchService.fetchFresh(ROSTER_DATE)).willReturn(List.of(
                scheduleGame("game-1", ROSTER_NOW, "LG", "HH", KboGameStatus.READY)
        ));
        String token = jwtAccessTokenFactory.create(1L, "USER");

        mockMvc.perform(post("/api/rosters/me")
                        .cookie(accessTokenCookie(token)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(rosterRequest(defaultPlayerIds()))))
                .andExpect(status().isBadRequest());
    }

    /** 경기가 시작된 팀의 선수를 뒤늦게 명단에 추가할 수 없다. */
    @Test
    void rosters_me는_이미_시작한_경기의_선수를_제출할_수_없다() throws Exception {
        // given
        insertRosterPlayers(defaultPlayerIds());
        givenStartedSchedule("LG", "HH");
        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        String requestBody = objectMapper.writeValueAsString(rosterRequest(defaultPlayerIds()));

        // when then
        mockMvc.perform(post("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.status").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    /** 잠긴 선수를 그대로 두면 아직 경기 전인 선수는 교체할 수 있다. */
    @Test
    void rosters_me는_이미_시작한_경기의_선수가_그대로_남아있으면_수정한다() throws Exception {
        // given
        List<Long> firstPlayerIds = defaultPlayerIds();
        List<Long> secondPlayerIds = replacementPlayerIds();
        secondPlayerIds.set(FIRST_PITCHER, firstPlayerIds.get(FIRST_PITCHER));

        insertRosterPlayers(firstPlayerIds);
        insertRosterPlayers(replacementPlayerIds());

        String accessToken = jwtAccessTokenFactory.create(1L, "USER");
        mockMvc.perform(post("/api/rosters/me")
                .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(rosterRequest(firstPlayerIds))));

        givenStartedSchedule("LG", "HH");

        // when then
        mockMvc.perform(put("/api/rosters/me")
                        .cookie(accessTokenCookie(accessToken)).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(rosterRequest(secondPlayerIds))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.players[0].playerId").value(101))
                .andExpect(jsonPath("$.data.players[1].playerId").value(202));
    }

    /** 경기 시작 후에도 잠금 대상인 선수를 그대로 두면 투수 순번은 바꿀 수 있다. */
    @Test
    void rosters_me는_잠긴_원정팀_투수의_순번_변경을_허용한다() throws Exception {
        // given 원정팀 LG의 첫 투수만 잠겼다.
        var cookie = registerReplacementLineup();
        givenStartedSchedule("HH", "LG");
        var reordered = replacementPlayerIds();
        Collections.swap(reordered, FIRST_PITCHER, 1);

        // when 잠긴 투수를 두 번째 자리에 배치한다.
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(reordered, 0)))
                .andExpect(status().isOk());

        // then 새 순번과 버전을 함께 저장한다.
        mockMvc.perform(get("/api/rosters/me").cookie(cookie).param("date", ROSTER_DATE.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.players[*].playerId", contains(
                        202, 201, 203, 204, 205, 206, 207, 208, 209, 210, 211, 212, 213, 214)));
    }

    /** 경기가 시작되면 같은 팀의 다른 투수로 바꿔도 잠긴 선수 수가 같다는 이유로 허용하면 안 된다. */
    @Test
    void rosters_me는_이미_시작한_경기의_선수를_교체하면_거절한다() throws Exception {
        // given 기존 투수와 새 투수는 모두 경기를 시작한 원정팀 LG 소속이다.
        insertRosterPlayers(defaultPlayerIds());
        var cookie = registerReplacementLineup();
        var movedPlayerIds = replacementPlayerIds();
        movedPlayerIds.set(FIRST_PITCHER, defaultPlayerIds().get(FIRST_PITCHER));
        givenStartedSchedule("HH", "LG");

        // when 첫 투수 한 명만 교체한다.
        mockMvc.perform(put("/api/rosters/me").cookie(cookie).with(trustedOrigin())
                        .contentType(MediaType.APPLICATION_JSON).content(versionedRequest(movedPlayerIds, 0)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.status").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("이미 시작한 경기의 선수는 변경할 수 없습니다."))
                .andExpect(jsonPath("$.data").doesNotExist());

        // then 거절된 수정은 버전과 선수 14명 모두에 영향을 주지 않는다.
        assertReplacementLineupUnchanged(cookie);
    }

    private Map<String, Object> rosterRequest(List<Long> playerIds) {
        List<Map<String, Object>> players = IntStream.range(0, playerIds.size())
                .mapToObj(index -> Map.<String, Object>of(
                        "rosterPosition", rosterPosition(index).name(),
                        "positionOrder", positionOrder(index),
                        "playerId", playerIds.get(index)
                ))
                .toList();

        return Map.of(
                "players", players
        );
    }

    private void insertRosterPlayers(List<Long> playerIds) {
        insertRosterPlayers(playerIds, 1);
    }

    private void insertRosterPlayers(List<Long> playerIds, int cost) {
        playerDao.upsertAll(rosterPlayers(playerIds));
        playerProfilePointDao.insertAll(playerIds.stream().map(playerId -> PlayerProfile.builder()
                .dateId(DateIds.from(ROSTER_DATE))
                .playerId(playerId)
                .cost(cost)
                .createdAt(ROSTER_NOW)
                .updatedAt(ROSTER_NOW)
                .build()).toList());
    }

    private List<Player> rosterPlayers(List<Long> playerIds) {
        List<Player> players = new ArrayList<>();
        for (int index = 0; index < playerIds.size(); index++) {
            long playerId = playerIds.get(index);
            PlayerPosition position = rosterPosition(index);
            players.add(Player.builder()
                    .id(playerId)
                    .name("선수" + playerId)
                    .type(position == PlayerPosition.P ? PlayerType.PITCHER : PlayerType.BATTER)
                    .position(position)
                    .teamCode(index == FIRST_PITCHER ? "LG" : "KT")
                    .status(PlayerStatus.ACTIVE)
                    .teamUpdatedAt(ROSTER_NOW)
                    .createdAt(ROSTER_NOW)
                    .updatedAt(ROSTER_NOW)
                    .build());
        }

        return players;
    }

    private PlayerPosition rosterPosition(int index) {
        if (index < CATCHER)
            return PlayerPosition.P;

        return List.of(
                PlayerPosition.C,
                PlayerPosition.B1,
                PlayerPosition.B2,
                PlayerPosition.B3,
                PlayerPosition.SS,
                PlayerPosition.LF,
                PlayerPosition.CF,
                PlayerPosition.RF,
                PlayerPosition.DH
        ).get(index - CATCHER);
    }

    private int positionOrder(int index) {
        if (index < CATCHER)
            return index + 1;

        return 1;
    }

    private void givenStartedSchedule(String homeTeamCode, String awayTeamCode) {
        given(scheduleFetchService.fetchFresh(ROSTER_DATE)).willReturn(List.of(
                scheduleGame("game-1", ROSTER_NOW.minusMinutes(10), homeTeamCode, awayTeamCode, KboGameStatus.PLAYING)
        ));
    }

    private KboScheduleGame scheduleGame(
            String gameId, LocalDateTime startAt, String homeTeamCode, String awayTeamCode, KboGameStatus status) {
        return KboScheduleGame.builder()
                .gameId(gameId)
                .startAt(startAt)
                .homeTeamCode(homeTeamCode)
                .awayTeamCode(awayTeamCode)
                .status(status)
                .build();
    }

    private PlayerRecordResponse buildPlayerRecord(long playerId) {

        return PlayerRecordResponse.builder()
                .gameId("game-1")
                .playerId(playerId)
                .name("선수" + playerId)
                .playerType(PlayerType.BATTER)
                .pos("C")
                .ab(4)
                .hit(2)
                .build();
    }

    private List<Long> defaultPlayerIds() {
        return new ArrayList<>(List.of(101L, 102L, 103L, 104L, 105L, 106L, 107L, 108L, 109L, 110L, 111L, 112L, 113L, 114L));
    }

    private List<Long> replacementPlayerIds() {
        return new ArrayList<>(List.of(201L, 202L, 203L, 204L, 205L, 206L, 207L, 208L, 209L, 210L, 211L, 212L, 213L, 214L));
    }

}
