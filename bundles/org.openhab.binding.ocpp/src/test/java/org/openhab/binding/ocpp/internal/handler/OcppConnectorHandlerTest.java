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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.openhab.binding.ocpp.internal.OcppBindingConstants.*;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openhab.binding.ocpp.internal.transport.ChargerCapabilities;
import org.openhab.binding.ocpp.internal.transport.Ocpp16Commands;
import org.openhab.binding.ocpp.internal.transport.Ocpp16Events;
import org.openhab.binding.ocpp.internal.transport.Ocpp201Commands;
import org.openhab.binding.ocpp.internal.transport.event.MeterSample;
import org.openhab.binding.ocpp.internal.transport.event.StatusInfo;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;
import org.openhab.binding.ocpp.internal.transport.event.TransactionEvent;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;

import eu.chargetime.ocpp.CallErrorException;
import eu.chargetime.ocpp.model.Confirmation;
import eu.chargetime.ocpp.model.Request;
import eu.chargetime.ocpp.model.core.ChargePointErrorCode;
import eu.chargetime.ocpp.model.core.ChargePointStatus;
import eu.chargetime.ocpp.model.core.ChargingProfilePurposeType;
import eu.chargetime.ocpp.model.core.RemoteStopTransactionRequest;
import eu.chargetime.ocpp.model.core.StatusNotificationRequest;
import eu.chargetime.ocpp.model.smartcharging.ChargingProfileStatus;
import eu.chargetime.ocpp.model.smartcharging.ClearChargingProfileConfirmation;
import eu.chargetime.ocpp.model.smartcharging.ClearChargingProfileRequest;
import eu.chargetime.ocpp.model.smartcharging.ClearChargingProfileStatus;
import eu.chargetime.ocpp.model.smartcharging.GetCompositeScheduleConfirmation;
import eu.chargetime.ocpp.model.smartcharging.GetCompositeScheduleRequest;
import eu.chargetime.ocpp.model.smartcharging.GetCompositeScheduleStatus;
import eu.chargetime.ocpp.model.smartcharging.SetChargingProfileConfirmation;
import eu.chargetime.ocpp.model.smartcharging.SetChargingProfileRequest;
import eu.chargetime.ocpp.v201.model.messages.RequestStopTransactionRequest;

