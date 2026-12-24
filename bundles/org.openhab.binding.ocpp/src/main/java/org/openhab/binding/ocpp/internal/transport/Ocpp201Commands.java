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

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;

import eu.chargetime.ocpp.model.Confirmation;
import eu.chargetime.ocpp.model.Request;
import eu.chargetime.ocpp.v201.model.messages.ChangeAvailabilityRequest;
import eu.chargetime.ocpp.v201.model.messages.ChangeAvailabilityResponse;
import eu.chargetime.ocpp.v201.model.messages.ClearChargingProfileRequest;
import eu.chargetime.ocpp.v201.model.messages.ClearChargingProfileResponse;
import eu.chargetime.ocpp.v201.model.messages.ClearDisplayMessageRequest;
import eu.chargetime.ocpp.v201.model.messages.DataTransferRequest;
import eu.chargetime.ocpp.v201.model.messages.GetBaseReportRequest;
import eu.chargetime.ocpp.v201.model.messages.GetBaseReportResponse;
import eu.chargetime.ocpp.v201.model.messages.GetLocalListVersionRequest;
import eu.chargetime.ocpp.v201.model.messages.GetLocalListVersionResponse;
import eu.chargetime.ocpp.v201.model.messages.RequestStartTransactionRequest;
import eu.chargetime.ocpp.v201.model.messages.RequestStartTransactionResponse;
import eu.chargetime.ocpp.v201.model.messages.RequestStopTransactionRequest;
import eu.chargetime.ocpp.v201.model.messages.RequestStopTransactionResponse;
import eu.chargetime.ocpp.v201.model.messages.ResetRequest;
import eu.chargetime.ocpp.v201.model.messages.ResetResponse;
import eu.chargetime.ocpp.v201.model.messages.SendLocalListRequest;
import eu.chargetime.ocpp.v201.model.messages.SendLocalListResponse;
import eu.chargetime.ocpp.v201.model.messages.SetChargingProfileRequest;
import eu.chargetime.ocpp.v201.model.messages.SetChargingProfileResponse;
import eu.chargetime.ocpp.v201.model.messages.SetDisplayMessageRequest;
import eu.chargetime.ocpp.v201.model.messages.SetDisplayMessageResponse;
import eu.chargetime.ocpp.v201.model.messages.SetVariablesRequest;
import eu.chargetime.ocpp.v201.model.messages.SetVariablesResponse;
import eu.chargetime.ocpp.v201.model.messages.TriggerMessageRequest;
import eu.chargetime.ocpp.v201.model.messages.TriggerMessageResponse;
import eu.chargetime.ocpp.v201.model.messages.UnlockConnectorRequest;
import eu.chargetime.ocpp.v201.model.messages.UnlockConnectorResponse;
import eu.chargetime.ocpp.v201.model.types.AuthorizationData;
import eu.chargetime.ocpp.v201.model.types.AuthorizationStatusEnum;
import eu.chargetime.ocpp.v201.model.types.ChangeAvailabilityStatusEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingProfile;
import eu.chargetime.ocpp.v201.model.types.ChargingProfileKindEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingProfilePurposeEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingProfileStatusEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingRateUnitEnum;
import eu.chargetime.ocpp.v201.model.types.ChargingSchedule;
import eu.chargetime.ocpp.v201.model.types.ChargingSchedulePeriod;
import eu.chargetime.ocpp.v201.model.types.ClearChargingProfile;
import eu.chargetime.ocpp.v201.model.types.ClearChargingProfileStatusEnum;
import eu.chargetime.ocpp.v201.model.types.Component;
import eu.chargetime.ocpp.v201.model.types.DisplayMessageStatusEnum;
import eu.chargetime.ocpp.v201.model.types.EVSE;
import eu.chargetime.ocpp.v201.model.types.GenericDeviceModelStatusEnum;
import eu.chargetime.ocpp.v201.model.types.IdToken;
import eu.chargetime.ocpp.v201.model.types.IdTokenEnum;
import eu.chargetime.ocpp.v201.model.types.IdTokenInfo;
import eu.chargetime.ocpp.v201.model.types.MessageContent;
import eu.chargetime.ocpp.v201.model.types.MessageFormatEnum;
import eu.chargetime.ocpp.v201.model.types.MessageInfo;
import eu.chargetime.ocpp.v201.model.types.MessagePriorityEnum;
import eu.chargetime.ocpp.v201.model.types.MessageTriggerEnum;
import eu.chargetime.ocpp.v201.model.types.OperationalStatusEnum;
import eu.chargetime.ocpp.v201.model.types.ReportBaseEnum;
import eu.chargetime.ocpp.v201.model.types.RequestStartStopStatusEnum;
import eu.chargetime.ocpp.v201.model.types.ResetEnum;
import eu.chargetime.ocpp.v201.model.types.ResetStatusEnum;
import eu.chargetime.ocpp.v201.model.types.SendLocalListStatusEnum;
import eu.chargetime.ocpp.v201.model.types.SetVariableData;
import eu.chargetime.ocpp.v201.model.types.SetVariableResult;
import eu.chargetime.ocpp.v201.model.types.SetVariableStatusEnum;
import eu.chargetime.ocpp.v201.model.types.TriggerMessageStatusEnum;
import eu.chargetime.ocpp.v201.model.types.UnlockStatusEnum;
import eu.chargetime.ocpp.v201.model.types.UpdateEnum;
import eu.chargetime.ocpp.v201.model.types.Variable;

