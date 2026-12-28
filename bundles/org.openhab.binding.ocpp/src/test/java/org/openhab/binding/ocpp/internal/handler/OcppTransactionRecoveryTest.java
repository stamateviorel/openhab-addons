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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.openhab.binding.ocpp.internal.OcppBindingConstants.*;

import java.time.ZonedDateTime;
import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.openhab.binding.ocpp.internal.transport.Ocpp16Events;
import org.openhab.binding.ocpp.internal.transport.event.StatusInfo;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;
import org.openhab.binding.ocpp.internal.transport.event.TransactionEvent;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;

import eu.chargetime.ocpp.model.core.ChargePointErrorCode;
import eu.chargetime.ocpp.model.core.ChargePointStatus;
import eu.chargetime.ocpp.model.core.MeterValuesRequest;
import eu.chargetime.ocpp.model.core.StartTransactionRequest;
import eu.chargetime.ocpp.model.core.StatusNotificationRequest;
import eu.chargetime.ocpp.model.core.StopTransactionRequest;

/**
 * Tests that transaction state survives an openHAB restart, persisted through the server bridge.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@SuppressWarnings({ "null" })
class OcppTransactionRecoveryTest {

    private static final ThingUID SERVER_UID = new ThingUID(THING_TYPE_SERVER, "server");
    private static final ThingUID CP_UID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");

    private @NonNullByDefault({}) OcppServerBridgeHandler server;
    private @NonNullByDefault({}) OcppChargePointHandler handler;

    @BeforeEach
    void setUp() {
        server = mock(OcppServerBridgeHandler.class);
        when(server.getServerConfig())
                .thenReturn(new org.openhab.binding.ocpp.internal.config.OcppServerConfiguration());

        Bridge serverThing = mock(Bridge.class);
        when(serverThing.getHandler()).thenReturn(server);

        Bridge cpThing = mock(Bridge.class);
        when(cpThing.getUID()).thenReturn(CP_UID);
        when(cpThing.getBridgeUID()).thenReturn(SERVER_UID);
        when(cpThing.getStatus()).thenReturn(ThingStatus.ONLINE);
        when(cpThing.getConfiguration()).thenReturn(new Configuration(Map.of("chargePointId", "charger")));

        ThingHandlerCallback callback = mock(ThingHandlerCallback.class);
        when(callback.getBridge(SERVER_UID)).thenReturn(serverThing);

        handler = new OcppChargePointHandler(cpThing);
        handler.setCallback(callback);
        handler.initialize();
    }

    private static StatusInfo available() {
        return Ocpp16Events.toStatusInfo(
                new StatusNotificationRequest(1, ChargePointErrorCode.NoError, ChargePointStatus.Available));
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
    void aStartedTransactionIsRoutedToItsConnector() {
        OcppConnectorHandler connector = mock(OcppConnectorHandler.class);
        handler.registerConnector(1, connector);

        handler.onTransactionStarted(started(1, 100));

        verify(connector).onTransactionStarted(anyInt(), any());
        verify(server, org.mockito.Mockito.never()).rememberTransaction(org.mockito.ArgumentMatchers.anyInt(), any(),
                org.mockito.ArgumentMatchers.anyInt(), any(), any());
    }

    @Test
    void aStopAfterARestartRecoversTheConnectorFromThePersistedMapping() {
        OcppConnectorHandler connector = mock(OcppConnectorHandler.class);
        handler.registerConnector(1, connector);
        when(server.transactionConnector(100, "charger")).thenReturn(1);

        handler.onTransactionEnded(ended(100));

        verify(connector).onTransactionEnded(anyInt(), any());
        verify(server).forgetTransaction(100);
    }

    @Test
    void aStopIsReleasedFromTheStoreBeforeTheConnectorSeesIt() {
        OcppConnectorHandler connector = mock(OcppConnectorHandler.class);
        handler.registerConnector(1, connector);
        when(server.transactionConnector(100, "charger")).thenReturn(1);

        handler.onTransactionEnded(ended(100));

        InOrder order = inOrder(server, connector);
        order.verify(server).forgetTransaction(100);
        order.verify(connector).onTransactionEnded(anyInt(), any());
    }

    @Test
    void aStopForAnotherChargersTransactionDoesNotClearItFromTheStore() {
        when(server.transactionConnector(500, "charger")).thenReturn(null);

        handler.onTransactionEnded(ended(500));

        verify(server, org.mockito.Mockito.never()).forgetTransaction(500);
    }

    @Test
    void aConnectorRecoversTheNameTheChargerGaveItsTransaction() {
        when(server.remoteIdOf(55, "charger")).thenReturn("10848555779671014738");
        assertEquals("10848555779671014738", handler.recoverRemoteId(55));
    }

    @Test
    void anUpdateForATransactionNeverSeenToStartIsRoutedByItsConnector() {
        OcppConnectorHandler connector = mock(OcppConnectorHandler.class);
        handler.registerConnector(1, connector);
        TransactionEvent update = new TransactionEvent(TransactionEvent.Kind.UPDATED, 1, 60, "t9", null,
                TokenType.UNKNOWN, null, null, null);

        handler.onTransactionUpdated(update);

        verify(connector).onTransactionUpdated(anyInt(), eq(update));
    }

    @Test
    void aThingMovedToAnotherConnectorGetsNoMessageForTheOldOne() {
        OcppConnectorHandler connector = mock(OcppConnectorHandler.class);
        when(connector.outletServing(1, handler)).thenReturn(OcppConnectorHandler.NOT_SERVING);
        handler.registerConnector(1, connector);
        when(server.transactionConnector(100, "charger")).thenReturn(1);

        handler.onStatusNotification(available());
        handler.onMeterValues(Ocpp16Events.toMeterSample(new MeterValuesRequest(1)));
        handler.onTransactionStarted(started(1, 100));
        handler.onTransactionUpdated(new TransactionEvent(TransactionEvent.Kind.UPDATED, 1, 100, null, "CARD-X",
                TokenType.CARD, null, null, null));
        handler.onTransactionEnded(ended(100));

        verify(connector, never()).onStatusNotification(anyInt(), any());
        verify(connector, never()).onMeterValues(anyInt(), any());
        verify(connector, never()).onTransactionStarted(anyInt(), any());
        verify(connector, never()).onTransactionUpdated(anyInt(), any());
        verify(connector, never()).onTransactionEnded(anyInt(), any());
        verify(server, never()).connectorDiscovered(any(), anyInt());
    }

    @Test
    void aConnectorRecoversTheMeterRegisterAtTheStart() {
        when(server.meterStartOf(55, "charger")).thenReturn(1000);
        assertEquals(Integer.valueOf(1000), handler.recoverMeterStart(55));
    }

    @Test
    void aConnectorRecoversItsOpenTransactionIdFromTheServer() {
        when(server.openTransactionFor("charger", 1)).thenReturn(55);

        assertEquals(Integer.valueOf(55), handler.recoverTransactionId(1));
    }

    @Test
    void anAvailableStatusWithoutAStopClearsThePersistedTransaction() {
        // Available means no active transaction, so a lost StopTransaction must not leave a persisted one.
        when(server.openTransactionFor("charger", 1)).thenReturn(55);
        when(server.meterStartOf(55, "charger")).thenReturn(1000);
        OcppConnectorHandler connector = realConnector(1);

        connector.onStatusNotification(1, available());

        verify(server).releaseTransaction(55);
    }

    @Test
    void aStopArrivingAfterAvailableIsStillLogged() {
        // Chargers report Available before the stop, so the usage entry has to outlive the connector going idle.
        when(server.openTransactionFor("charger", 1)).thenReturn(55);
        when(server.meterStartOf(55, "charger")).thenReturn(1000);
        OcppConnectorHandler connector = realConnector(1);

        connector.onStatusNotification(1, available());

        verify(server, org.mockito.Mockito.never()).forgetTransaction(55);
    }

    private OcppConnectorHandler realConnector(int connectorId) {
        Bridge cpBridge = mock(Bridge.class);
        when(cpBridge.getHandler()).thenReturn(handler);

        org.openhab.core.thing.Thing connThing = mock(org.openhab.core.thing.Thing.class);
        ThingUID connUid = new ThingUID(org.openhab.binding.ocpp.internal.OcppBindingConstants.THING_TYPE_CONNECTOR,
                "server", "charger", "c" + connectorId);
        when(connThing.getUID()).thenReturn(connUid);
        when(connThing.getThingTypeUID())
                .thenReturn(org.openhab.binding.ocpp.internal.OcppBindingConstants.THING_TYPE_CONNECTOR);
        when(connThing.getBridgeUID()).thenReturn(CP_UID);
        when(connThing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", connectorId)));
        when(connThing.getChannels()).thenReturn(java.util.List.of());
        when(connThing.getProperties()).thenReturn(Map.of());

        ThingHandlerCallback connCallback = mock(ThingHandlerCallback.class);
        when(connCallback.getBridge(CP_UID)).thenReturn(cpBridge);

        OcppConnectorHandler connector = new OcppConnectorHandler(connThing);
        connector.setCallback(connCallback);
        connector.initialize();
        return connector;
    }
}
