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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.openhab.binding.ocpp.internal.OcppBindingConstants.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openhab.binding.ocpp.internal.transport.ChargerCapabilities;
import org.openhab.binding.ocpp.internal.transport.Ocpp201Commands;
import org.openhab.binding.ocpp.internal.transport.event.ConnectorStatus;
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
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;

import eu.chargetime.ocpp.model.Confirmation;
import eu.chargetime.ocpp.model.Request;
import eu.chargetime.ocpp.v201.model.messages.RequestStartTransactionRequest;
import eu.chargetime.ocpp.v201.model.messages.RequestStopTransactionRequest;
import eu.chargetime.ocpp.v201.model.messages.SetChargingProfileRequest;
import eu.chargetime.ocpp.v201.model.messages.SetChargingProfileResponse;
import eu.chargetime.ocpp.v201.model.messages.TriggerMessageRequest;
import eu.chargetime.ocpp.v201.model.types.ChargingProfilePurposeEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingProfileStatusEnum;
import eu.chargetime.ocpp.v201.model.types.MessageTriggerEnum;

/**
 * Tests {@link OcppConnectorHandler} on a 2.0.1 charger, whose transactions and connector statuses follow other rules
 * than on 1.6.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@SuppressWarnings({ "null" })
class OcppConnectorOn201Test {

    private static final ThingUID THING_UID = new ThingUID(THING_TYPE_CONNECTOR, "server", "charger", "c1");
    private static final ThingUID CHARGE_POINT_UID = new ThingUID(THING_TYPE_CHARGEPOINT, "server", "charger");

    private @NonNullByDefault({}) Thing thing;
    private @NonNullByDefault({}) ThingHandlerCallback callback;
    private @NonNullByDefault({}) OcppChargePointHandler chargePoint;
    private @NonNullByDefault({}) OcppConnectorHandler handler;

    @BeforeEach
    void setUp() {
        thing = mock(Thing.class);
        when(thing.getUID()).thenReturn(THING_UID);
        when(thing.getThingTypeUID()).thenReturn(THING_TYPE_CONNECTOR);
        when(thing.getChannels()).thenReturn(List.of());
        when(thing.getConfiguration()).thenReturn(new Configuration());
        when(thing.getProperties()).thenReturn(Map.of());
        when(thing.getBridgeUID()).thenReturn(CHARGE_POINT_UID);
        chargePoint = mock(OcppChargePointHandler.class);
        when(chargePoint.commands()).thenReturn(new Ocpp201Commands());
        when(chargePoint.isReady()).thenReturn(true);
        when(chargePoint.getChargePointId()).thenReturn("charger");
        when(chargePoint.getCapabilities()).thenReturn(ChargerCapabilities.unknown());
        when(chargePoint.tokenTypeOf(any())).thenReturn(TokenType.UNKNOWN);
        // Mockito answers 0 for an Integer, which would read as a recovered transaction.
        when(chargePoint.recoverTransactionId(anyInt())).thenReturn(null);
        when(chargePoint.send(any(), any())).thenAnswer(invocation -> {
            java.util.function.BooleanSupplier wanted = invocation.getArgument(1);
            return wanted.getAsBoolean() ? chargePoint.send((Request) invocation.getArgument(0))
                    : CompletableFuture.failedFuture(new IllegalStateException("withdrawn"));
        });
        when(chargePoint.send(any())).thenAnswer(invocation -> CompletableFuture
                .completedFuture(invocation.getArgument(0) instanceof SetChargingProfileRequest
                        ? new SetChargingProfileResponse(ChargingProfileStatusEnum.Accepted)
                        : mock(Confirmation.class)));
        Bridge bridge = mock(Bridge.class);
        when(bridge.getHandler()).thenReturn(chargePoint);
        callback = mock(ThingHandlerCallback.class);
        when(callback.getBridge(CHARGE_POINT_UID)).thenReturn(bridge);
        handler = new OcppConnectorHandler(thing);
        handler.setCallback(callback);
    }

    @Test
    void aCarUnpluggedDuringATransactionThatStaysOpenCanStillBeStopped() {
        handler.initialize();
        started(7, "t7", "CARD");

        bare(ConnectorStatus.AVAILABLE);
        updated(7, "t7", null);
        state(ConnectorStatus.CHARGING);
        command(CHANNEL_CHARGING, OnOffType.OFF);

        assertEquals("t7", last(RequestStopTransactionRequest.class).getTransactionId());
        verify(chargePoint, never()).transactionCompleted(anyInt());
    }

    @Test
    void aBareOccupiedDoesNotDowngradeARunningCharge() {
        handler.initialize();
        started(7, "t7", "CARD");
        state(ConnectorStatus.CHARGING);

        bare(ConnectorStatus.PREPARING);

        assertEquals(new StringType("Charging"), shown(CHANNEL_STATUS));
        assertEquals(OnOffType.ON, shown(CHANNEL_CHARGING));
    }

    @Test
    void aRebootDuringAChargeEndsItOnTheChannels() {
        handler.initialize();
        started(7, "t7", "CARD");
        state(ConnectorStatus.CHARGING);

        handler.onChargerBooted();
        bare(ConnectorStatus.PREPARING);

        assertEquals(OnOffType.OFF, shown(CHANNEL_CHARGING));
    }

    @Test
    void aLimitHeldByATransactionTheRebootEndedBecomesTheDefault() {
        handler.initialize();
        started(7, "t7", "CARD");
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        when(chargePoint.isReady()).thenReturn(false);
        handler.onChargerBooted();
        verify(chargePoint, never()).send(any(SetChargingProfileRequest.class));
        when(chargePoint.isReady()).thenReturn(true);
        handler.onChargePointReady();

        assertProfile(ChargingProfilePurposeEnum.TxDefaultProfile, 10);
    }

    @Test
    void aLimitSurvivesATransactionThatNeverGotItsEnd() {
        handler.initialize();
        started(7, "t7", "CARD");
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        started(8, "t8", "CARD");

        assertProfile(ChargingProfilePurposeEnum.TxDefaultProfile, 10);
    }

    @Test
    void aRepeatedStartDoesNotSendTheLimitAgain() {
        handler.initialize();
        started(7, "t7", "CARD");
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        started(7, "t7", "CARD");

        verify(chargePoint, never()).send(any(SetChargingProfileRequest.class));
    }

    @Test
    void aFaultStaysUntilTheConnectorReportsAgain() {
        handler.initialize();
        started(7, "t7", "CARD");
        bare(ConnectorStatus.FAULTED);

        state(ConnectorStatus.PREPARING);
        assertEquals(new StringType("Faulted"), shown(CHANNEL_STATUS));

        state(ConnectorStatus.SUSPENDED_EV);
        bare(ConnectorStatus.PREPARING);
        assertEquals(new StringType("SuspendedEV"), shown(CHANNEL_STATUS));
    }

    @Test
    void aFaultThatClearsWithNothingSaidMeanwhileIsNoLongerShown() {
        handler.initialize();
        started(7, "t7", "CARD");
        bare(ConnectorStatus.FAULTED);

        bare(ConnectorStatus.PREPARING);

        assertEquals(new StringType("Preparing"), shown(CHANNEL_STATUS));
    }

    @Test
    void anEndReportedAfterTheCableIsOutDoesNotPutItBack() {
        handler.initialize();
        started(7, "t7", "CARD");
        bare(ConnectorStatus.AVAILABLE);

        state(ConnectorStatus.FINISHING);

        assertEquals(new StringType("Available"), shown(CHANNEL_STATUS));
        assertEquals(OnOffType.OFF, shown(CHANNEL_CABLE_CONNECTED));
    }

    @Test
    void anActiveStateReportedAfterTheCableIsOutDoesNotOutliveTheTransaction() {
        handler.initialize();
        started(7, "t7", "CARD");
        bare(ConnectorStatus.AVAILABLE);
        state(ConnectorStatus.SUSPENDED_EV);

        handler.onTransactionEnded(1, event(TransactionEvent.Kind.ENDED, 7, "t7", null, null));
        state(ConnectorStatus.FINISHING);

        assertEquals(new StringType("Available"), shown(CHANNEL_STATUS));
        assertEquals(OnOffType.OFF, shown(CHANNEL_CHARGING));
    }

    @Test
    void theNextCarIsSeenUnderATransactionThatNeverGotItsEnd() {
        handler.initialize();
        started(7, "t7", "CARD");
        bare(ConnectorStatus.AVAILABLE);

        bare(ConnectorStatus.PREPARING);

        assertEquals(new StringType("Preparing"), shown(CHANNEL_STATUS));
        assertEquals(OnOffType.ON, shown(CHANNEL_CABLE_CONNECTED));
    }

    @Test
    void aTransactionThatEndsUnderAFaultStopsCharging() {
        handler.initialize();
        started(7, "t7", "CARD");
        state(ConnectorStatus.CHARGING);
        bare(ConnectorStatus.FAULTED);

        state(ConnectorStatus.FINISHING);

        assertEquals(new StringType("Faulted"), shown(CHANNEL_STATUS));
        assertEquals(OnOffType.OFF, shown(CHANNEL_CHARGING));
    }

    @Test
    void aBootOnASessionInUseSendsTheHeldLimitAtOnce() {
        handler.initialize();
        started(7, "t7", "CARD");
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        handler.onChargerBooted();

        assertProfile(ChargingProfilePurposeEnum.TxDefaultProfile, 10);
    }

    @Test
    void anUpdateThatReplacesTheOpenTransactionKeepsTheLimit() {
        handler.initialize();
        started(7, "t7", "CARD");
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        updated(8, "t8", null);

        assertEquals("t8", last(SetChargingProfileRequest.class).getChargingProfile().getTransactionId());
        assertProfile(ChargingProfilePurposeEnum.TxProfile, 10);
    }

    @Test
    void aTagChosenBeforePluggingInIsStillPresentedOnACableFirstCharger() {
        handler.initialize();
        command(CHANNEL_ID_TAG, new StringType("CARD-X"));

        started(7, "t7", null);
        command(CHANNEL_CHARGING, OnOffType.ON);

        assertEquals("CARD-X", last(RequestStartTransactionRequest.class).getIdToken().getIdToken());
    }

    @Test
    void aTagIsUsedUpOnceTheTransactionPresentsOne() {
        handler.initialize();
        command(CHANNEL_ID_TAG, new StringType("CARD-X"));
        started(7, "t7", null);

        updated(7, "t7", "CARD-Y");
        command(CHANNEL_CHARGING, OnOffType.ON);

        assertEquals("openhab", last(RequestStartTransactionRequest.class).getIdToken().getIdToken());
    }

    @Test
    void theChargePointMaxModeStillPausesOnAChargerWithoutIt() {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("profilePurpose", "ChargePointMaxProfile")));
        handler.initialize();
        started(7, "t7", "CARD");

        command(CHANNEL_PAUSE, OnOffType.ON);

        assertProfile(ChargingProfilePurposeEnum.TxProfile, 0);
        assertEquals(OnOffType.ON, shown(CHANNEL_PAUSE));
    }

    @Test
    void aLimitInTheChargePointMaxModeOutlivesTheTransaction() {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("profilePurpose", "ChargePointMaxProfile")));
        handler.initialize();
        started(7, "t7", "CARD");
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        clearInvocations(chargePoint);

        handler.onTransactionEnded(1, event(TransactionEvent.Kind.ENDED, 7, "t7", null, 1600));

        assertProfile(ChargingProfilePurposeEnum.TxDefaultProfile, 10);
    }

    @Test
    void aRecoveredTransactionIsAskedWhatItIsDoing() {
        when(chargePoint.recoverTransactionId(1)).thenReturn(7);
        when(chargePoint.recoverRemoteId(7)).thenReturn("t7");
        handler.initialize();

        assertEquals(MessageTriggerEnum.TransactionEvent, last(TriggerMessageRequest.class).getRequestedMessage());

        bare(ConnectorStatus.PREPARING);
        assertEquals(OnOffType.ON, shown(CHANNEL_CABLE_CONNECTED));
        assertEquals(OnOffType.ON, shown(CHANNEL_AVAILABILITY));
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_CHARGING)), any());
    }

    @Test
    void withoutATransactionOnlyTheStatusIsAskedFor() {
        handler.initialize();

        assertEquals(MessageTriggerEnum.StatusNotification, last(TriggerMessageRequest.class).getRequestedMessage());
    }

    @Test
    void aSessionWhoseStartCarriedNoRegisterIsSizedFromItsFirstReading() {
        handler.initialize();
        started(7, "t7", "CARD");

        handler.onTransactionUpdated(1, event(TransactionEvent.Kind.UPDATED, 7, "t7", null, 1000));
        handler.onTransactionUpdated(1, event(TransactionEvent.Kind.UPDATED, 7, "t7", null, 1500));
        register(7, "1500");

        assertEquals(new QuantityType<>(500, Units.WATT_HOUR), shown(CHANNEL_SESSION_ENERGY));

        handler.onTransactionEnded(1, event(TransactionEvent.Kind.ENDED, 7, "t7", null, 1600));

        assertEquals(new QuantityType<>(600, Units.WATT_HOUR), shown(CHANNEL_LAST_SESSION_ENERGY));
    }

    @Test
    void aTransactionJoinedHalfwayIsNotSizedFromTheReadingItWasJoinedAt() {
        handler.initialize();
        updated(7, "t7", null);

        handler.onTransactionUpdated(1, event(TransactionEvent.Kind.UPDATED, 7, "t7", null, 1000));
        register(7, "1500");

        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, CHANNEL_SESSION_ENERGY)), any());
    }

    @Test
    void aPauseSentAfterABootReachesATransactionThatOutlivedIt() {
        handler.initialize();
        started(7, "t7", "CARD");
        command(CHANNEL_CHARGE_LIMIT, new DecimalType(10));
        handler.onChargerBooted();
        command(CHANNEL_PAUSE, OnOffType.ON);
        assertProfile(ChargingProfilePurposeEnum.TxDefaultProfile, 0);

        updated(7, "t7", null);

        assertProfile(ChargingProfilePurposeEnum.TxProfile, 0);
        clearInvocations(chargePoint);
        updated(7, "t7", null);
        verify(chargePoint, never()).send(any(SetChargingProfileRequest.class));
    }

    @Test
    void aBootWithNothingSentSinceLeavesTheLimitAlone() {
        handler.initialize();
        started(7, "t7", "CARD");
        handler.onChargerBooted();
        clearInvocations(chargePoint);

        updated(7, "t7", null);

        verify(chargePoint, never()).send(any());
    }

    @Test
    void aFaultDuringAChargeGivesWayToTheChargeAgain() {
        handler.initialize();
        started(7, "t7", "CARD");
        state(ConnectorStatus.CHARGING);

        bare(ConnectorStatus.UNAVAILABLE);
        assertEquals(OnOffType.OFF, shown(CHANNEL_CHARGING));
        bare(ConnectorStatus.FAULTED);
        bare(ConnectorStatus.PREPARING);

        assertEquals(new StringType("Charging"), shown(CHANNEL_STATUS));
        assertEquals(OnOffType.ON, shown(CHANNEL_CHARGING));
    }

    @Test
    void aFaultDoesNotCarryOneTransactionsStateIntoTheNext() {
        handler.initialize();
        started(7, "t7", "CARD");
        state(ConnectorStatus.CHARGING);
        bare(ConnectorStatus.FAULTED);

        started(8, "t8", "CARD");
        bare(ConnectorStatus.PREPARING);

        assertEquals(new StringType("Preparing"), shown(CHANNEL_STATUS));
    }

    @Test
    void aBootClearsAFault() {
        handler.initialize();
        bare(ConnectorStatus.FAULTED);

        handler.onChargerBooted();
        started(7, "t7", "CARD");
        state(ConnectorStatus.CHARGING);

        assertEquals(new StringType("Charging"), shown(CHANNEL_STATUS));
    }

    @Test
    void aLateEndOfAReplacedTransactionSettlesItAndLeavesTheNewOneOpen() {
        handler.initialize();
        handler.onTransactionStarted(1, event(TransactionEvent.Kind.STARTED, 7, "t7", "CARD", 1000));
        started(8, "t8", "CARD");

        handler.onTransactionEnded(1, event(TransactionEvent.Kind.ENDED, 7, "t7", null, 1600));

        assertEquals(new QuantityType<>(600, Units.WATT_HOUR), shown(CHANNEL_LAST_SESSION_ENERGY));
        assertEquals(new DecimalType(8), shown(CHANNEL_TRANSACTION_ID));
    }

    @Test
    void aStartIsRetriedWhileTheOpenTransactionHasNoCard() {
        assertStartIsRetried(() -> started(7, "t7", null));
    }

    @Test
    void aStartIsRetriedWhenTheOpenTransactionEndedInABoot() {
        assertStartIsRetried(() -> {
            started(7, "t7", "CARD");
            handler.onChargerBooted();
        });
    }

    private void assertStartIsRetried(Runnable before) {
        when(thing.getConfiguration()).thenReturn(new Configuration(Map.of("remoteStartRetries", new BigDecimal(1))));
        when(chargePoint.send(any(RequestStartTransactionRequest.class)))
                .thenReturn(CompletableFuture.failedFuture(new TimeoutException("no answer")));
        handler.initialize();
        before.run();

        command(CHANNEL_CHARGING, OnOffType.ON);

        verify(chargePoint, timeout(10000).times(2)).send(any(RequestStartTransactionRequest.class));
    }

    private void started(int id, String remoteId, @Nullable String token) {
        handler.onTransactionStarted(1, event(TransactionEvent.Kind.STARTED, id, remoteId, token, null));
    }

    private void updated(int id, String remoteId, @Nullable String token) {
        handler.onTransactionUpdated(1, event(TransactionEvent.Kind.UPDATED, id, remoteId, token, null));
    }

    private static TransactionEvent event(TransactionEvent.Kind kind, int id, String remoteId, @Nullable String token,
            @Nullable Integer meterWh) {
        return new TransactionEvent(kind, 1, id, remoteId, token, TokenType.CARD, meterWh, null, null);
    }

    private void bare(ConnectorStatus status) {
        handler.onStatusNotification(1, new StatusInfo(1, status, null, true));
    }

    private void state(ConnectorStatus status) {
        handler.onStatusNotification(1, new StatusInfo(1, status, null));
    }

    private void register(int transactionId, String wh) {
        handler.onMeterValues(1,
                new MeterSample(1,
                        List.of(new MeterSample.Block(null,
                                List.of(new MeterSample.Reading("Energy.Active.Import.Register", null, "Wh", wh)))),
                        transactionId));
    }

    private void command(String channelId, Command command) {
        handler.handleCommand(new ChannelUID(THING_UID, channelId), command);
    }

    private State shown(String channelId) {
        ArgumentCaptor<State> states = ArgumentCaptor.forClass(State.class);
        verify(callback, atLeastOnce()).stateUpdated(eq(new ChannelUID(THING_UID, channelId)), states.capture());
        return states.getValue();
    }

    private <T extends Request> T last(Class<T> type) {
        ArgumentCaptor<Request> sent = ArgumentCaptor.forClass(Request.class);
        verify(chargePoint, atLeastOnce()).send(sent.capture());
        return sent.getAllValues().stream().filter(type::isInstance).map(type::cast).reduce((first, second) -> second)
                .orElseThrow();
    }

    private void assertProfile(ChargingProfilePurposeEnum purpose, double limit) {
        var profile = last(SetChargingProfileRequest.class).getChargingProfile();
        assertEquals(purpose, profile.getChargingProfilePurpose());
        assertEquals(limit, profile.getChargingSchedule()[0].getChargingSchedulePeriod()[0].getLimit());
    }
}
