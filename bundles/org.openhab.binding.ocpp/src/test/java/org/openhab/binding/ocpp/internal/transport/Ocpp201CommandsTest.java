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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;

import eu.chargetime.ocpp.v201.model.messages.ChangeAvailabilityRequest;
import eu.chargetime.ocpp.v201.model.messages.ClearChargingProfileResponse;
import eu.chargetime.ocpp.v201.model.messages.ClearDisplayMessageRequest;
import eu.chargetime.ocpp.v201.model.messages.DataTransferRequest;
import eu.chargetime.ocpp.v201.model.messages.GetLocalListVersionResponse;
import eu.chargetime.ocpp.v201.model.messages.RequestStartTransactionRequest;
import eu.chargetime.ocpp.v201.model.messages.RequestStopTransactionRequest;
import eu.chargetime.ocpp.v201.model.messages.RequestStopTransactionResponse;
import eu.chargetime.ocpp.v201.model.messages.ResetRequest;
import eu.chargetime.ocpp.v201.model.messages.ResetResponse;
import eu.chargetime.ocpp.v201.model.messages.SendLocalListRequest;
import eu.chargetime.ocpp.v201.model.messages.SetChargingProfileRequest;
import eu.chargetime.ocpp.v201.model.messages.SetChargingProfileResponse;
import eu.chargetime.ocpp.v201.model.messages.SetDisplayMessageRequest;
import eu.chargetime.ocpp.v201.model.messages.SetVariablesRequest;
import eu.chargetime.ocpp.v201.model.messages.SetVariablesResponse;
import eu.chargetime.ocpp.v201.model.messages.TriggerMessageRequest;
import eu.chargetime.ocpp.v201.model.messages.UnlockConnectorResponse;
import eu.chargetime.ocpp.v201.model.types.AuthorizationStatusEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingProfilePurposeEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingProfileStatusEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingRateUnitEnum;
import eu.chargetime.ocpp.v201.model.types.ClearChargingProfileStatusEnum;
import eu.chargetime.ocpp.v201.model.types.Component;
import eu.chargetime.ocpp.v201.model.types.IdTokenEnum;
import eu.chargetime.ocpp.v201.model.types.MessageFormatEnum;
import eu.chargetime.ocpp.v201.model.types.OperationalStatusEnum;
import eu.chargetime.ocpp.v201.model.types.RequestStartStopStatusEnum;
import eu.chargetime.ocpp.v201.model.types.ResetEnum;
import eu.chargetime.ocpp.v201.model.types.ResetStatusEnum;
import eu.chargetime.ocpp.v201.model.types.SetVariableResult;
import eu.chargetime.ocpp.v201.model.types.SetVariableStatusEnum;
import eu.chargetime.ocpp.v201.model.types.UnlockStatusEnum;
import eu.chargetime.ocpp.v201.model.types.UpdateEnum;
import eu.chargetime.ocpp.v201.model.types.Variable;

