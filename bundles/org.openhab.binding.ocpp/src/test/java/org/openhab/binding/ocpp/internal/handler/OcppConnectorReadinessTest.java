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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.openhab.binding.ocpp.internal.OcppBindingConstants.*;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openhab.binding.ocpp.internal.transport.ChargerCapabilities;
import org.openhab.binding.ocpp.internal.transport.Ocpp16Commands;
import org.openhab.binding.ocpp.internal.transport.Ocpp16Events;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.UnDefType;

import eu.chargetime.ocpp.CallErrorException;
import eu.chargetime.ocpp.model.Confirmation;
import eu.chargetime.ocpp.model.Request;
import eu.chargetime.ocpp.model.core.ChargePointErrorCode;
import eu.chargetime.ocpp.model.core.ChargePointStatus;
import eu.chargetime.ocpp.model.core.ChargingRateUnitType;
import eu.chargetime.ocpp.model.core.ChargingSchedule;
import eu.chargetime.ocpp.model.core.GetConfigurationConfirmation;
import eu.chargetime.ocpp.model.core.KeyValueType;
import eu.chargetime.ocpp.model.core.StartTransactionRequest;
import eu.chargetime.ocpp.model.core.StatusNotificationRequest;
import eu.chargetime.ocpp.model.core.UnlockConnectorRequest;
import eu.chargetime.ocpp.model.smartcharging.ChargingProfileStatus;
import eu.chargetime.ocpp.model.smartcharging.ClearChargingProfileRequest;
import eu.chargetime.ocpp.model.smartcharging.SetChargingProfileConfirmation;
import eu.chargetime.ocpp.model.smartcharging.SetChargingProfileRequest;

