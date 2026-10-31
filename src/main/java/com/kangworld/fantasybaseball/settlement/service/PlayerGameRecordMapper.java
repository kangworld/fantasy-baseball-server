package com.kangworld.fantasybaseball.settlement.service;

import java.util.List;

import org.springframework.stereotype.Component;

import com.kangworld.fantasybaseball.external.kbo.model.KboBatterRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboEtcRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboGameRecord;
import com.kangworld.fantasybaseball.external.kbo.model.KboPitcherRecord;
import com.kangworld.fantasybaseball.point.model.BatterGameRecord;
import com.kangworld.fantasybaseball.point.model.PitcherGameRecord;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
class PlayerGameRecordMapper {

    /** 선수 등록과 점수 정산에서 식별할 수 없는 선수를 만나면 저장 전에 정산을 중단한다. */
    long parsePlayerId(String playerCode, String playerName) {
        if (playerCode == null || playerCode.isBlank()) {
            log.warn("KBO record player code is empty. playerName={}", playerName);
            throw new IllegalStateException("KBO 선수 ID가 비어 있습니다.");
        }

        try {
            return Long.parseLong(playerCode);
        } catch (NumberFormatException exception) {
            log.warn("KBO record player code is invalid. playerCode={}, playerName={}", playerCode, playerName, exception);
            throw new IllegalStateException("KBO 선수 ID 형식이 올바르지 않습니다.", exception);
        }
    }

    List<BatterGameRecord> toBatterRecords(KboGameRecord gameRecord) {
        return gameRecord.getBatterRecords().stream()
                .map(record -> toBatterRecord(gameRecord, record))
                .toList();
    }

    List<PitcherGameRecord> toPitcherRecords(KboGameRecord gameRecord) {
        return gameRecord.getPitcherRecords().stream()
                .map(record -> toPitcherRecord(gameRecord, record))
                .toList();
    }

    private BatterGameRecord toBatterRecord(KboGameRecord gameRecord, KboBatterRecord record) {
        return BatterGameRecord.builder()
                .gameId(gameRecord.getGameId())
                .playerId(parsePlayerId(record.getPlayerCode(), record.getName()))
                .playerName(record.getName())
                .pos(record.getPos())
                .ab(record.getAb())
                .hit(record.getHit())
                .rbi(record.getRbi())
                .run(record.getRun())
                .bb(record.getBb())
                .kk(record.getKk())
                .hr(record.getHr())
                .sb(record.getSb())
                .paResults(record.getPaResults())
                // 도루자와 주루사는 경기의 기타 기록에서 집계한다.
                .cs(countEtcRecord(gameRecord.getEtcRecords(), KboEtcRecordType.CS, record.getName()))
                .runnerOut(countEtcRecord(gameRecord.getEtcRecords(), KboEtcRecordType.RUNNER_OUT, record.getName()))
                .build();
    }

    private PitcherGameRecord toPitcherRecord(KboGameRecord gameRecord, KboPitcherRecord record) {
        return PitcherGameRecord.builder()
                .gameId(gameRecord.getGameId())
                .playerId(parsePlayerId(record.getPlayerCode(), record.getName()))
                .playerName(record.getName())
                .inn(record.getInn())
                .hit(record.getHit())
                .r(record.getR())
                .er(record.getEr())
                .bb(record.getBb())
                .bbhp(record.getBbhp())
                .kk(record.getKk())
                .hr(record.getHr())
                .bf(record.getBf())
                .wls(record.getWls())
                // 폭투와 보크는 경기의 기타 기록에서 집계한다.
                .wildPitch(countEtcRecord(gameRecord.getEtcRecords(), KboEtcRecordType.WILD_PITCH, record.getName()))
                .balk(countEtcRecord(gameRecord.getEtcRecords(), KboEtcRecordType.BALK, record.getName()))
                .build();
    }

    private int countEtcRecord(List<KboEtcRecord> etcRecords, KboEtcRecordType recordType, String playerName) {
        // 기타 기록에는 선수 코드가 없어 이름으로 횟수를 센다.
        if (etcRecords == null || playerName == null || playerName.isBlank())
            return 0;

        return etcRecords.stream()
                .filter(record -> recordType.matches(record.getHow()))
                .mapToInt(record -> countPlayerMentions(record.getResult(), playerName))
                .sum();
    }

    private int countPlayerMentions(String result, String playerName) {
        if (result == null || result.isBlank())
            return 0;

        int count = 0;
        int fromIndex = 0;
        while (fromIndex < result.length()) {
            int foundIndex = result.indexOf(playerName, fromIndex);
            if (foundIndex < 0)
                return count;

            count++;
            fromIndex = foundIndex + playerName.length();
        }

        return count;
    }

    // KBO 응답의 how 필드로 기타 기록의 종류를 구분한다.
    private enum KboEtcRecordType {
        CS("도루자"),
        RUNNER_OUT("주루사"),
        WILD_PITCH("폭투"),
        BALK("보크");

        private final String how;

        KboEtcRecordType(String how) {
            this.how = how;
        }

        private boolean matches(String how) {
            return this.how.equals(how);
        }
    }

}
