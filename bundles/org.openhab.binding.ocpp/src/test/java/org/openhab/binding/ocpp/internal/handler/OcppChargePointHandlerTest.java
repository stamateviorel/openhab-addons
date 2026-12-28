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
package org.openhab.binding.ocpp.internal.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.openhab.binding.ocpp.internal.OcppBindingConstants.*;

import java.time.ZonedDateTime;
import java.util.UUID;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openhab.binding.ocpp.internal.transport.Ocpp16Events;
import org.openhab.binding.ocpp.internal.transport.event.BootInfo;
import org.openhab.binding.ocpp.internal.transport.event.OcppVersion;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;
import org.openhab.binding.ocpp.internal.transport.event.TransactionEvent;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;

import eu.chargetime.ocpp.model.core.BootNotificationRequest;
import eu.chargetime.ocpp.model.core.ChargePointErrorCode;
import eu.chargetime.ocpp.model.core.ChargePointStatus;
import eu.chargetime.ocpp.model.core.MeterValuesRequest;
import eu.chargetime.ocpp.model.core.StartTransactionRequest;
import eu.chargetime.ocpp.model.core.StatusNotificationRequest;
import eu.chargetime.ocpp.model.core.StopTransactionRequest;

/**
 * Tests how {@link OcppChargePointHandler} routes a charger's messages to its connectors, and how it
 * tracks transactions.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@SuppressWarnings({ "null" })
class OcppChargePointHandlerTest {

    private static final ThingUID THING_UID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");

    private @NonNullByDefault({}) OcppChargePointHandler handler;
    private @NonNullByDefault({}) OcppConnectorHandler connector1;
    private @NonNullByDefault({}) OcppConnectorHandler connector2;

    @BeforeEach
    void setUp() {
        Bridge bridge = mock(Bridge.class);
        when(bridge.getUID()).thenReturn(THING_UID);
        when(bridge.getStatus()).thenReturn(ThingStatus.ONLINE);
        handler = new OcppChargePointHandler(bridge);
        handler.setCallback(mock(ThingHandlerCallback.class));

        connector1 = mock(OcppConnectorHandler.class);
        connector2 = mock(OcppConnectorHandler.class);
        handler.registerConnector(1, connector1);
        handler.registerConnector(2, connector2);
    }

    /** A charger has one ChargePointMaxProfile: with two connectors set to send it, the lower one keeps it. */
    @Test
    void theLowerConnectorKeepsTheChargePointMaxProfileWhenTwoAreSetToIt() {
        when(connector1.sendsChargePointMax(1)).thenReturn(true);
        when(connector2.sendsChargePointMax(2)).thenReturn(true);

        assertEquals(0, handler.otherChargePointMaxConnector(1));
        assertEquals(1, handler.otherChargePointMaxConnector(2));
    }

    @Test
    void aSingleChargePointMaxConnectorKeepsItWhateverItsNumber() {
        when(connector2.sendsChargePointMax(2)).thenReturn(true);

        assertEquals(0, handler.otherChargePointMaxConnector(2));
    }

    private static TransactionEvent started(int connectorId, int transactionId) {
        return Ocpp16Events.toStarted(
                new StartTransactionRequest(connectorId, "tag", 0, ZonedDateTime.now(java.time.ZoneOffset.UTC)),
                transactionId);
    }

    private static TransactionEvent ended(int transactionId) {
        return Ocpp16Events.toEnded(
                new StopTransactionRequest(0, ZonedDateTime.now(java.time.ZoneOffset.UTC), transactionId),
                transactionId);
    }

    @Test
    void aLateTokenReachesTheConnectorWhoseTransactionItIs() {
        handler.onTransactionStarted(started(2, 5));
        TransactionEvent update = new TransactionEvent(TransactionEvent.Kind.UPDATED, null, 5, null, "CARD-X",
                TokenType.CARD, null, null, null);

        handler.onTransactionUpdated(update);

        verify(connector2).onTransactionUpdated(anyInt(), eq(update));
        verify(connector1, never()).onTransactionUpdated(anyInt(), any());
    }

    @Test
    void messagesReachTheConnectorTheyNameAndNoOther() {
        handler.onStatusNotification(Ocpp16Events.toStatusInfo(
                new StatusNotificationRequest(2, ChargePointErrorCode.NoError, ChargePointStatus.Charging)));

        verify(connector2).onStatusNotification(anyInt(), any());
        verify(connector1, never()).onStatusNotification(anyInt(), any());
    }

    @Test
    void aMessageNamesTheOutletItWasRoutedFor() {
        when(connector2.outletServing(2, handler)).thenReturn(5);
        handler.onStatusNotification(Ocpp16Events.toStatusInfo(
                new StatusNotificationRequest(2, ChargePointErrorCode.NoError, ChargePointStatus.Charging)));
        handler.onMeterValues(Ocpp16Events.toMeterSample(new MeterValuesRequest(2)));
        handler.onTransactionStarted(started(2, 5));
        handler.onTransactionEnded(ended(5));

        verify(connector2).onStatusNotification(eq(5), any());
        verify(connector2).onMeterValues(eq(5), any());
        verify(connector2).onTransactionStarted(eq(5), any());
        verify(connector2).onTransactionEnded(eq(5), any());
    }

    @Test
    void theLastWriterOfADefaultProfileIsKeptPerConnector() {
        ThingUID one = new ThingUID("ocpp:connector:server:charger:one");
        ThingUID two = new ThingUID("ocpp:connector:server:charger:two");
        assertFalse(handler.holdsLimitOfAnother(1, one));

        handler.defaultProfileWritten(1, two, false);

        assertTrue(handler.holdsLimitOfAnother(1, one));
        assertFalse(handler.holdsLimitOfAnother(1, two));
        assertFalse(handler.holdsLimitOfAnother(2, one));
        handler.defaultProfileWritten(1, two, true);
        assertFalse(handler.holdsLimitOfAnother(1, one));
    }

    @Test
    void chargePointWideMessagesAreNotRoutedToAConnector() {
        // Connector 0 addresses the charge point itself, so there is no connector to hand it to.
        handler.onStatusNotification(Ocpp16Events.toStatusInfo(
                new StatusNotificationRequest(0, ChargePointErrorCode.NoError, ChargePointStatus.Available)));
        handler.onMeterValues(Ocpp16Events.toMeterSample(new MeterValuesRequest(0)));

        verify(connector1, never()).onStatusNotification(anyInt(), any());
        verify(connector1, never()).onMeterValues(anyInt(), any());
        verify(connector2, never()).onStatusNotification(anyInt(), any());
    }

    @Test
    void aStoppedTransactionIsReportedToTheConnectorThatOwnsIt() {
        handler.onTransactionStarted(started(1, 100));
        handler.onTransactionStarted(started(2, 200));

        handler.onTransactionEnded(ended(200));

        verify(connector2).onTransactionEnded(anyInt(), any());
        verify(connector1, never()).onTransactionEnded(anyInt(), any());
    }

    @Test
    void aTransactionThatWasNeverStoppedIsDiscardedWhenTheNextOneStarts() {
        handler.onTransactionStarted(started(1, 100));
        handler.onTransactionStarted(started(1, 101));

        handler.onTransactionEnded(ended(100));

        verify(connector1, never()).onTransactionEnded(anyInt(), any());

        handler.onTransactionEnded(ended(101));
        verify(connector1).onTransactionEnded(anyInt(), any());
    }

    @Test
    void aStopThatArrivesAfterTheConnectorReportedAvailableStillReachesIt() {
        handler.onTransactionStarted(started(1, 100));
        handler.transactionCompleted(100);

        handler.onTransactionEnded(ended(100));

        verify(connector1).onTransactionEnded(anyInt(), any());
    }

    @Test
    void anUnknownTransactionIdIsIgnored() {
        handler.onTransactionEnded(ended(999));

        verify(connector1, never()).onTransactionEnded(anyInt(), any());
        verify(connector2, never()).onTransactionEnded(anyInt(), any());
    }

    @Test
    void aTransactionOnAConnectorThatHasNoThingIsIgnored() {
        handler.onTransactionStarted(started(7, 300));

        verify(connector1, never()).onTransactionStarted(anyInt(), any());
        verify(connector2, never()).onTransactionStarted(anyInt(), any());
    }

    private void awaitReady() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (!handler.isReady() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(handler.isReady(), "charge point should have become ready");
    }

    @Test
    void aChargePointIsNotReadyUntilItHasBooted() throws InterruptedException {
        handler.onConnected(UUID.randomUUID(), OcppVersion.V1_6);
        assertFalse(handler.isReady(), "a just-connected charger has not booted yet");

        handler.onBootNotification(Ocpp16Events.toBootInfo(new BootNotificationRequest("vendor", "model")));
        // Readiness must NOT flip inside the boot handler; it flips asynchronously once the confirmation is sent.
        assertFalse(handler.isReady(), "not ready while the boot notification is still being handled");
        awaitReady();
    }

    @Test
    void aBootNotificationTheChargerWasAskedForIsNoRebootToItsConnectors() {
        handler.onConnected(UUID.randomUUID(), OcppVersion.V2_0_1);

        handler.onBootNotification(new BootInfo("vendor", "model", null, null, false));
        verify(connector1, never()).onChargerBooted();

        handler.onBootNotification(new BootInfo("vendor", "model", null, null, true));
        verify(connector1).onChargerBooted();
    }

    @Test
    void theBootConfirmationLeavingTheTransportMakesItReadyWithoutWaitingForTheBackstop() {
        UUID session = UUID.randomUUID();
        handler.onConnected(session, OcppVersion.V1_6);
        handler.onBootNotification(Ocpp16Events.toBootInfo(new BootNotificationRequest("vendor", "model")));

        handler.onBootConfirmationSent(session);

        assertTrue(handler.isReady(), "readiness must not wait on the scheduled backstop");
        verify(connector1).onChargePointReady();
        verify(connector2).onChargePointReady();
    }

    @Test
    void aStaleSessionsBootConfirmationDoesNotMakeAReconnectedChargerReady() {
        UUID stale = UUID.randomUUID();
        handler.onConnected(stale, OcppVersion.V1_6);
        handler.onDisconnected(stale);
        handler.onConnected(UUID.randomUUID(), OcppVersion.V1_6);

        handler.onBootConfirmationSent(stale);

        assertFalse(handler.isReady(), "a confirmation from the previous session says nothing about this one");
    }

    @Test
    void becomingReadyReleasesConnectorsThatDeferredASend() {
        handler.onConnected(UUID.randomUUID(), OcppVersion.V1_6);
        // A heartbeat also proves the charger booted (socket reopened, no fresh BootNotification); release is async.
        handler.onHeartbeat();

        verify(connector1, org.mockito.Mockito.timeout(2000)).onChargePointReady();
        verify(connector2, org.mockito.Mockito.timeout(2000)).onChargePointReady();
    }

    @Test
    void aBootNotificationTellsTheConnectorsTheChargerRestarted() {
        handler.onConnected(UUID.randomUUID(), OcppVersion.V1_6);

        handler.onBootNotification(Ocpp16Events.toBootInfo(new BootNotificationRequest("vendor", "model")));

        verify(connector1).onChargerBooted();
        verify(connector2).onChargerBooted();
    }

    @Test
    void aChargerThatOnlyReopensItsSocketDidNotRestart() {
        // Readiness is reached by a reconnect, or here by a plain heartbeat, so it says nothing about a reboot.
        handler.onConnected(UUID.randomUUID(), OcppVersion.V1_6);

        handler.onHeartbeat();

        verify(connector1, org.mockito.Mockito.timeout(2000)).onChargePointReady();
        verify(connector1, never()).onChargerBooted();
        verify(connector2, never()).onChargerBooted();
    }

    @Test
    void aDisconnectMakesItNotReadyAgain() throws InterruptedException {
        UUID session = UUID.randomUUID();
        handler.onConnected(session, OcppVersion.V1_6);
        handler.onHeartbeat();
        awaitReady();

        handler.onDisconnected(session);
        assertFalse(handler.isReady(), "a disconnected charger is not ready");
    }
}
