package com.kangworld.fantasybaseball.roster.service.dto;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.kangworld.fantasybaseball.player.model.PlayerPosition;
import com.kangworld.fantasybaseball.player.model.PlayerSummary;
import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.roster.model.RosterPlayer;

class RosterResponseTest {

    /** 포수를 지명타자로 배치해도 원래 수비 위치와 경기일의 프로필을 함께 보여 준다. */
    @Test
    void from은_선수의_배치와_프로필을_구분해_응답에_담는다() {
        // given 지명타자 한 자리에 포수를 배치하고 누적 점수와 평균 점수를 다르게 둔다.
        LocalDate date = LocalDate.of(2026, 6, 8);
        RosterPlayer slot = RosterPlayer.builder()
                .rosterPosition(PlayerPosition.DH).positionOrder(1).playerId(14L).build();
        PlayerSummary catcher = PlayerSummary.builder()
                .id(14L).name("김포수").type(PlayerType.BATTER).position(PlayerPosition.C)
                .cost(3).point(28).avgPoint(7).imgPath("players/14.png").build();

        // when 저장한 자리와 같은 선수 ID의 프로필을 합친다.
        RosterResponse response = RosterResponse.from(31L, 2L, date, List.of(slot), Map.of(14L, catcher));

        // then 명단 정보와 함께 배치 위치, 원래 포지션, 비용, 점수와 사진 경로를 보존한다.
        assertThat(response.getRosterId()).isEqualTo(31L);
        assertThat(response.getVersion()).isEqualTo(2L);
        assertThat(response.getDate()).isEqualTo(date);
        assertThat(response.getPlayers()).singleElement().satisfies(player -> {
            assertThat(player.getRosterPosition()).isEqualTo(PlayerPosition.DH);
            assertThat(player.getPositionOrder()).isOne();
            assertThat(player.getPlayerId()).isEqualTo(14L);
            assertThat(player.getPlayerName()).isEqualTo("김포수");
            assertThat(player.getPlayerType()).isEqualTo(PlayerType.BATTER);
            assertThat(player.getPositionCode()).isEqualTo(PlayerPosition.C);
            assertThat(player.getCost()).isEqualTo(3);
            assertThat(player.getPoint()).isEqualTo(28);
            assertThat(player.getAvgPoint()).isEqualTo(7);
            assertThat(player.getImgPath()).isEqualTo("players/14.png");
        });
    }

}
