package com.kangworld.fantasybaseball.roster.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kangworld.fantasybaseball.common.api.ApiResponse;
import com.kangworld.fantasybaseball.roster.RosterConstants;
import com.kangworld.fantasybaseball.roster.service.dto.RosterConfigResponse;
import com.kangworld.fantasybaseball.roster.service.dto.RosterPositionConfigResponse;

@RestController
@RequestMapping("/api/rosters/config")
public class RosterConfigController {

    @GetMapping
    public ApiResponse<RosterConfigResponse> find() {
        RosterConfigResponse response = RosterConfigResponse.builder()
                .costLimit(RosterConstants.COST_LIMIT)
                .positions(RosterConstants.POSITIONS.stream()
                        .map(position -> RosterPositionConfigResponse.builder()
                                .rosterPosition(position)
                                .count(RosterConstants.POSITION_COUNTS.get(position))
                                .build())
                        .toList())
                .build();

        return ApiResponse.ok(response);
    }

}
