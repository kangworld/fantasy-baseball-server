package com.kangworld.fantasybaseball.roster.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(HttpStatus.CONFLICT)
public class RosterWriteConflictException extends RuntimeException {

    public RosterWriteConflictException() {
        super("다른 요청에서 로스터를 저장하고 있습니다. 잠시 뒤 다시 시도해 주세요.");
    }

}
