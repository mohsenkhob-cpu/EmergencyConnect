package com.rahyab.next;

import org.junit.Test;
import static org.junit.Assert.*;

public class NativeHealthPolicyTest {
    @Test public void twoMissesDoNotCloseAnOtherwiseLiveTunnel() {
        NativeHealthPolicy policy = new NativeHealthPolicy();
        assertEquals(5_000L, policy.record(false));
        assertEquals(10_000L, policy.record(false));
        assertEquals(0L, policy.record(false));
    }

    @Test public void aSuccessClearsTheFailureStreak() {
        NativeHealthPolicy policy = new NativeHealthPolicy();
        policy.record(false);
        policy.record(false);
        assertEquals(30_000L, policy.record(true));
        assertEquals(0, policy.failures());
        assertEquals(5_000L, policy.record(false));
    }

    @Test public void aChangedNetworkGetsItsOwnFailureBudget() {
        NativeHealthPolicy policy = new NativeHealthPolicy();
        policy.record(false);
        policy.record(false);
        policy.reset();
        assertEquals(5_000L, policy.record(false));
    }
}
