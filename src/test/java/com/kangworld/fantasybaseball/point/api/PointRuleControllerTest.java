package com.kangworld.fantasybaseball.point.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.point.dao.PointRuleDao;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class PointRuleControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private NamedParameterJdbcTemplate namedParameterJdbcTemplate;

    @Autowired
    private PointRuleDao pointRuleDao;

    /** 비로그인 사용자도 타자와 투수의 활성 배점을 기록 코드순으로 볼 수 있다. */
    @Test
    void findAll은_인증없이_active_규칙을_타자와_투수로_묶어_반환한다() throws Exception {
        // when & then 배점표에 표시하는 순서는 enum 선언 순서와 다르다.
        mockMvc.perform(get("/api/point-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.batter[*].recordCode", contains(
                        "BAT_2B", "BAT_3B", "BAT_BB", "BAT_CS", "BAT_GDP", "BAT_HBP", "BAT_HIT", "BAT_HR",
                        "BAT_RBI", "BAT_RUN", "BAT_RUNNER_OUT", "BAT_SB", "BAT_SF", "BAT_SH", "BAT_SO")))
                .andExpect(jsonPath("$.data.pitcher[*].recordCode", contains(
                        "PIT_BB", "PIT_BK", "PIT_ER", "PIT_HBP", "PIT_HIT", "PIT_HOLD", "PIT_HR", "PIT_LOSS",
                        "PIT_OUT", "PIT_QS", "PIT_QSP", "PIT_SAVE", "PIT_SO", "PIT_WIN", "PIT_WP")))
                .andExpect(jsonPath("$.data.batter[0].point").value(2))
                .andExpect(jsonPath("$.data.batter[0].description").value("2루타 추가"))
                .andExpect(jsonPath("$.data.pitcher[0].point").value(-1))
                .andExpect(jsonPath("$.data.pitcher[0].description").value("볼넷 허용"))
                .andExpect(jsonPath("$.data.batter[0].playerType").doesNotExist())
                .andExpect(jsonPath("$.data.batter[0].active").doesNotExist());
    }

    /** 운영자가 비활성화한 규칙은 다음 조회부터 배점표에서 빠져야 한다. */
    @Test
    void findAll은_규칙_활성상태_변경을_다음_조회에_즉시_반영한다() throws Exception {
        // given 안타 규칙은 처음에는 활성 상태다.
        mockMvc.perform(get("/api/point-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batter[*].recordCode", hasItem("BAT_HIT")));

        // when 규칙 변경 API가 없어 테스트 트랜잭션에서만 안타 배점을 끈다.
        namedParameterJdbcTemplate.update(
                "update point_rule set active = false where record_code = :recordCode",
                Map.of("recordCode", "BAT_HIT")
        );

        // then 안타 규칙만 제외하고 투수 배점은 그대로 둔다.
        mockMvc.perform(get("/api/point-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batter.length()").value(14))
                .andExpect(jsonPath("$.data.pitcher.length()").value(15))
                .andExpect(jsonPath("$.data.batter[*].recordCode", not(hasItem("BAT_HIT"))));
    }

    /** 잘못 저장한 규칙은 계산기에 전달되기 전에 DAO가 선수 유형별 기록 코드를 읽을 때 실패한다. */
    @ParameterizedTest
    @CsvSource({"PITCHER, BAT_HIT, PitcherPointRecordCode", "BATTER, PIT_OUT, BatterPointRecordCode"})
    void findAllActive는_선수_유형에_없는_기록_코드를_읽으면_실패한다(
            String playerType, String recordCode, String expectedEnum) {
        // given 기록 코드는 그대로 두고 활성 규칙 한 건의 선수 유형만 반대로 바꾼다.
        int changed = namedParameterJdbcTemplate.update(
                "update point_rule set player_type = :playerType where record_code = :recordCode and active = true",
                Map.of("playerType", playerType, "recordCode", recordCode));
        assertThat(changed).isEqualTo(1);

        // when & then 해당 유형의 enum에 존재하지 않는 코드가 실패 원인이다.
        assertThatThrownBy(pointRuleDao::findAllActive)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageEndingWith(expectedEnum + "." + recordCode);
    }

}
