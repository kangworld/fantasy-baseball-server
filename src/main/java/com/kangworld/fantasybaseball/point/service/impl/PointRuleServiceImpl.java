package com.kangworld.fantasybaseball.point.service.impl;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.kangworld.fantasybaseball.player.model.PlayerType;
import com.kangworld.fantasybaseball.point.dao.PointRuleDao;
import com.kangworld.fantasybaseball.point.model.PointRule;
import com.kangworld.fantasybaseball.point.service.PointRuleService;
import com.kangworld.fantasybaseball.point.service.dto.PointRuleItemResponse;
import com.kangworld.fantasybaseball.point.service.dto.PointRuleResponse;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class PointRuleServiceImpl implements PointRuleService {

    private final PointRuleDao pointRuleDao;

    @Override
    @Transactional(readOnly = true)
    public PointRuleResponse findAll() {
        // 운영자가 변경한 배점을 바로 보여 주도록 활성 규칙을 매번 조회한다.
        List<PointRule> activeRules = pointRuleDao.findAllActive();

        // 타자 배점은 DAO가 반환한 기록 코드 순서를 유지한다.
        List<PointRuleItemResponse> batter = rulesFor(activeRules, PlayerType.BATTER);

        // 투수 배점도 같은 조회 결과에서 골라 두 목록에 같은 시점의 규칙을 보여 준다.
        List<PointRuleItemResponse> pitcher = rulesFor(activeRules, PlayerType.PITCHER);

        return new PointRuleResponse(batter, pitcher);
    }

    private List<PointRuleItemResponse> rulesFor(List<PointRule> rules, PlayerType playerType) {
        return rules.stream()
                .filter(rule -> rule.getPlayerType() == playerType)
                .map(PointRuleItemResponse::from)
                .toList();
    }

}