/**
 * Tests that a connector holds a command sent before its charge point is ready, then sends it once
 * the charge point becomes ready, along with charge-limit conversion and coalescing behaviour.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@SuppressWarnings({ "null" })
class OcppConnectorReadinessTest {

    private static final ThingUID CP_UID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");
    private static final ThingUID CONN_UID = new ThingUID(THING_TYPE_CONNECTOR, "server", "charger", "c1");

    private final AtomicBoolean ready = new AtomicBoolean(false);
    private @NonNullByDefault({}) OcppChargePointHandler parent;
    private @NonNullByDefault({}) OcppConnectorHandler handler;
    private @NonNullByDefault({}) ThingHandlerCallback callback;

    @BeforeEach
    void setUp() {
        parent = mock(OcppChargePointHandler.class);
        when(parent.commands()).thenReturn(new Ocpp16Commands());
        when(parent.isReady()).thenAnswer(invocation -> ready.get());
        when(parent.getChargePointId()).thenReturn("charger");
        when(parent.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        // A bare mock answers 0 for an Integer, which would recover a transaction 0 on every connector.
        when(parent.recoverTransactionId(anyInt())).thenReturn(null);
        when(parent.send(any(), any())).thenAnswer(invocation -> {
            java.util.function.BooleanSupplier wanted = invocation.getArgument(1);
            return wanted.getAsBoolean() ? parent.send((Request) invocation.getArgument(0))
                    : CompletableFuture.failedFuture(new IllegalStateException("withdrawn"));
        });
        when(parent.send(any())).thenReturn(
                CompletableFuture.completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted)));

        Bridge parentThing = mock(Bridge.class);
        when(parentThing.getHandler()).thenReturn(parent);

        Thing connThing = mock(Thing.class);
        when(connThing.getUID()).thenReturn(CONN_UID);
        when(connThing.getThingTypeUID()).thenReturn(THING_TYPE_CONNECTOR);
        when(connThing.getBridgeUID()).thenReturn(CP_UID);
        when(connThing.getConfiguration()).thenReturn(new Configuration(Map.of("connectorId", 1)));
        when(connThing.getChannels()).thenReturn(List.of());
        when(connThing.getProperties()).thenReturn(Map.of());

        callback = mock(ThingHandlerCallback.class);
        when(callback.getBridge(CP_UID)).thenReturn(parentThing);

        handler = new OcppConnectorHandler(connThing);
        handler.setCallback(callback);
        handler.initialize();
    }

    private static boolean isSetChargingProfile(Request request) {
        return request instanceof SetChargingProfileRequest;
    }

    private static ChargerCapabilities capsWithoutSmartCharging() {
        KeyValueType profiles = new KeyValueType("SupportedFeatureProfiles", Boolean.TRUE);
        profiles.setValue("Core,FirmwareManagement,RemoteTrigger");
        GetConfigurationConfirmation confirmation = new GetConfigurationConfirmation();
        confirmation.setConfigurationKey(new KeyValueType[] { profiles });
        return ChargerCapabilities.from(confirmation);
    }

    @Test
    void aChargerWithoutSmartChargingIsNeverSentAProfile() {
        ready.set(true);
        when(parent.getCapabilities()).thenReturn(capsWithoutSmartCharging());

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_PAUSE), OnOffType.ON);

        verify(parent, never()).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    private static ChargerCapabilities capsWithRateUnit(String allowedUnits) {
        KeyValueType profiles = new KeyValueType("SupportedFeatureProfiles", Boolean.TRUE);
        profiles.setValue("Core,SmartCharging");
        KeyValueType unit = new KeyValueType("ChargingScheduleAllowedChargingRateUnit", Boolean.TRUE);
        unit.setValue(allowedUnits);
        GetConfigurationConfirmation confirmation = new GetConfigurationConfirmation();
        confirmation.setConfigurationKey(new KeyValueType[] { profiles, unit });
        return ChargerCapabilities.from(confirmation);
    }

    private List<Request> captureAcceptedSends() {
        List<Request> sent = new java.util.ArrayList<>();
        when(parent.send(any())).thenAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return CompletableFuture
                    .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        });
        return sent;
    }

    private static ChargingSchedule firstSchedule(List<Request> sent) {
        SetChargingProfileRequest profile = (SetChargingProfileRequest) sent.stream()
                .filter(OcppConnectorReadinessTest::isSetChargingProfile).findFirst().orElseThrow();
        return profile.getCsChargingProfiles().getChargingSchedule();
    }

    @Test
    void aPowerOnlyChargerGetsTheAmpsLimitConvertedToWatts() {
        ready.set(true);
        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Power"));
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));

        ChargingSchedule schedule = firstSchedule(sent);
        org.junit.jupiter.api.Assertions.assertEquals(ChargingRateUnitType.W, schedule.getChargingRateUnit());
        org.junit.jupiter.api.Assertions.assertEquals(3680.0,
                schedule.getChargingSchedulePeriod()[0].getLimit().doubleValue());
    }

    @Test
    void aWattsPowerLimitIsSentDirectlyWhenTheChargerAcceptsPower() {
        ready.set(true);
        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Current,Power"));
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_POWER_LIMIT), new QuantityType<>(3000, Units.WATT));

        ChargingSchedule schedule = firstSchedule(sent);
        org.junit.jupiter.api.Assertions.assertEquals(ChargingRateUnitType.W, schedule.getChargingRateUnit());
        org.junit.jupiter.api.Assertions.assertEquals(3000.0,
                schedule.getChargingSchedulePeriod()[0].getLimit().doubleValue());
    }

    @Test
    void aPowerLimitOnACurrentOnlyChargerGoesOutAsAmpsRoundedDown() {
        ready.set(true);
        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Current"));
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_POWER_LIMIT), new QuantityType<>(3000, Units.WATT));

        ChargingSchedule schedule = firstSchedule(sent);
        org.junit.jupiter.api.Assertions.assertEquals(ChargingRateUnitType.A, schedule.getChargingRateUnit());
        org.junit.jupiter.api.Assertions.assertEquals(13.0,
                schedule.getChargingSchedulePeriod()[0].getLimit().doubleValue());
        verify(callback).stateUpdated(new ChannelUID(CONN_UID, CHANNEL_POWER_LIMIT),
                new QuantityType<>(3000.0, Units.WATT));
    }

    @Test
    void aZeroPowerLimitOnACurrentOnlyChargerStopsInsteadOfClearing() {
        ready.set(true);
        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Current"));
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_POWER_LIMIT), new QuantityType<>(0, Units.WATT));

        org.junit.jupiter.api.Assertions.assertEquals(0.0,
                firstSchedule(sent).getChargingSchedulePeriod()[0].getLimit().doubleValue());
        org.junit.jupiter.api.Assertions
                .assertTrue(sent.stream().noneMatch(ClearChargingProfileRequest.class::isInstance));
    }

    @Test
    void aProfileTheChargerNeverAnsweredIsSentAgainWhileTheSessionStaysUp() {
        ready.set(true);
        handler.profileRetryMillis = 50;
        AtomicInteger sends = new AtomicInteger();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile)))
                .thenAnswer(invocation -> sends.getAndIncrement() == 0
                        ? CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("no response"))
                        : CompletableFuture
                                .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted)));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(6, Units.AMPERE));

        verify(parent, org.mockito.Mockito.timeout(2000).times(2))
                .send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
        verify(callback, org.mockito.Mockito.timeout(2000)).stateUpdated(channel(CHANNEL_CHARGE_LIMIT),
                new QuantityType<>(6.0, Units.AMPERE));
    }

    @Test
    void aChargerThatNeverAnswersIsOnlyRetriedAFewTimes() {
        ready.set(true);
        handler.profileRetryMillis = 20;
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile)))
                .thenReturn(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("no response")));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(6, Units.AMPERE));

        verify(parent, org.mockito.Mockito.after(1000).times(4))
                .send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aCurrentChargerStillGetsAmpsUnconverted() {
        ready.set(true);
        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Current"));
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));

        ChargingSchedule schedule = firstSchedule(sent);
        org.junit.jupiter.api.Assertions.assertEquals(ChargingRateUnitType.A, schedule.getChargingRateUnit());
        org.junit.jupiter.api.Assertions.assertEquals(16.0,
                schedule.getChargingSchedulePeriod()[0].getLimit().doubleValue());
    }

    @Test
    void hardwareMaxCurrentPublishesTheWholeAmpereActuallySent() {
        // The hardware-max key takes whole amperes: 16.4 A rounds to 16 A and the channel reports the rounded value.
        ready.set(true);
        List<Request> sent = new java.util.ArrayList<>();
        when(parent.send(argThat(r -> r instanceof eu.chargetime.ocpp.model.core.ChangeConfigurationRequest)))
                .thenAnswer(inv -> {
                    sent.add(inv.getArgument(0));
                    return CompletableFuture
                            .completedFuture(new eu.chargetime.ocpp.model.core.ChangeConfigurationConfirmation(
                                    eu.chargetime.ocpp.model.core.ConfigurationStatus.Accepted));
                });
        OcppConnectorHandler connector = newConnector(Map.of("connectorId", 1, "hardwareMaxCurrentKey", "MaxCurrent"));

        connector.handleCommand(new ChannelUID(CONN_UID, CHANNEL_HARDWARE_MAX_CURRENT),
                new QuantityType<>(16.4, Units.AMPERE));

        org.junit.jupiter.api.Assertions.assertEquals("16",
                ((eu.chargetime.ocpp.model.core.ChangeConfigurationRequest) sent.get(0)).getValue(),
                "the whole-ampere value must go on the wire");
        verify(callback).stateUpdated(
                org.mockito.ArgumentMatchers.eq(new ChannelUID(CONN_UID, CHANNEL_HARDWARE_MAX_CURRENT)),
                org.mockito.ArgumentMatchers.eq(new QuantityType<>(16, Units.AMPERE)));
    }

    @Test
    void aRequestedPhaseCountIsPutOnTheProfile() {
        // A phase command with no limit yet sends nothing; the following limit send carries the phase.
        ready.set(true);
        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Current"));
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_NUMBER_PHASES), new DecimalType(1));
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));

        org.junit.jupiter.api.Assertions.assertEquals(Integer.valueOf(1),
                firstSchedule(sent).getChargingSchedulePeriod()[0].getNumberPhases());
    }

    @Test
    void withNoPhaseCountTheProfileKeepsTheDefault() {
        // Unset ⇒ numberPhases stays at the library schedule-period default of 3.
        ready.set(true);
        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Current"));
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));

        org.junit.jupiter.api.Assertions.assertEquals(Integer.valueOf(3),
                firstSchedule(sent).getChargingSchedulePeriod()[0].getNumberPhases());
    }

    @Test
    void aLimitSetBeforeTheChargePointIsReadyIsHeldThenSentWhenItBecomesReady() {
        ready.set(false);
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));

        verify(parent, never()).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));

        ready.set(true);
        handler.onChargePointReady();

        verify(parent).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    private void assertLimitNeverPublished(double amps) {
        verify(callback, never()).stateUpdated(
                org.mockito.ArgumentMatchers.eq(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT)),
                argThat(state -> state instanceof QuantityType<?> quantity && quantity.doubleValue() == amps));
    }

    @Test
    @SuppressWarnings("unchecked")
    void anAcceptedOlderRequestPublishesWhenTheNewerOneIsRejected() {
        ready.set(true);
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> first = new CompletableFuture<>();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> second = new CompletableFuture<>();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile))).thenReturn(first, second);

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(20, Units.AMPERE));

        first.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        second.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Rejected));

        verify(callback).stateUpdated(org.mockito.ArgumentMatchers.eq(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT)),
                argThat(state -> state instanceof QuantityType<?> quantity && quantity.doubleValue() == 10.0));
        assertLimitNeverPublished(20.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aLateStaleConfirmationCannotOverwriteANewerResult() {
        ready.set(true);
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> first = new CompletableFuture<>();
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> second = new CompletableFuture<>();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile))).thenReturn(first, second);

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(20, Units.AMPERE));

        // Out-of-order completion: the newer request is accepted before the older one.
        second.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        verify(callback).stateUpdated(org.mockito.ArgumentMatchers.eq(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT)),
                argThat(state -> state instanceof QuantityType<?> quantity && quantity.doubleValue() == 20.0));

        first.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        assertLimitNeverPublished(10.0);
    }

    @Test
    void aLimitCaughtMidCoalesceWindowIsReappliedAfterAnOfflineBlip() {
        OcppConnectorHandler coalescing = newConnector(Map.of("connectorId", 1, "profileMinIntervalMs", 100));

        ready.set(true);
        coalescing.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        verify(parent, org.mockito.Mockito.timeout(1000).times(1))
                .send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
        coalescing.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));

        coalescing
                .bridgeStatusChanged(new ThingStatusInfo(ThingStatus.OFFLINE, ThingStatusDetail.BRIDGE_OFFLINE, null));
        ready.set(false);
        verify(parent, org.mockito.Mockito.after(400).times(1))
                .send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));

        ready.set(true);
        coalescing.onChargePointReady();
        verify(parent, org.mockito.Mockito.timeout(1000).times(2))
                .send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void pausingSendsZeroAmpsAndUnpausingRestoresTheLimit() {
        ready.set(true);
        List<Request> sent = new java.util.ArrayList<>();
        when(parent.send(any())).thenAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return CompletableFuture
                    .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        });

        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_PAUSE), OnOffType.ON);
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_PAUSE), OnOffType.OFF);

        List<Double> limits = sent.stream().filter(OcppConnectorReadinessTest::isSetChargingProfile)
                .map(r -> ((SetChargingProfileRequest) r).getCsChargingProfiles().getChargingSchedule()
                        .getChargingSchedulePeriod()[0].getLimit().doubleValue())
                .toList();
        org.junit.jupiter.api.Assertions.assertEquals(List.of(16.0, 0.0, 16.0), limits,
                "pause should send 0 A and unpause should restore 16 A");
    }

    @Test
    void aTransientStateDoesNotAutoUnlockWhenStuckRecoveryIsOff() {
        ready.set(true);
        handler.onStatusNotification(1, Ocpp16Events.toStatusInfo(
                new StatusNotificationRequest(1, ChargePointErrorCode.NoError, ChargePointStatus.Preparing)));

        verify(parent, org.mockito.Mockito.after(300).never()).send(argThat(r -> r instanceof UnlockConnectorRequest));
    }

    @Test
    void meterValuesPollingCoalescesWhileAPreviousPollIsOutstanding() throws InterruptedException {
        ready.set(true);
        java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
        when(parent.send(argThat(OcppConnectorReadinessTest::isMeterValuesTrigger))).thenAnswer(inv -> {
            polls.incrementAndGet();
            return new CompletableFuture<>(); // never completes — the charger is not answering
        });
        OcppConnectorHandler polling = newConnector(Map.of("connectorId", 1, "refreshInterval", 1));

        Thread.sleep(3200); // three 1-second poll ticks elapse

        try {
            org.junit.jupiter.api.Assertions.assertEquals(1, polls.get(),
                    "only the first poll should go out while it is still outstanding");
        } finally {
            polling.dispose();
        }
    }

    private static boolean isMeterValuesTrigger(Request request) {
        return request instanceof eu.chargetime.ocpp.model.remotetrigger.TriggerMessageRequest trigger && trigger
                .getRequestedMessage() == eu.chargetime.ocpp.model.remotetrigger.TriggerMessageRequestType.MeterValues;
    }

    private void refuseProfilesWith(ChargingProfileStatus status) {
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile)))
                .thenReturn(CompletableFuture.completedFuture(new SetChargingProfileConfirmation(status)));
    }

    private static ChannelUID channel(String channelId) {
        return new ChannelUID(CONN_UID, channelId);
    }

    @Test
    void aNotSupportedProfileStopsEveryFurtherProfileIncludingAPause() {
        // The charger advertises SmartCharging and refuses it anyway. Once it says NotSupported nothing more is
        // sent — a pause most of all, since it is a 0 A profile and such a charger may end the transaction on one.
        ready.set(true);
        refuseProfilesWith(ChargingProfileStatus.NotSupported);

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);

        verify(parent, times(1)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aPlainRejectedLeavesSmartChargingOn() {
        // Rejected is about this one profile, not the feature; backing off on it would cost a working charger
        // its charge limit for the rest of the session.
        ready.set(true);
        refuseProfilesWith(ChargingProfileStatus.Rejected);

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));

        verify(parent, times(2)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aNotSupportedCallErrorStopsThemToo() {
        // How OCPP 2.0.1 says the same thing: its ChargingProfileStatusEnum has no NotSupported, so a station
        // without SmartCharging refuses the message itself.
        ready.set(true);
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile))).thenReturn(CompletableFuture
                .failedFuture(new eu.chargetime.ocpp.CallErrorException("NotSupported", "no smart charging", null)));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);

        verify(parent, times(1)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void anOrdinarySendFailureIsStillRetriedOnceTheChargePointIsReadyAgain() {
        // Only a NotSupported answer backs off; a dropped connection must still leave the limit to re-send.
        ready.set(true);
        AtomicInteger sends = new AtomicInteger();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile)))
                .thenAnswer(invocation -> sends.getAndIncrement() == 0
                        ? CompletableFuture.failedFuture(new IllegalStateException("Charger charger disconnected"))
                        : CompletableFuture
                                .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted)));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.onChargePointReady();

        verify(parent, times(2)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void theBackoffOutlivesAReconnectAndEndsOnlyOnAFreshBoot() {
        // onChargePointReady is reached by a bare reconnect and even by a heartbeat, so the re-probe hangs off
        // the BootNotification instead: only a charger that actually restarted gets another profile.
        ready.set(true);
        refuseProfilesWith(ChargingProfileStatus.NotSupported);

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.onChargePointReady();
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        verify(parent, times(1)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));

        handler.onChargerBooted();
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(12, Units.AMPERE));

        verify(parent, times(2)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void theControlChannelsStopReportingALimitTheBindingNoLongerHolds() {
        // The charger takes one profile and refuses the next. The accepted 16 A must not stay on the channel:
        // REFRESH answers from what was last reported, and nothing maintains that value any more.
        ready.set(true);
        AtomicInteger answered = new AtomicInteger();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile)))
                .thenAnswer(invocation -> CompletableFuture.completedFuture(new SetChargingProfileConfirmation(
                        answered.getAndIncrement() == 0 ? ChargingProfileStatus.Accepted
                                : ChargingProfileStatus.NotSupported)));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);
        org.mockito.Mockito.clearInvocations(callback);

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), RefreshType.REFRESH);
        handler.handleCommand(channel(CHANNEL_PAUSE), RefreshType.REFRESH);

        verify(callback).stateUpdated(org.mockito.ArgumentMatchers.eq(channel(CHANNEL_CHARGE_LIMIT)),
                org.mockito.ArgumentMatchers.eq(UnDefType.UNDEF));
        verify(callback).stateUpdated(org.mockito.ArgumentMatchers.eq(channel(CHANNEL_PAUSE)),
                org.mockito.ArgumentMatchers.eq(UnDefType.UNDEF));
        verify(callback, never()).stateUpdated(org.mockito.ArgumentMatchers.eq(channel(CHANNEL_CHARGE_LIMIT)),
                argThat(state -> state instanceof QuantityType<?>));
    }

    @Test
    void disableSmartChargingNeverSendsEvenTheFirstProfile() {
        ready.set(true);
        OcppConnectorHandler off = newConnector(Map.of("connectorId", 1, "disableSmartCharging", true));

        off.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        off.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);

        verify(parent, never()).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    private static boolean isClearChargingProfile(Request request) {
        return request instanceof ClearChargingProfileRequest;
    }

    private static boolean isChargingProfileMessage(Request request) {
        return isSetChargingProfile(request) || isClearChargingProfile(request);
    }

    @Test
    void aPauseCoalescedBeforeTheRefusalNeverGoesOut() {
        // profileMinIntervalMs holds the pause back as a scheduled flush, which reaches the charger without
        // passing applyLimit() again. A pause is a 0 A profile, so it is the one send that must not survive.
        ready.set(true);
        CompletableFuture<Confirmation> firstAnswer = new CompletableFuture<>();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile))).thenReturn(firstAnswer);
        OcppConnectorHandler coalescing = newConnector(Map.of("connectorId", 1, "profileMinIntervalMs", 600));

        coalescing.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        coalescing.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);
        firstAnswer.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.NotSupported));

        // Any charging-profile message: with the pause flag already neutralised, a surviving flush leaves as
        // a ClearChargingProfile rather than the 0 A profile, and neither may reach this charger.
        verify(parent, org.mockito.Mockito.after(1500).times(1))
                .send(argThat(OcppConnectorReadinessTest::isChargingProfileMessage));
    }

    @Test
    void aConfigEditClearsTheBackoff() {
        // thingUpdated() is dispose() then initialize() on this same handler, and editing the connector is
        // what a user reaches for first — a charger may want forceTxDefaultProfile before it takes a profile.
        ready.set(true);
        refuseProfilesWith(ChargingProfileStatus.NotSupported);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        verify(parent, times(1)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));

        handler.thingUpdated(handler.getThing());
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(12, Units.AMPERE));

        verify(parent, times(2)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aPauseTheBackoffSwallowedDoesNotGateTheLimitAfterABoot() {
        // Only a pause OFF command clears the pause flag, and the pause channel reads UNDEF once the backoff
        // arms, so a pause recorded but never sent would silently swallow every later limit.
        ready.set(true);
        refuseProfilesWith(ChargingProfileStatus.NotSupported);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);

        handler.onChargerBooted();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile))).thenReturn(
                CompletableFuture.completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted)));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));

        ArgumentCaptor<Request> sent = ArgumentCaptor.forClass(Request.class);
        verify(parent, org.mockito.Mockito.atLeastOnce()).send(sent.capture());
        List<Request> profiles = sent.getAllValues().stream().filter(OcppConnectorReadinessTest::isSetChargingProfile)
                .toList();
        assertEquals(2, profiles.size());
        SetChargingProfileRequest resent = (SetChargingProfileRequest) profiles.get(1);
        org.junit.jupiter.api.Assertions.assertEquals(10.0,
                resent.getCsChargingProfiles().getChargingSchedule().getChargingSchedulePeriod()[0].getLimit()
                        .doubleValue());
    }

    @Test
    void aPauseRefusedOnTheWireDoesNotGateTheLimitAfterABoot() {
        // The same trap from the other side: the pause is recorded, then refused on the wire. The flag has to
        // go with the UNDEF the backoff publishes, or every later limit is swallowed once the charger reboots.
        ready.set(true);
        AtomicInteger answered = new AtomicInteger();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile)))
                .thenAnswer(invocation -> CompletableFuture.completedFuture(new SetChargingProfileConfirmation(
                        answered.getAndIncrement() == 0 ? ChargingProfileStatus.Accepted
                                : ChargingProfileStatus.NotSupported)));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);
        verify(parent, times(2)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));

        handler.onChargerBooted();
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));

        verify(parent, times(3)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aChargerThatLacksOnlyClearChargingProfileKeepsItsChargeLimit() {
        // ClearChargingProfile is a message of its own, and ClearChargingProfileStatus has no NotSupported, so
        // a charger without it refuses with a CALL ERROR. That says nothing about SetChargingProfile.
        ready.set(true);
        when(parent.send(argThat(OcppConnectorReadinessTest::isClearChargingProfile))).thenReturn(CompletableFuture
                .failedFuture(new eu.chargetime.ocpp.CallErrorException("NotSupported", "no clear", null)));

        handler.handleCommand(channel(CHANNEL_CLEAR_LIMIT), OnOffType.ON);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));

        verify(parent, times(1)).send(argThat(OcppConnectorReadinessTest::isClearChargingProfile));
        verify(parent, times(1)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aCallErrorWithAnotherCodeTakesTheOrdinaryRetryPath() {
        // Only NotSupported and NotImplemented say the feature is missing; anything else is one failed call
        // and must still leave the limit to re-send.
        ready.set(true);
        AtomicInteger sends = new AtomicInteger();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile)))
                .thenAnswer(invocation -> sends.getAndIncrement() == 0
                        ? CompletableFuture
                                .failedFuture(new eu.chargetime.ocpp.CallErrorException("GenericError", "busy", null))
                        : CompletableFuture
                                .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted)));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.onChargePointReady();

        verify(parent, times(2)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aProfileStillInFlightCannotRepublishALimitTheBackoffJustCleared() {
        // Two profiles outstanding: the later one is refused and arms the backoff, then the earlier one is
        // accepted. Its Accepted must not put a limit back on channels that have just gone UNDEF.
        ready.set(true);
        CompletableFuture<Confirmation> first = new CompletableFuture<>();
        CompletableFuture<Confirmation> second = new CompletableFuture<>();
        AtomicInteger sends = new AtomicInteger();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile)))
                .thenAnswer(invocation -> sends.getAndIncrement() == 0 ? first : second);

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        second.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.NotSupported));
        org.mockito.Mockito.clearInvocations(callback);
        first.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));

        verify(callback, never()).stateUpdated(org.mockito.ArgumentMatchers.eq(channel(CHANNEL_CHARGE_LIMIT)),
                argThat(state -> state instanceof QuantityType<?>));
    }

    @Test
    void aHeldLimitReleasedBeforeTheUnitsAreKnownIsResentInWattsToAPowerOnlyCharger() {
        List<Request> sent = captureAcceptedSends();
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        ready.set(true);
        handler.onChargePointReady();
        org.junit.jupiter.api.Assertions.assertEquals(ChargingRateUnitType.A,
                firstSchedule(sent).getChargingRateUnit());
        sent.clear();

        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Power"));
        handler.onCapabilitiesRead();

        ChargingSchedule schedule = firstSchedule(sent);
        org.junit.jupiter.api.Assertions.assertEquals(ChargingRateUnitType.W, schedule.getChargingRateUnit());
        org.junit.jupiter.api.Assertions.assertEquals(3680.0,
                schedule.getChargingSchedulePeriod()[0].getLimit().doubleValue());
    }

    @Test
    void aLimitAlreadyInAnAcceptedUnitIsNotResentWhenTheUnitsArrive() {
        List<Request> sent = captureAcceptedSends();
        ready.set(true);
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        sent.clear();

        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Current,Power"));
        handler.onCapabilitiesRead();

        org.junit.jupiter.api.Assertions.assertTrue(sent.isEmpty());
    }

    @Test
    void aRefusedPhaseCountIsSentAgainWithoutItAndSmartChargingStaysOn() {
        ready.set(true);
        List<Request> sent = answerPhaseCountsWith(ChargingProfileStatus.NotSupported);

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_NUMBER_PHASES), new DecimalType(1));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));

        List<Integer> phases = sent.stream().map(OcppConnectorReadinessTest::phaseCountOf).toList();
        assertEquals(List.of(3, 1, 3, 3), phases, "the refused phase count goes out once, then never again");
        verify(callback).stateUpdated(channel(CHANNEL_NUMBER_PHASES), UnDefType.UNDEF);
    }

    @Test
    void aChargerRefusingTheProfileWithoutThePhaseCountTooStopsBeingSentProfiles() {
        List<Request> sent = answerEveryProfileWith(ChargingProfileStatus.NotSupported);
        handler.handleCommand(channel(CHANNEL_NUMBER_PHASES), new DecimalType(1));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        ready.set(true);

        handler.onChargePointReady();
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));

        assertEquals(List.of(1, 3), sent.stream().map(OcppConnectorReadinessTest::phaseCountOf).toList());
    }

    @Test
    void aRefusedThreePhaseProfileIsTheDefaultFormAndIsNotSentAgain() {
        List<Request> sent = answerEveryProfileWith(ChargingProfileStatus.NotSupported);
        handler.handleCommand(channel(CHANNEL_NUMBER_PHASES), new DecimalType(3));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        ready.set(true);

        handler.onChargePointReady();
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));

        assertEquals(1, sent.size());
    }

    @Test
    void aNotSupportedTxProfileLeavesSmartChargingOn() {
        ready.set(true);
        refuseProfilesWith(ChargingProfileStatus.NotSupported);
        handler.onTransactionStarted(1, Ocpp16Events
                .toStarted(new StartTransactionRequest(1, "tag", 100, ZonedDateTime.now(ZoneOffset.UTC)), 7));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));

        verify(parent, times(2)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aNotSupportedProfileInWattsLeavesSmartChargingOn() {
        ready.set(true);
        refuseProfilesWith(ChargingProfileStatus.NotSupported);

        handler.handleCommand(channel(CHANNEL_POWER_LIMIT), new QuantityType<>(4000, Units.WATT));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));

        verify(parent, times(2)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aStaleNotSupportedAfterANewerAcceptedDoesNotStopProfiling() {
        ready.set(true);
        CompletableFuture<Confirmation> first = new CompletableFuture<>();
        AtomicInteger sends = new AtomicInteger();
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile)))
                .thenAnswer(invocation -> sends.getAndIncrement() == 0 ? first
                        : CompletableFuture
                                .completedFuture(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted)));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        first.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.NotSupported));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(12, Units.AMPERE));

        verify(parent, times(3)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    @Test
    void aNotImplementedCallErrorStopsProfilesToo() {
        ready.set(true);
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile))).thenReturn(
                CompletableFuture.failedFuture(new CallErrorException("NotImplemented", "no smart charging", null)));

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));

        verify(parent, times(1)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
    }

    /** Answers a profile carrying numberPhases with {@code status}, any other with Accepted. */
    private List<Request> answerPhaseCountsWith(ChargingProfileStatus status) {
        List<Request> sent = new ArrayList<>();
        when(parent.send(any())).thenAnswer(invocation -> {
            Request request = invocation.getArgument(0);
            if (!isSetChargingProfile(request)) {
                return CompletableFuture.completedFuture(new SetChargingProfileConfirmation(status));
            }
            sent.add(request);
            boolean phased = phaseCountOf(request) != 3;
            return CompletableFuture.completedFuture(
                    new SetChargingProfileConfirmation(phased ? status : ChargingProfileStatus.Accepted));
        });
        return sent;
    }

    private List<Request> answerEveryProfileWith(ChargingProfileStatus status) {
        List<Request> sent = new ArrayList<>();
        when(parent.send(any())).thenAnswer(invocation -> {
            Request request = invocation.getArgument(0);
            if (isSetChargingProfile(request)) {
                sent.add(request);
            }
            return CompletableFuture.completedFuture(new SetChargingProfileConfirmation(status));
        });
        return sent;
    }

    private static int phaseCountOf(Request request) {
        Integer phases = ((SetChargingProfileRequest) request).getCsChargingProfiles().getChargingSchedule()
                .getChargingSchedulePeriod()[0].getNumberPhases();
        return phases == null ? 3 : phases;
    }

    private OcppConnectorHandler newConnector(Map<String, Object> config) {
        Thing connThing = mock(Thing.class);
        when(connThing.getUID()).thenReturn(CONN_UID);
        when(connThing.getThingTypeUID()).thenReturn(THING_TYPE_CONNECTOR);
        when(connThing.getBridgeUID()).thenReturn(CP_UID);
        when(connThing.getConfiguration()).thenReturn(new Configuration(config));
        when(connThing.getChannels()).thenReturn(List.of());
        when(connThing.getProperties()).thenReturn(Map.of());
        OcppConnectorHandler connector = new OcppConnectorHandler(connThing);
        connector.setCallback(callback);
        connector.initialize();
        return connector;
    }

    private static org.openhab.binding.ocpp.internal.transport.event.TransactionEvent started() {
        return org.openhab.binding.ocpp.internal.transport.Ocpp16Events
                .toStarted(new eu.chargetime.ocpp.model.core.StartTransactionRequest(1, "tag", 100,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)), 7);
    }

    private static org.openhab.binding.ocpp.internal.transport.event.TransactionEvent ended() {
        return org.openhab.binding.ocpp.internal.transport.Ocpp16Events
                .toEnded(new eu.chargetime.ocpp.model.core.StopTransactionRequest(1600,
                        java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC), 7), 7);
    }

    private int stopsSentAfter(Runnable change, String server) {
        when(parent.getServerUID()).thenReturn(new ThingUID(THING_TYPE_SERVER, "server"));
        handler.thingUpdated(handler.getThing());
        handler.onTransactionStarted(1, started());
        handler.handleCommand(new ChannelUID(CONN_UID, CHANNEL_CHARGING), OnOffType.OFF);
        when(parent.getServerUID()).thenReturn(new ThingUID(THING_TYPE_SERVER, server));
        when(parent.recoverTransactionId(1)).thenReturn(7);
        change.run();
        org.mockito.Mockito.clearInvocations(parent);

        ready.set(true);
        handler.onChargePointReady();

        return (int) org.mockito.Mockito.mockingDetails(parent).getInvocations().stream()
                .filter(call -> "send".equals(call.getMethod().getName()) && call.getArguments().length == 1
                        && call.getArgument(0) instanceof eu.chargetime.ocpp.model.core.RemoteStopTransactionRequest)
                .count();
    }

    @Test
    void aStopThatWaitsDoesNotFollowTheThingToAnotherServer() {
        assertEquals(0, stopsSentAfter(() -> handler.thingUpdated(handler.getThing()), "other"));
    }

    @Test
    void aStopThatWaitsDoesNotFollowTheChargePointToAnotherServer() {
        assertEquals(0, stopsSentAfter(this::chargePointGoesOffline, "other"));
    }

    @Test
    void aStopThatWaitsOutlivesTheChargePointGoingOffline() {
        assertEquals(1, stopsSentAfter(this::chargePointGoesOffline, "server"));
    }

    private void chargePointGoesOffline() {
        handler.bridgeStatusChanged(new org.openhab.core.thing.ThingStatusInfo(
                org.openhab.core.thing.ThingStatus.OFFLINE, org.openhab.core.thing.ThingStatusDetail.NONE, null));
    }

    @Test
    void aStopThatWaitsOutlivesAnEditOnTheSameServer() {
        assertEquals(1, stopsSentAfter(() -> handler.thingUpdated(handler.getThing()), "server"));
    }

    @Test
    void theStopTimeSettlesBeforeTheTransactionIsCleared() {
        handler.onTransactionStarted(1, started());

        handler.onTransactionEnded(1, ended());

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(callback);
        order.verify(callback).stateUpdated(eq(new ChannelUID(CONN_UID, CHANNEL_TIMESTAMP_STOP)), any());
        order.verify(callback).stateUpdated(eq(new ChannelUID(CONN_UID, CHANNEL_TRANSACTION_ID)), eq(UnDefType.UNDEF));
    }

    @Test
    void aStopWithoutAKnownMeterStartPublishesNoSessionTotal() {
        handler.onTransactionEnded(1, ended());

        verify(callback).stateUpdated(eq(new ChannelUID(CONN_UID, CHANNEL_SESSION_ENERGY)), eq(UnDefType.UNDEF));
    }

    @Test
    void aStopAfterAvailableStillGivesTheTotalWhenTheThingWasEditedInBetween() {
        handler.onTransactionStarted(1, started());
        handler.onStatusNotification(1,
                org.openhab.binding.ocpp.internal.transport.Ocpp16Events
                        .toStatusInfo(new eu.chargetime.ocpp.model.core.StatusNotificationRequest(1,
                                eu.chargetime.ocpp.model.core.ChargePointErrorCode.NoError,
                                eu.chargetime.ocpp.model.core.ChargePointStatus.Available)));
        handler.thingUpdated(handler.getThing());

        handler.onTransactionEnded(1, ended());

        verify(callback).stateUpdated(eq(new ChannelUID(CONN_UID, CHANNEL_LAST_SESSION_ENERGY)),
                eq(new QuantityType<>(1500, Units.WATT_HOUR)));
    }

    private final java.util.Map<Integer, String> storedLimits = new java.util.concurrent.ConcurrentHashMap<>();

    /** The limits outlive the handler, as the server's storage does. */
    private void storeLimits() {
        org.mockito.Mockito.doAnswer(invocation -> {
            String limit = invocation.getArgument(1);
            return limit == null ? storedLimits.remove(invocation.getArgument(0))
                    : storedLimits.put(invocation.getArgument(0), limit);
        }).when(parent).rememberLimit(anyInt(), any());
        when(parent.rememberedLimit(anyInt())).thenAnswer(call -> storedLimits.get(call.getArgument(0)));
    }

    private void restart() {
        Thing thing = handler.getThing();
        handler.dispose();
        handler = new OcppConnectorHandler(thing);
        handler.setCallback(callback);
        handler.initialize();
        handler.onChargePointReady();
    }

    private void pauseAndResume() {
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.OFF);
    }

    private static List<Double> limitsIn(List<Request> sent) {
        return sent.stream().filter(OcppConnectorReadinessTest::isSetChargingProfile)
                .map(r -> ((SetChargingProfileRequest) r).getCsChargingProfiles().getChargingSchedule()
                        .getChargingSchedulePeriod()[0].getLimit())
                .toList();
    }

    @Test
    void aResumeAfterARestartGoesBackToTheLimitOfTheRunBefore() {
        storeLimits();
        ready.set(true);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        restart();
        List<Request> sent = captureAcceptedSends();

        pauseAndResume();

        assertEquals(List.of(0.0, 10.0), limitsIn(sent));
        assertEquals(0, sent.stream().filter(ClearChargingProfileRequest.class::isInstance).count());
    }

    @Test
    void aPauseAfterARestartKeepsShowingTheLimit() {
        storeLimits();
        ready.set(true);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        restart();

        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);

        verify(callback, never()).stateUpdated(channel(CHANNEL_CHARGE_LIMIT), UnDefType.UNDEF);
    }

    @Test
    void aPowerLimitComesBackAfterARestartToo() {
        storeLimits();
        ready.set(true);
        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Power"));
        handler.handleCommand(channel(CHANNEL_POWER_LIMIT), new QuantityType<>(7000, Units.WATT));
        restart();
        List<Request> sent = captureAcceptedSends();

        pauseAndResume();

        assertEquals(List.of(0.0, 7000.0), limitsIn(sent));
    }

    @Test
    void aClearedLimitDoesNotComeBack() {
        storeLimits();
        ready.set(true);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_CLEAR_LIMIT), OnOffType.ON);
        restart();
        List<Request> sent = captureAcceptedSends();

        pauseAndResume();

        assertEquals(List.of(0.0), limitsIn(sent));
        assertEquals(1, sent.stream().filter(ClearChargingProfileRequest.class::isInstance).count());
    }

    @Test
    void aRestartAloneSendsNoLimit() {
        storeLimits();
        ready.set(true);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        List<Request> sent = captureAcceptedSends();

        restart();

        assertEquals(List.of(), limitsIn(sent));
    }

    private void limitThenRestart(int amps) {
        storeLimits();
        ready.set(true);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(amps, Units.AMPERE));
        restart();
    }

    @Test
    void aLimitSetDuringAPauseIsTheOneThatComesBack() {
        storeLimits();
        ready.set(true);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(6, Units.AMPERE));
        restart();
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.OFF);

        assertEquals(List.of(6.0), limitsIn(sent));
    }

    @Test
    void aLimitOfZeroStaysAStopAfterARestart() {
        limitThenRestart(0);
        List<Request> sent = captureAcceptedSends();

        pauseAndResume();

        assertEquals(List.of(0.0, 0.0), limitsIn(sent));
        assertEquals(0, sent.stream().filter(ClearChargingProfileRequest.class::isInstance).count());
    }

    @Test
    void thePhaseCountComesBackWithTheLimit() {
        storeLimits();
        ready.set(true);
        handler.handleCommand(channel(CHANNEL_NUMBER_PHASES), new org.openhab.core.library.types.DecimalType(1));
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(16, Units.AMPERE));
        restart();
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.OFF);

        assertEquals(List.of(16.0), limitsIn(sent));
        assertEquals(1, firstSchedule(sent).getChargingSchedulePeriod()[0].getNumberPhases());
    }

    @Test
    void aPauseBeforeTheChargerIsReadyKeepsTheStartLimit() {
        when(handler.getThing().getConfiguration())
                .thenReturn(new Configuration(Map.of("connectorId", 1, "startLimit", 6)));
        limitThenRestart(16);
        ready.set(false);
        storedLimits.put(1, "A16.0;0");
        restart();
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.OFF);
        List<Request> sent = captureAcceptedSends();

        ready.set(true);
        handler.onChargePointReady();

        assertEquals(List.of(6.0), limitsIn(sent));
    }

    @Test
    void aLimitClearedWhileThePauseIsOnItsWayStaysCleared() {
        storeLimits();
        ready.set(true);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> pauseAnswer = new CompletableFuture<>();
        when(parent.send(any())).thenReturn(pauseAnswer);
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.ON);
        handler.handleCommand(channel(CHANNEL_CLEAR_LIMIT), OnOffType.ON);
        pauseAnswer.complete(new SetChargingProfileConfirmation(ChargingProfileStatus.Accepted));
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.OFF);

        assertEquals(List.of(), limitsIn(sent));
        assertEquals(1, sent.stream().filter(ClearChargingProfileRequest.class::isInstance).count());
    }

    @Test
    void aStopLeftByTheRunBeforeIsReplacedByTheLimitItCovered() {
        when(handler.getThing().getProperties()).thenReturn(Map.of(PROPERTY_PERSISTED_STOP, "true"));
        storeLimits();
        storedLimits.put(1, "A10.0;0");
        ready.set(true);
        List<Request> sent = captureAcceptedSends();

        restart();

        assertEquals(List.of(10.0), limitsIn(sent));
        // Released first, so a charger that refuses the limit is not left stopped.
        assertTrue(sent.indexOf(
                sent.stream().filter(ClearChargingProfileRequest.class::isInstance).findFirst().orElseThrow()) < sent
                        .indexOf(sent.stream().filter(OcppConnectorReadinessTest::isSetChargingProfile).findFirst()
                                .orElseThrow()));
    }

    @Test
    void aStopLeftByTheRunBeforeIsReleasedWhenItWasTheLimit() {
        when(handler.getThing().getProperties()).thenReturn(Map.of(PROPERTY_PERSISTED_STOP, "true"));
        storeLimits();
        storedLimits.put(1, "A0.0;0");
        ready.set(true);
        List<Request> sent = captureAcceptedSends();

        restart();

        assertEquals(List.of(), limitsIn(sent));
        assertEquals(1, sent.stream().filter(ClearChargingProfileRequest.class::isInstance).count());
    }

    @Test
    void aStopLeftByTheRunBeforeIsReleasedWhenTheChargerRefusesTheLimitItCovered() {
        Map<String, String> properties = new java.util.HashMap<>(Map.of(PROPERTY_PERSISTED_STOP, "true"));
        when(handler.getThing().getProperties()).thenReturn(properties);
        when(handler.getThing().setProperty(any(), any()))
                .thenAnswer(call -> call.getArgument(1) == null ? properties.remove(call.getArgument(0))
                        : properties.put(call.getArgument(0), call.getArgument(1)));
        storeLimits();
        storedLimits.put(1, "A10.0;0");
        ready.set(true);
        refuseProfilesWith(ChargingProfileStatus.Rejected);

        restart();

        verify(parent, times(1)).send(argThat(OcppConnectorReadinessTest::isSetChargingProfile));
        verify(parent, times(1)).send(argThat(ClearChargingProfileRequest.class::isInstance));
    }

    @Test
    void aStopIsReleasedDuringAChargeWhateverTheChargerSaysToTheLimit() {
        when(handler.getThing().getProperties()).thenReturn(Map.of(PROPERTY_PERSISTED_STOP, "true"));
        storeLimits();
        storedLimits.put(1, "A10.0;0");
        when(parent.recoverTransactionId(1)).thenReturn(7);
        ready.set(true);
        when(parent.send(argThat(OcppConnectorReadinessTest::isSetChargingProfile))).thenReturn(
                CompletableFuture.failedFuture(new eu.chargetime.ocpp.CallErrorException("InternalError", "", null)));

        restart();

        verify(parent, org.mockito.Mockito.atLeastOnce()).send(argThat(ClearChargingProfileRequest.class::isInstance));
    }

    @Test
    void aRefusedZeroLeavesTheCapOfTheRunBeforeToGoBackTo() {
        when(handler.getThing().getConfiguration())
                .thenReturn(new Configuration(Map.of("connectorId", 1, "profilePurpose", "ChargePointMaxProfile")));
        storeLimits();
        storedLimits.put(1, "A10.0;0");
        ready.set(true);
        restart();
        List<Request> sent = captureAcceptedSends();

        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(0, Units.AMPERE));
        handler.handleCommand(channel(CHANNEL_PAUSE), OnOffType.OFF);

        assertEquals(List.of(10.0), limitsIn(sent));
        assertEquals(0, sent.stream().filter(ClearChargingProfileRequest.class::isInstance).count());
    }

    @Test
    void aTinyLimitIsReadBackAndStaysAStop() {
        storeLimits();
        storedLimits.put(1, "A1.0E-4;0");
        ready.set(true);
        restart();
        List<Request> sent = captureAcceptedSends();

        pauseAndResume();

        assertEquals(List.of(0.0, 0.0), limitsIn(sent));
    }

    @Test
    void aRecalledLimitIsKeptWithThePhaseCountOfThisRun() {
        storeLimits();
        storedLimits.put(1, "A16.0;3");
        ready.set(true);
        restart();

        handler.handleCommand(channel(CHANNEL_NUMBER_PHASES), new org.openhab.core.library.types.DecimalType(1));
        pauseAndResume();

        assertEquals("A16.0;1", storedLimits.get(1));
    }

    @Test
    void theLimitMovesAlongToAnotherServer() {
        storeLimits();
        ready.set(true);
        handler.handleCommand(channel(CHANNEL_CHARGE_LIMIT), new QuantityType<>(10, Units.AMPERE));
        // The storage of the other server knows nothing of it yet.
        storedLimits.clear();

        handler.bridgeStatusChanged(new org.openhab.core.thing.ThingStatusInfo(
                org.openhab.core.thing.ThingStatus.ONLINE, org.openhab.core.thing.ThingStatusDetail.NONE, null));

        assertEquals("A10.0;0", storedLimits.get(1));
    }

    /** The Thing remembers a stop of the run before, and its limit; the answer to the release is still to come. */
    private CompletableFuture<eu.chargetime.ocpp.model.Confirmation> releaseUnanswered() {
        Map<String, String> properties = new java.util.HashMap<>(Map.of(PROPERTY_PERSISTED_STOP, "true"));
        when(handler.getThing().getProperties()).thenReturn(properties);
        when(handler.getThing().setProperty(any(), any()))
                .thenAnswer(call -> call.getArgument(1) == null ? properties.remove(call.getArgument(0))
                        : properties.put(call.getArgument(0), call.getArgument(1)));
        storeLimits();
        storedLimits.put(1, "A10.0;0");
        ready.set(true);
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = new CompletableFuture<>();
        when(parent.send(argThat(ClearChargingProfileRequest.class::isInstance))).thenReturn(answer);
        restart();
        return answer;
    }

    private static eu.chargetime.ocpp.model.Confirmation cleared() {
        return new eu.chargetime.ocpp.model.smartcharging.ClearChargingProfileConfirmation(
                eu.chargetime.ocpp.model.smartcharging.ClearChargingProfileStatus.Accepted);
    }

    @Test
    void aReleaseAnsweredWhileTheThingIsEditedStillBringsTheLimitBack() {
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = releaseUnanswered();
        handler.dispose();
        answer.complete(cleared());
        List<Request> sent = captureAcceptedSends();

        handler.initialize();
        handler.onChargePointReady();

        assertEquals(List.of(10.0), limitsIn(sent));
        assertEquals("A10.0;0", storedLimits.get(1));
    }

    @Test
    void aReleaseAnsweredAfterTheThingWasEditedStillBringsTheLimitBack() {
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> answer = releaseUnanswered();
        handler.thingUpdated(handler.getThing());
        List<Request> sent = captureAcceptedSends();

        answer.complete(cleared());

        assertEquals(List.of(10.0), limitsIn(sent));
    }

    @Test
    void aPowerLimitThatGoesOutAsZeroOnTheConfiguredPhasesIsReleased() {
        when(handler.getThing().getConfiguration())
                .thenReturn(new Configuration(Map.of("connectorId", 1, "phases", 3)));
        when(handler.getThing().getProperties()).thenReturn(Map.of(PROPERTY_PERSISTED_STOP, "true"));
        when(parent.getCapabilities()).thenReturn(capsWithRateUnit("Current"));
        storeLimits();
        storedLimits.put(1, "W50.0;0");
        ready.set(true);
        List<Request> sent = captureAcceptedSends();

        restart();

        assertEquals(List.of(), limitsIn(sent));
    }
}
