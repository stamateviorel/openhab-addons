/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.ocpp.internal.cpms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;
import org.openhab.core.storage.Storage;

/**
 * Tests the CPMS registry, person-based authorization and the transaction log.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
class CpmsServiceTest {

    private final MemoryStorage storage = new MemoryStorage();
    private final CpmsService cpms = new CpmsService(storage);

    @Test
    void authorizationDefersToTheWhitelistWhenNoUsersAreDefined() {
        assertNull(cpms.authorize("ANY"));
    }

    @Test
    void aCardOfAnEnabledUserIsAllowedAndAnUnknownOrDisabledOneIsNot() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        cpms.registerUser(new CpmsUser("u2", "Anna", false, 0, List.of("CARD-B"), List.of()));

        assertEquals(Boolean.TRUE, cpms.authorize("CARD-A"));
        assertEquals(Boolean.FALSE, cpms.authorize("CARD-B"));
        assertEquals(Boolean.FALSE, cpms.authorize("CARD-X"));
    }

    @Test
    void aSessionIsLoggedWithTheResolvedUserAndEnergyAndSurvivesARestart() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        cpms.onTransactionStart(7, "CARD-A", "charger3", 1, 1000, 100L);
        cpms.onTransactionStop(7, 7200, 200L);

        List<CpmsTransaction> log = new CpmsService(storage).transactions();
        assertEquals(1, log.size());
        CpmsTransaction tx = log.get(0);
        assertEquals("CARD-A", tx.idTag());
        assertEquals("u1", tx.userId());
        assertEquals("charger3", tx.chargePointId());
        assertEquals(6200.0, tx.energyWh());
        assertEquals(100L, tx.startEpoch());
        assertEquals(200L, tx.stopEpoch());
    }

    @Test
    void aTokenPresentedAfterAPlugFirstStartIsWhatTheSessionIsLoggedUnder() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        cpms.onTransactionStart(9, null, "charger3", 1, 1000, 100L);
        cpms.onTransactionAuthorized(9, "CARD-A");
        cpms.onTransactionStop(9, 1500, 200L);

        CpmsTransaction tx = cpms.transactions().get(0);
        assertEquals("CARD-A", tx.idTag());
        assertEquals("u1", tx.userId());
        assertEquals(500.0, tx.energyWh());
    }

    @Test
    void aSessionThatNeverSawATokenIsNotRecorded() {
        cpms.onTransactionStart(10, null, "charger3", 1, 1000, 100L);
        cpms.onTransactionStop(10, 1500, 200L);

        assertTrue(cpms.transactions().isEmpty());
        assertNull(storage.get("open:10"));
    }

    @Test
    void aTokenIsTypedByWhereAUserListsIt() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of("AA:BB:CC:DD:EE:FF")));

        assertEquals(TokenType.CARD, cpms.tokenTypeOf("CARD-A"));
        assertEquals(TokenType.VEHICLE, cpms.tokenTypeOf("AA:BB:CC:DD:EE:FF"));
        assertEquals(TokenType.UNKNOWN, cpms.tokenTypeOf("nobody"));
    }

    @Test
    void aStopWithoutAMatchingStartIsIgnored() {
        cpms.onTransactionStop(99, 5000, 200L);

        assertTrue(cpms.transactions().isEmpty());
    }

    @Test
    void aSessionWhoseStopNeverArrivesIsForgottenRatherThanLogged() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        cpms.onTransactionStart(7, "CARD-A", "charger3", 1, 1000, 100L);

        cpms.forgetTransaction(7);

        assertTrue(cpms.transactions().isEmpty(),
                "without a StopTransaction there is no stop reading to log as that session's energy");
        assertNull(storage.get("open:7"), "the open session must still be dropped, not left behind for good");
    }

    @Test
    void aStopThatDoesArriveAfterARestartIsStillLoggedFromTheChargersOwnRegister() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        cpms.onTransactionStart(7, "CARD-A", "charger3", 1, 1000, 100L);
        CpmsService afterRestart = new CpmsService(storage);
        afterRestart.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));

        afterRestart.onTransactionStop(7, 4200, 200L);

        assertEquals(3200.0, afterRestart.transactions().get(0).energyWh());
    }

    @Test
    void aMeterlessSessionLogsZeroEnergy() {
        cpms.onTransactionStart(8, "CARD-A", "charx", 1, null, 100L);
        cpms.onTransactionStop(8, null, 200L);

        assertEquals(0.0, cpms.transactions().get(0).energyWh());
    }

    @Test
    void removingAUserDropsTheirAuthorization() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        cpms.unregisterUser("u1");

        assertNull(cpms.authorize("CARD-A"));
    }

    @Test
    void usageSumsPerUserForTheMonthAndTheYear() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        cpms.registerUser(new CpmsUser("u2", "Anna", true, 0, List.of("CARD-B"), List.of()));
        session(1, "CARD-A", 1_500L, 4000);
        session(2, "CARD-A", 6_000L, 2000);
        session(3, "CARD-B", 6_000L, 10000);

        List<CpmsService.Usage> usage = cpms.usage(5_000L, 1_000L, 10_000L);
        CpmsService.Usage geert = usage.stream().filter(u -> "u1".equals(u.user().id())).findFirst().orElseThrow();
        CpmsService.Usage anna = usage.stream().filter(u -> "u2".equals(u.user().id())).findFirst().orElseThrow();

        assertEquals(2.0, geert.monthKwh());
        assertEquals(6.0, geert.yearKwh());
        assertEquals(10.0, anna.monthKwh());
        assertEquals(10.0, anna.yearKwh());
    }

    @Test
    void recentTransactionsReturnsTheNewestFirst() {
        session(1, "CARD-A", 100L, 1000);
        session(2, "CARD-A", 200L, 2000);
        session(3, "CARD-A", 300L, 3000);

        List<CpmsTransaction> recent = cpms.recentTransactions(2);

        assertEquals(2, recent.size());
        assertEquals(300L, recent.get(0).stopEpoch());
        assertEquals(200L, recent.get(1).stopEpoch());
    }

    @Test
    void aCardIsBlockedOnceThisMonthReachesTheCap() {
        CpmsService capped = new CpmsService(storage,
                Clock.fixed(Instant.parse("2026-06-15T12:00:00Z"), ZoneOffset.UTC));
        capped.registerUser(new CpmsUser("u1", "Geert", true, 10, List.of("CARD-A"), List.of()));

        cappedSession(capped, 1, "CARD-A", "2026-06-10T00:00:00Z", 6000);
        assertEquals(Boolean.TRUE, capped.authorize("CARD-A"));

        cappedSession(capped, 2, "CARD-A", "2026-06-12T00:00:00Z", 5000);
        assertEquals(Boolean.FALSE, capped.authorize("CARD-A"));
    }

    @Test
    void lastMonthUsageDoesNotCountAgainstThisMonthsCap() {
        CpmsService capped = new CpmsService(storage,
                Clock.fixed(Instant.parse("2026-06-15T12:00:00Z"), ZoneOffset.UTC));
        capped.registerUser(new CpmsUser("u1", "Geert", true, 10, List.of("CARD-A"), List.of()));

        cappedSession(capped, 1, "CARD-A", "2026-05-20T00:00:00Z", 50000);

        assertEquals(Boolean.TRUE, capped.authorize("CARD-A"));
    }

    @Test
    void everySessionIsRetainedAndPastYearsStayComputable() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        cappedSession(cpms, 1, "CARD-A", "2025-01-10T00:00:00Z", 3000);
        cappedSession(cpms, 2, "CARD-A", "2026-06-10T00:00:00Z", 4000);

        assertEquals(2, cpms.transactions().size());
        assertEquals(3.0, cpms.energyKwh("u1", ms("2025-01-01T00:00:00Z"), ms("2026-01-01T00:00:00Z")));
        assertEquals(4.0, cpms.energyKwh("u1", ms("2026-01-01T00:00:00Z"), ms("2027-01-01T00:00:00Z")));
    }

    @Test
    void anUnreadableLogIsNotOverwrittenByANewSession() {
        storage.put("transactions", "{not a valid transaction array");
        cpms.onTransactionStart(5, "CARD-A", "charger1", 1, 0, 100L);
        cpms.onTransactionStop(5, 5000, 200L);

        assertEquals("{not a valid transaction array", storage.get("transactions"));
    }

    @Test
    void aJsonNullInTheStoredLogIsSkippedInsteadOfFailingEveryRead() {
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        session(1, "CARD-A", 1_000L, 2000);
        String stored = Objects.requireNonNull(storage.get("transactions"));
        storage.put("transactions", "[null," + stored.substring(1));

        List<CpmsTransaction> log = new CpmsService(storage).transactions();

        assertEquals(1, log.size());
        assertEquals(2000.0, log.get(0).energyWh());
    }

    @Test
    void aCappedCardIsRefusedWhileTheLogIsUnreadable() {
        storage.put("transactions", "{not a valid transaction array");
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 10, List.of("CARD-A"), List.of()));
        cpms.registerUser(new CpmsUser("u2", "Anna", true, 0, List.of("CARD-B"), List.of()));

        assertEquals(Boolean.FALSE, cpms.authorize("CARD-A"));
        assertEquals(Boolean.TRUE, cpms.authorize("CARD-B"));
    }

    @Test
    void anUnreadableOpenSessionIsDroppedInsteadOfBreakingTheStop() {
        storage.put("open:5", "{not a session");

        assertFalse(cpms.onTransactionAuthorized(5, "CARD-A"));
        cpms.onTransactionStop(5, 5000, 200L);

        assertNull(storage.get("open:5"));
        assertTrue(cpms.transactions().isEmpty());
    }

    @Test
    void theLogSummaryReportsTheCountAndTheNewestStop() {
        session(1, "CARD-A", 100L, 1000);
        session(2, "CARD-A", 300L, 2000);

        assertEquals(2, cpms.transactionCount());
        assertEquals(300L, cpms.lastStopEpoch());
    }

    @Test
    void aStopByAnotherCardDoesNotReattributeASessionThatHasAnOwner() {
        // On 1.6 every StopTransaction carries a tag, and it need not be the one that started the session.
        cpms.registerUser(new CpmsUser("u1", "Geert", true, 0, List.of("CARD-A"), List.of()));
        cpms.registerUser(new CpmsUser("u2", "Anna", true, 0, List.of("CARD-B"), List.of()));
        cpms.onTransactionStart(11, "CARD-A", "charger3", 1, 1000, 100L);
        cpms.onTransactionAuthorized(11, "CARD-B");
        cpms.onTransactionStop(11, 1500, 200L);

        CpmsTransaction tx = cpms.transactions().get(0);
        assertEquals("CARD-A", tx.idTag());
        assertEquals("u1", tx.userId());
    }

    @Test
    void adoptingATokenReportsWhetherItTookOwnership() {
        cpms.onTransactionStart(12, null, "charger3", 1, 1000, 100L);

        org.junit.jupiter.api.Assertions.assertTrue(cpms.onTransactionAuthorized(12, "CARD-B"));
        org.junit.jupiter.api.Assertions.assertFalse(cpms.onTransactionAuthorized(12, "CARD-C"));
        org.junit.jupiter.api.Assertions.assertFalse(cpms.onTransactionAuthorized(99, "CARD-B"));
    }

    private static long ms(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    private void cappedSession(CpmsService svc, int transactionId, String card, String stopIso, int energyWh) {
        long stopEpoch = ms(stopIso);
        svc.onTransactionStart(transactionId, card, "charger1", 1, 0, stopEpoch - 1000);
        svc.onTransactionStop(transactionId, energyWh, stopEpoch);
    }

    private void session(int transactionId, String card, long stopEpoch, int energyWh) {
        cpms.onTransactionStart(transactionId, card, "charger1", 1, 0, stopEpoch - 1);
        cpms.onTransactionStop(transactionId, energyWh, stopEpoch);
    }

    private static class MemoryStorage implements Storage<String> {
        private final Map<String, String> map = new HashMap<>();

        @Override
        public @Nullable String put(String key, @Nullable String value) {
            return value == null ? map.remove(key) : map.put(key, value);
        }

        @Override
        public @Nullable String remove(String key) {
            return map.remove(key);
        }

        @Override
        public boolean containsKey(String key) {
            return map.containsKey(key);
        }

        @Override
        public @Nullable String get(String key) {
            return map.get(key);
        }

        @Override
        public Collection<String> getKeys() {
            return new HashSet<>(map.keySet());
        }

        @Override
        public Collection<@Nullable String> getValues() {
            return new ArrayList<>(map.values());
        }
    }

    @Test
    void aVehicleAuthorizesJustAsACardDoes() {
        cpms.registerUser(new CpmsUser("u1", "Stijn", true, 0, List.of("CARD1"), List.of("001122334455")));

        assertEquals(Boolean.TRUE, cpms.authorize("CARD1"));
        assertEquals(Boolean.TRUE, cpms.authorize("001122334455"));
        assertEquals(Boolean.FALSE, cpms.authorize("SOMEONE-ELSE"));
    }

    @Test
    void aSessionWhoseStartHadNoRegisterIsNotLoggedWithTheMetersLifetimeTotal() {
        cpms.onTransactionStart(8, "CARD-A", "charger3", 1, null, 100L);
        cpms.onTransactionStop(8, 1_239_000, 200L);

        assertEquals(0.0, cpms.transactions().get(0).energyWh());
    }

    @Test
    void onlyTheFirstRegisterStandsInForAMissingStart() {
        cpms.onTransactionStart(8, "CARD-A", "charger3", 1, null, 100L);
        cpms.onTransactionRegister(8, 1000);
        cpms.onTransactionRegister(8, 1400);
        cpms.onTransactionStop(8, 1600, 200L);
        cpms.onTransactionStart(9, "CARD-A", "charger3", 1, 1600, 300L);
        cpms.onTransactionRegister(9, 1700);
        cpms.onTransactionStop(9, 1800, 400L);

        assertEquals(600.0, cpms.transactions().get(0).energyWh());
        assertEquals(200.0, cpms.transactions().get(1).energyWh());
    }
}
