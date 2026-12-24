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
package org.openhab.binding.ocpp.internal.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openhab.binding.ocpp.internal.transport.event.ConnectorStatus;
import org.openhab.binding.ocpp.internal.transport.event.MeterSample;
import org.openhab.binding.ocpp.internal.transport.event.StatusInfo;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;
import org.openhab.binding.ocpp.internal.transport.event.TransactionEvent;

import eu.chargetime.ocpp.v201.model.messages.AuthorizeRequest;
import eu.chargetime.ocpp.v201.model.messages.BootNotificationRequest;
import eu.chargetime.ocpp.v201.model.messages.ClearedChargingLimitRequest;
import eu.chargetime.ocpp.v201.model.messages.NotifyChargingLimitRequest;
import eu.chargetime.ocpp.v201.model.messages.NotifyEVChargingNeedsRequest;
import eu.chargetime.ocpp.v201.model.messages.NotifyEVChargingNeedsResponse;
import eu.chargetime.ocpp.v201.model.messages.NotifyEventRequest;
import eu.chargetime.ocpp.v201.model.messages.StatusNotificationRequest;
import eu.chargetime.ocpp.v201.model.messages.TransactionEventRequest;
import eu.chargetime.ocpp.v201.model.messages.TransactionEventResponse;
import eu.chargetime.ocpp.v201.model.types.AuthorizationStatusEnum;
import eu.chargetime.ocpp.v201.model.types.BootReasonEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingLimit;
import eu.chargetime.ocpp.v201.model.types.ChargingLimitSourceEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingNeeds;
import eu.chargetime.ocpp.v201.model.types.ChargingStateEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingStation;
import eu.chargetime.ocpp.v201.model.types.ConnectorStatusEnum;
import eu.chargetime.ocpp.v201.model.types.EVSE;
import eu.chargetime.ocpp.v201.model.types.EnergyTransferModeEnum;
import eu.chargetime.ocpp.v201.model.types.IdToken;
import eu.chargetime.ocpp.v201.model.types.IdTokenEnum;
import eu.chargetime.ocpp.v201.model.types.MeasurandEnum;
import eu.chargetime.ocpp.v201.model.types.MeterValue;
import eu.chargetime.ocpp.v201.model.types.NotifyEVChargingNeedsStatusEnum;
import eu.chargetime.ocpp.v201.model.types.PhaseEnum;
import eu.chargetime.ocpp.v201.model.types.SampledValue;
import eu.chargetime.ocpp.v201.model.types.Transaction;
import eu.chargetime.ocpp.v201.model.types.TransactionEventEnum;
import eu.chargetime.ocpp.v201.model.types.TriggerReasonEnum;
import eu.chargetime.ocpp.v201.model.types.UnitOfMeasure;