/**
 * Tests how {@link OcppConnectorHandler} turns a charger's reported status into channel state.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@SuppressWarnings({ "null" })
class OcppConnectorHandlerTest {

    private static final ThingUID THING_UID = new ThingUID(THING_TYPE_CONNECTOR, "server", "charger", "c1");

    private static final ThingUID CHARGE_POINT_UID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");

    private @NonNullByDefault({}) ThingHandlerCallback callback;
    private @NonNullByDefault({}) OcppConnectorHandler handler;

    private @NonNullByDefault({}) Thing thing;

    @BeforeEach
    void setUp() {
        thing = mock(Thing.class);
        when(thing.getUID()).thenReturn(THING_UID);
        when(thing.getThingTypeUID()).thenReturn(THING_TYPE_CONNECTOR);
        when(thing.getChannels()).thenReturn(java.util.List.of());
        when(thing.getConfiguration()).thenReturn(new org.openhab.core.config.core.Configuration());
        when(thing.getProperties()).thenReturn(java.util.Map.of());
        when(thing.getBridgeUID()).thenReturn(CHARGE_POINT_UID);
        callback = mock(ThingHandlerCallback.class);
        handler = new OcppConnectorHandler(thing);
        handler.setCallback(callback);
    }

    private static StatusInfo status(ChargePointStatus status) {
        return Ocpp16Events.toStatusInfo(new StatusNotificationRequest(1, ChargePointErrorCode.NoError, status));
    }

    private void assertChannel(String channelId, org.openhab.core.types.State expected) {
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, channelId)), eq(expected));
    }

    @Test
    void aLateTokenIsPublishedOnTheIdTagChannel() {
        handler.onTransactionUpdated(1, new TransactionEvent(TransactionEvent.Kind.UPDATED, 1, 5, null, "CARD-X",
                TokenType.CARD, null, null, null));

        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_ID_TAG)), eq(new StringType("CARD-X")));
    }

    @Test
    void chargingReportsAnActiveSessionWithACablePresent() {
        handler.onStatusNotification(1, status(ChargePointStatus.Charging));

        assertChannel(CHANNEL_STATUS, new StringType("Charging"));
        assertChannel(CHANNEL_CHARGING, OnOffType.ON);
        assertChannel(CHANNEL_CABLE_CONNECTED, OnOffType.ON);
    }

    @Test
    void aSuspendedSessionIsStillAnActiveSession() {
        handler.onStatusNotification(1, status(ChargePointStatus.SuspendedEV));

        assertChannel(CHANNEL_CHARGING, OnOffType.ON);
        assertChannel(CHANNEL_CABLE_CONNECTED, OnOffType.ON);
    }

    @Test
    void availableClearsChargingEvenIfATransactionWasNeverStopped() {
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 0,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));

        handler.onStatusNotification(1, status(ChargePointStatus.Available));

        assertChannel(CHANNEL_CHARGING, OnOffType.OFF);
        assertChannel(CHANNEL_CABLE_CONNECTED, OnOffType.OFF);
    }

    @Test
    void aRecoveredTransactionSizesItsSessionFromTheStoredMeterStart() {
        ThingUID chargePointUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
        when(thing.getBridgeUID()).thenReturn(chargePointUID);
        OcppChargePointHandler chargePoint = mock(OcppChargePointHandler.class);
        sendUnlessWithdrawn(chargePoint);
        when(chargePoint.commands()).thenReturn(new Ocpp16Commands());
        when(chargePoint.getChargePointId()).thenReturn("charger");
        when(chargePoint.recoverTransactionId(1)).thenReturn(7);
        when(chargePoint.recoverMeterStart(7)).thenReturn(1000);
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(chargePoint);
        when(callback.getBridge(chargePointUID)).thenReturn(bridge);
        handler.initialize();

        handler.onMeterValues(1, meterValues("Energy.Active.Import.Register", null, "kWh", "1.5"));

        assertChannel(CHANNEL_SESSION_ENERGY,
                new org.openhab.core.library.types.QuantityType<>(500, org.openhab.core.library.unit.Units.WATT_HOUR));
    }

    @Test
    void sessionEnergyCountsLiveFromTheMeterRegisterWhileATransactionRuns() {
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 1000,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));

        handler.onMeterValues(1, meterValues("Energy.Active.Import.Register", null, "kWh", "1.5"));

        assertChannel(CHANNEL_SESSION_ENERGY,
                new org.openhab.core.library.types.QuantityType<>(500, org.openhab.core.library.unit.Units.WATT_HOUR));
    }

    @Test
    void aPhaseCountWithoutALimitWaitsForTheNextLimit() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        command(CHANNEL_NUMBER_PHASES, new DecimalType(1));

        verify(chargePoint, never()).send(argThat(r -> r instanceof ClearChargingProfileRequest));
        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));

        assertEquals(1,
                lastProfile(chargePoint).getCsChargingProfiles().getChargingSchedule().getChargingSchedulePeriod()[0]
                        .getNumberPhases());
        assertChannel(CHANNEL_NUMBER_PHASES, new DecimalType(1));
    }

    @Test
    void aPhaseCountOfZeroIsShownOnceTheChargerTakesIt() {
        attachReadyChargePoint();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));
        command(CHANNEL_NUMBER_PHASES, new DecimalType(1));
        clearInvocations(callback);

        command(CHANNEL_NUMBER_PHASES, new DecimalType(0));

        assertChannel(CHANNEL_NUMBER_PHASES, new DecimalType(0));
    }

    @Test
    void aPhaseCountOfZeroWithoutALimitIsShownAtOnce() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        command(CHANNEL_NUMBER_PHASES, new DecimalType(0));

        assertChannel(CHANNEL_NUMBER_PHASES, new DecimalType(0));
        verify(chargePoint, never()).send(any());
    }

    @Test
    void aConnectorIdEditDuringAChargeForgetsTheOldTransaction() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.initialize();
        startTransaction(7);
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", 2)));

        handler.thingUpdated(thing);
        clearInvocations(chargePoint);
        command(CHANNEL_CHARGING, OnOffType.OFF);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        assertChannel(CHANNEL_TRANSACTION_ID, UnDefType.UNDEF);
        verify(chargePoint, never()).send(argThat(r -> r instanceof RemoteStopTransactionRequest));
        assertEquals(ChargingProfilePurposeType.TxDefaultProfile,
                lastProfile(chargePoint).getCsChargingProfiles().getChargingProfilePurpose());
        assertEquals(OcppConnectorHandler.NOT_SERVING, handler.runAt(1));
    }

    @Test
    void aStartResetsTheSessionEnergyToZero() {
        startTransaction(7);

        assertChannel(CHANNEL_SESSION_ENERGY, new QuantityType<>(0, Units.WATT_HOUR));
    }

    @Test
    void aStartWithoutAMeterReadingLeavesTheSessionEnergyUndefined() {
        handler.onTransactionStarted(1, new TransactionEvent(TransactionEvent.Kind.STARTED, 1, 9, "tx-9", "tag",
                TokenType.CARD, null, null, null));

        assertChannel(CHANNEL_SESSION_ENERGY, UnDefType.UNDEF);
    }

    @Test
    void meterValuesOfAnotherTransactionDoNotCountTowardsTheRunningOne() {
        startTransaction(7);
        MeterSample queued = new MeterSample(1,
                meterValues("Energy.Active.Import.Register", null, "kWh", "1.5").blocks(), 6);

        handler.onMeterValues(1, queued);

        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_SESSION_ENERGY)),
                eq(new QuantityType<>(1400, Units.WATT_HOUR)));
    }

    @Test
    void meterValuesNamingTheRunningTransactionCount() {
        startTransaction(7);

        handler.onMeterValues(1,
                new MeterSample(1, meterValues("Energy.Active.Import.Register", null, "kWh", "1.5").blocks(), 7));

        assertChannel(CHANNEL_SESSION_ENERGY, new QuantityType<>(1400, Units.WATT_HOUR));
    }

    @Test
    void aRegisterBelowMeterStartIsNotCounted() {
        startTransaction(7);
        clearInvocations(callback);

        handler.onMeterValues(1, meterValues("Energy.Active.Import.Register", null, "Wh", "50"));

        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_SESSION_ENERGY)), any());
    }

    @Test
    void aStopBelowMeterStartSettlesNoTotal() {
        startTransaction(7);

        handler.onTransactionEnded(1,
                new TransactionEvent(TransactionEvent.Kind.ENDED, 1, 7, null, null, TokenType.UNKNOWN, 40, null, null));

        assertChannel(CHANNEL_SESSION_ENERGY, UnDefType.UNDEF);
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_LAST_SESSION_ENERGY)), any());
    }

    @Test
    void sessionEnergyIsPublishedAtStopAsMeterStopMinusMeterStart() {
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));
        handler.onTransactionEnded(1,
                Ocpp16Events.toEnded(new eu.chargetime.ocpp.model.core.StopTransactionRequest(1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC), 7), 7));

        assertChannel(CHANNEL_SESSION_ENERGY,
                new org.openhab.core.library.types.QuantityType<>(1500, org.openhab.core.library.unit.Units.WATT_HOUR));
    }

    @Test
    void theLastSessionTotalIsPublishedOnceAndSurvivesTheNextSessionsMeterValues() {
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));
        handler.onTransactionEnded(1,
                Ocpp16Events.toEnded(new eu.chargetime.ocpp.model.core.StopTransactionRequest(1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC), 7), 7));
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 8));
        handler.onMeterValues(1, meterValues("Energy.Active.Import.Register", null, "kWh", "1.9"));

        verify(callback, times(1)).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_LAST_SESSION_ENERGY)),
                eq(new org.openhab.core.library.types.QuantityType<>(1500,
                        org.openhab.core.library.unit.Units.WATT_HOUR)));
        verify(callback, org.mockito.Mockito.never()).stateUpdated(
                eq(new ChannelUID(THING_UID, CHANNEL_LAST_SESSION_ENERGY)),
                eq(new org.openhab.core.library.types.QuantityType<>(300,
                        org.openhab.core.library.unit.Units.WATT_HOUR)));
    }

    @Test
    void anUpdateTellsTheConnectorWhichTransactionAStopMustName() {
        ThingUID chargePointUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
        when(thing.getBridgeUID()).thenReturn(chargePointUID);
        OcppChargePointHandler chargePoint = mock(OcppChargePointHandler.class);
        when(chargePoint.commands()).thenReturn(new Ocpp201Commands());
        when(chargePoint.isReady()).thenReturn(true);
        when(chargePoint.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        when(chargePoint.getChargePointId()).thenReturn("charger");
        when(chargePoint.send(any(), any()))
                .thenAnswer(invocation -> chargePoint.send((Request) invocation.getArgument(0)));
        when(chargePoint.send(any()))
                .thenReturn(CompletableFuture.completedFuture(mock(eu.chargetime.ocpp.model.Confirmation.class)));
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(chargePoint);
        when(callback.getBridge(chargePointUID)).thenReturn(bridge);
        handler.initialize();

        // The handler never saw this transaction start; the charger's update is what it has to go on.
        handler.onTransactionUpdated(1, new TransactionEvent(TransactionEvent.Kind.UPDATED, 1, 12,
                "10848555779671014738", null, TokenType.UNKNOWN, null, null, null));
        command(CHANNEL_CHARGING, OnOffType.OFF);

        ArgumentCaptor<eu.chargetime.ocpp.model.Request> captor = ArgumentCaptor
                .forClass(eu.chargetime.ocpp.model.Request.class);
        verify(chargePoint, timeout(2000).atLeastOnce()).send(captor.capture());
        RequestStopTransactionRequest stop = captor.getAllValues().stream()
                .filter(RequestStopTransactionRequest.class::isInstance).map(RequestStopTransactionRequest.class::cast)
                .findFirst().orElseThrow();
        assertEquals("10848555779671014738", stop.getTransactionId());
    }

    @Test
    void aCommandOnIdTagChoosesTheTokenTheNextRemoteStartPresents() {
        ThingUID chargePointUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
        when(thing.getBridgeUID()).thenReturn(chargePointUID);
        OcppChargePointHandler chargePoint = mock(OcppChargePointHandler.class);
        sendUnlessWithdrawn(chargePoint);
        when(chargePoint.commands()).thenReturn(new Ocpp16Commands());
        when(chargePoint.isReady()).thenReturn(true);
        when(chargePoint.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        when(chargePoint.getChargePointId()).thenReturn("charger");
        when(chargePoint.tokenTypeOf(any())).thenReturn(TokenType.VEHICLE);
        when(chargePoint.send(any()))
                .thenReturn(CompletableFuture.completedFuture(mock(eu.chargetime.ocpp.model.Confirmation.class)));
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(chargePoint);
        when(callback.getBridge(chargePointUID)).thenReturn(bridge);
        handler.initialize();

        command(CHANNEL_ID_TAG, new StringType("AA:BB:CC:DD:EE:FF"));
        command(CHANNEL_CHARGING, OnOffType.ON);

        ArgumentCaptor<eu.chargetime.ocpp.model.Request> captor = ArgumentCaptor
                .forClass(eu.chargetime.ocpp.model.Request.class);
        verify(chargePoint, timeout(2000).atLeastOnce())
                .send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest));
        verify(chargePoint, org.mockito.Mockito.atLeastOnce()).send(captor.capture());
        eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest start = captor.getAllValues().stream()
                .filter(eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest.class::isInstance)
                .map(eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest.class::cast).findFirst().orElseThrow();
        assertEquals("AA:BB:CC:DD:EE:FF", start.getIdTag());
    }

    @Test
    void aChosenTokenIsSpentByOneStartAndTheNextUsesTheConfiguredTag() {
        ThingUID chargePointUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
        when(thing.getBridgeUID()).thenReturn(chargePointUID);
        OcppChargePointHandler chargePoint = mock(OcppChargePointHandler.class);
        sendUnlessWithdrawn(chargePoint);
        when(chargePoint.commands()).thenReturn(new Ocpp16Commands());
        when(chargePoint.isReady()).thenReturn(true);
        when(chargePoint.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        when(chargePoint.getChargePointId()).thenReturn("charger");
        when(chargePoint.tokenTypeOf(any())).thenReturn(TokenType.VEHICLE);
        when(chargePoint.send(any()))
                .thenReturn(CompletableFuture.completedFuture(mock(eu.chargetime.ocpp.model.Confirmation.class)));
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(chargePoint);
        when(callback.getBridge(chargePointUID)).thenReturn(bridge);
        handler.initialize();

        command(CHANNEL_ID_TAG, new StringType("AA:BB:CC:DD:EE:FF"));
        command(CHANNEL_CHARGING, OnOffType.ON);
        command(CHANNEL_CHARGING, OnOffType.ON);

        ArgumentCaptor<eu.chargetime.ocpp.model.Request> captor = ArgumentCaptor
                .forClass(eu.chargetime.ocpp.model.Request.class);
        verify(chargePoint, timeout(2000).times(2))
                .send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest));
        verify(chargePoint, org.mockito.Mockito.atLeastOnce()).send(captor.capture());
        java.util.List<String> tags = captor.getAllValues().stream()
                .filter(eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest.class::isInstance)
                .map(eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest.class::cast)
                .map(eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest::getIdTag).toList();
        assertEquals(java.util.List.of("AA:BB:CC:DD:EE:FF", "openhab"), tags);
    }

    @Test
    void aChosenTokenSurvivesAStartTheChargerRejected() {
        ThingUID chargePointUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
        when(thing.getBridgeUID()).thenReturn(chargePointUID);
        OcppChargePointHandler chargePoint = mock(OcppChargePointHandler.class);
        sendUnlessWithdrawn(chargePoint);
        when(chargePoint.commands()).thenReturn(new Ocpp16Commands());
        when(chargePoint.isReady()).thenReturn(true);
        when(chargePoint.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        when(chargePoint.getChargePointId()).thenReturn("charger");
        when(chargePoint.tokenTypeOf(any())).thenReturn(TokenType.VEHICLE);
        when(chargePoint.send(any())).thenReturn(
                CompletableFuture.completedFuture(new eu.chargetime.ocpp.model.core.RemoteStartTransactionConfirmation(
                        eu.chargetime.ocpp.model.core.RemoteStartStopStatus.Rejected)));
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(chargePoint);
        when(callback.getBridge(chargePointUID)).thenReturn(bridge);
        handler.initialize();

        command(CHANNEL_ID_TAG, new StringType("AA:BB:CC:DD:EE:FF"));
        command(CHANNEL_CHARGING, OnOffType.ON);
        command(CHANNEL_CHARGING, OnOffType.ON);

        ArgumentCaptor<eu.chargetime.ocpp.model.Request> captor = ArgumentCaptor
                .forClass(eu.chargetime.ocpp.model.Request.class);
        verify(chargePoint, timeout(2000).times(2))
                .send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest));
        verify(chargePoint, org.mockito.Mockito.atLeastOnce()).send(captor.capture());
        java.util.List<String> tags = captor.getAllValues().stream()
                .filter(eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest.class::isInstance)
                .map(eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest.class::cast)
                .map(eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest::getIdTag).toList();
        assertEquals(java.util.List.of("AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF"), tags);
        assertChannel(CHANNEL_ID_TAG, new StringType("AA:BB:CC:DD:EE:FF"));
    }

    @Test
    void aRemoteStartTheChargerDoesNotAnswerIsRetried() {
        ThingUID chargePointUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
        when(thing.getBridgeUID()).thenReturn(chargePointUID);
        when(thing.getConfiguration()).thenReturn(new org.openhab.core.config.core.Configuration(
                java.util.Map.of("remoteStartRetries", new java.math.BigDecimal(1))));
        OcppChargePointHandler chargePoint = mock(OcppChargePointHandler.class);
        sendUnlessWithdrawn(chargePoint);
        when(chargePoint.commands()).thenReturn(new Ocpp16Commands());
        when(chargePoint.isReady()).thenReturn(true);
        when(chargePoint.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        when(chargePoint.getChargePointId()).thenReturn("charger");
        when(chargePoint.recoverTransactionId(org.mockito.ArgumentMatchers.anyInt())).thenReturn(null);
        when(chargePoint.send(any()))
                .thenReturn(CompletableFuture.completedFuture(mock(eu.chargetime.ocpp.model.Confirmation.class)));
        when(chargePoint.send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest)))
                .thenReturn(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("no answer")));
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(chargePoint);
        when(callback.getBridge(chargePointUID)).thenReturn(bridge);

        handler.initialize();
        command(CHANNEL_CHARGING, OnOffType.ON);

        verify(chargePoint, timeout(10000).times(2))
                .send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest));
    }

    @Test
    void aStartStillWaitingForItsAnswerIsNotRetriedAfterOff() {
        ThingUID chargePointUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
        when(thing.getBridgeUID()).thenReturn(chargePointUID);
        when(thing.getConfiguration()).thenReturn(new org.openhab.core.config.core.Configuration(
                java.util.Map.of("remoteStartRetries", new java.math.BigDecimal(1))));
        OcppChargePointHandler chargePoint = mock(OcppChargePointHandler.class);
        sendUnlessWithdrawn(chargePoint);
        when(chargePoint.commands()).thenReturn(new Ocpp16Commands());
        when(chargePoint.isReady()).thenReturn(true);
        when(chargePoint.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        when(chargePoint.getChargePointId()).thenReturn("charger");
        when(chargePoint.recoverTransactionId(org.mockito.ArgumentMatchers.anyInt())).thenReturn(null);
        when(chargePoint.send(any()))
                .thenReturn(CompletableFuture.completedFuture(mock(eu.chargetime.ocpp.model.Confirmation.class)));
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> unanswered = new CompletableFuture<>();
        when(chargePoint.send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest)))
                .thenReturn(unanswered);
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(chargePoint);
        when(callback.getBridge(chargePointUID)).thenReturn(bridge);
        handler.initialize();

        command(CHANNEL_CHARGING, OnOffType.ON);
        verify(chargePoint, timeout(2000))
                .send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest));
        command(CHANNEL_CHARGING, OnOffType.OFF);
        unanswered.completeExceptionally(new java.util.concurrent.TimeoutException("no answer"));

        verify(chargePoint, org.mockito.Mockito.after(6500).times(1))
                .send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest));
    }

    @Test
    void preparingMeansACableIsPluggedInButNotYetCharging() {
        handler.onStatusNotification(1, status(ChargePointStatus.Preparing));

        assertChannel(CHANNEL_CABLE_CONNECTED, OnOffType.ON);
        assertChannel(CHANNEL_CHARGING, OnOffType.OFF);
    }

    @Test
    void unavailableIsReportedAsNotAvailable() {
        handler.onStatusNotification(1, status(ChargePointStatus.Unavailable));

        assertChannel(CHANNEL_AVAILABILITY, OnOffType.OFF);
    }

    @Test
    void anOperationalStatusIsReportedAsAvailable() {
        handler.onStatusNotification(1, status(ChargePointStatus.Available));

        assertChannel(CHANNEL_AVAILABILITY, OnOffType.ON);
    }

    private static MeterSample meterValues(String measurand, @org.eclipse.jdt.annotation.Nullable String phase,
            String unit, String value) {
        eu.chargetime.ocpp.model.core.SampledValue sample = new eu.chargetime.ocpp.model.core.SampledValue(value);
        sample.setMeasurand(measurand);
        if (phase != null) {
            sample.setPhase(phase);
        }
        sample.setUnit(unit);
        eu.chargetime.ocpp.model.core.MeterValuesRequest request = new eu.chargetime.ocpp.model.core.MeterValuesRequest(
                1);
        request.setMeterValue(new eu.chargetime.ocpp.model.core.MeterValue[] {
                new eu.chargetime.ocpp.model.core.MeterValue(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC),
                        new eu.chargetime.ocpp.model.core.SampledValue[] { sample }) });
        return Ocpp16Events.toMeterSample(request);
    }

    @Test
    void aMeasurandTheChargerReportsGetsAChannelEvenIfItIsNotDeclared() {
        handler.onMeterValues(1, meterValues("SoC", null, "Percent", "62"));

        org.mockito.ArgumentCaptor<Thing> updated = org.mockito.ArgumentCaptor.forClass(Thing.class);
        verify(callback).thingUpdated(updated.capture());
        org.junit.jupiter.api.Assertions.assertNotNull(
                updated.getValue().getChannel(new ChannelUID(THING_UID, CHANNEL_SOC)),
                "reporting SoC should have added the soc channel");
    }

    @Test
    void aDeclaredMeasurandDoesNotTriggerAThingUpdate() {
        handler.onMeterValues(1, meterValues("Current.Import", "L1", "A", "14.2"));

        verify(callback, org.mockito.Mockito.never()).thingUpdated(org.mockito.ArgumentMatchers.any());
        assertChannel(CHANNEL_CURRENT_L1, new org.openhab.core.library.types.QuantityType<>("14.2 A"));
    }

    @Test
    void aMultiBlockMeterValuesPublishesTheLastBlocksTimestamp() {
        java.time.ZonedDateTime older = java.time.ZonedDateTime.parse("2026-01-01T10:00:00Z");
        java.time.ZonedDateTime newer = java.time.ZonedDateTime.parse("2026-01-01T10:05:00Z");
        eu.chargetime.ocpp.model.core.SampledValue first = new eu.chargetime.ocpp.model.core.SampledValue("10");
        first.setMeasurand("Energy.Active.Import.Register");
        first.setUnit("Wh");
        eu.chargetime.ocpp.model.core.SampledValue second = new eu.chargetime.ocpp.model.core.SampledValue("20");
        second.setMeasurand("Energy.Active.Import.Register");
        second.setUnit("Wh");
        eu.chargetime.ocpp.model.core.MeterValuesRequest request = new eu.chargetime.ocpp.model.core.MeterValuesRequest(
                1);
        request.setMeterValue(new eu.chargetime.ocpp.model.core.MeterValue[] {
                new eu.chargetime.ocpp.model.core.MeterValue(older,
                        new eu.chargetime.ocpp.model.core.SampledValue[] { first }),
                new eu.chargetime.ocpp.model.core.MeterValue(newer,
                        new eu.chargetime.ocpp.model.core.SampledValue[] { second }) });

        handler.onMeterValues(1, Ocpp16Events.toMeterSample(request));

        assertChannel(CHANNEL_TIMESTAMP, new org.openhab.core.library.types.DateTimeType(newer));
    }

    @Test
    void aFaultLeavesAvailabilityAlone() {
        // Faulted reports a fault, not the operator taking the connector out of service, so availability must stand.
        handler.onStatusNotification(1, status(ChargePointStatus.Faulted));

        verify(callback, org.mockito.Mockito.never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_AVAILABILITY)),
                org.mockito.ArgumentMatchers.any());
    }

    /** Attaches via the ONLINE bridge-status path, not initialize(), so set-up sends nothing. */
    private OcppChargePointHandler attachReadyChargePoint() {
        return attachReadyChargePoint(ClearChargingProfileStatus.Accepted);
    }

    private OcppChargePointHandler attachReadyChargePoint(ClearChargingProfileStatus clearStatus) {
        ThingUID chargePointUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
        when(thing.getBridgeUID()).thenReturn(chargePointUID);
        OcppChargePointHandler chargePoint = mock(OcppChargePointHandler.class);
        when(chargePoint.commands()).thenReturn(new Ocpp16Commands());
        when(chargePoint.isReady()).thenReturn(true);
        when(chargePoint.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        when(chargePoint.send(any(), any())).thenAnswer(invocation -> {
            java.util.function.BooleanSupplier wanted = invocation.getArgument(1);
            return wanted.getAsBoolean() ? chargePoint.send((Request) invocation.getArgument(0))
                    : CompletableFuture.failedFuture(new IllegalStateException("withdrawn"));
        });
        when(chargePoint.send(any())).thenAnswer(invocation -> {
            Request request = invocation.getArgument(0);
            if (request instanceof ClearChargingProfileRequest) {
                return CompletableFuture.completedFuture(new ClearChargingProfileConfirmation(clearStatus));
            }
            return CompletableFuture
                    .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        });
        Bridge chargePointBridge = mock(Bridge.class);
        when(chargePointBridge.getHandler()).thenReturn(chargePoint);
        when(callback.getBridge(chargePointUID)).thenReturn(chargePointBridge);
        handler.bridgeStatusChanged(new ThingStatusInfo(ThingStatus.ONLINE, ThingStatusDetail.NONE, null));
        return chargePoint;
    }

    private void command(String channelId, Command value) {
        handler.handleCommand(new ChannelUID(THING_UID, channelId), value);
    }

    @Test
    void aLimitSetDuringATransactionBecomesTheDefaultOnceItEnds() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        endTransaction(7);

        SetChargingProfileRequest carried = lastProfile(chargePoint);
        assertEquals(ChargingProfilePurposeType.TxDefaultProfile,
                carried.getCsChargingProfiles().getChargingProfilePurpose());
        assertEquals(10.0, sentLimit(carried));
    }

    @Test
    void aLimitThatRoundsToZeroIsRememberedAsAStop() {
        attachReadyChargePoint();

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(0.04));

        verify(thing).setProperty(eq(PROPERTY_PERSISTED_STOP), org.mockito.ArgumentMatchers.endsWith("#1"));
    }

    @Test
    void aPauseDuringATransactionStillHoldsForTheNextOne() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        startTransaction(7);
        command(CHANNEL_PAUSE, OnOffType.ON);
        clearInvocations(chargePoint);

        endTransaction(7);

        SetChargingProfileRequest carried = lastProfile(chargePoint);
        assertEquals(ChargingProfilePurposeType.TxDefaultProfile,
                carried.getCsChargingProfiles().getChargingProfilePurpose());
        assertEquals(0.0, sentLimit(carried));
    }

    @Test
    void aSessionThatEndsWithoutAStopStillPassesItsLimitOn() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        handler.onStatusNotification(1, status(ChargePointStatus.Available));

        assertEquals(ChargingProfilePurposeType.TxDefaultProfile,
                lastProfile(chargePoint).getCsChargingProfiles().getChargingProfilePurpose());
    }

    @Test
    void aTransactionNobodyThrottledEndsWithoutTouchingTheProfile() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        startTransaction(7);

        endTransaction(7);

        verify(chargePoint, never())
                .send(argThat(r -> r instanceof SetChargingProfileRequest || r instanceof ClearChargingProfileRequest));
    }

    @Test
    void aConnectorThatAlwaysUsesTheDefaultIsNotSentItAgain() {
        when(thing.getConfiguration()).thenReturn(
                new org.openhab.core.config.core.Configuration(java.util.Map.of("forceTxDefaultProfile", true)));
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        endTransaction(7);

        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    /**
     * An EN+ charger on firmware V1.10.311 rejects a TxProfile and stores a TxDefaultProfile without applying it to a
     * running charge. With profilePurpose ChargePointMaxProfile the cap goes to connector 0 as the charge point's
     * maximum, also during a transaction.
     */
    @Test
    void aChargePointMaxConnectorSendsItsCapToConnectorZeroDuringACharge() {
        OcppChargePointHandler chargePoint = attachChargePointMax();
        startTransaction(7);
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        SetChargingProfileRequest sent = lastProfile(chargePoint);
        assertEquals(0, sent.getConnectorId().intValue());
        assertEquals(ChargingProfilePurposeType.ChargePointMaxProfile,
                sent.getCsChargingProfiles().getChargingProfilePurpose());
        assertEquals(0, sent.getCsChargingProfiles().getStackLevel().intValue());
        assertEquals(10.0, sentLimit(sent));
    }

    /** The cap is stored in the charger and outlives the charge, so clear-limit must remove it where it is. */
    @Test
    void clearLimitRemovesTheChargePointMaxProfileFromConnectorZero() {
        OcppChargePointHandler chargePoint = attachChargePointMax();
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        command(CHANNEL_CLEAR_LIMIT, OnOffType.ON);

        List<Request> requests = limitRequests(chargePoint);
        assertEquals(1, requests.size(), requests.toString());
        ClearChargingProfileRequest clear = (ClearChargingProfileRequest) requests.get(0);
        assertEquals(Integer.valueOf(0), clear.getConnectorId());
        assertEquals(ChargingProfilePurposeType.ChargePointMaxProfile, clear.getChargingProfilePurpose());
        verify(callback, org.mockito.Mockito.atLeastOnce())
                .stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), eq(UnDefType.UNDEF));
    }

    /**
     * A ChargePointMaxProfile of 0 is no stop: the charger above answered one by applying its own 32 A maximum. So a
     * pause is not sent, the cap in force stays and the channels say so, and the limit still follows afterwards.
     */
    @Test
    void aPauseIsNotSentAsAChargePointMaxProfileOfZero() {
        OcppChargePointHandler chargePoint = attachChargePointMax();
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint, callback);

        command(CHANNEL_PAUSE, OnOffType.ON);

        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
        verify(chargePoint, never()).send(argThat(r -> r instanceof ClearChargingProfileRequest));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_PAUSE)), eq(OnOffType.OFF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), eq(
                new org.openhab.core.library.types.QuantityType<>(10.0, org.openhab.core.library.unit.Units.AMPERE)));

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(6));
        assertEquals(6.0, sentLimit(lastProfile(chargePoint)), "the refused pause must not gate later limits");
    }

    @Test
    void aZeroLimitIsNotSentAsAChargePointMaxProfileEither() {
        OcppChargePointHandler chargePoint = attachChargePointMax();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(0));
        command(CHANNEL_POWER_LIMIT, new DecimalType(0));

        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    /** The default purpose is untouched: a pause is still a 0 A profile on the connector. */
    @Test
    void anAutoConnectorStillPausesWithAZeroProfileOnItsConnector() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        startTransaction(7);

        command(CHANNEL_PAUSE, OnOffType.ON);

        SetChargingProfileRequest sent = lastProfile(chargePoint);
        assertEquals(1, sent.getConnectorId().intValue());
        assertEquals(ChargingProfilePurposeType.TxProfile, sent.getCsChargingProfiles().getChargingProfilePurpose());
        assertEquals(0.0, sentLimit(sent));
    }

    /**
     * Two connectors on ChargePointMaxProfile would overwrite each other's cap, and a clear-limit on one would clear
     * both: the second sends nothing at all, and its channels say it holds no limit.
     */
    @Test
    void aSecondChargePointMaxConnectorOnTheSameChargerSendsNothing() {
        OcppChargePointHandler chargePoint = attachChargePointMax();
        when(chargePoint.otherChargePointMaxConnector(org.mockito.ArgumentMatchers.anyInt())).thenReturn(1);
        startTransaction(7);
        clearInvocations(chargePoint, callback);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_POWER_LIMIT, new DecimalType(4000));
        command(CHANNEL_PAUSE, OnOffType.ON);
        command(CHANNEL_CLEAR_LIMIT, OnOffType.ON);

        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
        verify(chargePoint, never()).send(argThat(r -> r instanceof ClearChargingProfileRequest));
        verify(callback, org.mockito.Mockito.atLeastOnce())
                .stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), eq(UnDefType.UNDEF));
    }

    @Test
    void aChargePointMaxCapKeepsTheNoteOfAStopStillOnTheConnector() {
        rememberStop();
        when(thing.getConfiguration())
                .thenReturn(new Configuration(Map.of("profilePurpose", PURPOSE_CHARGE_POINT_MAX)));
        OcppChargePointHandler chargePoint = chargerApplying(10.0);
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        when(chargePoint.send(argThat(r -> r instanceof ClearChargingProfileRequest clear
                && clear.getChargingProfilePurpose() == ChargingProfilePurposeType.TxDefaultProfile)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("offline")));
        handler.initialize();

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CLEAR_LIMIT, OnOffType.ON);

        verify(chargePoint).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        verify(thing, never()).setProperty(PROPERTY_PERSISTED_STOP, null);
    }

    /** A cap on connector 0 does not overwrite a 0 A default an earlier run left on the connector itself. */
    @Test
    void aStopLeftByAnEarlierRunIsReleasedInChargePointMaxModeEvenWithAStartLimit() {
        rememberStop();
        when(thing.getConfiguration())
                .thenReturn(new Configuration(Map.of("profilePurpose", PURPOSE_CHARGE_POINT_MAX, "startLimit", 8)));
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);

        handler.initialize();

        verify(chargePoint)
                .send(argThat(r -> r instanceof ClearChargingProfileRequest clear && clear.getConnectorId() == 1
                        && clear.getChargingProfilePurpose() == ChargingProfilePurposeType.TxDefaultProfile));
        verify(chargePoint).send(argThat(
                r -> r instanceof SetChargingProfileRequest set && set.getConnectorId() == 0 && sentLimit(set) == 8.0));
    }

    @Test
    void switchingToChargePointMaxReleasesAStopTheEarlierModeLeft() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        rememberStop();
        when(thing.getConfiguration())
                .thenReturn(new Configuration(Map.of("profilePurpose", PURPOSE_CHARGE_POINT_MAX)));

        handler.thingUpdated(thing);

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    private OcppChargePointHandler attachChargePointMax() {
        when(thing.getConfiguration()).thenReturn(new org.openhab.core.config.core.Configuration(
                java.util.Map.of("profilePurpose", "ChargePointMaxProfile")));
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        return chargePoint;
    }

    private void rememberStop() {
        when(thing.getProperties()).thenReturn(java.util.Map.of(PROPERTY_PERSISTED_STOP, "true"));
    }

    private static boolean isClear(Request request) {
        return request instanceof ClearChargingProfileRequest;
    }

    /**
     * The bug this guards. A session that ends stopped leaves 0 A in the charger's persistent default profile,
     * which outlives the runtime that wrote it: openHAB restarts knowing no limit, the stop stands, and every
     * charge after it is suspended with nothing on screen to say why. A rule that only writes on change never
     * lifts it.
     */
    @Test
    void aStopLeftByAnEarlierRunIsReleased() {
        rememberStop();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        handler.onChargePointReady();

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    /**
     * The other half, and the reason this reads the remembered value instead of clearing on principle: a cap is
     * somebody's fuse. Dropping it on every restart would trade a charge that never starts for one that draws
     * more than the wiring allows.
     */
    @Test
    void aReleasedStopShowsTheConnectorAsNoLongerPaused() {
        rememberStop();
        attachReadyChargePoint();

        handler.onChargePointReady();

        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_PAUSE)), eq(OnOffType.OFF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), eq(UnDefType.UNDEF));
    }

    @Test
    void aCapLeftByAnEarlierRunIsLeftExactlyWhereItIs() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        handler.onChargePointReady();

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    @Test
    void nothingRememberedIsNothingToRelease() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        handler.onChargePointReady();

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    /** This run's own pause is live intent, not residue, so releasing it would start a car somebody stopped. */
    @Test
    void aPauseThisRunSetIsNotMistakenForResidue() {
        rememberStop();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        command(CHANNEL_PAUSE, OnOffType.ON);
        clearInvocations(chargePoint);

        handler.onChargePointReady();

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    /** The wallboxes reconnect all day; only the first readiness of a run has anything to account for. */
    @Test
    void aStopIsReleasedOnceNotOnEveryReconnect() {
        rememberStop();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        handler.onChargePointReady();
        handler.onChargePointReady();

        verify(chargePoint, times(1)).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    /** A restart mid-session must not lift the transaction's own cap along with the old stop. */
    @Test
    void releasingAStopLeavesTheTransactionsOwnCap() {
        rememberStop();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        handler.onChargePointReady();

        verify(chargePoint).send(argThat(r -> r instanceof ClearChargingProfileRequest clear
                && clear.getChargingProfilePurpose() == ChargingProfilePurposeType.TxDefaultProfile));
    }

    @Test
    void aConnectorAddedToAConnectedChargerReleasesTheStop() {
        rememberStop();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);

        handler.initialize();

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    /**
     * Joins the two halves: the release above can only work if the run that persisted the stop wrote it down.
     * A pause carried past its transaction is exactly how a charger ends up holding one.
     */
    @Test
    void aPauseCarriedPastATransactionIsWrittenDown() {
        attachReadyChargePoint();
        startTransaction(7);
        command(CHANNEL_PAUSE, OnOffType.ON);

        endTransaction(7);

        verify(thing).setProperty(eq(PROPERTY_PERSISTED_STOP), org.mockito.ArgumentMatchers.endsWith("#1"));
    }

    /** Carrying a cap past a transaction overwrites the stop on the charger, so the note goes with it. */
    @Test
    void aCapCarriedPastATransactionForgetsAnEarlierStop() {
        rememberStop();
        attachReadyChargePoint();
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        endTransaction(7);

        verify(thing).setProperty(PROPERTY_PERSISTED_STOP, null);
    }

    /**
     * The churn guard. A connector that always writes the default profile does so on every solar ramp step, and
     * a property update puts the Thing through the registry each time, so an unchanged state writes nothing.
     */
    @Test
    void aRampingCapWritesNoPropertyWhenNoStopIsRemembered() {
        attachReadyChargePoint();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(12));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(14));

        verify(thing, never()).setProperty(eq(PROPERTY_PERSISTED_STOP), any());
    }

    private void startTransaction(int transactionId) {
        startTransaction(1, transactionId);
    }

    private void startTransaction(int outlet, int transactionId) {
        handler.onTransactionStarted(outlet,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), transactionId));
    }

    private void endTransaction(int transactionId) {
        handler.onTransactionEnded(1,
                Ocpp16Events.toEnded(new eu.chargetime.ocpp.model.core.StopTransactionRequest(1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC), transactionId), transactionId));
    }

    private static SetChargingProfileRequest lastProfile(OcppChargePointHandler chargePoint) {
        ArgumentCaptor<Request> captor = ArgumentCaptor.forClass(Request.class);
        verify(chargePoint, org.mockito.Mockito.atLeastOnce()).send(captor.capture());
        List<Request> sent = captor.getAllValues();
        return (SetChargingProfileRequest) sent.get(sent.size() - 1);
    }

    @Test
    void aRepeatedDefaultTheChargerAlreadyAppliesIsNotWrittenAgain() {
        OcppChargePointHandler chargePoint = chargerApplying(10.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint, callback);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)),
                eq(new QuantityType<>(10.0, Units.AMPERE)));
    }

    @Test
    void theFirstDefaultIsWrittenWithoutAsking() {
        OcppChargePointHandler chargePoint = chargerApplying(10.0);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        assertEquals(10.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aChangedDefaultIsWrittenWithoutAsking() {
        OcppChargePointHandler chargePoint = chargerApplying(12.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(12));

        verify(chargePoint, never()).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        assertEquals(12.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aRepeatTheChargerDoesNotConfirmIsWritten() {
        OcppChargePointHandler chargePoint = chargerApplying(16.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        assertEquals(10.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aRepeatedStopIsNotWrittenAgain() {
        OcppChargePointHandler chargePoint = chargerApplying(0.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(0));
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(0));

        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void liftingAPauseIsWrittenEvenWhenTheReadSaysTheLimitIsBack() {
        AtomicReference<@Nullable Double> reported = new AtomicReference<>(32.0);
        OcppChargePointHandler chargePoint = chargerReporting(reported);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(32));
        startTransaction(7);
        command(CHANNEL_PAUSE, OnOffType.ON);
        reported.set(0.0);
        endTransaction(7);
        reported.set(32.0);
        clearInvocations(chargePoint);

        command(CHANNEL_PAUSE, OnOffType.OFF);

        assertEquals(32.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void liftingAPauseThatWentUnansweredIsWrittenWhateverTheReadSays() {
        OcppChargePointHandler chargePoint = chargerApplying(32.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(32));
        when(chargePoint.send(argThat(r -> r instanceof SetChargingProfileRequest && sentLimit(r) == 0.0)))
                .thenReturn(CompletableFuture.failedFuture(new TimeoutException()));
        command(CHANNEL_PAUSE, OnOffType.ON);
        clearInvocations(chargePoint);

        command(CHANNEL_PAUSE, OnOffType.OFF);

        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest && sentLimit(r) == 32.0));
    }

    @Test
    void anOlderLimitAcceptedWhileANewerOneIsOnItsWayIsNotTakenForTheStoredDefault() {
        OcppChargePointHandler chargePoint = chargerApplying(10.0);
        CompletableFuture<Confirmation> older = new CompletableFuture<>();
        CompletableFuture<Confirmation> newer = new CompletableFuture<>();
        when(chargePoint.send(argThat(r -> r instanceof SetChargingProfileRequest))).thenReturn(older)
                .thenReturn(newer);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(12));
        older.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void raisingA0ALimitIsWrittenEvenWhenTheReadMatches() {
        AtomicReference<@Nullable Double> reported = new AtomicReference<>(5.0);
        OcppChargePointHandler chargePoint = chargerReporting(reported);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(0));
        reported.set(16.0);
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));

        assertEquals(16.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aReadThatMatchesAnotherLimitIsNotTakenForTheStoredDefault() {
        AtomicReference<@Nullable Double> reported = new AtomicReference<>(5.0);
        OcppChargePointHandler chargePoint = chargerReporting(reported);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        reported.set(16.0);
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));

        assertEquals(16.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aDefaultAfterAClearIsWrittenAgain() {
        OcppChargePointHandler chargePoint = chargerApplying(10.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CLEAR_LIMIT, OnOffType.ON);
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        assertEquals(10.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void theFirstDefaultAfterAChargerBootIsWrittenWithoutAsking() {
        OcppChargePointHandler chargePoint = chargerApplying(10.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        handler.onChargerBooted();
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        assertEquals(10.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aChargerThatDeclinesTheReadStillGetsTheWrite() {
        OcppChargePointHandler chargePoint = chargerApplying(null);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        assertEquals(10.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aChargerWithoutTheReadIsWrittenToAndNotAskedAgain() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.send(any()))
                .thenAnswer(invocation -> invocation.getArgument(0) instanceof GetCompositeScheduleRequest
                        ? CompletableFuture.failedFuture(new CallErrorException("NotSupported", "no composite", null))
                        : CompletableFuture
                                .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted)));

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, times(1)).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        assertEquals(3, limitRequests(chargePoint).size());
    }

    @Test
    void aLimitDuringATransactionIsNotReadBack() {
        OcppChargePointHandler chargePoint = chargerApplying(10.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        startTransaction(7);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        assertEquals(2, limitRequests(chargePoint).size());
    }

    @Test
    void aSlowReadDoesNotOverwriteANewerLimit() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        CompletableFuture<Confirmation> slowRead = new CompletableFuture<>();
        when(chargePoint.send(any()))
                .thenAnswer(invocation -> invocation.getArgument(0) instanceof GetCompositeScheduleRequest ? slowRead
                        : CompletableFuture
                                .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted)));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(12));
        slowRead.complete(new GetCompositeScheduleConfirmation(GetCompositeScheduleStatus.Rejected));

        assertEquals(2, limitRequests(chargePoint).size());
        assertEquals(12.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aReadAnsweredAfterAReinitialisationWritesNothing() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        CompletableFuture<Confirmation> slowRead = new CompletableFuture<>();
        when(chargePoint.send(any()))
                .thenAnswer(invocation -> invocation.getArgument(0) instanceof GetCompositeScheduleRequest ? slowRead
                        : CompletableFuture
                                .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted)));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        handler.dispose();
        when(chargePoint.isReady()).thenReturn(false);
        handler.initialize();
        slowRead.complete(new GetCompositeScheduleConfirmation(GetCompositeScheduleStatus.Rejected));

        verify(chargePoint, times(1)).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void aRepeatedChargePointMaxCapIsReadBackAndSkipped() {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("profilePurpose", "ChargePointMaxProfile")));
        OcppChargePointHandler chargePoint = chargerApplying(10.0);
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        verify(chargePoint, never()).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void readsStopAfterThreeThatSayNothing() {
        OcppChargePointHandler chargePoint = chargerApplying(null);
        for (int i = 0; i < 5; i++) {
            command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        }

        verify(chargePoint, times(3)).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        assertEquals(5, limitRequests(chargePoint).size());
    }

    @Test
    void aUsableReadResetsTheFailedReadCount() {
        AtomicReference<@Nullable Double> reported = new AtomicReference<>(null);
        OcppChargePointHandler chargePoint = chargerReporting(reported);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        reported.set(16.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        reported.set(null);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, times(5)).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
    }

    @Test
    void aChargerReportingOnePhaseConfirmsADefaultThatNamesNone() {
        OcppChargePointHandler chargePoint = chargerReporting(new AtomicReference<>(10.0), 1);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void aRepeatOnOnePhaseIsWrittenWhenTheChargerStatesNoPhaseCount() {
        OcppChargePointHandler chargePoint = chargerApplying(10.0);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_NUMBER_PHASES, new DecimalType(1));
        clearInvocations(chargePoint);

        command(CHANNEL_NUMBER_PHASES, new DecimalType(1));

        verify(chargePoint).send(argThat(r -> r instanceof GetCompositeScheduleRequest));
        assertEquals(10.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aChargeEndingOnAnotherLimitStartsTheNextAtTheStartLimit() {
        OcppChargePointHandler chargePoint = attachWithStartLimit(8);
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));
        clearInvocations(chargePoint);

        endTransaction(7);

        SetChargingProfileRequest next = lastProfile(chargePoint);
        assertEquals(ChargingProfilePurposeType.TxDefaultProfile,
                next.getCsChargingProfiles().getChargingProfilePurpose());
        assertEquals(8.0, sentLimit(next));
    }

    @Test
    void aChargeEndingPausedStartsTheNextAtTheStartLimitUnpaused() {
        OcppChargePointHandler chargePoint = attachWithStartLimit(8);
        startTransaction(7);
        command(CHANNEL_PAUSE, OnOffType.ON);
        clearInvocations(chargePoint, callback);

        endTransaction(7);

        assertEquals(8.0, sentLimit(lastProfile(chargePoint)));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_PAUSE)), eq(OnOffType.OFF));
    }

    @Test
    void aChargeNobodyThrottledStillEndsAtTheStartLimit() {
        OcppChargePointHandler chargePoint = attachWithStartLimit(8);
        startTransaction(7);
        clearInvocations(chargePoint);

        endTransaction(7);

        assertEquals(8.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void theStartLimitIsWhereAChargerStartsOutOnce() {
        OcppChargePointHandler chargePoint = attachWithStartLimit(8);
        handler.onChargePointReady();
        handler.onChargePointReady();

        verify(chargePoint, times(1)).send(argThat(r -> r instanceof SetChargingProfileRequest));
        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest && sentLimit(r) == 8.0));
    }

    @Test
    void aConnectorAddedToAConnectedChargerStartsAtTheStartLimit() {
        OcppChargePointHandler chargePoint = attachWithStartLimit(8);

        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest && sentLimit(r) == 8.0));
    }

    @Test
    void aLimitOfThisRunIsNotReplacedByTheStartLimit() {
        OcppChargePointHandler chargePoint = attachWithStartLimit(8);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(12));
        clearInvocations(chargePoint);

        handler.onChargePointReady();

        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    private OcppChargePointHandler attachWithStartLimit(double amps) {
        when(thing.getConfiguration())
                .thenReturn(new org.openhab.core.config.core.Configuration(java.util.Map.of("startLimit", amps)));
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        return chargePoint;
    }

    /** A charge point that reports {@code limit} amps in force now, or declines to say when it is null. */
    private OcppChargePointHandler chargerApplying(@Nullable Double limit) {
        return chargerReporting(new AtomicReference<>(limit));
    }

    /** As {@link #chargerApplying}, with the reported limit read again on every request. */
    private OcppChargePointHandler chargerReporting(AtomicReference<@Nullable Double> reported) {
        return chargerReporting(reported, null);
    }

    private OcppChargePointHandler chargerReporting(AtomicReference<@Nullable Double> reported,
            @Nullable Integer numberPhases) {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.send(any())).thenAnswer(invocation -> {
            Double limit = reported.get();
            Request request = invocation.getArgument(0);
            if (request instanceof GetCompositeScheduleRequest) {
                GetCompositeScheduleConfirmation answer = new GetCompositeScheduleConfirmation(
                        limit == null ? GetCompositeScheduleStatus.Rejected : GetCompositeScheduleStatus.Accepted);
                if (limit != null) {
                    answer.setChargingSchedule(new eu.chargetime.ocpp.model.core.ChargingSchedule(
                            eu.chargetime.ocpp.model.core.ChargingRateUnitType.A,
                            new eu.chargetime.ocpp.model.core.ChargingSchedulePeriod[] {
                                    new eu.chargetime.ocpp.model.core.ChargingSchedulePeriod(0, limit) }));
                    answer.getChargingSchedule().getChargingSchedulePeriod()[0].setNumberPhases(numberPhases);
                }
                return CompletableFuture.completedFuture(answer);
            }
            if (request instanceof ClearChargingProfileRequest) {
                return CompletableFuture
                        .completedFuture(new ClearChargingProfileConfirmation(ClearChargingProfileStatus.Accepted));
            }
            return CompletableFuture
                    .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        });
        return chargePoint;
    }

    /** The profile writes and clears sent so far, without the read-backs that may come before them. */
    private static List<Request> limitRequests(OcppChargePointHandler chargePoint) {
        ArgumentCaptor<Request> captor = ArgumentCaptor.forClass(Request.class);
        verify(chargePoint, org.mockito.Mockito.atLeastOnce()).send(captor.capture());
        return captor.getAllValues().stream().filter(r -> !(r instanceof GetCompositeScheduleRequest)).toList();
    }

    private static double sentLimit(Request request) {
        return ((SetChargingProfileRequest) request).getCsChargingProfiles().getChargingSchedule()
                .getChargingSchedulePeriod()[0].getLimit();
    }

    @Test
    void unpausingWithoutALimitClearsTheProfileInsteadOfSuspending() {
        // Un-pause with no stored limit must clear the cap, not re-send 0 A (0 A reads as suspend).
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        command(CHANNEL_PAUSE, OnOffType.ON);
        command(CHANNEL_PAUSE, OnOffType.OFF);

        List<Request> requests = limitRequests(chargePoint);
        assertEquals(2, requests.size());

        assertTrue(requests.get(0) instanceof SetChargingProfileRequest, "pause must send a SetChargingProfile");
        assertEquals(0.0, sentLimit(requests.get(0)), "pause must cap the connector at 0 A");

        Request unpause = requests.get(1);
        assertTrue(unpause instanceof ClearChargingProfileRequest,
                "un-pausing without a limit must clear the profile, not re-send 0 A");
        ClearChargingProfileRequest clear = (ClearChargingProfileRequest) unpause;
        assertEquals(Integer.valueOf(1), clear.getConnectorId(), "clear must target this connector");
        assertEquals(Integer.valueOf(0), clear.getStackLevel(), "clear must target our stack level");
        verify(callback, org.mockito.Mockito.atLeastOnce())
                .stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), eq(UnDefType.UNDEF));
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)),
                eq(new org.openhab.core.library.types.QuantityType<>(0.0, org.openhab.core.library.unit.Units.AMPERE)));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_PAUSE)), eq(OnOffType.OFF));
    }

    @Test
    void aZeroChargeLimitStopsTheChargeRatherThanLiftingTheCap() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(0));

        assertEquals(0.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aNegativeChargeLimitStopsTheChargeToo() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(-3));

        assertEquals(0.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aZeroPowerLimitStopsTheCharge() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        command(CHANNEL_POWER_LIMIT, new DecimalType(0));

        assertEquals(0.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void clearLimitHandsTheCurrentBackToTheCharger() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        command(CHANNEL_CLEAR_LIMIT, OnOffType.ON);

        List<Request> requests = limitRequests(chargePoint);
        assertEquals(2, requests.size());
        assertTrue(requests.get(1) instanceof ClearChargingProfileRequest);
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), eq(UnDefType.UNDEF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CLEAR_LIMIT)), eq(OnOffType.OFF));
    }

    @Test
    void aLimitClearedDuringAPauseIsLiftedWhenThePauseEnds() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_PAUSE, OnOffType.ON);

        command(CHANNEL_CLEAR_LIMIT, OnOffType.ON);
        assertEquals(2, limitRequests(chargePoint).size());
        command(CHANNEL_PAUSE, OnOffType.OFF);

        List<Request> requests = limitRequests(chargePoint);
        assertEquals(3, requests.size());
        assertTrue(requests.get(2) instanceof ClearChargingProfileRequest);
    }

    @Test
    void unpausingWithAZeroLimitKeepsTheChargeStopped() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(0));
        command(CHANNEL_PAUSE, OnOffType.ON);

        command(CHANNEL_PAUSE, OnOffType.OFF);

        assertEquals(0.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aResumeIsPublishedEvenWhenTheChargerReportsNoProfileToClear() {
        // A charger with no matching profile answers ClearChargingProfile Unknown (not Accepted); still uncapped.
        OcppChargePointHandler chargePoint = attachReadyChargePoint(ClearChargingProfileStatus.Unknown);

        command(CHANNEL_CLEAR_LIMIT, OnOffType.ON);

        ArgumentCaptor<Request> captor = ArgumentCaptor.forClass(Request.class);
        verify(chargePoint, times(1)).send(captor.capture());
        assertTrue(captor.getValue() instanceof ClearChargingProfileRequest, "clear-limit must clear the cap");
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), eq(UnDefType.UNDEF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_PAUSE)), eq(OnOffType.OFF));
    }

    @Test
    void unpausingRestoresAPreviouslySetLimit() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));
        command(CHANNEL_PAUSE, OnOffType.ON);
        command(CHANNEL_PAUSE, OnOffType.OFF);

        List<Request> requests = limitRequests(chargePoint);
        assertEquals(3, requests.size());

        assertEquals(16.0, sentLimit(requests.get(0)), "the explicit limit must be sent");
        assertEquals(0.0, sentLimit(requests.get(1)), "pause must cap at 0 A");
        Request unpause = requests.get(2);
        assertTrue(unpause instanceof SetChargingProfileRequest,
                "un-pausing with a set limit must restore it, not clear the cap");
        assertEquals(16.0, sentLimit(unpause), "un-pausing must restore the previous 16 A limit");
    }

    @Test
    void aRefreshAnswersWithTheLimitAndPauseTheChargerAccepted() {
        attachReadyChargePoint();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));
        command(CHANNEL_PAUSE, OnOffType.ON);
        clearInvocations(callback);

        command(CHANNEL_CHARGE_LIMIT, RefreshType.REFRESH);
        command(CHANNEL_PAUSE, RefreshType.REFRESH);

        assertChannel(CHANNEL_CHARGE_LIMIT,
                new org.openhab.core.library.types.QuantityType<>(16.0, org.openhab.core.library.unit.Units.AMPERE));
        assertChannel(CHANNEL_PAUSE, OnOffType.ON);
    }

    @Test
    void aRefreshDoesNotAnswerWithALimitTheChargerNeverTook() {
        // No charge point: the limit is only remembered for later, so the channel never reported it.
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));

        command(CHANNEL_CHARGE_LIMIT, RefreshType.REFRESH);

        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), any());
    }

    @Test
    void aRefreshAnswersIdTagWithTheTokenTheSessionRunsOn() {
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "CARD-9", 0,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));
        clearInvocations(callback);

        command(CHANNEL_ID_TAG, RefreshType.REFRESH);

        assertChannel(CHANNEL_ID_TAG, new StringType("CARD-9"));
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_ID_TAG)),
                eq(new StringType("openhab")));
    }

    @Test
    void aRefreshAnswersIdTagWithTheTokenTheNextStartWillPresent() {
        command(CHANNEL_ID_TAG, new StringType("CARD-2"));
        clearInvocations(callback);

        command(CHANNEL_ID_TAG, RefreshType.REFRESH);

        assertChannel(CHANNEL_ID_TAG, new StringType("CARD-2"));
    }

    @Test
    void aRefreshAnswersWithTheLastMeterReading() {
        handler.onMeterValues(1, meterValues("Energy.Active.Import.Register", null, "kWh", "1.6"));
        clearInvocations(callback);

        command(CHANNEL_ENERGY_ACTIVE_IMPORT, RefreshType.REFRESH);

        assertChannel(CHANNEL_ENERGY_ACTIVE_IMPORT, new org.openhab.core.library.types.QuantityType<>(1.6,
                org.openhab.core.library.unit.Units.KILOWATT_HOUR));
    }

    @Test
    void aRefreshAnswersWithTheRunningTransaction() {
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));

        command(CHANNEL_TRANSACTION_ID, RefreshType.REFRESH);
        command(CHANNEL_METER_START, RefreshType.REFRESH);

        verify(callback, times(2)).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_TRANSACTION_ID)),
                eq(new DecimalType(7)));
        verify(callback, times(2)).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_METER_START)), eq(
                new org.openhab.core.library.types.QuantityType<>(100, org.openhab.core.library.unit.Units.WATT_HOUR)));
    }

    @Test
    void aRefreshCannotReplayATransactionThatAStopEndedMeanwhile() throws Exception {
        CountDownLatch inRefresh = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean pauseNextReplay = new AtomicBoolean(false);
        OcppConnectorHandler racing = new OcppConnectorHandler(thing) {
            @Override
            protected void updateState(String channelID, State state) {
                if (CHANNEL_TRANSACTION_ID.equals(channelID) && state instanceof DecimalType
                        && pauseNextReplay.getAndSet(false)) {
                    inRefresh.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.updateState(channelID, state);
            }
        };
        racing.setCallback(callback);
        racing.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));
        List<State> seen = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> seen.add(invocation.getArgument(1))).when(callback)
                .stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_TRANSACTION_ID)), any());
        pauseNextReplay.set(true);

        Thread refresh = new Thread(
                () -> racing.handleCommand(new ChannelUID(THING_UID, CHANNEL_TRANSACTION_ID), RefreshType.REFRESH));
        Thread stop = new Thread(() -> racing.onTransactionEnded(1,
                Ocpp16Events.toEnded(new eu.chargetime.ocpp.model.core.StopTransactionRequest(1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC), 7), 7)));
        try {
            refresh.start();
            assertTrue(inRefresh.await(5, TimeUnit.SECONDS));
            stop.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (stop.getState() != Thread.State.TERMINATED && !blockedOn(stop, refresh)) {
                assertTrue(System.nanoTime() < deadline, "the stop neither finished nor waited for the refresh");
                Thread.sleep(1);
            }
        } finally {
            release.countDown();
            refresh.join(5000);
            stop.join(5000);
        }

        assertEquals(UnDefType.UNDEF, seen.get(seen.size() - 1));
    }

    private static boolean blockedOn(Thread waiter, Thread owner) {
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(waiter.threadId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED
                && info.getLockOwnerId() == owner.threadId();
    }

    @Test
    void aReadingMappedWhileTheConnectorIsReassignedIsNotReplayedByARefresh() {
        handler.initialize();
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", 2)));
        AtomicBoolean reassigned = new AtomicBoolean();
        when(thing.getChannel(any(ChannelUID.class))).thenAnswer(invocation -> {
            if (reassigned.compareAndSet(false, true)) {
                handler.thingUpdated(thing);
            }
            return mock(Channel.class);
        });

        handler.onMeterValues(1, meterValues("Voltage", null, "V", "230"));
        assertTrue(reassigned.get());
        clearInvocations(callback);
        command(CHANNEL_VOLTAGE, RefreshType.REFRESH);
        command(CHANNEL_TIMESTAMP, RefreshType.REFRESH);

        verify(callback, never()).stateUpdated(any(), any());
        assertEquals(OcppConnectorHandler.NOT_SERVING, handler.runAt(1));
    }

    @Test
    void aStatusAppliedWhileTheConnectorIsReassignedIsNotReplayedByARefresh() {
        handler.initialize();
        reassignOnFirstUpdateOf(CHANNEL_STATUS);

        handler.onStatusNotification(1, status(ChargePointStatus.Charging));
        clearInvocations(callback);
        command(CHANNEL_CABLE_CONNECTED, RefreshType.REFRESH);
        command(CHANNEL_AVAILABILITY, RefreshType.REFRESH);
        command(CHANNEL_CHARGING, RefreshType.REFRESH);

        verify(callback, never()).stateUpdated(any(), any());
        assertEquals(OcppConnectorHandler.NOT_SERVING, handler.runAt(1));
    }

    @Test
    void aStartAppliedWhileTheConnectorIsReassignedIsNotReplayedByARefresh() {
        handler.initialize();
        reassignOnFirstUpdateOf(CHANNEL_TRANSACTION_ID);

        startTransaction(7);
        clearInvocations(callback);
        command(CHANNEL_ID_TAG, RefreshType.REFRESH);
        command(CHANNEL_METER_START, RefreshType.REFRESH);

        // The move itself cleared what the previous connector had shown.
        verify(callback, never()).stateUpdated(any(), argThat(state -> state != UnDefType.UNDEF));
        assertEquals(OcppConnectorHandler.NOT_SERVING, handler.runAt(1));
    }

    private void reassignOnFirstUpdateOf(String channelId) {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", 2)));
        AtomicBoolean reassigned = new AtomicBoolean();
        doAnswer(invocation -> {
            if (reassigned.compareAndSet(false, true)) {
                handler.thingUpdated(thing);
            }
            return null;
        }).when(callback).stateUpdated(eq(new ChannelUID(THING_UID, channelId)), any());
    }

    @Test
    void aReadingHandledBetweenDisposeAndInitializeIsNotReplayedByARefresh() {
        handler.initialize();
        handler.dispose();
        handler.onMeterValues(1, meterValues("Energy.Active.Import.Register", null, "kWh", "1.6"));
        handler.initialize();
        clearInvocations(callback);

        command(CHANNEL_ENERGY_ACTIVE_IMPORT, RefreshType.REFRESH);

        verify(callback, never()).stateUpdated(any(), any());
    }

    @Test
    void aMoveLeavesTheLimitAndPauseOfThePreviousConnectorBehind() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(6));
        command(CHANNEL_PAUSE, OnOffType.ON);
        clearInvocations(callback);

        moveToConnector2();

        assertChannel(CHANNEL_CHARGE_LIMIT, UnDefType.UNDEF);
        assertChannel(CHANNEL_PAUSE, OnOffType.OFF);
        clearInvocations(chargePoint);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));
        verify(chargePoint)
                .send(argThat(r -> r instanceof SetChargingProfileRequest profile && profile.getConnectorId() == 2
                        && profile.getCsChargingProfiles().getChargingSchedule().getChargingSchedulePeriod()[0]
                                .getLimit() == 16.0));
    }

    @Test
    void anotherChargePointIsAMoveAndAnotherSettingIsNot() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(6));
        clearInvocations(callback);
        handler.thingUpdated(thing);
        verify(callback, never()).stateUpdated(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT), UnDefType.UNDEF);

        Bridge other = mock(Bridge.class);
        when(other.getHandler()).thenReturn(chargePoint);
        ThingUID otherUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "other");
        when(callback.getBridge(otherUID)).thenReturn(other);
        when(thing.getBridgeUID()).thenReturn(otherUID);
        handler.thingUpdated(thing);

        assertChannel(CHANNEL_CHARGE_LIMIT, UnDefType.UNDEF);
    }

    @Test
    void aReadingRoutedBeforeTheThingMovedToAnotherConnectorIsNotReplayedByARefresh() {
        handler.initialize();
        int oldOutlet = 1;
        moveToConnector2();

        handler.onMeterValues(oldOutlet, meterValues("Energy.Active.Import.Register", null, "kWh", "1.6"));
        clearInvocations(callback);
        command(CHANNEL_ENERGY_ACTIVE_IMPORT, RefreshType.REFRESH);
        command(CHANNEL_TIMESTAMP, RefreshType.REFRESH);

        assertEquals(OcppConnectorHandler.NOT_SERVING, handler.runAt(1));
        verify(callback, never()).stateUpdated(any(), any());
    }

    @Test
    void anAvailableRoutedBeforeTheThingMovedLeavesTheNextTransactionOpen() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        startTransaction(7);
        int oldOutlet = 1;
        moveToConnector2();
        startTransaction(2, 8);

        handler.onStatusNotification(oldOutlet, status(ChargePointStatus.Available));
        clearInvocations(callback, chargePoint);
        command(CHANNEL_TRANSACTION_ID, RefreshType.REFRESH);
        command(CHANNEL_CHARGING, OnOffType.OFF);

        verify(chargePoint, never()).transactionCompleted(anyInt());
        assertChannel(CHANNEL_TRANSACTION_ID, new DecimalType(8));
        verify(chargePoint).send(argThat(r -> r instanceof RemoteStopTransactionRequest stop
                && Integer.valueOf(8).equals(stop.getTransactionId())));
    }

    @Test
    void aStartOrStopRoutedBeforeTheThingMovedLeavesTheNextTransactionAlone() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        int oldOutlet = 1;
        moveToConnector2();
        startTransaction(2, 8);

        handler.onTransactionEnded(oldOutlet,
                Ocpp16Events.toEnded(new eu.chargetime.ocpp.model.core.StopTransactionRequest(1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC), 8), 8));
        handler.onTransactionStarted(oldOutlet,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 9));
        clearInvocations(callback, chargePoint);
        command(CHANNEL_TRANSACTION_ID, RefreshType.REFRESH);
        command(CHANNEL_CHARGING, OnOffType.OFF);

        assertChannel(CHANNEL_TRANSACTION_ID, new DecimalType(8));
        verify(chargePoint).send(argThat(r -> r instanceof RemoteStopTransactionRequest stop
                && Integer.valueOf(8).equals(stop.getTransactionId())));
    }

    @Test
    void aLimitCarriedPastAStopIsNotSentOnceTheThingMoved() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        AtomicBoolean moved = new AtomicBoolean();
        // The move lands between the stop's bookkeeping and the re-send it asked for.
        when(chargePoint.isReady()).thenAnswer(invocation -> {
            if (moved.compareAndSet(false, true)) {
                moveToConnector2();
                clearInvocations(chargePoint);
            }
            return true;
        });

        endTransaction(7);

        assertTrue(moved.get());
        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void aStuckWatchdogStillRunningWhenTheThingMovedDoesNotUnlockTheNewConnector() {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("stuckStateRecovery", true)));
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        doReturn(mock(ScheduledFuture.class)).when(timer).schedule(any(Runnable.class), anyLong(), any());
        handler.stuckScheduler = timer;
        handler.initialize();
        handler.onStatusNotification(1, status(ChargePointStatus.Preparing));
        ArgumentCaptor<Runnable> watchdog = ArgumentCaptor.forClass(Runnable.class);
        verify(timer).schedule(watchdog.capture(), anyLong(), any());
        when(thing.getConfiguration())
                .thenReturn(new Configuration(Map.of("connectorId", 2, "stuckStateRecovery", true)));
        handler.thingUpdated(thing);
        clearInvocations(chargePoint);

        // Already running when the cancel came, so only the run check stands between it and connector 2.
        watchdog.getValue().run();

        verify(chargePoint, never())
                .send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.UnlockConnectorRequest));
    }

    @Test
    void aStatusRoutedBeforeTheThingMovedLeavesTheNewRunAlone() {
        handler.initialize();
        int oldOutlet = 1;
        moveToConnector2();
        clearInvocations(callback);

        handler.onStatusNotification(oldOutlet, status(ChargePointStatus.Preparing));

        verify(callback, never()).statusUpdated(any(), any());
    }

    @Test
    void aReadingRoutedBeforeTheThingMovedAddsNoChannel() {
        handler.initialize();
        int oldOutlet = 1;
        moveToConnector2();
        clearInvocations(callback);

        handler.onMeterValues(oldOutlet, meterValues("SoC", null, "Percent", "62"));

        verify(callback, never()).thingUpdated(any());
        verify(callback, never()).statusUpdated(any(), any());
    }

    @Test
    void theExternalMeterBelongsToTheConnectorTheThingServesNow() {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("externalEnergyItem", "Meter")));
        handler.initialize();
        when(thing.getConfiguration())
                .thenReturn(new Configuration(Map.of("connectorId", 2, "externalEnergyItem", "Meter")));
        handler.thingUpdated(thing);

        assertNull(handler.externalMeter(1));
        assertNotNull(handler.externalMeter(2));
    }

    @Test
    void aStartRoutedDuringRecoveryIsNotOverwrittenByTheStoredTransaction() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenAnswer(invocation -> {
            startTransaction(9);
            return 7;
        });
        handler.initialize();
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGING, OnOffType.OFF);

        verify(chargePoint).send(argThat(r -> r instanceof RemoteStopTransactionRequest stop
                && Integer.valueOf(9).equals(stop.getTransactionId())));
    }

    @Test
    void aProfileRefusedAfterTheThingMovedDoesNotSwitchOffTheNewRun() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = holdFirstProfile(chargePoint);
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        moveToConnector2();

        answer.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.NotSupported));
        clearInvocations(chargePoint);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(12));

        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void aProfileAcceptedAfterTheThingMovedLeavesTheNewRunsDeferredLimit() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = holdFirstProfile(chargePoint);
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        moveToConnector2();
        when(chargePoint.isReady()).thenReturn(false);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(12));

        answer.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        clearInvocations(chargePoint);
        when(chargePoint.isReady()).thenReturn(true);
        handler.onChargePointReady();

        assertEquals(12.0, sentLimit(lastProfile(chargePoint)));
    }

    /** The first SetChargingProfile stays unanswered until the test completes it; everything else is Accepted. */
    private static CompletableFuture<eu.chargetime.ocpp.model.Confirmation> holdFirstProfile(
            OcppChargePointHandler chargePoint) {
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> held = new CompletableFuture<>();
        AtomicBoolean first = new AtomicBoolean(true);
        // Mockito answers 0 for an Integer, which would read as a recovered transaction.
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        when(chargePoint.send(any())).thenAnswer(invocation -> {
            if (invocation.getArgument(0) instanceof SetChargingProfileRequest && first.getAndSet(false)) {
                return held;
            }
            return CompletableFuture
                    .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        });
        return held;
    }

    @Test
    void aMoveTakesTheTransactionTheStoreHoldsForTheNewConnector() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        when(chargePoint.recoverTransactionId(2)).thenReturn(8);
        handler.initialize();
        startTransaction(7);

        moveToConnector2();
        clearInvocations(chargePoint);
        command(CHANNEL_CHARGING, OnOffType.OFF);
        handler.onStatusNotification(2, status(ChargePointStatus.Available));

        verify(chargePoint).send(argThat(r -> r instanceof RemoteStopTransactionRequest stop
                && Integer.valueOf(8).equals(stop.getTransactionId())));
        verify(chargePoint, never()).transactionCompleted(7);
    }

    @Test
    void aStopAfterAConfigEditClosesTheTransactionTheNewRunRecovered() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        startTransaction(7);
        when(chargePoint.recoverTransactionId(1)).thenReturn(7);
        handler.thingUpdated(thing);

        endTransaction(7);
        clearInvocations(chargePoint);
        command(CHANNEL_CHARGING, OnOffType.OFF);

        verify(chargePoint, never()).send(argThat(r -> r instanceof RemoteStopTransactionRequest));
    }

    @Test
    void aStopRoutedWhileTheNewRunReadsTheStoreIsNotReopenedByIt() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenAnswer(invocation -> {
            // The stop is applied before the store lets go of the transaction it closes.
            endTransaction(7);
            return 7;
        });
        handler.initialize();
        clearInvocations(chargePoint);

        command(CHANNEL_CHARGING, OnOffType.OFF);

        verify(chargePoint, never()).send(argThat(r -> r instanceof RemoteStopTransactionRequest));
    }

    @Test
    void aProfileFailingWhileTheThingIsDisposedLeavesNoRetryBehind() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.profileRetryMillis = 20;
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> held = new CompletableFuture<>();
        AtomicInteger twelves = new AtomicInteger();
        when(chargePoint.send(any())).thenAnswer(invocation -> {
            if (invocation.getArgument(0) instanceof SetChargingProfileRequest request) {
                if (sentLimit(request) == 10) {
                    return held;
                }
                if (twelves.incrementAndGet() == 1) {
                    return CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("no answer"));
                }
            }
            return CompletableFuture
                    .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        });
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        // The old run's profile goes unanswered while the Thing is being torn down.
        doAnswer(invocation -> {
            held.completeExceptionally(new java.util.concurrent.TimeoutException("no answer"));
            return null;
        }).when(chargePoint).unregisterConnector(anyInt(), any());
        handler.thingUpdated(thing);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(12));

        verify(chargePoint, timeout(2000).times(2))
                .send(argThat(r -> r instanceof SetChargingProfileRequest request && sentLimit(request) == 12));
    }

    @Test
    void aProfileClaimedBeforeTheThingMovedIsSentToNeitherConnector() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        AtomicInteger reads = new AtomicInteger();
        // The third read is the send's own check, after the claim and before the dispatch.
        when(chargePoint.getCapabilities()).thenAnswer(invocation -> {
            if (reads.incrementAndGet() == 3) {
                moveToConnector2();
            }
            return ChargerCapabilities.unknown();
        });

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        assertTrue(reads.get() >= 3);
        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void aRememberedStopClaimedBeforeTheThingMovedIsNotReleasedOnTheNewConnector() {
        Map<String, String> properties = keepProperties();
        properties.put(PROPERTY_PERSISTED_STOP, "true");
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.isReady()).thenReturn(false);
        handler.initialize();
        when(chargePoint.isReady()).thenReturn(true);
        AtomicBoolean moved = new AtomicBoolean();
        when(thing.getProperties()).thenAnswer(invocation -> {
            if (moved.compareAndSet(false, true)) {
                moveToConnector2();
            }
            return properties;
        });

        handler.onChargePointReady();

        assertTrue(moved.get());
        verify(chargePoint, never()).send(argThat(r -> r instanceof ClearChargingProfileRequest clear
                && Integer.valueOf(2).equals(clear.getConnectorId())));
    }

    @Test
    void aCommandGivenForThePreviousConnectorIsNotSentToTheNewOne() {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("hardwareMaxCurrentKey", "MaxCurrent")));
        for (String channel : List.of(CHANNEL_AVAILABILITY, CHANNEL_UNLOCK, CHANNEL_CHARGING,
                CHANNEL_HARDWARE_MAX_CURRENT)) {
            setUp();
            when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("hardwareMaxCurrentKey", "MaxCurrent")));
            OcppChargePointHandler chargePoint = attachReadyChargePoint();
            handler.initialize();
            AtomicBoolean moved = new AtomicBoolean();
            when(chargePoint.isReady()).thenAnswer(invocation -> {
                if (moved.compareAndSet(false, true)) {
                    when(thing.getConfiguration()).thenReturn(
                            new Configuration(Map.of("connectorId", 2, "hardwareMaxCurrentKey", "MaxCurrent")));
                    handler.thingUpdated(thing);
                    clearInvocations(chargePoint);
                }
                return true;
            });

            command(channel, CHANNEL_HARDWARE_MAX_CURRENT.equals(channel) ? new DecimalType(16) : OnOffType.ON);

            assertTrue(moved.get(), channel);
            verify(chargePoint, never()).send(any());
        }
    }

    @Test
    void aLimitStillQueuedWhenTheThingMovesIsWithdrawn() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        List<java.util.function.BooleanSupplier> queued = new java.util.ArrayList<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            queued.add(invocation.getArgument(1));
            return new CompletableFuture<>();
        }).when(chargePoint).send(any(), any());
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        assertTrue(queued.get(0).getAsBoolean());

        moveToConnector2();

        assertFalse(queued.get(0).getAsBoolean());
    }

    @Test
    void aStopLeftOnTheOldConnectorIsReleasedWhenTheThingComesBack() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.initialize();
        command(CHANNEL_PAUSE, OnOffType.ON);

        moveToConnector2();
        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
        assertTrue(properties.getOrDefault(PROPERTY_PERSISTED_STOP, "").endsWith("#1"));

        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", 1)));
        handler.thingUpdated(thing);

        verify(chargePoint).send(argThat(r -> r instanceof ClearChargingProfileRequest clear
                && Integer.valueOf(1).equals(clear.getConnectorId())));
        assertFalse(properties.containsKey(PROPERTY_PERSISTED_STOP));
    }

    @Test
    void aStopNotedByAnEarlierVersionStaysWithItsConnector() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.isReady()).thenReturn(false);
        handler.initialize();
        properties.put(PROPERTY_PERSISTED_STOP, "true");

        moveToConnector2();
        when(chargePoint.isReady()).thenReturn(true);
        handler.onChargePointReady();

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
        assertTrue(properties.getOrDefault(PROPERTY_PERSISTED_STOP, "").endsWith("#1"));
    }

    @Test
    void aStopIsReleasedOnTheWayBackAlsoWhenAFileEditDropsTheProperties() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.initialize();
        command(CHANNEL_PAUSE, OnOffType.ON);

        properties.clear();
        moveToConnector2();
        properties.clear();
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", 1)));
        handler.thingUpdated(thing);

        verify(chargePoint).send(argThat(request -> request instanceof ClearChargingProfileRequest clear
                && Integer.valueOf(1).equals(clear.getConnectorId())));
    }

    @Test
    void aStopAcceptedWhileTheThingIsBeingMovedIsReleasedOnTheWayBack() {
        keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.initialize();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> late = new CompletableFuture<>();
        when(chargePoint.send(argThat(SetChargingProfileRequest.class::isInstance))).thenReturn(late);
        command(CHANNEL_PAUSE, OnOffType.ON);
        when(thing.getConfiguration()).thenAnswer(invocation -> {
            // Read between dispose() and initialize().
            late.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
            return new Configuration(Map.of("connectorId", 2));
        });
        handler.thingUpdated(thing);
        assertTrue(late.isDone());
        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));

        org.mockito.Mockito.doReturn(new Configuration(Map.of("connectorId", 1))).when(thing).getConfiguration();
        handler.thingUpdated(thing);

        verify(chargePoint).send(argThat(request -> request instanceof ClearChargingProfileRequest clear
                && Integer.valueOf(1).equals(clear.getConnectorId())));
    }

    @Test
    void aReleaseThatFailsAfterAnEditIsTriedAgain() {
        keepProperties().put(PROPERTY_PERSISTED_STOP, "true");
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> release = new CompletableFuture<>();
        when(chargePoint.send(argThat(ClearChargingProfileRequest.class::isInstance))).thenReturn(release);
        handler.initialize();
        handler.thingUpdated(thing);
        clearInvocations(chargePoint);

        release.completeExceptionally(new IllegalStateException("timeout"));
        handler.onChargePointReady();

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    @Test
    void anUnlockStillQueuedSurvivesAnEditThatDoesNotMoveTheThing() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        List<java.util.function.BooleanSupplier> queued = new java.util.ArrayList<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            queued.add(invocation.getArgument(1));
            return new CompletableFuture<>();
        }).when(chargePoint).send(any(), any());
        command(CHANNEL_UNLOCK, OnOffType.ON);

        handler.thingUpdated(thing);

        assertTrue(queued.get(0).getAsBoolean());
    }

    @Test
    void aStopAcceptedOnceTheThingIsBackIsReleased() {
        keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.initialize();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> late = new CompletableFuture<>();
        when(chargePoint.send(argThat(SetChargingProfileRequest.class::isInstance))).thenReturn(late);
        command(CHANNEL_PAUSE, OnOffType.ON);
        moveToConnector2();
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", 1)));
        handler.thingUpdated(thing);
        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));

        late.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));

        verify(chargePoint).send(argThat(request -> request instanceof ClearChargingProfileRequest clear
                && Integer.valueOf(1).equals(clear.getConnectorId())));
    }

    @Test
    void aStopAcceptedAfterTheThingMovedIsStillNoted() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.initialize();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = new CompletableFuture<>();
        when(chargePoint.send(argThat(r -> r instanceof SetChargingProfileRequest))).thenReturn(answer);
        command(CHANNEL_PAUSE, OnOffType.ON);
        moveToConnector2();

        answer.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));

        assertTrue(properties.getOrDefault(PROPERTY_PERSISTED_STOP, "").endsWith("#1"));
    }

    @Test
    void aMessageOfTheSameConnectorOnAnotherChargerIsNotServed() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        int routed = handler.outletServing(1, chargePoint);
        OcppChargePointHandler other = moveToOtherCharger();
        clearInvocations(callback);

        handler.onStatusNotification(routed, status(ChargePointStatus.Charging));

        verify(callback, never()).stateUpdated(any(), any());
        assertEquals(OcppConnectorHandler.NOT_SERVING, handler.outletServing(1, chargePoint));
        handler.onStatusNotification(handler.outletServing(1, other), status(ChargePointStatus.Charging));
        assertChannel(CHANNEL_STATUS, new StringType("Charging"));
    }

    private OcppChargePointHandler moveToOtherCharger() {
        ThingUID otherUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "other");
        OcppChargePointHandler other = mock(OcppChargePointHandler.class);
        when(other.commands()).thenReturn(new Ocpp16Commands());
        when(other.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        when(other.recoverTransactionId(anyInt())).thenReturn(null);
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(other);
        when(callback.getBridge(otherUID)).thenReturn(bridge);
        when(thing.getBridgeUID()).thenReturn(otherUID);
        handler.thingUpdated(thing);
        return other;
    }

    @Test
    void aBridgeComingOnlineDuringAMoveDoesNotBringThePreviousChargerBack() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.initialize();
        Bridge bridge = callback.getBridge(CHARGE_POINT_UID);
        java.util.concurrent.atomic.AtomicReference<@Nullable OcppChargePointHandler> other = new java.util.concurrent.atomic.AtomicReference<>();
        when(callback.getBridge(CHARGE_POINT_UID)).thenAnswer(invocation -> {
            if (other.get() == null) {
                other.set(moveToOtherCharger());
            }
            return bridge;
        });

        handler.bridgeStatusChanged(new ThingStatusInfo(ThingStatus.ONLINE, ThingStatusDetail.NONE, null));

        assertEquals(OcppConnectorHandler.NOT_SERVING, handler.outletServing(1, chargePoint));
        assertTrue(handler.outletServing(1, java.util.Objects.requireNonNull(other.get())) > 0);
    }

    /** @return the retries scheduled so far, the last one the one that is due */
    private List<Runnable> holdStartRetries(OcppChargePointHandler chargePoint) {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("remoteStartRetries", 2)));
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        List<Runnable> retries = new java.util.ArrayList<>();
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> {
            retries.add(invocation.getArgument(0));
            return mock(ScheduledFuture.class);
        }).when(timer).schedule(any(Runnable.class), anyLong(), any());
        handler.startScheduler = timer;
        when(chargePoint.send(argThat(OcppConnectorHandlerTest::isRemoteStart)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("disconnected")));
        return retries;
    }

    @Test
    void aStartWaitingForItsRetrySurvivesAnEditThatDoesNotMoveTheThing() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        List<Runnable> retries = holdStartRetries(chargePoint);
        handler.initialize();
        command(CHANNEL_CHARGING, OnOffType.ON);
        assertEquals(1, retries.size());

        handler.thingUpdated(thing);
        clearInvocations(chargePoint);
        assertEquals(2, retries.size());
        retries.get(1).run();
        retries.get(0).run();

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isRemoteStart));
    }

    @Test
    void aStartWaitingForItsRetryIsDroppedByAMoveAStopAndARemoval() {
        for (String end : List.of("move", "stop", "removal")) {
            setUp();
            OcppChargePointHandler chargePoint = attachReadyChargePoint();
            List<Runnable> retries = holdStartRetries(chargePoint);
            handler.initialize();
            command(CHANNEL_CHARGING, OnOffType.ON);
            switch (end) {
                case "move" -> moveToConnector2();
                case "stop" -> {
                    command(CHANNEL_CHARGING, OnOffType.OFF);
                    handler.thingUpdated(thing);
                }
                default -> handler.dispose();
            }
            clearInvocations(chargePoint);

            List.copyOf(retries).forEach(Runnable::run);

            assertEquals(1, retries.size(), end);
            verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isRemoteStart));
        }
    }

    @Test
    void aStartUnansweredWhileTheThingIsEditedIsRetriedByTheNextRun() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        List<Runnable> retries = holdStartRetries(chargePoint);
        handler.initialize();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = new CompletableFuture<>();
        when(chargePoint.send(argThat(OcppConnectorHandlerTest::isRemoteStart))).thenReturn(answer);
        command(CHANNEL_CHARGING, OnOffType.ON);

        handler.dispose();
        answer.completeExceptionally(new IllegalStateException("timeout"));
        assertEquals(0, retries.size());
        handler.initialize();
        clearInvocations(chargePoint);
        retries.get(0).run();

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isRemoteStart));
    }

    @Test
    void aStartIsNotSentLongAfterItWasAskedForWhenTheThingWasAway() {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000);
        handler = new OcppConnectorHandler(thing) {
            @Override
            long currentTimeMillis() {
                return now.get();
            }
        };
        handler.setCallback(callback);
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        List<Runnable> retries = holdStartRetries(chargePoint);
        handler.initialize();
        command(CHANNEL_CHARGING, OnOffType.ON);
        handler.dispose();
        now.addAndGet(3_600_000);

        handler.initialize();

        assertEquals(1, retries.size());
    }

    @Test
    void aLimitGivenWhileTheChargerBecomesReadyGoesOut() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        clearInvocations(chargePoint);
        AtomicBoolean first = new AtomicBoolean(true);
        // Ready right after the command found it was not, and before the command noted that its limit waits.
        when(chargePoint.isReady()).thenAnswer(invocation -> {
            if (first.getAndSet(false)) {
                handler.onChargePointReady();
                return false;
            }
            return true;
        });

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        assertEquals(10.0, sentLimit(lastProfile(chargePoint)));
        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void aLimitTheReadyChargerAlreadyTookIsNotSentTwice() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        clearInvocations(chargePoint);
        AtomicInteger looks = new AtomicInteger();
        // Ready right after the command noted that its limit waits.
        when(chargePoint.isReady()).thenAnswer(invocation -> {
            int look = looks.incrementAndGet();
            if (look == 2) {
                handler.onChargePointReady();
            }
            return look > 1;
        });

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest));
    }

    @Test
    void aLimitOvertakenByAPauseGoesOutAsThePause() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        clearInvocations(chargePoint);
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicBoolean pausing = new AtomicBoolean();
        when(chargePoint.isReady()).thenAnswer(invocation -> {
            if (first.getAndSet(false)) {
                pausing.set(true);
                command(CHANNEL_PAUSE, OnOffType.ON);
            }
            return true;
        });

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        assertTrue(pausing.get());
        assertEquals(0.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aStopWhoseAnswerIsLostInAMoveIsReleasedOnTheWayBack() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = holdFirstProfile(chargePoint);
        handler.initialize();
        command(CHANNEL_PAUSE, OnOffType.ON);
        moveToConnector2();

        answer.completeExceptionally(new IllegalStateException("timeout"));

        assertTrue(properties.getOrDefault(PROPERTY_PERSISTED_STOP, "").endsWith("#1"));
    }

    @Test
    void aStopThatNeverLeftOrWasRefusedIsNotNoted() {
        for (boolean sent : List.of(true, false)) {
            setUp();
            Map<String, String> properties = keepProperties();
            OcppChargePointHandler chargePoint = attachReadyChargePoint();
            when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
            handler.initialize();
            CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = new CompletableFuture<>();
            org.mockito.Mockito.doAnswer(invocation -> {
                if (sent) {
                    invocation.<java.util.function.BooleanSupplier> getArgument(1).getAsBoolean();
                }
                return answer;
            }).when(chargePoint).send(any(), any());
            command(CHANNEL_PAUSE, OnOffType.ON);
            moveToConnector2();

            answer.completeExceptionally(
                    sent ? new eu.chargetime.ocpp.CallErrorException("GenericError", "refused", null)
                            : new IllegalStateException("withdrawn"));

            assertFalse(properties.containsKey(PROPERTY_PERSISTED_STOP));
        }
    }

    @Test
    void aStopAnotherThingHasOverwrittenIsNotReleased() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.initialize();
        command(CHANNEL_PAUSE, OnOffType.ON);
        verify(chargePoint).defaultProfileWritten(1, THING_UID, true);
        moveToConnector2();
        when(chargePoint.holdsLimitOfAnother(1, THING_UID)).thenReturn(true);

        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", 1)));
        handler.thingUpdated(thing);

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
        assertFalse(properties.containsKey(PROPERTY_PERSISTED_STOP));
    }

    @Test
    void aReleaseStillQueuedIsWithdrawnByAPause() {
        keepProperties().put(PROPERTY_PERSISTED_STOP, "true");
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        Map<Request, java.util.function.BooleanSupplier> queued = new java.util.LinkedHashMap<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            queued.put(invocation.getArgument(0), invocation.getArgument(1));
            return new CompletableFuture<>();
        }).when(chargePoint).send(any(), any());
        handler.initialize();
        java.util.function.BooleanSupplier release = queued.entrySet().stream().filter(e -> isClear(e.getKey()))
                .map(Map.Entry::getValue).findFirst().orElseThrow();
        assertTrue(release.getAsBoolean());

        command(CHANNEL_PAUSE, OnOffType.ON);

        assertFalse(release.getAsBoolean());
    }

    @Test
    void aReleaseAnsweredAfterAPauseLeavesThePauseOnTheChannel() {
        keepProperties().put(PROPERTY_PERSISTED_STOP, "true");
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> release = new CompletableFuture<>();
        when(chargePoint.send(argThat(ClearChargingProfileRequest.class::isInstance))).thenReturn(release);
        handler.initialize();
        command(CHANNEL_PAUSE, OnOffType.ON);
        clearInvocations(callback);

        release.complete(new ClearChargingProfileConfirmation(ClearChargingProfileStatus.Accepted));

        verify(callback, never()).stateUpdated(new ChannelUID(THING_UID, CHANNEL_PAUSE), OnOffType.OFF);
    }

    @Test
    void aStartStillQueuedIsWithdrawnByAStopOrARemovalAndKeptByAnEdit() {
        for (String end : List.of("stop", "removal", "edit")) {
            setUp();
            OcppChargePointHandler chargePoint = attachReadyChargePoint();
            List<Runnable> retries = holdStartRetries(chargePoint);
            when(thing.getConfiguration()).thenReturn(new Configuration());
            handler.initialize();
            java.util.concurrent.atomic.AtomicReference<java.util.function.BooleanSupplier> wanted = new java.util.concurrent.atomic.AtomicReference<>();
            CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = new CompletableFuture<>();
            doAnswer(invocation -> {
                wanted.set(invocation.getArgument(1));
                return answer;
            }).when(chargePoint).send(argThat(OcppConnectorHandlerTest::isRemoteStart), any());
            command(CHANNEL_CHARGING, OnOffType.ON);
            assertTrue(wanted.get().getAsBoolean());

            if ("stop".equals(end)) {
                command(CHANNEL_CHARGING, OnOffType.OFF);
            } else {
                handler.dispose();
            }

            assertFalse(wanted.get().getAsBoolean(), end);
            answer.completeExceptionally(new IllegalStateException("withdrawn"));
            if ("edit".equals(end)) {
                handler.initialize();
            }
            assertEquals("edit".equals(end) ? 1 : 0, retries.size(), end);
        }
    }

    @Test
    void aStopUnansweredBeforeTheMoveIsNoted() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = holdFirstProfile(chargePoint);
        handler.initialize();
        command(CHANNEL_PAUSE, OnOffType.ON);
        answer.completeExceptionally(new IllegalStateException("timeout"));

        moveToConnector2();

        assertTrue(properties.getOrDefault(PROPERTY_PERSISTED_STOP, "").endsWith("#1"));
        verify(chargePoint).defaultProfileWritten(1, THING_UID, true);
    }

    @Test
    void anOlderLimitAcceptedLeavesTheNewerOneWaiting() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = holdFirstProfile(chargePoint);
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(16));
        when(chargePoint.isReady()).thenReturn(false);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        answer.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        clearInvocations(chargePoint);

        when(chargePoint.isReady()).thenReturn(true);
        handler.onChargePointReady();

        assertEquals(10.0, sentLimit(lastProfile(chargePoint)));
    }

    @Test
    void aStopIsReleasedWhenTheChargerRefusesTheLimitMeantToReplaceIt() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        when(chargePoint.isReady()).thenReturn(false);
        handler.initialize();
        properties.put(PROPERTY_PERSISTED_STOP, "true");
        when(chargePoint.send(argThat(SetChargingProfileRequest.class::isInstance))).thenReturn(
                CompletableFuture.completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Rejected)));
        when(chargePoint.isReady()).thenReturn(true);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isClear));
        verify(chargePoint).defaultProfileWritten(1, THING_UID, false);
        assertFalse(properties.containsKey(PROPERTY_PERSISTED_STOP));
        assertChannel(CHANNEL_PAUSE, OnOffType.OFF);
    }

    @Test
    void aStopOfThisRunStaysWhenTheChargerRefusesTheNextLimit() {
        for (boolean charging : List.of(true, false)) {
            setUp();
            Map<String, String> properties = keepProperties();
            OcppChargePointHandler chargePoint = attachReadyChargePoint();
            when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
            handler.initialize();
            command(CHANNEL_CHARGE_LIMIT, new DecimalType(0));
            if (charging) {
                startTransaction(7);
            }
            when(chargePoint.send(argThat(SetChargingProfileRequest.class::isInstance))).thenReturn(CompletableFuture
                    .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Rejected)));

            command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

            verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
            assertTrue(properties.containsKey(PROPERTY_PERSISTED_STOP));
        }
    }

    @Test
    void aStopOfAnEarlierRunStaysWhenALimitIsRefusedDuringACharge() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        when(chargePoint.isReady()).thenReturn(false);
        handler.initialize();
        properties.put(PROPERTY_PERSISTED_STOP, "true");
        startTransaction(7);
        when(chargePoint.send(argThat(SetChargingProfileRequest.class::isInstance))).thenReturn(
                CompletableFuture.completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Rejected)));
        when(chargePoint.isReady()).thenReturn(true);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    @Test
    void aStopOfAnEarlierRunStaysWhenALimitIsRefusedDuringAChargeOnAnAlwaysDefaultConnector() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        when(chargePoint.isReady()).thenReturn(false);
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("forceTxDefaultProfile", true)));
        handler.initialize();
        properties.put(PROPERTY_PERSISTED_STOP, "true");
        startTransaction(7);
        when(chargePoint.send(argThat(SetChargingProfileRequest.class::isInstance))).thenReturn(
                CompletableFuture.completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Rejected)));
        when(chargePoint.isReady()).thenReturn(true);

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));

        endTransaction(7);

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isClear));
        assertFalse(properties.containsKey(PROPERTY_PERSISTED_STOP));
    }

    @Test
    void aStopOfThisRunStaysWhenALimitIsRefusedAfterAnEdit() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(0));
        handler.thingUpdated(thing);
        when(chargePoint.send(argThat(SetChargingProfileRequest.class::isInstance))).thenReturn(
                CompletableFuture.completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Rejected)));

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
        assertTrue(properties.containsKey(PROPERTY_PERSISTED_STOP));
    }

    @Test
    void aStopOfAnEarlierRunStaysWhenTheChargeStartsBeforeTheLimitIsRefused() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        when(chargePoint.isReady()).thenReturn(false);
        handler.initialize();
        properties.put(PROPERTY_PERSISTED_STOP, "true");
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = holdFirstProfile(chargePoint);
        when(chargePoint.isReady()).thenReturn(true);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        startTransaction(7);

        answer.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Rejected));

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
    }

    @Test
    void aStopOfThisRunWhoseAnswerWasLostStaysWhenTheNextLimitIsRefused() {
        Map<String, String> properties = keepProperties();
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = holdFirstProfile(chargePoint);
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(0));
        answer.completeExceptionally(new java.util.concurrent.TimeoutException("no answer"));
        when(chargePoint.send(argThat(SetChargingProfileRequest.class::isInstance))).thenReturn(
                CompletableFuture.completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Rejected)));

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isClear));
        assertTrue(properties.containsKey(PROPERTY_PERSISTED_STOP));
    }

    private static void sendUnlessWithdrawn(OcppChargePointHandler chargePoint) {
        when(chargePoint.send(any(), any())).thenAnswer(invocation -> {
            java.util.function.BooleanSupplier wanted = invocation.getArgument(1);
            return wanted.getAsBoolean() ? chargePoint.send((Request) invocation.getArgument(0))
                    : CompletableFuture.failedFuture(new IllegalStateException("withdrawn"));
        });
    }

    private Map<String, String> keepProperties() {
        Map<String, String> properties = new ConcurrentHashMap<>();
        when(thing.getProperties()).thenReturn(properties);
        when(thing.setProperty(any(), any())).thenAnswer(invocation -> {
            String value = invocation.getArgument(1);
            return value == null ? properties.remove(invocation.getArgument(0))
                    : properties.put(invocation.getArgument(0), value);
        });
        return properties;
    }

    @Test
    void aLimitCommandedWhileTheThingReinitialisesStillGoesOut() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        AtomicBoolean reinitialised = new AtomicBoolean();
        when(chargePoint.getCapabilities()).thenAnswer(invocation -> {
            if (reinitialised.compareAndSet(false, true)) {
                handler.thingUpdated(thing);
                clearInvocations(chargePoint);
            }
            return ChargerCapabilities.unknown();
        });

        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        assertTrue(reinitialised.get());
        verify(chargePoint)
                .send(argThat(r -> r instanceof SetChargingProfileRequest request && sentLimit(request) == 10));
    }

    @Test
    void aPauseHeldInATransactionSurvivesAConfigEditAndHoldsForTheNextCharge() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        startTransaction(7);
        command(CHANNEL_PAUSE, OnOffType.ON);
        when(chargePoint.recoverTransactionId(1)).thenReturn(7);
        handler.thingUpdated(thing);
        clearInvocations(chargePoint);

        endTransaction(7);

        SetChargingProfileRequest carried = lastProfile(chargePoint);
        assertEquals(ChargingProfilePurposeType.TxDefaultProfile,
                carried.getCsChargingProfiles().getChargingProfilePurpose());
        assertEquals(0.0, sentLimit(carried));
    }

    @Test
    void aLimitCarriedPastAStopStillGoesOutWhenAConfigEditLandsBeforeIt() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        AtomicBoolean edited = new AtomicBoolean();
        // The edit lands between the stop's bookkeeping and the re-send it asked for.
        when(chargePoint.isReady()).thenAnswer(invocation -> {
            if (edited.compareAndSet(false, true)) {
                clearInvocations(chargePoint);
                handler.thingUpdated(thing);
            }
            return true;
        });

        endTransaction(7);

        assertTrue(edited.get());
        SetChargingProfileRequest carried = lastProfile(chargePoint);
        assertEquals(ChargingProfilePurposeType.TxDefaultProfile,
                carried.getCsChargingProfiles().getChargingProfilePurpose());
        assertEquals(10.0, sentLimit(carried));
    }

    @Test
    void aConfigEditDuringAChargeLeavesTheTransactionIdAlone() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        startTransaction(7);
        when(chargePoint.recoverTransactionId(1)).thenReturn(7);
        clearInvocations(callback);

        handler.thingUpdated(thing);

        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_TRANSACTION_ID)),
                eq(UnDefType.UNDEF));
    }

    @Test
    void aProfileInFlightWhenTheConfigIsEditedIsSentAgain() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = holdFirstProfile(chargePoint);
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        handler.thingUpdated(thing);

        answer.completeExceptionally(new java.util.concurrent.TimeoutException("no answer"));

        verify(chargePoint, times(2))
                .send(argThat(r -> r instanceof SetChargingProfileRequest request && sentLimit(request) == 10));
    }

    @Test
    void aLimitWaitingOutTheMinimumIntervalIsSentAfterAConfigEdit() {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("profileMinIntervalMs", 3_600_000)));
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(12));
        when(thing.getConfiguration()).thenReturn(new Configuration());

        handler.thingUpdated(thing);

        verify(chargePoint)
                .send(argThat(r -> r instanceof SetChargingProfileRequest request && sentLimit(request) == 12));
    }

    @Test
    void aLimitCommandedWhileTheThingIsDisposedGoesOutFromTheNextRun() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        doAnswer(invocation -> {
            command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
            return null;
        }).when(chargePoint).unregisterConnector(anyInt(), any());

        handler.dispose();
        verify(chargePoint, never()).send(argThat(r -> r instanceof SetChargingProfileRequest));
        handler.initialize();

        verify(chargePoint)
                .send(argThat(r -> r instanceof SetChargingProfileRequest request && sentLimit(request) == 10));
    }

    @Test
    void aBridgeComingOnlineAfterDisposeDoesNotRegisterTheConnectorAgain() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        handler.dispose();
        clearInvocations(chargePoint);

        handler.bridgeStatusChanged(new ThingStatusInfo(ThingStatus.ONLINE, ThingStatusDetail.NONE, null));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));

        verify(chargePoint, never()).registerConnector(anyInt(), any());
        verify(chargePoint, never()).send(any());
    }

    private void moveToConnector2() {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", 2)));
        handler.thingUpdated(thing);
    }

    @Test
    void anUnlockOverlappingDisposeIsNotReplayedByARefresh() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        handler.initialize();
        when(chargePoint.send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.UnlockConnectorRequest)))
                .thenAnswer(invocation -> {
                    handler.dispose();
                    handler.initialize();
                    return new CompletableFuture<>();
                });

        command(CHANNEL_UNLOCK, OnOffType.ON);
        clearInvocations(callback);
        command(CHANNEL_UNLOCK, RefreshType.REFRESH);

        verify(callback, never()).stateUpdated(any(), any());
    }

    @Test
    void aProfileAnsweredAfterDisposeIsNotReplayedByARefresh() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> late = new CompletableFuture<>();
        when(chargePoint.send(argThat(r -> r instanceof SetChargingProfileRequest))).thenReturn(late);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest));
        handler.dispose();
        when(chargePoint.isReady()).thenReturn(false);
        handler.initialize();
        handler.bridgeStatusChanged(new ThingStatusInfo(ThingStatus.ONLINE, ThingStatusDetail.NONE, null));

        late.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        clearInvocations(callback);
        command(CHANNEL_CHARGE_LIMIT, RefreshType.REFRESH);

        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), any());
    }

    @Test
    void aProfileConfirmedWhileTheConnectorIsDisposedIsNotReplayedByARefresh() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        AtomicBoolean disposed = new AtomicBoolean();
        SetChargingProfileConfirmation accepted = new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted) {
            @Override
            public ChargingProfileStatus getStatus() {
                if (disposed.compareAndSet(false, true)) {
                    handler.dispose();
                }
                return super.getStatus();
            }
        };
        when(chargePoint.send(argThat(r -> r instanceof SetChargingProfileRequest)))
                .thenReturn(CompletableFuture.completedFuture(accepted));
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest));
        assertTrue(disposed.get());
        when(chargePoint.isReady()).thenReturn(false);
        handler.initialize();
        handler.bridgeStatusChanged(new ThingStatusInfo(ThingStatus.ONLINE, ThingStatusDetail.NONE, null));

        clearInvocations(callback);
        command(CHANNEL_CHARGE_LIMIT, RefreshType.REFRESH);

        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGE_LIMIT)), any());
    }

    @Test
    void aMeterPollOutstandingAtDisposeDoesNotHoldBackPollingAfterReinitialize() {
        when(thing.getConfiguration())
                .thenReturn(new Configuration(Map.of("refreshInterval", new java.math.BigDecimal(1))));
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        doReturn(mock(ScheduledFuture.class)).when(timer).scheduleWithFixedDelay(any(Runnable.class), anyLong(),
                anyLong(), any());
        handler.pollScheduler = timer;
        AtomicInteger polls = new AtomicInteger();
        when(chargePoint.send(argThat(OcppConnectorHandlerTest::isMeterPoll))).thenAnswer(invocation -> {
            if (polls.incrementAndGet() == 2) {
                handler.dispose();
            }
            return new CompletableFuture<>();
        });
        handler.initialize();
        lastPollTask(timer, 1).run();

        handler.dispose();
        handler.initialize();
        lastPollTask(timer, 2).run();
        handler.initialize();
        lastPollTask(timer, 3).run();

        verify(chargePoint, times(3)).send(argThat(OcppConnectorHandlerTest::isMeterPoll));
    }

    private static Runnable lastPollTask(ScheduledExecutorService timer, int scheduled) {
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(timer, times(scheduled)).scheduleWithFixedDelay(task.capture(), anyLong(), anyLong(), any());
        return task.getValue();
    }

    private static boolean isMeterPoll(@Nullable Request request) {
        return request instanceof eu.chargetime.ocpp.model.remotetrigger.TriggerMessageRequest trigger && trigger
                .getRequestedMessage() == eu.chargetime.ocpp.model.remotetrigger.TriggerMessageRequestType.MeterValues;
    }

    @Test
    void aRefreshNeverAsksTheCharger() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();

        command(CHANNEL_STATUS, RefreshType.REFRESH);
        command(CHANNEL_ENERGY_ACTIVE_IMPORT, RefreshType.REFRESH);
        command(CHANNEL_CHARGE_LIMIT, RefreshType.REFRESH);

        verify(chargePoint, never()).send(any());
    }

    @Test
    void aRefreshAfterDisposeDoesNotReplayTheOldSession() {
        startTransaction(7);
        handler.dispose();
        clearInvocations(callback);

        command(CHANNEL_TRANSACTION_ID, RefreshType.REFRESH);

        verify(callback, never()).stateUpdated(any(), any());
    }

    @Test
    void anAvailableForgetsAnOpenSessionWithoutLoggingATotalForIt() {
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));
        handler.onMeterValues(1, meterValues("Energy.Active.Import.Register", null, "kWh", "1.6"));

        handler.onStatusNotification(1, status(ChargePointStatus.Available));

        assertChannel(CHANNEL_TRANSACTION_ID, UnDefType.UNDEF);
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_METER_STOP)), any());
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_LAST_SESSION_ENERGY)), any());
    }

    @Test
    void aSessionRecoveredAfterARestartIsForgottenWithoutInventingAStopReading() {
        ThingUID chargePointUID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
        when(thing.getBridgeUID()).thenReturn(chargePointUID);
        OcppChargePointHandler chargePoint = mock(OcppChargePointHandler.class);
        sendUnlessWithdrawn(chargePoint);
        when(chargePoint.commands()).thenReturn(new Ocpp16Commands());
        when(chargePoint.getChargePointId()).thenReturn("charger");
        when(chargePoint.recoverTransactionId(1)).thenReturn(7);
        when(chargePoint.recoverMeterStart(7)).thenReturn(1000);
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(chargePoint);
        when(callback.getBridge(chargePointUID)).thenReturn(bridge);
        handler.initialize();
        handler.onMeterValues(1, meterValues("Energy.Active.Import.Register", null, "kWh", "48.0"));

        handler.onStatusNotification(1, status(ChargePointStatus.Available));

        verify(chargePoint).transactionCompleted(7);
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_METER_STOP)), any());
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_LAST_SESSION_ENERGY)), any());
    }

    @Test
    void aStopThatArrivesAfterAvailableStillLogsTheSessionTotal() {
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));
        handler.onStatusNotification(1, status(ChargePointStatus.Available));

        handler.onTransactionEnded(1,
                Ocpp16Events.toEnded(new eu.chargetime.ocpp.model.core.StopTransactionRequest(1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC), 7), 7));

        assertChannel(CHANNEL_METER_STOP,
                new org.openhab.core.library.types.QuantityType<>(1600, org.openhab.core.library.unit.Units.WATT_HOUR));
        assertChannel(CHANNEL_SESSION_ENERGY,
                new org.openhab.core.library.types.QuantityType<>(1500, org.openhab.core.library.unit.Units.WATT_HOUR));
        assertChannel(CHANNEL_LAST_SESSION_ENERGY,
                new org.openhab.core.library.types.QuantityType<>(1500, org.openhab.core.library.unit.Units.WATT_HOUR));
    }

    @Test
    void anUpdateQueuedBehindAvailableDoesNotReopenTheTransaction() {
        handler.onTransactionStarted(1, new TransactionEvent(TransactionEvent.Kind.STARTED, 1, 9, "tx-9", "tag",
                TokenType.CARD, 100, null, null));
        handler.onStatusNotification(1, status(ChargePointStatus.Available));
        clearInvocations(callback);

        handler.onTransactionUpdated(1, new TransactionEvent(TransactionEvent.Kind.UPDATED, 1, 9, "tx-9", null,
                TokenType.UNKNOWN, null, null, null));
        handler.onTransactionEnded(1, new TransactionEvent(TransactionEvent.Kind.ENDED, 1, 9, "tx-9", null,
                TokenType.UNKNOWN, 1600, null, null));

        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_TRANSACTION_ID)), any());
        assertChannel(CHANNEL_LAST_SESSION_ENERGY,
                new org.openhab.core.library.types.QuantityType<>(1500, org.openhab.core.library.unit.Units.WATT_HOUR));
    }

    @Test
    void aLateStopLeavesTheNextSessionRunning() {
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7));
        handler.onStatusNotification(1, status(ChargePointStatus.Available));
        handler.onTransactionStarted(1,
                Ocpp16Events.toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 8));
        clearInvocations(callback);

        handler.onTransactionEnded(1,
                Ocpp16Events.toEnded(new eu.chargetime.ocpp.model.core.StopTransactionRequest(1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC), 7), 7));
        handler.onMeterValues(1, meterValues("Energy.Active.Import.Register", null, "kWh", "1.9"));

        assertChannel(CHANNEL_LAST_SESSION_ENERGY,
                new org.openhab.core.library.types.QuantityType<>(1500, org.openhab.core.library.unit.Units.WATT_HOUR));
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_TRANSACTION_ID)), any());
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_SESSION_ENERGY)),
                eq(new org.openhab.core.library.types.QuantityType<>(1500,
                        org.openhab.core.library.unit.Units.WATT_HOUR)));
        assertChannel(CHANNEL_SESSION_ENERGY,
                new org.openhab.core.library.types.QuantityType<>(300, org.openhab.core.library.unit.Units.WATT_HOUR));
    }

    @Test
    void aLimitSurvivesAChargeWhoseStopNeverArrived() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        startTransaction(7);
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        startTransaction(8);

        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest set && set.getCsChargingProfiles()
                .getChargingProfilePurpose() == eu.chargetime.ocpp.model.core.ChargingProfilePurposeType.TxDefaultProfile
                && set.getCsChargingProfiles().getChargingSchedule().getChargingSchedulePeriod()[0].getLimit() == 10));
    }

    @Test
    void aStartSentAgainForTheSameChargeKeepsThePause() {
        OcppChargePointHandler chargePoint = attachWithStartLimit(8);
        var start = new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC));
        handler.onTransactionStarted(1, Ocpp16Events.toStarted(start, 7));
        command(CHANNEL_PAUSE, OnOffType.ON);
        clearInvocations(chargePoint);

        handler.onTransactionStarted(1, Ocpp16Events.toStarted(start, 8));

        verify(chargePoint).send(argThat(r -> r instanceof SetChargingProfileRequest set
                && set.getCsChargingProfiles().getChargingSchedule().getChargingSchedulePeriod()[0].getLimit() == 0));
    }

    @Test
    void aStopWaitsForAChargerThatIsNotReady() {
        OcppChargePointHandler chargePoint = attachWithTransaction(7);
        when(chargePoint.isReady()).thenReturn(false);
        command(CHANNEL_CHARGING, OnOffType.OFF);
        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isRemoteStop));

        when(chargePoint.isReady()).thenReturn(true);
        handler.onChargePointReady();

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isRemoteStop));
    }

    @Test
    void aStopLostWithTheConnectionIsSentOnceMoreAndNotAfterItsAnswer() {
        OcppChargePointHandler chargePoint = attachWithTransaction(7);
        when(chargePoint.send(argThat(OcppConnectorHandlerTest::isRemoteStop)))
                .thenReturn(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("no answer")))
                .thenReturn(CompletableFuture.completedFuture(stopAnswer(true)));

        command(CHANNEL_CHARGING, OnOffType.OFF);
        handler.onChargePointReady();
        handler.onChargePointReady();

        verify(chargePoint, times(2)).send(argThat(OcppConnectorHandlerTest::isRemoteStop));
    }

    @Test
    void aStopThatWaitsIsDroppedByANewStartOrANewCharge() {
        OcppChargePointHandler chargePoint = attachWithTransaction(7);
        when(chargePoint.isReady()).thenReturn(false);
        command(CHANNEL_CHARGING, OnOffType.OFF);
        startTransaction(8);
        when(chargePoint.isReady()).thenReturn(true);
        handler.onChargePointReady();

        when(chargePoint.isReady()).thenReturn(false);
        command(CHANNEL_CHARGING, OnOffType.OFF);
        command(CHANNEL_CHARGING, OnOffType.ON);
        when(chargePoint.isReady()).thenReturn(true);
        handler.onChargePointReady();

        verify(chargePoint, never()).send(argThat(OcppConnectorHandlerTest::isRemoteStop));
    }

    @Test
    void aStartLostWithTheConnectionIsRetriedOnceTheChargerIsBack() {
        when(thing.getConfiguration()).thenReturn(new org.openhab.core.config.core.Configuration(
                java.util.Map.of("remoteStartRetries", new java.math.BigDecimal(2))));
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        // Down when the start fails and at the first retry, back for the second.
        when(chargePoint.isReady()).thenReturn(true, false, true);
        when(chargePoint.send(argThat(OcppConnectorHandlerTest::isRemoteStart)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("disconnected")))
                .thenReturn(CompletableFuture.completedFuture(mock(eu.chargetime.ocpp.model.Confirmation.class)));

        command(CHANNEL_CHARGING, OnOffType.ON);

        verify(chargePoint, timeout(15000).times(2)).send(argThat(OcppConnectorHandlerTest::isRemoteStart));
    }

    @Test
    void aStopNobodyAnsweredIsNotRepeatedHoursLater() {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000);
        handler = new OcppConnectorHandler(thing) {
            @Override
            long currentTimeMillis() {
                return now.get();
            }
        };
        handler.setCallback(callback);
        OcppChargePointHandler chargePoint = attachWithTransaction(7);
        when(chargePoint.send(argThat(OcppConnectorHandlerTest::isRemoteStop)))
                .thenReturn(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("no answer")));
        command(CHANNEL_CHARGING, OnOffType.OFF);

        now.addAndGet(OcppConnectorHandler.UNANSWERED_STOP_MILLIS + 1);
        handler.onChargePointReady();

        verify(chargePoint).send(argThat(OcppConnectorHandlerTest::isRemoteStop));

        // One that never went out has not been overtaken by anything: the charger was away all along.
        when(chargePoint.isReady()).thenReturn(false);
        command(CHANNEL_CHARGING, OnOffType.OFF);
        now.addAndGet(OcppConnectorHandler.UNANSWERED_STOP_MILLIS + 1);
        when(chargePoint.isReady()).thenReturn(true);
        handler.onChargePointReady();

        verify(chargePoint, times(2)).send(argThat(OcppConnectorHandlerTest::isRemoteStop));
    }

    @Test
    void aStopIsDatedAndCheckedWhenItLeavesTheQueue() {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000);
        handler = new OcppConnectorHandler(thing) {
            @Override
            long currentTimeMillis() {
                return now.get();
            }
        };
        handler.setCallback(callback);
        OcppChargePointHandler chargePoint = attachWithTransaction(7);
        java.util.List<java.util.function.BooleanSupplier> queued = new java.util.ArrayList<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            queued.add(invocation.getArgument(1));
            return CompletableFuture.failedFuture(new IllegalStateException("disconnected"));
        }).when(chargePoint).send(any(), any());

        command(CHANNEL_CHARGING, OnOffType.OFF);
        now.addAndGet(OcppConnectorHandler.UNANSWERED_STOP_MILLIS + 1);
        handler.onChargePointReady();
        assertEquals(2, queued.size(), "one that never left the queue does not expire");
        assertTrue(queued.get(1).getAsBoolean());

        handler.onChargePointReady();
        now.addAndGet(OcppConnectorHandler.UNANSWERED_STOP_MILLIS + 1);
        assertEquals(3, queued.size());
        assertFalse(queued.get(2).getAsBoolean(), "past its deadline while queued");
    }

    @Test
    void aStopFollowsAChargeWhoseStartIsSentAgain() {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        when(chargePoint.send(argThat(OcppConnectorHandlerTest::isRemoteStop)))
                .thenReturn(CompletableFuture.completedFuture(stopAnswer(false)));
        handler.initialize();
        var start = new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC));
        handler.onTransactionStarted(1, Ocpp16Events.toStarted(start, 7));
        command(CHANNEL_CHARGING, OnOffType.OFF);

        handler.onTransactionStarted(1, Ocpp16Events.toStarted(start, 8));

        verify(chargePoint, timeout(10000))
                .send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.RemoteStopTransactionRequest stop
                        && stop.getTransactionId() == 8));
    }

    private static eu.chargetime.ocpp.model.Confirmation stopAnswer(boolean accepted) {
        return new eu.chargetime.ocpp.model.core.RemoteStopTransactionConfirmation(
                accepted ? eu.chargetime.ocpp.model.core.RemoteStartStopStatus.Accepted
                        : eu.chargetime.ocpp.model.core.RemoteStartStopStatus.Rejected);
    }

    private OcppChargePointHandler attachWithTransaction(int transactionId) {
        OcppChargePointHandler chargePoint = attachReadyChargePoint();
        when(chargePoint.recoverTransactionId(1)).thenReturn(null);
        handler.initialize();
        startTransaction(transactionId);
        return chargePoint;
    }

    private static boolean isRemoteStop(@Nullable Request request) {
        return request instanceof eu.chargetime.ocpp.model.core.RemoteStopTransactionRequest;
    }

    private static boolean isRemoteStart(@Nullable Request request) {
        return request instanceof eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest;
    }
}