/**
 * The OCPP 2.0.1 shape of the outbound commands.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@SuppressWarnings({ "null" })
class Ocpp201CommandsTest {

    private final Ocpp201Commands commands = new Ocpp201Commands();

    @Test
    void aStopQuotesTheChargersOwnTransactionId() {
        // 2.0.1 identifies a transaction by the string the charger chose, not the binding's number.
        RequestStopTransactionRequest request = assertInstanceOf(RequestStopTransactionRequest.class,
                commands.remoteStop(77, "charger-side-id"));

        assertEquals("charger-side-id", request.getTransactionId());
    }

    @Test
    void aStopFallsBackToTheNumericIdWhenTheChargerNeverGaveOne() {
        RequestStopTransactionRequest request = assertInstanceOf(RequestStopTransactionRequest.class,
                commands.remoteStop(77, null));

        assertEquals("77", request.getTransactionId());
    }

    @Test
    void aChargeLimitTargetsTheEvseAndKeepsTheUnitItWasGiven() {
        SetChargingProfileRequest amps = assertInstanceOf(SetChargingProfileRequest.class,
                commands.setChargingProfile(2, 16, false, 3, false, null, null));

        assertEquals(2, amps.getEvseId());
        assertEquals(ChargingRateUnitEnum.A, amps.getChargingProfile().getChargingSchedule()[0].getChargingRateUnit());
        assertEquals(16, amps.getChargingProfile().getChargingSchedule()[0].getChargingSchedulePeriod()[0].getLimit());
        assertEquals(3,
                amps.getChargingProfile().getChargingSchedule()[0].getChargingSchedulePeriod()[0].getNumberPhases());

        SetChargingProfileRequest watts = assertInstanceOf(SetChargingProfileRequest.class,
                commands.setChargingProfile(2, 11000, true, 0, false, null, null));

        assertEquals(ChargingRateUnitEnum.W, watts.getChargingProfile().getChargingSchedule()[0].getChargingRateUnit());
    }

    @Test
    void aLimitInsideATransactionIsATxProfileCarryingTheChargersId() {
        SetChargingProfileRequest request = assertInstanceOf(SetChargingProfileRequest.class,
                commands.setChargingProfile(1, 16, false, 0, false, 55, "charger-side-id"));

        assertEquals(ChargingProfilePurposeEnum.TxProfile, request.getChargingProfile().getChargingProfilePurpose());
        assertEquals("charger-side-id", request.getChargingProfile().getTransactionId());
    }

    @Test
    void forcingATxDefaultProfileOverridesTheTransaction() {
        SetChargingProfileRequest request = assertInstanceOf(SetChargingProfileRequest.class,
                commands.setChargingProfile(1, 16, false, 0, true, 55, "charger-side-id"));

        assertEquals(ChargingProfilePurposeEnum.TxDefaultProfile,
                request.getChargingProfile().getChargingProfilePurpose());
    }

    @Test
    void aResetRebootsNowOnEitherProtocolVersion() {
        // 2.0.1 split reset into Immediate and OnIdle; only Immediate matches the 1.6 soft reset, which
        // is the one behaviour the reset channel documents.
        assertEquals(ResetEnum.Immediate, assertInstanceOf(ResetRequest.class, commands.reset()).getType());
    }

    @Test
    void availabilityTargetsTheEvse() {
        ChangeAvailabilityRequest request = assertInstanceOf(ChangeAvailabilityRequest.class,
                commands.changeAvailability(2, false));

        assertEquals(OperationalStatusEnum.Inoperative, request.getOperationalStatus());
        assertEquals(2, request.getEvse().getId());
    }

    @Test
    void aKnownSettingIsWrittenToItsDeviceModelVariable() {
        SetVariablesRequest request = assertInstanceOf(SetVariablesRequest.class,
                commands.setConfiguration("MeterValueSampleInterval", "15"));

        assertEquals("SampledDataCtrlr", request.getSetVariableData()[0].getComponent().getName());
        assertEquals("TxUpdatedInterval", request.getSetVariableData()[0].getVariable().getName());
        assertEquals("15", request.getSetVariableData()[0].getAttributeValue());
    }

    @Test
    void anExtraSettingCanNameItsOwnComponentAndVariable() {
        SetVariablesRequest request = assertInstanceOf(SetVariablesRequest.class,
                commands.setConfiguration("SecurityCtrlr.OrganizationName", "interni"));

        assertEquals("SecurityCtrlr", request.getSetVariableData()[0].getComponent().getName());
        assertEquals("OrganizationName", request.getSetVariableData()[0].getVariable().getName());
    }

    @Test
    void aSettingWithNoDeviceModelEquivalentIsSkippedRatherThanSentWrong() {
        // A bare 1.6 key the mapping does not know cannot be addressed in the component tree.
        assertNull(commands.setConfiguration("SomeVendorKey", "1"));
    }

    @Test
    void aVariableWriteCountsOnlyIfEveryResultAccepted() {
        assertTrue(commands.isAccepted(
                new SetVariablesResponse(new SetVariableResult[] { result(SetVariableStatusEnum.Accepted) })));
        assertTrue(commands.isAccepted(
                new SetVariablesResponse(new SetVariableResult[] { result(SetVariableStatusEnum.RebootRequired) })));
        assertFalse(commands.isAccepted(new SetVariablesResponse(new SetVariableResult[] {
                result(SetVariableStatusEnum.Accepted), result(SetVariableStatusEnum.UnknownVariable) })));
    }

    @Test
    void aSettingTheChargerDoesNotHaveIsNotApplicableRatherThanRefused() {
        assertTrue(commands.isNotApplicable(
                new SetVariablesResponse(new SetVariableResult[] { result(SetVariableStatusEnum.UnknownComponent) })));
        assertFalse(commands.isNotApplicable(
                new SetVariablesResponse(new SetVariableResult[] { result(SetVariableStatusEnum.Rejected) })));
        assertFalse(commands.isNotApplicable(
                new SetVariablesResponse(new SetVariableResult[] { result(SetVariableStatusEnum.Accepted) })));
    }

    private static SetVariableResult result(SetVariableStatusEnum status) {
        return new SetVariableResult(status, new Component("SampledDataCtrlr"), new Variable("TxUpdatedInterval"));
    }

    @Test
    void aCustomMessageIsSentAsADataTransfer() {
        DataTransferRequest request = assertInstanceOf(DataTransferRequest.class,
                commands.customMessage("Alfen", "SetSetting", "{\"key\":1}"));

        assertEquals("Alfen", request.getVendorId());
        assertEquals("SetSetting", request.getMessageId());
        assertEquals("{\"key\":1}", request.getData());
    }

    @Test
    void aCustomMessageNeedsOnlyAVendor() {
        DataTransferRequest request = assertInstanceOf(DataTransferRequest.class,
                commands.customMessage("Alfen", null, null));

        assertEquals("Alfen", request.getVendorId());
        assertNull(request.getMessageId());
        assertNull(request.getData());
    }

    @Test
    void theLocalListIsSentWithEveryTokenAccepted() {
        SendLocalListRequest request = assertInstanceOf(SendLocalListRequest.class,
                commands.sendLocalList(7, tokens("CARD1", "CARD2")));

        assertEquals(7, request.getVersionNumber());
        assertEquals(UpdateEnum.Full, request.getUpdateType());
        assertEquals(2, request.getLocalAuthorizationList().length);
        assertEquals("CARD1", request.getLocalAuthorizationList()[0].getIdToken().getIdToken());
        assertEquals(AuthorizationStatusEnum.Accepted,
                request.getLocalAuthorizationList()[0].getIdTokenInfo().getStatus());
    }

    @Test
    void theReportedLocalListVersionIsReadBack() {
        assertEquals(9, commands.localListVersionOf(new GetLocalListVersionResponse(9)));
        assertNull(commands.localListVersionOf(new ResetResponse(ResetStatusEnum.Accepted)));
    }

    @Test
    void textIsPutOnTheChargersScreen() {
        SetDisplayMessageRequest request = assertInstanceOf(SetDisplayMessageRequest.class,
                commands.displayMessage("Reserved for site staff"));

        assertEquals("Reserved for site staff", request.getMessage().getMessage().getContent());
        assertEquals(MessageFormatEnum.UTF8, request.getMessage().getMessage().getFormat());
    }

    @Test
    void anEmptyStringClearsTheScreenInsteadOfShowingNothing() {
        ClearDisplayMessageRequest request = assertInstanceOf(ClearDisplayMessageRequest.class,
                commands.displayMessage(""));

        assertEquals(
                assertInstanceOf(SetDisplayMessageRequest.class, commands.displayMessage("x")).getMessage().getId(),
                request.getId(), "the clear must name the id the binding sets its message under");
    }

    @Test
    void aClearThatFindsNoProfileStillCounts() {
        ClearChargingProfileResponse unknown = new ClearChargingProfileResponse(ClearChargingProfileStatusEnum.Unknown);

        assertTrue(commands.isAccepted(unknown));
    }

    @Test
    void aRejectedProfileIsNotAccepted() {
        assertFalse(commands.isAccepted(new SetChargingProfileResponse(ChargingProfileStatusEnum.Rejected)));
        assertTrue(commands.isAccepted(new SetChargingProfileResponse(ChargingProfileStatusEnum.Accepted)));
    }

    @Test
    void aRefusedProfileNeverReadsAsTheFeatureMissing() {
        // ChargingProfileStatusEnum has no NotSupported: a 2.0.1 station without SmartCharging raises a CALL
        // ERROR instead, which the binding sees as a failure rather than a confirmation.
        assertFalse(commands.isFeatureUnsupported(new SetChargingProfileResponse(ChargingProfileStatusEnum.Rejected)));
        assertFalse(commands.isFeatureUnsupported(new SetChargingProfileResponse(ChargingProfileStatusEnum.Accepted)));
        assertFalse(commands.isFeatureUnsupported(null));
    }

    @Test
    void aVehicleTokenIsPresentedAsAMacAddress() {
        RequestStartTransactionRequest start = (RequestStartTransactionRequest) commands.remoteStart(1,
                "AA:BB:CC:DD:EE:FF", TokenType.VEHICLE);
        assertEquals(IdTokenEnum.MacAddress, start.getIdToken().getType());
        // A tag the binding cannot place is one it supplied itself, not a card standard it can claim.
        assertEquals(IdTokenEnum.Central,
                ((RequestStartTransactionRequest) commands.remoteStart(1, "CARD", TokenType.UNKNOWN)).getIdToken()
                        .getType());

        Map<String, TokenType> mixed = new LinkedHashMap<>();
        mixed.put("CARD1", TokenType.CARD);
        mixed.put("AA:BB:CC:DD:EE:FF", TokenType.VEHICLE);
        SendLocalListRequest list = (SendLocalListRequest) commands.sendLocalList(3, mixed);
        assertEquals(IdTokenEnum.ISO14443, list.getLocalAuthorizationList()[0].getIdToken().getType());
        assertEquals(IdTokenEnum.MacAddress, list.getLocalAuthorizationList()[1].getIdToken().getType());
    }

    @Test
    void aRefusedVariableIsNamedInTheDescription() {
        SetVariableResult refused = new SetVariableResult(SetVariableStatusEnum.Rejected,
                new Component("OCPPCommCtrlr"), new Variable("NetworkConfigurationPriority"));
        SetVariablesResponse response = new SetVariablesResponse(new SetVariableResult[] { refused });

        assertEquals("OCPPCommCtrlr.NetworkConfigurationPriority=Rejected", commands.describe(response));
    }

    @Test
    void anEmptiedLocalListIsSentWithoutTheField() {
        SendLocalListRequest request = (SendLocalListRequest) commands.sendLocalList(3, Map.of());

        assertNull(request.getLocalAuthorizationList());
        assertTrue(request.validate());
    }

    @Test
    void aStatusTriggerNamesTheConnectorAndTheOthersOnlyTheEvse() {
        TriggerMessageRequest status = (TriggerMessageRequest) commands.triggerStatusNotification(2);
        TriggerMessageRequest event = (TriggerMessageRequest) commands.triggerTransactionEvent(2);

        assertEquals(2, status.getEvse().getId());
        assertEquals(1, status.getEvse().getConnectorId());
        assertEquals(2, event.getEvse().getId());
        assertNull(event.getEvse().getConnectorId());
    }

    @Test
    void aLimitIsSentWithOneDecimal() {
        SetChargingProfileRequest request = (SetChargingProfileRequest) commands.setChargingProfile(1, 6.333, false, 0,
                true, null, null);

        assertEquals(6.3,
                request.getChargingProfile().getChargingSchedule()[0].getChargingSchedulePeriod()[0].getLimit());
    }

    @Test
    void aRefusedStopOrUnlockIsNotAccepted() {
        assertFalse(commands.isAccepted(new RequestStopTransactionResponse(RequestStartStopStatusEnum.Rejected)));
        assertFalse(commands.isAccepted(new UnlockConnectorResponse(UnlockStatusEnum.UnlockFailed)));
        assertTrue(commands.isAccepted(new UnlockConnectorResponse(UnlockStatusEnum.Unlocked)));
    }

    private static Map<String, TokenType> tokens(String... ids) {
        Map<String, TokenType> map = new LinkedHashMap<>();
        for (String id : ids) {
            map.put(id, TokenType.CARD);
        }
        return map;
    }
}