/**
 * Translation of inbound OCPP 2.0.1 messages onto the binding's protocol-neutral events.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@SuppressWarnings({ "null" })
class Ocpp201InboundHandlerTest {

    private @NonNullByDefault({}) OcppServerListener listener;
    private @NonNullByDefault({}) Ocpp201InboundHandler handler;
    private final UUID session = UUID.randomUUID();
    private final AtomicInteger sequence = new AtomicInteger();

    @BeforeEach
    void setUp() {
        listener = mock(OcppServerListener.class);
        when(listener.isTagAuthorized(any())).thenReturn(true);
        when(listener.heartbeatFor(any())).thenReturn(300);
        when(listener.onTransactionEvent(any(), any())).thenReturn(true);
        // Mockito answers 0 for a boxed Integer, which would read as a known transaction.
        when(listener.knownTransactionId(any(), any())).thenReturn(null);
        when(listener.knownConnector(any(), anyInt())).thenReturn(null);
        AtomicInteger sequence = new AtomicInteger();
        when(listener.nextTransactionId()).thenAnswer(invocation -> sequence.incrementAndGet());
        handler = new Ocpp201InboundHandler(listener);
    }

    @Test
    void bootNotificationReportsTheChargingStationIdentity() {
        ChargingStation station = new ChargingStation("model", "vendor");
        station.setFirmwareVersion("1.2.3");
        station.setSerialNumber("SER1");

        handler.handleBootNotificationRequest(session, new BootNotificationRequest(station, BootReasonEnum.PowerUp));

        var captor = ArgumentCaptor.forClass(org.openhab.binding.ocpp.internal.transport.event.BootInfo.class);
        verify(listener).onBootNotification(eq(session), captor.capture());
        assertEquals("vendor", captor.getValue().vendor());
        assertEquals("model", captor.getValue().model());
        assertEquals("1.2.3", captor.getValue().firmwareVersion());
        assertEquals("SER1", captor.getValue().serialNumber());
        assertTrue(captor.getValue().reboot());
    }

    @Test
    void anOccupiedConnectorIsReportedAsPreparingUntilTheTransactionSaysMore() {
        // 2.0.1 has five connector states where 1.6 has nine; Occupied only says a vehicle is there.
        StatusNotificationRequest request = new StatusNotificationRequest(ZonedDateTime.now(ZoneOffset.UTC),
                ConnectorStatusEnum.Occupied, 2, 1);

        handler.handleStatusNotificationRequest(session, request);

        ArgumentCaptor<StatusInfo> captor = ArgumentCaptor.forClass(StatusInfo.class);
        verify(listener).onStatusNotification(eq(session), captor.capture());
        assertEquals(2, captor.getValue().connectorId());
        assertEquals(ConnectorStatus.PREPARING, captor.getValue().status());
    }

    @Test
    void aStartedTransactionKeepsItsIdWhenItEnds() {
        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "abc", null));
        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Ended, "abc", null));

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener, times(2)).onTransactionEvent(eq(session), captor.capture());
        List<TransactionEvent> events = captor.getAllValues();
        assertEquals(TransactionEvent.Kind.STARTED, events.get(0).kind());
        assertEquals(TransactionEvent.Kind.ENDED, events.get(1).kind());
        assertEquals(events.get(0).transactionId(), events.get(1).transactionId(),
                "both halves of one transaction must log under the same id");
        assertEquals("abc", events.get(0).remoteId(), "the charger's own id has to survive for RequestStopTransaction");
    }

    @Test
    void twoTransactionsGetDifferentIds() {
        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "one", null));
        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "two", null));

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener, times(2)).onTransactionEvent(eq(session), captor.capture());
        assertEquals(2, captor.getAllValues().stream().map(TransactionEvent::transactionId).distinct().count());
    }

    @Test
    void anEventReplayedAfterAnOutageIsNotCountedTwice() {
        // 2.0.1 stations re-send events undelivered while offline; seqNo must dedupe them.
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Updated, "abc", 1));
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Updated, "abc", 1));

        verify(listener, times(2)).onTransactionEvent(eq(session), any());
    }

    @Test
    void anEventReplayedAfterTheTransactionEndedIsStillRecognised() {
        // The event most likely to be re-sent is the one that ended the transaction, so the watermark
        // cannot be dropped with the transaction it guards.
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Ended, "abc", 1));
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Ended, "abc", 1));

        verify(listener, times(2)).onTransactionEvent(eq(session), any());
        verify(listener, times(1)).nextTransactionId();
    }

    @Test
    void aTransactionIdReusedAfterARebootStartsCountingAgain() {
        // A station that restarted may hand out an id it has used before; only its BootNotification says so.
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Ended, "abc", 1));
        handler.handleBootNotificationRequest(session,
                new BootNotificationRequest(new ChargingStation("model", "vendor"), BootReasonEnum.PowerUp));
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));

        verify(listener, times(3)).onTransactionEvent(eq(session), any());
    }

    @Test
    void aReplayedEventStillAnswersTheTokenItCarried() {
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));

        TransactionEventResponse response = handler.handleTransactionEventRequest(session,
                seq(TransactionEventEnum.Started, "abc", 0));

        assertEquals(AuthorizationStatusEnum.Accepted, response.getIdTokenInfo().getStatus());
    }

    @Test
    void aVehicleRecognisedByItsMacIsReportedAsAVehicle() {
        // AutoCharge presents the car's MAC where a card would be; 2.0.1 says which it is.
        TransactionEventRequest request = transaction(TransactionEventEnum.Started, "abc", null);
        request.setIdToken(new IdToken("001122334455", IdTokenEnum.MacAddress));

        handler.handleTransactionEventRequest(session, request);

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), captor.capture());
        assertEquals(TokenType.VEHICLE, captor.getValue().tokenType());
        assertEquals("001122334455", captor.getValue().idToken());
    }

    @Test
    void aCardIsReportedAsACardWhicheverReaderStandardItUses() {
        TransactionEventRequest request = transaction(TransactionEventEnum.Started, "abc", null);
        request.setIdToken(new IdToken("04318BCA682095", IdTokenEnum.ISO15693));

        handler.handleTransactionEventRequest(session, request);

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), captor.capture());
        assertEquals(TokenType.CARD, captor.getValue().tokenType());
    }

    @Test
    void aTokenTheChargerDoesNotClassifyIsNotGuessedAt() {
        TransactionEventRequest request = transaction(TransactionEventEnum.Started, "abc", null);
        request.setIdToken(new IdToken("free-vend", IdTokenEnum.Local));

        handler.handleTransactionEventRequest(session, request);

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), captor.capture());
        assertEquals(TokenType.OTHER, captor.getValue().tokenType());
    }

    @Test
    void aStartFromAnUnknownTokenIsNotRoutedOnwards() {
        when(listener.isTagAuthorized(any())).thenReturn(false);

        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "abc", null));

        verify(listener, never()).onTransactionEvent(any(), any());
    }

    @Test
    void anUpdateCarriesTheReadingsThatUsedToArriveAsMeterValues() {
        SampledValue sample = new SampledValue(14.2);
        sample.setMeasurand(MeasurandEnum.CurrentImport);
        sample.setPhase(PhaseEnum.L1);
        sample.setUnitOfMeasure(new UnitOfMeasure().withUnit("A"));

        handler.handleTransactionEventRequest(session,
                transaction(TransactionEventEnum.Updated, "abc", new SampledValue[] { sample }));

        ArgumentCaptor<MeterSample> captor = ArgumentCaptor.forClass(MeterSample.class);
        verify(listener).onMeterValues(eq(session), captor.capture());
        MeterSample.Reading reading = captor.getValue().blocks().get(0).readings().get(0);
        // The enums serialise to the OCPP names the channel mapping keys off, not the Java names.
        assertEquals("Current.Import", reading.measurand());
        assertEquals("L1", reading.phase());
        assertEquals("A", reading.unit());
        assertEquals("14.2", reading.value());
    }

    @Test
    void theReadingsOfATransactionEventNameItsTransaction() {
        handler.handleTransactionEventRequest(session,
                transaction(TransactionEventEnum.Updated, "abc", new SampledValue[] { new SampledValue(1500d) }));

        ArgumentCaptor<TransactionEvent> event = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), event.capture());
        ArgumentCaptor<MeterSample> captor = ArgumentCaptor.forClass(MeterSample.class);
        verify(listener).onMeterValues(eq(session), captor.capture());
        assertEquals(event.getValue().transactionId(), captor.getValue().transactionId());
    }

    @Test
    void aUnitMultiplierIsAppliedToTheReading() {
        // 2.0.1 may report 12 kWh as value 12 with multiplier 3; 1.6 had no multiplier at all.
        SampledValue sample = new SampledValue(12d);
        sample.setMeasurand(MeasurandEnum.EnergyActiveImportRegister);
        sample.setUnitOfMeasure(new UnitOfMeasure().withUnit("Wh").withMultiplier(3));

        handler.handleTransactionEventRequest(session,
                transaction(TransactionEventEnum.Updated, "abc", new SampledValue[] { sample }));

        ArgumentCaptor<MeterSample> captor = ArgumentCaptor.forClass(MeterSample.class);
        verify(listener).onMeterValues(eq(session), captor.capture());
        assertEquals("12000", captor.getValue().blocks().get(0).readings().get(0).value());
    }

    @Test
    void theChargingStateBecomesTheConnectorStatus() {
        TransactionEventRequest request = transaction(TransactionEventEnum.Updated, "abc", null);
        request.getTransactionInfo().setChargingState(ChargingStateEnum.SuspendedEVSE);

        handler.handleTransactionEventRequest(session, request);

        ArgumentCaptor<StatusInfo> captor = ArgumentCaptor.forClass(StatusInfo.class);
        verify(listener).onStatusNotification(eq(session), captor.capture());
        assertEquals(ConnectorStatus.SUSPENDED_EVSE, captor.getValue().status());
    }

    @Test
    void anIdleChargingStateDoesNotReportACableThatIsNotThere() {
        TransactionEventRequest request = transaction(TransactionEventEnum.Started, "abc", null);
        request.getTransactionInfo().setChargingState(ChargingStateEnum.Idle);

        handler.handleTransactionEventRequest(session, request);

        verify(listener, never()).onStatusNotification(eq(session), any());
    }

    @Test
    void aFreeVendStartIsTreatedAsNoTokenPresented() {
        when(listener.isTagAuthorized(any())).thenReturn(false);
        TransactionEventRequest request = transaction(TransactionEventEnum.Started, "abc", null);
        request.setIdToken(new IdToken("", IdTokenEnum.NoAuthorization));

        TransactionEventResponse response = handler.handleTransactionEventRequest(session, request);

        assertNull(response.getIdTokenInfo());
        verify(listener, never()).isTagAuthorized(any());
        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), captor.capture());
        assertNull(captor.getValue().idToken());
    }

    @Test
    void aTransactionWithNoIdStillGetsOne() {
        TransactionEventRequest request = transaction(TransactionEventEnum.Started, null, null);

        handler.handleTransactionEventRequest(session, request);

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), captor.capture());
        assertEquals("", captor.getValue().remoteId());
    }

    @Test
    void twoChargersPickingTheSameTransactionIdDoNotShareOne() {
        // A 2.0.1 transaction id is chosen by the station, and stations commonly start counting at 1.
        UUID other = UUID.randomUUID();
        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "1", null));
        handler.handleTransactionEventRequest(other, transaction(TransactionEventEnum.Started, "1", null));

        ArgumentCaptor<TransactionEvent> first = ArgumentCaptor.forClass(TransactionEvent.class);
        ArgumentCaptor<TransactionEvent> second = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), first.capture());
        verify(listener).onTransactionEvent(eq(other), second.capture());
        assertEquals(2, java.util.stream.Stream.of(first.getValue(), second.getValue())
                .map(TransactionEvent::transactionId).distinct().count());
    }

    @Test
    void anEndThatNeverArrivedDoesNotHideLaterCars() {
        StatusNotificationRequest occupied = new StatusNotificationRequest(ZonedDateTime.now(ZoneOffset.UTC),
                ConnectorStatusEnum.Occupied, 1, 1);
        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "lost", null));

        handler.handleStatusNotificationRequest(session, occupied);

        verify(listener).onStatusNotification(eq(session), argThat(StatusInfo::bare));
    }

    @Test
    void anEndLeavesTheConnectorFinishingWhateverTheChargerSaysOfTheCar() {
        for (ChargingStateEnum state : new ChargingStateEnum[] { null, ChargingStateEnum.SuspendedEV }) {
            clearInvocations(listener);
            TransactionEventRequest ended = transaction(TransactionEventEnum.Ended, "abc" + state, null);
            ended.getTransactionInfo().setChargingState(state);

            handler.handleTransactionEventRequest(session, ended);

            verify(listener).onStatusNotification(session, new StatusInfo(1, ConnectorStatus.FINISHING, null));
        }
    }

    @Test
    void whatWasQueuedWhileOfflineDoesNotPassForTheStateNow() {
        TransactionEventRequest update = transaction(TransactionEventEnum.Updated, "abc",
                new SampledValue[] { new SampledValue(7000.0) });
        update.getTransactionInfo().setChargingState(ChargingStateEnum.Charging);
        update.setOffline(true);

        handler.handleTransactionEventRequest(session, update);

        verify(listener).onTransactionEvent(eq(session), any());
        verify(listener, never()).onStatusNotification(any(), any());
        verify(listener, never()).onMeterValues(any(), any());
    }

    @Test
    void aStateQueuedOfflineHoldsForALiveEventThatDoesNotRepeatIt() {
        TransactionEventRequest started = transaction(TransactionEventEnum.Started, "abc", null);
        started.getTransactionInfo().setChargingState(ChargingStateEnum.Charging);
        started.setOffline(true);
        handler.handleTransactionEventRequest(session, started);

        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Updated, "abc", null));

        verify(listener).onStatusNotification(session, new StatusInfo(1, ConnectorStatus.CHARGING, null));
    }

    @Test
    void aStartThatNamesNoEvseIsDeliveredOnceOneIsKnown() {
        TransactionEventRequest started = transaction(TransactionEventEnum.Started, "abc", null);
        started.setEvse(null);
        TransactionEventRequest update = transaction(TransactionEventEnum.Updated, "abc", null);
        update.setIdToken(null);

        handler.handleTransactionEventRequest(session, started);
        verify(listener, never()).onTransactionEvent(any(), any());
        handler.handleTransactionEventRequest(session, update);

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener, times(2)).onTransactionEvent(eq(session), captor.capture());
        TransactionEvent start = captor.getAllValues().get(0);
        assertEquals(TransactionEvent.Kind.STARTED, start.kind());
        assertEquals(1, start.connectorId());
        assertEquals("CARD1", start.idToken());
        assertEquals(started.getTimestamp(), start.timestamp());
        assertEquals(TransactionEvent.Kind.UPDATED, captor.getAllValues().get(1).kind());
        assertEquals(start.transactionId(), captor.getAllValues().get(1).transactionId());
    }

    @Test
    void anEventReadFromAReplacedSocketIsTakenWhenItIsSentAgain() {
        UUID replacement = UUID.randomUUID();
        handler.bindSession(session, "charger");
        handler.bindSession(replacement, "charger");
        handler.handleTransactionEventRequest(replacement, seq(TransactionEventEnum.Started, "abc", 0));
        when(listener.onTransactionEvent(eq(session), any())).thenReturn(false);

        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Ended, "abc", 1));
        handler.handleTransactionEventRequest(replacement, seq(TransactionEventEnum.Ended, "abc", 1));

        verify(listener).onTransactionEvent(eq(replacement),
                argThat(event -> event.kind() == TransactionEvent.Kind.ENDED));
        verify(listener, never()).onStatusNotification(eq(session), any());
    }

    @Test
    void anEventWhoseSocketClosedWhileItWasReadIsTakenWhenItIsSentAgain() {
        UUID replacement = UUID.randomUUID();
        handler.bindSession(session, "charger");
        handler.bindSession(replacement, "charger");
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));
        when(listener.onTransactionEvent(eq(session), any())).thenAnswer(invocation -> {
            handler.forget(session);
            return false;
        });

        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Ended, "abc", 1));
        handler.handleTransactionEventRequest(replacement, seq(TransactionEventEnum.Ended, "abc", 1));

        verify(listener).onTransactionEvent(eq(replacement),
                argThat(event -> event.kind() == TransactionEvent.Kind.ENDED));
    }

    @Test
    void anEventFromAReplacedSocketDoesNotGiveAKnownTransactionANewId() {
        UUID replacement = UUID.randomUUID();
        handler.bindSession(session, "charger");
        handler.bindSession(replacement, "charger");
        when(listener.knownTransactionId(replacement, "abc")).thenReturn(7);
        when(listener.nextTransactionId()).thenReturn(12);
        when(listener.onTransactionEvent(eq(session), any())).thenReturn(false);

        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Updated, "abc", 4));
        handler.handleTransactionEventRequest(replacement, seq(TransactionEventEnum.Updated, "abc", 4));

        verify(listener).onTransactionEvent(eq(replacement), argThat(event -> event.transactionId() == 7));
    }

    @Test
    void aHeldStartOutlivesTheSocketThatShouldHavePlacedIt() {
        UUID replacement = UUID.randomUUID();
        handler.bindSession(session, "charger");
        handler.bindSession(replacement, "charger");
        TransactionEventRequest started = seq(TransactionEventEnum.Started, "abc", 0);
        started.setEvse(null);
        handler.handleTransactionEventRequest(session, started);
        when(listener.onTransactionEvent(eq(session), any())).thenReturn(false);

        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Updated, "abc", 1));
        handler.handleTransactionEventRequest(replacement, seq(TransactionEventEnum.Updated, "abc", 1));

        verify(listener).onTransactionEvent(eq(replacement),
                argThat(event -> event.kind() == TransactionEvent.Kind.STARTED));
    }

    @Test
    void aTokenPresentedBeforeTheEvseIsKnownGoesWithTheHeldStart() {
        TransactionEventRequest started = seq(TransactionEventEnum.Started, "abc", 0);
        started.setEvse(null);
        started.setIdToken(null);
        TransactionEventRequest authorized = seq(TransactionEventEnum.Updated, "abc", 1);
        authorized.setEvse(null);
        TransactionEventRequest placed = seq(TransactionEventEnum.Updated, "abc", 2);
        placed.setIdToken(null);

        handler.handleTransactionEventRequest(session, started);
        handler.handleTransactionEventRequest(session, authorized);
        handler.handleTransactionEventRequest(session, placed);

        verify(listener).onTransactionEvent(eq(session),
                argThat(event -> event.kind() == TransactionEvent.Kind.STARTED && "CARD1".equals(event.idToken())));
    }

    @Test
    void aReplayedEventShowsTheChargerIsAlive() {
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));
        verify(listener, never()).onHeartbeat(session);

        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));

        verify(listener).onHeartbeat(session);
    }

    @Test
    void aStartRefusedForWantOfAnIdIsAcceptedWhenItIsSentAgain() {
        when(listener.nextTransactionId()).thenReturn(0, 5);

        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));

        verify(listener).onTransactionEvent(eq(session), argThat(event -> event.transactionId() == 5));
    }

    @Test
    void aTriggeredBootNotificationIsNoReboot() {
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));

        handler.handleBootNotificationRequest(session,
                new BootNotificationRequest(new ChargingStation("model", "vendor"), BootReasonEnum.Triggered));
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));

        verify(listener).onTransactionEvent(any(), any());
        verify(listener).onBootNotification(eq(session), argThat(boot -> !boot.reboot()));
    }

    @Test
    void anyRequestShowsTheChargerIsAlive() {
        handler.handleNotifyEventRequest(session, mock(NotifyEventRequest.class));
        handler.handleAuthorizeRequest(session, new AuthorizeRequest(new IdToken("CARD1", IdTokenEnum.ISO14443)));

        verify(listener, times(2)).onHeartbeat(session);
    }

    @Test
    void aRefusedStartDoesNotSpendATransactionId() {
        when(listener.isTagAuthorized(any())).thenReturn(false);

        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "abc", null));

        verify(listener, never()).nextTransactionId();
    }

    @Test
    void aRetransmittedRefusedStartIsRefusedAgain() {
        when(listener.isTagAuthorized(any())).thenReturn(false);

        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));
        TransactionEventResponse again = handler.handleTransactionEventRequest(session,
                seq(TransactionEventEnum.Started, "abc", 0));

        org.junit.jupiter.api.Assertions.assertEquals(
                eu.chargetime.ocpp.v201.model.types.AuthorizationStatusEnum.Invalid,
                again.getIdTokenInfo().getStatus());
    }

    @Test
    void anEventReplayedOnANewSocketIsStillRecognised() {
        // A charger that reconnects gets a new session; the events it re-sends belong to the same charger.
        UUID reconnected = UUID.randomUUID();
        handler.bindSession(session, "charger");
        handler.handleTransactionEventRequest(session, seq(TransactionEventEnum.Started, "abc", 0));
        handler.forget(session);
        handler.bindSession(reconnected, "charger");
        handler.handleTransactionEventRequest(reconnected, seq(TransactionEventEnum.Started, "abc", 0));

        verify(listener, times(1)).onTransactionEvent(any(), any());
    }

    @Test
    void theStationsOwnChargingLimitIsAcknowledged() {
        assertNotNull(handler.handleNotifyChargingLimitRequest(session,
                new NotifyChargingLimitRequest(new ChargingLimit(ChargingLimitSourceEnum.EMS))));
        assertNotNull(handler.handleClearedChargingLimitRequest(session,
                new ClearedChargingLimitRequest(ChargingLimitSourceEnum.EMS)));
    }

    @Test
    void theCarsChargingNeedsAreRefusedRatherThanLeftWaitingForASchedule() {
        // Accepted promises an ISO 15118 schedule the binding never sends, which strands the car.
        NotifyEVChargingNeedsResponse response = handler.handleNotifyEVChargingNeedsRequest(session,
                new NotifyEVChargingNeedsRequest(new ChargingNeeds(EnergyTransferModeEnum.AC_three_phase), 1));

        assertEquals(NotifyEVChargingNeedsStatusEnum.Rejected, response.getStatus());
    }

    private TransactionEventRequest seq(TransactionEventEnum kind, String transactionId, int seqNo) {
        TransactionEventRequest request = transaction(kind, transactionId, null);
        request.setSeqNo(seqNo);
        return request;
    }

    @Test
    void aPlugFirstStartWithoutATokenIsDeliveredWithoutBeingAskedAbout() {
        when(listener.isTagAuthorized(any())).thenReturn(false);
        TransactionEventRequest request = transaction(TransactionEventEnum.Started, "abc", null);
        request.setIdToken(null);

        TransactionEventResponse response = handler.handleTransactionEventRequest(session, request);

        assertNull(response.getIdTokenInfo());
        verify(listener, never()).isTagAuthorized(any());
        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), captor.capture());
        assertEquals(TransactionEvent.Kind.STARTED, captor.getValue().kind());
        assertNull(captor.getValue().idToken());
    }

    @Test
    void aRefusedTokenOnALaterEventIsAnsweredButTheEventStillCounts() {
        when(listener.isTagAuthorized("CARD1")).thenReturn(false);
        TransactionEventRequest started = transaction(TransactionEventEnum.Started, "abc", null);
        started.setIdToken(null);
        handler.handleTransactionEventRequest(session, started);

        TransactionEventResponse response = handler.handleTransactionEventRequest(session,
                transaction(TransactionEventEnum.Ended, "abc", null));

        assertEquals(AuthorizationStatusEnum.Invalid, response.getIdTokenInfo().getStatus());
        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener, times(2)).onTransactionEvent(eq(session), captor.capture());
        assertEquals(TransactionEvent.Kind.ENDED, captor.getAllValues().get(1).kind());
    }

    @Test
    void aRefusedTokenKeepsASessionFromStarting() {
        when(listener.isTagAuthorized("CARD1")).thenReturn(false);

        TransactionEventResponse response = handler.handleTransactionEventRequest(session,
                transaction(TransactionEventEnum.Started, "abc", null));

        assertEquals(AuthorizationStatusEnum.Invalid, response.getIdTokenInfo().getStatus());
        verify(listener, never()).onTransactionEvent(any(), any());
    }

    @Test
    void theEnergyRegisterIsTakenInWattHoursWhateverUnitItCameIn() {
        SampledValue perPhase = new SampledValue(999d);
        perPhase.setMeasurand(MeasurandEnum.EnergyActiveImportRegister);
        perPhase.setPhase(PhaseEnum.L1);
        SampledValue total = new SampledValue(1.5);
        total.setMeasurand(MeasurandEnum.EnergyActiveImportRegister);
        total.setUnitOfMeasure(new UnitOfMeasure().withUnit("kWh"));

        handler.handleTransactionEventRequest(session,
                transaction(TransactionEventEnum.Started, "abc", new SampledValue[] { perPhase, total }));

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), captor.capture());
        assertEquals(1500, captor.getValue().meterWh());
    }

    @Test
    void anUpdateWithoutAnEvseIsPlacedOnTheConnectorTheTransactionStartedOn() {
        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "abc", null));
        TransactionEventRequest update = transaction(TransactionEventEnum.Updated, "abc", null);
        update.setEvse(null);
        update.getTransactionInfo().setChargingState(ChargingStateEnum.Charging);

        handler.handleTransactionEventRequest(session, update);

        verify(listener).onStatusNotification(eq(session),
                argThat(status -> status.connectorId() == 1 && status.status() == ConnectorStatus.CHARGING));
    }

    @Test
    void aTransactionThatBeganBeforeARestartKeepsItsIdAndConnector() {
        when(listener.knownTransactionId(session, "abc")).thenReturn(42);
        when(listener.knownConnector(session, 42)).thenReturn(2);
        TransactionEventRequest update = transaction(TransactionEventEnum.Updated, "abc", null);
        update.setEvse(null);
        update.getTransactionInfo().setChargingState(ChargingStateEnum.SuspendedEV);

        handler.handleTransactionEventRequest(session, update);

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener).onTransactionEvent(eq(session), captor.capture());
        assertEquals(42, captor.getValue().transactionId());
        assertEquals(Integer.valueOf(2), captor.getValue().connectorId());
        verify(listener, never()).nextTransactionId();
    }

    @Test
    void anEndTakesTheRegisterFromItsLatestBlockNotTheTransactionsFirst() {
        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "abc", null));
        SampledValue begin = new SampledValue(21483d);
        begin.setMeasurand(MeasurandEnum.EnergyActiveImportRegister);
        SampledValue end = new SampledValue(33970d);
        end.setMeasurand(MeasurandEnum.EnergyActiveImportRegister);
        TransactionEventRequest ended = transaction(TransactionEventEnum.Ended, "abc", null);
        ended.setMeterValue(new MeterValue[] {
                new MeterValue(new SampledValue[] { begin }, ZonedDateTime.now(ZoneOffset.UTC).minusHours(9)),
                new MeterValue(new SampledValue[] { end }, ZonedDateTime.now(ZoneOffset.UTC)) });

        handler.handleTransactionEventRequest(session, ended);

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener, times(2)).onTransactionEvent(eq(session), captor.capture());
        assertEquals(33970, captor.getAllValues().get(1).meterWh());
    }

    @Test
    void theLatestBlockWinsEvenWhenTheChargerListsItFirst() {
        handler.handleTransactionEventRequest(session, transaction(TransactionEventEnum.Started, "abc", null));
        SampledValue end = new SampledValue(33970d);
        end.setMeasurand(MeasurandEnum.EnergyActiveImportRegister);
        SampledValue begin = new SampledValue(21483d);
        begin.setMeasurand(MeasurandEnum.EnergyActiveImportRegister);
        TransactionEventRequest ended = transaction(TransactionEventEnum.Ended, "abc", null);
        ended.setMeterValue(new MeterValue[] {
                new MeterValue(new SampledValue[] { end }, ZonedDateTime.now(ZoneOffset.UTC)),
                new MeterValue(new SampledValue[] { begin }, ZonedDateTime.now(ZoneOffset.UTC).minusHours(9)) });

        handler.handleTransactionEventRequest(session, ended);

        ArgumentCaptor<TransactionEvent> captor = ArgumentCaptor.forClass(TransactionEvent.class);
        verify(listener, times(2)).onTransactionEvent(eq(session), captor.capture());
        assertEquals(33970, captor.getAllValues().get(1).meterWh());
    }

    private TransactionEventRequest transaction(TransactionEventEnum kind, @Nullable String transactionId,
            SampledValue @Nullable [] samples) {
        Transaction info = new Transaction(transactionId == null ? "" : transactionId);
        // A charger numbers a transaction's events in order; reusing one would look like a replay.
        TransactionEventRequest request = new TransactionEventRequest(kind, ZonedDateTime.now(ZoneOffset.UTC),
                TriggerReasonEnum.Authorized, sequence.getAndIncrement(), info);
        IdToken idToken = new IdToken("CARD1", IdTokenEnum.ISO14443);
        request.setIdToken(idToken);
        EVSE evse = new EVSE(1);
        request.setEvse(evse);
        if (samples != null) {
            MeterValue meterValue = new MeterValue(samples, ZonedDateTime.now(ZoneOffset.UTC));
            request.setMeterValue(new MeterValue[] { meterValue });
        }
        return request;
    }
}
