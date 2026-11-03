package com.kangworld.fantasybaseball.point.model;

import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class PitcherGameRecord {

    private long playerId;
    // 투구 이닝을 아웃 수로 환산한 값
    private int outs;
    // 피안타
    private int hit;
    // 자책점
    private int er;
    // 볼넷
    private int bb;
    // 볼넷 + 몸에 맞는 공
    private int bbhp;
    // 탈삼진
    private int kk;
    // 피홈런
    private int hr;
    // 승패홀세 결과
    private String wls;
    // 폭투
    private int wildPitch;
    // 보크
    private int balk;

}
