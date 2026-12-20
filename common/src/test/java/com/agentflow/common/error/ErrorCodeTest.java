package com.agentflow.common.error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ErrorCodeTest {

    @Test
    void allCodesMatchPattern() {
        for (ErrorCode c : ErrorCode.values()) {
            assertTrue(c.code().matches("^[A-Z]{2,4}-[A-Z][A-Z_-]*-[0-9]{3}$"),
                    "malformed: " + c.code());
            assertTrue(c.problemType().startsWith("https://agentflow.example/problems/"));
        }
    }

    @Test
    void draftConflictCodeMatchesFrontendContract() {
        assertEquals("WF-DRAFT-CONFLICT-001", ErrorCode.WF_DRAFT_CONFLICT_001.code());
    }

    @Test
    void findByCode() {
        assertEquals(ErrorCode.WF_NOT_FOUND_001, ErrorCode.find("WF-NOT_FOUND-001").orElseThrow());
        assertTrue(ErrorCode.find("NOPE").isEmpty());
    }

    @Test
    void inviteRegistrationCodesAreRegistered() {
        assertEquals(ErrorCode.USR_INVITE_001, ErrorCode.find("USR-INVITE-001").orElseThrow());
        assertEquals(ErrorCode.USR_REGISTER_001, ErrorCode.find("USR-REGISTER-001").orElseThrow());
        assertEquals(ErrorCode.USR_REGISTER_002, ErrorCode.find("USR-REGISTER-002").orElseThrow());
    }
}
