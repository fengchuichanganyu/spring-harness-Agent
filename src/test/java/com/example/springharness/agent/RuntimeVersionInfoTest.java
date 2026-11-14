package com.example.springharness.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeVersionInfoTest {
    @Test
    void reportsResourceIdentityWithAccurateFieldName() {
        var snapshot = new RuntimeVersionInfo().snapshot();
        assertEquals(ProcessHandle.current().pid(), snapshot.processId());
        assertNotNull(snapshot.applicationStartedAt());
        assertNotNull(snapshot.classLoaderIdentity());
        assertEquals(64, snapshot.classResourceFingerprint().length());
    }
}