/**
 * Outbound requests in the OCPP 2.0.1 dialect.
 *
 * <p>
 * The binding models one connector per EVSE, so a connector id addresses an EVSE here.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class Ocpp201Commands implements OcppCommands {

    private static final int STACK_LEVEL = 0;
    private static final int PROFILE_ID_STRIDE = 10;
    // One id the binding owns, so setting a new message replaces its last one rather than stacking.
    private static final int DISPLAY_MESSAGE_ID = 1;
    private final AtomicInteger remoteStartIds = new AtomicInteger();
    private final AtomicInteger reportIds = new AtomicInteger();

    @Override
    public Request remoteStart(int connectorId, String idToken, TokenType type) {
        // A tag the binding cannot place is one it supplied itself, which is what Central means; claiming
        // ISO14443 would tell the station to expect a card it will never be shown.
        IdToken token = type == TokenType.UNKNOWN ? new IdToken(idToken, IdTokenEnum.Central)
                : idTokenOf(idToken, type);
        RequestStartTransactionRequest request = new RequestStartTransactionRequest(token,
                remoteStartIds.incrementAndGet());
        request.setEvseId(connectorId);
        return request;
    }

    @Override
    public Request remoteStop(int transactionId, @Nullable String remoteId) {
        // 2.0.1 stops by the charger's own transaction id, not by the one the binding logs under.
        return new RequestStopTransactionRequest(remoteId == null ? String.valueOf(transactionId) : remoteId);
    }

    @Override
    public Request unlock(int connectorId) {
        return new UnlockConnectorRequest(connectorId, 1);
    }

    @Override
    public Request changeAvailability(int connectorId, boolean operative) {
        ChangeAvailabilityRequest request = new ChangeAvailabilityRequest(
                operative ? OperationalStatusEnum.Operative : OperationalStatusEnum.Inoperative);
        request.setEvse(new EVSE(connectorId));
        return request;
    }

    @Override
    public Request reset() {
        // Immediate is the 2.0.1 counterpart of the 1.6 soft reset the reset channel documents; OnIdle
        // would answer Scheduled and reboot only once the transaction ends.
        return new ResetRequest(ResetEnum.Immediate);
    }

    @Override
    public Request triggerStatusNotification(int connectorId) {
        // A station refuses this one without the connector within the EVSE.
        return trigger(MessageTriggerEnum.StatusNotification, new EVSE(connectorId).withConnectorId(1));
    }

    @Override
    public Request triggerMeterValues(int connectorId) {
        return trigger(MessageTriggerEnum.MeterValues, new EVSE(connectorId));
    }

    @Override
    public @Nullable Request triggerTransactionEvent(int connectorId) {
        return trigger(MessageTriggerEnum.TransactionEvent, new EVSE(connectorId));
    }

    @Override
    public boolean rebootEndsTransactions() {
        return true;
    }

    private static Request trigger(MessageTriggerEnum message, EVSE evse) {
        TriggerMessageRequest request = new TriggerMessageRequest(message);
        request.setEvse(evse);
        return request;
    }

    @Override
    public Request setChargingProfile(int connectorId, double value, boolean inWatts, int numberPhases,
            boolean txDefault, @Nullable Integer transactionId, @Nullable String remoteId) {
        // 2.0.1 rejects a TxProfile that does not carry the station's own transactionId.
        boolean useTxProfile = transactionId != null && !txDefault;
        ChargingSchedulePeriod period = new ChargingSchedulePeriod(0, ChargingProfileBuilder.wireLimit(value));
        if (numberPhases > 0) {
            period.setNumberPhases(numberPhases);
        }
        ChargingSchedule schedule = new ChargingSchedule(connectorId,
                inWatts ? ChargingRateUnitEnum.W : ChargingRateUnitEnum.A, new ChargingSchedulePeriod[] { period });
        ChargingProfile profile = new ChargingProfile(profileId(connectorId, useTxProfile), STACK_LEVEL,
                useTxProfile ? ChargingProfilePurposeEnum.TxProfile : ChargingProfilePurposeEnum.TxDefaultProfile,
                ChargingProfileKindEnum.Relative, new ChargingSchedule[] { schedule });
        if (useTxProfile) {
            profile.setTransactionId(remoteId != null ? remoteId : String.valueOf(transactionId));
        }
        return new SetChargingProfileRequest(connectorId, profile);
    }

    @Override
    public @Nullable Request readCompositeSchedule(int connectorId, boolean inWatts) {
        return null;
    }

    @Override
    public @Nullable AppliedLimit appliedLimitOf(@Nullable Confirmation confirmation, boolean inWatts) {
        return null;
    }

    @Override
    public Request clearChargingProfile(int connectorId) {
        return clearProfiles(connectorId, null);
    }

    @Override
    public Request clearDefaultChargingProfile(int connectorId) {
        return clearProfiles(connectorId, ChargingProfilePurposeEnum.TxDefaultProfile);
    }

    private static Request clearProfiles(int connectorId, @Nullable ChargingProfilePurposeEnum purpose) {
        ClearChargingProfile criteria = new ClearChargingProfile();
        criteria.setEvseId(connectorId);
        criteria.setStackLevel(STACK_LEVEL);
        if (purpose != null) {
            criteria.setChargingProfilePurpose(purpose);
        }
        ClearChargingProfileRequest request = new ClearChargingProfileRequest();
        request.setChargingProfileCriteria(criteria);
        return request;
    }

    @Override
    public Request readCapabilities() {
        return new GetBaseReportRequest(reportIds.incrementAndGet(), ReportBaseEnum.FullInventory);
    }

    /** 1.6 configuration keys and their 2.0.1 Component.Variable names. */
    private static final Map<String, String> VARIABLES = Map.of("MeterValueSampleInterval",
            "SampledDataCtrlr.TxUpdatedInterval", "MeterValuesSampledData", "SampledDataCtrlr.TxUpdatedMeasurands",
            "MeterValuesAlignedData", "AlignedDataCtrlr.Measurands", "ClockAlignedDataInterval",
            "AlignedDataCtrlr.Interval", "AuthorizeRemoteTxRequests", "AuthCtrlr.AuthorizeRemoteStart");

    @Override
    public @Nullable Request setConfiguration(String key, String value) {
        String path = VARIABLES.getOrDefault(key, key);
        int dot = path.indexOf('.');
        if (dot <= 0 || dot == path.length() - 1) {
            return null;
        }
        SetVariableData data = new SetVariableData(value, new Component(path.substring(0, dot)),
                new Variable(path.substring(dot + 1)));
        return new SetVariablesRequest(new SetVariableData[] { data });
    }

    @Override
    public Request readLocalListVersion() {
        return new GetLocalListVersionRequest();
    }

    @Override
    public Request sendLocalList(int versionNumber, Map<String, TokenType> idTokens) {
        SendLocalListRequest request = new SendLocalListRequest(versionNumber, UpdateEnum.Full);
        AuthorizationData[] entries = idTokens.entrySet().stream()
                .map(entry -> new AuthorizationData(idTokenOf(entry.getKey(), entry.getValue()))
                        .withIdTokenInfo(new IdTokenInfo(AuthorizationStatusEnum.Accepted)))
                .toArray(AuthorizationData[]::new);
        // The field may not be empty; a full update without it is what clears the list.
        if (entries.length > 0) {
            request.setLocalAuthorizationList(entries);
        }
        return request;
    }

    @Override
    public @Nullable Integer localListVersionOf(@Nullable Confirmation confirmation) {
        return confirmation instanceof GetLocalListVersionResponse reported ? reported.getVersionNumber() : null;
    }

    @Override
    public @Nullable Request customMessage(String vendorId, @Nullable String messageId, @Nullable Object data) {
        DataTransferRequest request = new DataTransferRequest(vendorId);
        if (messageId != null) {
            request.setMessageId(messageId);
        }
        if (data != null) {
            request.setData(data);
        }
        return request;
    }

    @Override
    public @Nullable Request displayMessage(String text) {
        if (text.isBlank()) {
            return new ClearDisplayMessageRequest(DISPLAY_MESSAGE_ID);
        }
        MessageInfo info = new MessageInfo(DISPLAY_MESSAGE_ID, MessagePriorityEnum.NormalCycle,
                new MessageContent(MessageFormatEnum.UTF8, text));
        return new SetDisplayMessageRequest(info);
    }

    @Override
    public String describe(@Nullable Confirmation confirmation) {
        if (confirmation instanceof SetVariablesResponse variables && variables.getSetVariableResult() != null) {
            StringBuilder text = new StringBuilder();
            for (SetVariableResult result : variables.getSetVariableResult()) {
                if (text.length() > 0) {
                    text.append(", ");
                }
                Component component = result.getComponent();
                Variable variable = result.getVariable();
                text.append(component == null ? "?" : component.getName()).append('.')
                        .append(variable == null ? "?" : variable.getName()).append('=')
                        .append(result.getAttributeStatus());
                if (result.getAttributeStatusInfo() != null) {
                    text.append(" (").append(result.getAttributeStatusInfo().getReasonCode()).append(')');
                }
            }
            return text.toString();
        }
        return String.valueOf(confirmation);
    }

    @Override
    public boolean isAccepted(@Nullable Confirmation confirmation) {
        if (confirmation instanceof SetVariablesResponse variables) {
            SetVariableResult[] results = variables.getSetVariableResult();
            return results != null && results.length > 0
                    && !anyResult(confirmation, status -> status != SetVariableStatusEnum.Accepted
                            && status != SetVariableStatusEnum.RebootRequired);
        }
        if (confirmation instanceof SetChargingProfileResponse profile) {
            return profile.getStatus() == ChargingProfileStatusEnum.Accepted;
        }
        if (confirmation instanceof ClearChargingProfileResponse clear) {
            return clear.getStatus() == ClearChargingProfileStatusEnum.Accepted
                    || clear.getStatus() == ClearChargingProfileStatusEnum.Unknown;
        }
        if (confirmation instanceof ChangeAvailabilityResponse availability) {
            return availability.getStatus() != ChangeAvailabilityStatusEnum.Rejected;
        }
        if (confirmation instanceof ResetResponse reset) {
            return reset.getStatus() != ResetStatusEnum.Rejected;
        }
        if (confirmation instanceof SetDisplayMessageResponse display) {
            return display.getStatus() == DisplayMessageStatusEnum.Accepted;
        }
        if (confirmation instanceof TriggerMessageResponse trigger) {
            return trigger.getStatus() == TriggerMessageStatusEnum.Accepted;
        }
        if (confirmation instanceof RequestStartTransactionResponse start) {
            return start.getStatus() == RequestStartStopStatusEnum.Accepted;
        }
        if (confirmation instanceof RequestStopTransactionResponse stop) {
            return stop.getStatus() == RequestStartStopStatusEnum.Accepted;
        }
        if (confirmation instanceof UnlockConnectorResponse unlock) {
            return unlock.getStatus() == UnlockStatusEnum.Unlocked;
        }
        if (confirmation instanceof GetBaseReportResponse report) {
            return report.getStatus() == GenericDeviceModelStatusEnum.Accepted;
        }
        if (confirmation instanceof SendLocalListResponse list) {
            return list.getStatus() == SendLocalListStatusEnum.Accepted;
        }
        return confirmation != null;
    }

    @Override
    public boolean isFeatureUnsupported(@Nullable Confirmation confirmation) {
        // ChargingProfileStatusEnum is Accepted/Rejected only — 2.0.1 has no NotSupported answer. A station
        // that cannot smart-charge refuses with a CALL ERROR, which arrives as an exception, not a
        // confirmation.
        return false;
    }

    @Override
    public boolean isNotApplicable(@Nullable Confirmation confirmation) {
        if (!(confirmation instanceof SetVariablesResponse variables)) {
            return false;
        }
        SetVariableResult[] results = variables.getSetVariableResult();
        return results == null || results.length == 0
                || anyResult(confirmation,
                        status -> status == SetVariableStatusEnum.UnknownComponent
                                || status == SetVariableStatusEnum.UnknownVariable
                                || status == SetVariableStatusEnum.NotSupportedAttributeType);
    }

    private static IdToken idTokenOf(String idToken, TokenType type) {
        return new IdToken(idToken, type == TokenType.VEHICLE ? IdTokenEnum.MacAddress : IdTokenEnum.ISO14443);
    }

    static int profileId(int connectorId, boolean txProfile) {
        return connectorId * PROFILE_ID_STRIDE + (txProfile ? 2 : 1);
    }

    @Override
    public boolean isValueRejected(@Nullable Confirmation confirmation) {
        return anyResult(confirmation, status -> status == SetVariableStatusEnum.Rejected);
    }

    private static boolean anyResult(@Nullable Confirmation confirmation, Predicate<SetVariableStatusEnum> test) {
        SetVariableResult[] results = confirmation instanceof SetVariablesResponse variables
                ? variables.getSetVariableResult()
                : null;
        return results != null && Arrays.stream(results).map(SetVariableResult::getAttributeStatus).anyMatch(test);
    }
}
