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

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;

import eu.chargetime.ocpp.model.Confirmation;
import eu.chargetime.ocpp.model.Request;
import eu.chargetime.ocpp.model.core.AuthorizationStatus;
import eu.chargetime.ocpp.model.core.AvailabilityStatus;
import eu.chargetime.ocpp.model.core.AvailabilityType;
import eu.chargetime.ocpp.model.core.ChangeAvailabilityConfirmation;
import eu.chargetime.ocpp.model.core.ChangeAvailabilityRequest;
import eu.chargetime.ocpp.model.core.ChangeConfigurationConfirmation;
import eu.chargetime.ocpp.model.core.ChangeConfigurationRequest;
import eu.chargetime.ocpp.model.core.ChargingRateUnitType;
import eu.chargetime.ocpp.model.core.ChargingSchedule;
import eu.chargetime.ocpp.model.core.ChargingSchedulePeriod;
import eu.chargetime.ocpp.model.core.ConfigurationStatus;
import eu.chargetime.ocpp.model.core.GetConfigurationRequest;
import eu.chargetime.ocpp.model.core.IdTagInfo;
import eu.chargetime.ocpp.model.core.RemoteStartStopStatus;
import eu.chargetime.ocpp.model.core.RemoteStartTransactionConfirmation;
import eu.chargetime.ocpp.model.core.RemoteStartTransactionRequest;
import eu.chargetime.ocpp.model.core.RemoteStopTransactionConfirmation;
import eu.chargetime.ocpp.model.core.RemoteStopTransactionRequest;
import eu.chargetime.ocpp.model.core.ResetConfirmation;
import eu.chargetime.ocpp.model.core.ResetRequest;
import eu.chargetime.ocpp.model.core.ResetStatus;
import eu.chargetime.ocpp.model.core.ResetType;
import eu.chargetime.ocpp.model.core.UnlockConnectorConfirmation;
import eu.chargetime.ocpp.model.core.UnlockConnectorRequest;
import eu.chargetime.ocpp.model.core.UnlockStatus;
import eu.chargetime.ocpp.model.localauthlist.AuthorizationData;
import eu.chargetime.ocpp.model.localauthlist.GetLocalListVersionConfirmation;
import eu.chargetime.ocpp.model.localauthlist.GetLocalListVersionRequest;
import eu.chargetime.ocpp.model.localauthlist.SendLocalListConfirmation;
import eu.chargetime.ocpp.model.localauthlist.SendLocalListRequest;
import eu.chargetime.ocpp.model.localauthlist.UpdateStatus;
import eu.chargetime.ocpp.model.localauthlist.UpdateType;
import eu.chargetime.ocpp.model.remotetrigger.TriggerMessageConfirmation;
import eu.chargetime.ocpp.model.remotetrigger.TriggerMessageRequest;
import eu.chargetime.ocpp.model.remotetrigger.TriggerMessageRequestType;
import eu.chargetime.ocpp.model.remotetrigger.TriggerMessageStatus;
import eu.chargetime.ocpp.model.smartcharging.ChargingProfileStatus;
import eu.chargetime.ocpp.model.smartcharging.ClearChargingProfileConfirmation;
import eu.chargetime.ocpp.model.smartcharging.ClearChargingProfileStatus;
import eu.chargetime.ocpp.model.smartcharging.GetCompositeScheduleConfirmation;
import eu.chargetime.ocpp.model.smartcharging.GetCompositeScheduleRequest;
import eu.chargetime.ocpp.model.smartcharging.GetCompositeScheduleStatus;
import eu.chargetime.ocpp.model.smartcharging.SetChargingProfileConfirmation;

