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

import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;

import eu.chargetime.ocpp.model.Confirmation;
import eu.chargetime.ocpp.model.Request;

/**
 * Builds the outbound requests the handlers send, in the dialect of one OCPP version.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public interface OcppCommands {

    Request remoteStart(int connectorId, String idToken, TokenType type);

    Request remoteStop(int transactionId, @Nullable String remoteId);

    Request unlock(int connectorId);

    Request changeAvailability(int connectorId, boolean operative);

    Request reset();

    Request triggerStatusNotification(int connectorId);

    Request triggerMeterValues(int connectorId);

    /** Asks what an open transaction is doing; null on a version whose connector status already says so. */
    default @Nullable Request triggerTransactionEvent(int connectorId) {
        return null;
    }

    /** {@code value} is final (0 for pause), in the unit the caller chose. */
    Request setChargingProfile(int connectorId, double value, boolean inWatts, int numberPhases, boolean txDefault,
            @Nullable Integer transactionId, @Nullable String remoteId);

    Request clearChargingProfile(int connectorId);

    /** Only the binding's TxDefaultProfile, so a transaction's own cap stays. */
    Request clearDefaultChargingProfile(int connectorId);

    /**
     * As above, or with {@code chargePointMax} the cap as a ChargePointMaxProfile on connector 0, for chargers
     * that store a TxProfile/TxDefaultProfile but do not apply it during a charge. Only for a version that
     * {@link #supportsChargePointMax()}.
     */
    default Request setChargingProfile(int connectorId, double value, boolean inWatts, int numberPhases,
            boolean txDefault, @Nullable Integer transactionId, @Nullable String remoteId, boolean chargePointMax) {
        return setChargingProfile(connectorId, value, inWatts, numberPhases, txDefault, transactionId, remoteId);
    }

    /** Clears what {@link #setChargingProfile} with the same {@code chargePointMax} set. */
    default Request clearChargingProfile(int connectorId, boolean chargePointMax) {
        return clearChargingProfile(connectorId);
    }

    default boolean supportsChargePointMax() {
        return false;
    }

    /** Whether a transaction that was open is over once the charger has rebooted, with or without its end. */
    default boolean rebootEndsTransactions() {
        return false;
    }

    /** What the charger applies on the connector right now; null on a version this binding does not read it on. */
    @Nullable
    Request readCompositeSchedule(int connectorId, boolean inWatts);

    /** The limit in force now, or null unless the answer states one in the unit asked for. */
    @Nullable
    AppliedLimit appliedLimitOf(@Nullable Confirmation confirmation, boolean inWatts);

    record AppliedLimit(double limit, @Nullable Integer numberPhases) {
    }

    /** 1.6 answers in the confirmation; 2.0.1 answers later via {@link OcppServerListener#onCapabilities}. */
    Request readCapabilities();

    /** {@code key} is the OCPP 1.6 name; null when this version cannot express it. */
    @Nullable
    Request setConfiguration(String key, String value);

    Request readLocalListVersion();

    Request sendLocalList(int versionNumber, Map<String, TokenType> idTokens);

    @Nullable
    Integer localListVersionOf(@Nullable Confirmation confirmation);

    /** Null on a version this binding does not offer it for. */
    @Nullable
    Request customMessage(String vendorId, @Nullable String messageId, @Nullable Object data);

    /** Empty text clears the display; null on a version without SetDisplayMessage. */
    @Nullable
    Request displayMessage(String text);

    boolean isAccepted(@Nullable Confirmation confirmation);

    default String describe(@Nullable Confirmation confirmation) {
        return String.valueOf(confirmation);
    }

    /** Whether the charger refused the value itself (not the setting), so a shorter list is worth a retry. */
    boolean isValueRejected(@Nullable Confirmation confirmation);

    /** The charger does not implement the feature at all, as opposed to declining this one request. */
    boolean isFeatureUnsupported(@Nullable Confirmation confirmation);

    /** Unknown component/variable, as distinct from a rejected value. */
    boolean isNotApplicable(@Nullable Confirmation confirmation);
}