/**
 * Outbound requests in the OCPP 1.6 dialect.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class Ocpp16Commands implements OcppCommands {

    // Long enough to cover the moment of the answer, short enough not to ask the charger to plan ahead.
    private static final int COMPOSITE_WINDOW_SECONDS = 60;

    @Override
    public Request remoteStart(int connectorId, String idToken, TokenType type) {
        // 1.6 has one kind of idTag; a vehicle's identity goes in the same field.
        RemoteStartTransactionRequest request = new RemoteStartTransactionRequest(idToken);
        request.setConnectorId(connectorId);
        return request;
    }

    @Override
    public Request remoteStop(int transactionId, @Nullable String remoteId) {
        return new RemoteStopTransactionRequest(transactionId);
    }

    @Override
    public Request unlock(int connectorId) {
        return new UnlockConnectorRequest(connectorId);
    }

    @Override
    public Request changeAvailability(int connectorId, boolean operative) {
        return new ChangeAvailabilityRequest(connectorId,
                operative ? AvailabilityType.Operative : AvailabilityType.Inoperative);
    }

    @Override
    public Request reset() {
        return new ResetRequest(ResetType.Soft);
    }

    @Override
    public Request triggerStatusNotification(int connectorId) {
        TriggerMessageRequest request = new TriggerMessageRequest(TriggerMessageRequestType.StatusNotification);
        request.setConnectorId(connectorId);
        return request;
    }

    @Override
    public Request triggerMeterValues(int connectorId) {
        TriggerMessageRequest request = new TriggerMessageRequest(TriggerMessageRequestType.MeterValues);
        request.setConnectorId(connectorId);
        return request;
    }

    @Override
    public Request setChargingProfile(int connectorId, double value, boolean inWatts, int numberPhases,
            boolean txDefault, @Nullable Integer transactionId, @Nullable String remoteId) {
        return ChargingProfileBuilder.limit(connectorId, inWatts ? ChargingRateUnitType.W : ChargingRateUnitType.A,
                value, numberPhases > 0 ? numberPhases : null, txDefault, transactionId);
    }

    @Override
    public Request clearChargingProfile(int connectorId) {
        return ChargingProfileBuilder.clearLimit(connectorId);
    }

    @Override
    public Request clearDefaultChargingProfile(int connectorId) {
        return ChargingProfileBuilder.clearDefaultLimit(connectorId);
    }

    @Override
    public Request setChargingProfile(int connectorId, double value, boolean inWatts, int numberPhases,
            boolean txDefault, @Nullable Integer transactionId, @Nullable String remoteId, boolean chargePointMax) {
        return ChargingProfileBuilder.limit(connectorId, inWatts ? ChargingRateUnitType.W : ChargingRateUnitType.A,
                value, numberPhases > 0 ? numberPhases : null, txDefault, transactionId, chargePointMax,
                ZonedDateTime.now(ZoneOffset.UTC));
    }

    @Override
    public boolean supportsChargePointMax() {
        return true;
    }

    @Override
    public Request clearChargingProfile(int connectorId, boolean chargePointMax) {
        return ChargingProfileBuilder.clearLimit(connectorId, chargePointMax);
    }

    @Override
    public @Nullable Request readCompositeSchedule(int connectorId, boolean inWatts) {
        GetCompositeScheduleRequest request = new GetCompositeScheduleRequest(connectorId, COMPOSITE_WINDOW_SECONDS);
        request.setChargingRateUnit(inWatts ? eu.chargetime.ocpp.model.smartcharging.ChargingRateUnitType.W
                : eu.chargetime.ocpp.model.smartcharging.ChargingRateUnitType.A);
        return request;
    }

    @Override
    public @Nullable AppliedLimit appliedLimitOf(@Nullable Confirmation confirmation, boolean inWatts) {
        if (!(confirmation instanceof GetCompositeScheduleConfirmation composite)
                || composite.getStatus() != GetCompositeScheduleStatus.Accepted) {
            return null;
        }
        ChargingSchedule schedule = composite.getChargingSchedule();
        if (schedule == null
                || schedule.getChargingRateUnit() != (inWatts ? ChargingRateUnitType.W : ChargingRateUnitType.A)) {
            return null;
        }
        ChargingSchedulePeriod[] periods = schedule.getChargingSchedulePeriod();
        if (periods == null) {
            return null;
        }
        for (ChargingSchedulePeriod period : periods) {
            Integer start = period.getStartPeriod();
            Double limit = period.getLimit();
            if (start != null && start == 0 && limit != null) {
                return new AppliedLimit(limit, period.getNumberPhases());
            }
        }
        return null;
    }

    @Override
    public Request readCapabilities() {
        return new GetConfigurationRequest();
    }

    @Override
    public @Nullable Request setConfiguration(String key, String value) {
        return new ChangeConfigurationRequest(key, value);
    }

    @Override
    public Request readLocalListVersion() {
        return new GetLocalListVersionRequest();
    }

    @Override
    public Request sendLocalList(int versionNumber, Map<String, TokenType> idTokens) {
        SendLocalListRequest request = new SendLocalListRequest(versionNumber, UpdateType.Full);
        AuthorizationData[] entries = idTokens.keySet().stream().map(tag -> {
            AuthorizationData entry = new AuthorizationData(tag);
            entry.setIdTagInfo(new IdTagInfo(AuthorizationStatus.Accepted));
            return entry;
        }).toArray(AuthorizationData[]::new);
        request.setLocalAuthorizationList(entries);
        return request;
    }

    @Override
    public @Nullable Integer localListVersionOf(@Nullable Confirmation confirmation) {
        return confirmation instanceof GetLocalListVersionConfirmation reported ? reported.getListVersion() : null;
    }

    @Override
    public @Nullable Request customMessage(String vendorId, @Nullable String messageId, @Nullable Object data) {
        return null;
    }

    @Override
    public @Nullable Request displayMessage(String text) {
        // 1.6 has no SetDisplayMessage.
        return null;
    }

    @Override
    public String describe(@Nullable Confirmation confirmation) {
        return confirmation instanceof ChangeConfigurationConfirmation change ? String.valueOf(change.getStatus())
                : String.valueOf(confirmation);
    }

    @Override
    public boolean isAccepted(@Nullable Confirmation confirmation) {
        if (confirmation instanceof SetChargingProfileConfirmation profile) {
            return profile.getStatus() == ChargingProfileStatus.Accepted;
        }
        if (confirmation instanceof ClearChargingProfileConfirmation clear) {
            return clear.getStatus() == ClearChargingProfileStatus.Accepted
                    || clear.getStatus() == ClearChargingProfileStatus.Unknown;
        }
        if (confirmation instanceof ChangeAvailabilityConfirmation availability) {
            return availability.getStatus() == AvailabilityStatus.Accepted
                    || availability.getStatus() == AvailabilityStatus.Scheduled;
        }
        if (confirmation instanceof ResetConfirmation reset) {
            return reset.getStatus() == ResetStatus.Accepted;
        }
        if (confirmation instanceof TriggerMessageConfirmation trigger) {
            return trigger.getStatus() == TriggerMessageStatus.Accepted;
        }
        if (confirmation instanceof ChangeConfigurationConfirmation configuration) {
            return configuration.getStatus() == ConfigurationStatus.Accepted
                    || configuration.getStatus() == ConfigurationStatus.RebootRequired;
        }
        if (confirmation instanceof RemoteStartTransactionConfirmation start) {
            return start.getStatus() == RemoteStartStopStatus.Accepted;
        }
        if (confirmation instanceof RemoteStopTransactionConfirmation stop) {
            return stop.getStatus() == RemoteStartStopStatus.Accepted;
        }
        if (confirmation instanceof UnlockConnectorConfirmation unlock) {
            return unlock.getStatus() == UnlockStatus.Unlocked;
        }
        if (confirmation instanceof SendLocalListConfirmation list) {
            return list.getStatus() == UpdateStatus.Accepted;
        }
        return confirmation != null;
    }

    @Override
    public boolean isValueRejected(@Nullable Confirmation confirmation) {
        return confirmation instanceof ChangeConfigurationConfirmation change
                && change.getStatus() == ConfigurationStatus.Rejected;
    }

    @Override
    public boolean isFeatureUnsupported(@Nullable Confirmation confirmation) {
        return confirmation instanceof SetChargingProfileConfirmation profile
                && profile.getStatus() == ChargingProfileStatus.NotSupported;
    }

    @Override
    public boolean isNotApplicable(@Nullable Confirmation confirmation) {
        return false;
    }
}
