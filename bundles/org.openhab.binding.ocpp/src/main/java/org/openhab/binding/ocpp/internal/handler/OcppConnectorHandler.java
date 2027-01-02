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

import static org.openhab.binding.ocpp.internal.OcppBindingConstants.*;

import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.ocpp.internal.config.OcppConnectorConfiguration;
import org.openhab.binding.ocpp.internal.transport.ChargerCapabilities;
import org.openhab.binding.ocpp.internal.transport.ChargingProfileBuilder;
import org.openhab.binding.ocpp.internal.transport.MeterValueMapper;
import org.openhab.binding.ocpp.internal.transport.Ocpp16Commands;
import org.openhab.binding.ocpp.internal.transport.OcppCommands;
import org.openhab.binding.ocpp.internal.transport.event.ConnectorStatus;
import org.openhab.binding.ocpp.internal.transport.event.MeterSample;
import org.openhab.binding.ocpp.internal.transport.event.StatusInfo;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;
import org.openhab.binding.ocpp.internal.transport.event.TransactionEvent;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.BaseThingHandler;
import org.openhab.core.thing.binding.BridgeHandler;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import eu.chargetime.ocpp.CallErrorException;
import eu.chargetime.ocpp.model.core.ChargingRateUnitType;

/**
 * Handles one connector (outlet) of a charger: status, metering and transaction channels plus the
 * control channels.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class OcppConnectorHandler extends BaseThingHandler {

    private static final String LIMIT_IN_AMPS = "A";
    private static final String LIMIT_IN_WATTS = "W";
    private static final Pattern STORED_LIMIT = Pattern.compile("([AW])(\\d+(?:\\.\\d+)?(?:E-?\\d+)?);(\\d)");
    private static final EnumSet<ConnectorStatus> CABLE_PRESENT = EnumSet.of(ConnectorStatus.PREPARING,
            ConnectorStatus.CHARGING, ConnectorStatus.SUSPENDED_EV, ConnectorStatus.SUSPENDED_EVSE,
            ConnectorStatus.FINISHING);
    private static final EnumSet<ConnectorStatus> CHARGING_ACTIVE = EnumSet.of(ConnectorStatus.CHARGING,
            ConnectorStatus.SUSPENDED_EV, ConnectorStatus.SUSPENDED_EVSE);
    private static final EnumSet<ConnectorStatus> TRANSIENT = EnumSet.of(ConnectorStatus.PREPARING,
            ConnectorStatus.FINISHING);
    private static final long STUCK_STATE_SECONDS = 120;
    private static final int PROFILE_RETRY_LIMIT = 3;
    private static final long REMOTE_START_RETRY_DELAY_SECONDS = 5;
    // Longer than a dead connection can go unnoticed, short enough that nobody has decided otherwise since.
    static final long UNANSWERED_STOP_MILLIS = TimeUnit.MINUTES.toMillis(15);
    private static final int COMPOSITE_READ_FAILURE_LIMIT = 3;

    private record DynamicChannel(String channelTypeId, String itemType, @Nullable String label) {
    }

    private static final String ITEM_CURRENT = "Number:ElectricCurrent";
    private static final String ITEM_POWER = "Number:Power";
    private static final String ITEM_ENERGY = "Number:Energy";
    private static final String TYPE_ENERGY = "energy";
    private static final String TYPE_POWER_REACTIVE = "power-reactive";

    private static final Map<String, DynamicChannel> DYNAMIC_CHANNELS = Map.ofEntries(
            Map.entry(CHANNEL_HARDWARE_MAX_CURRENT, new DynamicChannel("hardware-max-current", ITEM_CURRENT, null)),
            Map.entry(CHANNEL_CURRENT_IMPORT, new DynamicChannel("current-measure", ITEM_CURRENT, "Current Imported")),
            Map.entry(CHANNEL_CURRENT_EXPORT, new DynamicChannel("current-measure", ITEM_CURRENT, "Current Exported")),
            Map.entry(CHANNEL_VOLTAGE, new DynamicChannel("voltage-measure", "Number:ElectricPotential", "Voltage")),
            Map.entry(CHANNEL_FREQUENCY, new DynamicChannel("frequency", "Number:Frequency", "Frequency")),
            Map.entry(CHANNEL_POWER_ACTIVE_EXPORT,
                    new DynamicChannel("power-active", ITEM_POWER, "Active Power Exported")),
            Map.entry(CHANNEL_POWER_REACTIVE_IMPORT,
                    new DynamicChannel(TYPE_POWER_REACTIVE, ITEM_POWER, "Reactive Power Imported")),
            Map.entry(CHANNEL_POWER_REACTIVE_EXPORT,
                    new DynamicChannel(TYPE_POWER_REACTIVE, ITEM_POWER, "Reactive Power Exported")),
            Map.entry(CHANNEL_POWER_FACTOR, new DynamicChannel("power-factor", "Number", "Power Factor")),
            Map.entry(CHANNEL_ENERGY_ACTIVE_EXPORT,
                    new DynamicChannel(TYPE_ENERGY, ITEM_ENERGY, "Active Energy Exported")),
            Map.entry(CHANNEL_ENERGY_ACTIVE_IMPORT_INTERVAL,
                    new DynamicChannel(TYPE_ENERGY, ITEM_ENERGY, "Energy Import Interval")),
            Map.entry(CHANNEL_ENERGY_ACTIVE_EXPORT_INTERVAL,
                    new DynamicChannel(TYPE_ENERGY, ITEM_ENERGY, "Energy Export Interval")),
            Map.entry(CHANNEL_ENERGY_REACTIVE_IMPORT,
                    new DynamicChannel(TYPE_ENERGY, ITEM_ENERGY, "Reactive Energy Imported")),
            Map.entry(CHANNEL_ENERGY_REACTIVE_EXPORT,
                    new DynamicChannel(TYPE_ENERGY, ITEM_ENERGY, "Reactive Energy Exported")),
            Map.entry(CHANNEL_ENERGY_REACTIVE_IMPORT_INTERVAL,
                    new DynamicChannel(TYPE_ENERGY, ITEM_ENERGY, "Reactive Import Interval")),
            Map.entry(CHANNEL_ENERGY_REACTIVE_EXPORT_INTERVAL,
                    new DynamicChannel(TYPE_ENERGY, ITEM_ENERGY, "Reactive Export Interval")),
            Map.entry(CHANNEL_SOC, new DynamicChannel("soc", "Number:Dimensionless", "State of Charge")),
            Map.entry(CHANNEL_RPM, new DynamicChannel("rpm", "Number", "RPM")),
            Map.entry(CHANNEL_TEMPERATURE, new DynamicChannel("temperature", "Number:Temperature", "Temperature")));

    static final int NOT_SERVING = -1;
    // Passed by user commands, which belong to the Thing whichever run is serving it when they go out.
    private static final long CURRENT_RUN = -2;

    private final Logger logger = LoggerFactory.getLogger(OcppConnectorHandler.class);
    private final MeterValueMapper meterValues = new MeterValueMapper();

    private volatile int connectorId = 1;
    private @Nullable ThingUID chargePointUID;
    private @Nullable ThingUID serverUID;
    /** Whether this run was given or cleared a limit, so the one of the run before no longer counts. */
    private volatile boolean limitKnown;
    private volatile boolean phasesKnown;
    private volatile boolean forceTxDefaultProfile;
    // The cap goes out as a ChargePointMaxProfile on connector 0 (profilePurpose), for chargers that store a
    // TxProfile/TxDefaultProfile and never apply it during a charge.
    private volatile boolean chargePointMax;
    private volatile boolean stopRefusalLogged;
    private volatile boolean secondCapLogged;
    // The last limit the charger accepted, so a refused stop can put the channels back to it.
    private volatile @Nullable ProfileClaim lastAccepted;
    private volatile boolean disableSmartCharging;
    private volatile int profileMinIntervalMs;
    private volatile double startLimit = -1;
    private volatile String hardwareMaxCurrentKey = "";
    private volatile String remoteStartTag = "openhab";
    private volatile @Nullable String pendingStartTag;
    // The transaction a stop is still wanted for: one the charger could not be reached for goes out once it is back.
    private final AtomicReference<@Nullable PendingStop> pendingStop = new AtomicReference<>();
    private volatile int refreshInterval;
    private volatile boolean stuckStateRecovery;
    private volatile double nominalVoltage = 230.0;
    private volatile int phases = 1;
    private volatile int remoteStartRetries;
    private volatile String externalEnergyItem = "";
    private volatile String externalMeterType = "energy-kwh";

    private volatile @Nullable OcppChargePointHandler chargePoint;
    // One record, so a limit or a stop sent while it changes never pairs one transaction's id with another's.
    private volatile @Nullable OpenTransaction transaction;
    // A charger may report Available before it sends the stop, which still has to settle the session it ends.
    private volatile @Nullable ForgottenTransaction forgotten;
    // The last plain 2.0.1 connector status. A transaction event refines Occupied, it does not lift a fault.
    private @Nullable ConnectorStatus bareStatus;
    // What a transaction event said meanwhile, shown once the fault is gone. Both guarded by published.
    private @Nullable ConnectorStatus heldStatus;
    // The charger rebooted under the open transaction, which on 2.0.1 ends it even if its end never arrives.
    private volatile boolean rebooted;
    // The last profile went out as the default because of that reboot.
    private volatile boolean sentPastReboot;
    private volatile boolean capUnsupportedLogged;
    // NaN is no limit, which leaves the charger at its own maximum; 0 is a limit that stops the charge.
    private volatile double currentLimitAmps = Double.NaN;
    private volatile double powerLimitWatts = Double.NaN;
    private volatile int numberPhasesRequested;
    private volatile boolean paused;
    // A TxProfile lapses with its transaction (OCPP 1.6 errata 7.10), so what it carried moves to the default.
    private volatile boolean limitHeldByTxProfile;
    private volatile boolean limitDeferred;
    // The charger turned the last limit down, so what an earlier run left there still applies.
    private volatile boolean limitRefused;
    // The connector's default is this run's own, also after an edit of the Thing.
    private volatile boolean defaultSetHere;
    // The unit the last profile went out in, checked again once the charger has said which units it takes.
    private volatile @Nullable ChargingRateUnitType lastWireUnit;
    // Cleared once this run has accounted for a stop a previous run may have left on the charger.
    private volatile boolean rememberedStopUnchecked = true;
    private volatile boolean smartChargingUnsupportedLogged;
    private volatile boolean phaseSwitchWarningLogged;
    // Set once the charger has answered a profile with NotSupported: nothing more is sent until it boots
    // or its Thing config is edited.
    private volatile boolean smartChargingObservedUnsupported;
    // Set once a profile carrying numberPhases was refused as unsupported and the same limit without it was not.
    private volatile boolean phaseCountRefused;
    // At the limit, defaults are written unread until the charger boots or the Thing re-initialises.
    private final AtomicInteger compositeReadFailures = new AtomicInteger();
    // GetCompositeSchedule folds in every profile and local limit: a Wallbox Copper SB answered 32 A while it still
    // held a 0 A default. So only a repeat of the default this run last saw accepted is read back.
    private volatile @Nullable StoredDefault storedDefault;

    // Dedicated lock: the base class synchronizes on the handler monitor.
    private final Object lock = new Object();
    private final Map<String, State> published = new ConcurrentHashMap<>();
    private volatile long lifecycle;
    // Unlike lifecycle only raised when the Thing moves to another outlet, so a command survives any other edit.
    // From 1, as it also names the outlet a message was routed to.
    private volatile int outletGeneration = 1;
    // Also kept here, as a Thing edited in a file comes back without its properties.
    private volatile Set<String> stopOutlets = Set.of();
    // Set between dispose() and the next initialize(), so nothing routed then lands in either run.
    private volatile boolean disposed;
    // The last transaction a stop closed, so a recovery that read the store before its release does not reopen it.
    private volatile @Nullable Integer closedTransaction;
    private static final OcppCommands FALLBACK_COMMANDS = new Ocpp16Commands();

    private long lastProfileSentAt;
    private long profileGeneration;
    private long lastPublishedGeneration;
    private @Nullable ScheduledFuture<?> pendingFlush;
    private @Nullable ScheduledFuture<?> pollTask;
    private @Nullable ScheduledFuture<?> stuckTask;
    private volatile @Nullable ScheduledFuture<?> remoteStartRetryTask;
    private @Nullable ScheduledFuture<?> profileRetryTask;
    private int profileRetries;
    long profileRetryMillis = TimeUnit.SECONDS.toMillis(30);
    ScheduledExecutorService stuckScheduler = scheduler;
    ScheduledExecutorService startScheduler = scheduler;
    ScheduledExecutorService pollScheduler = scheduler;
    // A start answered after a stop, or after a newer start, must not schedule another attempt.
    private final AtomicInteger remoteStartRun = new AtomicInteger();
    // Guarded by lock, and kept over an edit of the Thing.
    private @Nullable WaitingStart waitingStart;
    private volatile @Nullable CompletableFuture<eu.chargetime.ocpp.model.Confirmation> pendingPoll;

    /**
     * {@code remoteId} is the charger's own name for it, which 2.0.1 stops it by. {@code authorized} is false while a
     * cable-first 2.0.1 transaction waits for a token, {@code awaitsRegister} is true while one whose start carried no
     * energy register waits for its first reading.
     */
    private record OpenTransaction(int id, @Nullable String remoteId, @Nullable Integer meterStart, boolean authorized,
            boolean awaitsRegister, @Nullable ZonedDateTime startedAt) {

        /** A charger that got no answer to its start sends the same one again, and is given another id for it. */
        boolean isStartedBy(TransactionEvent start) {
            ZonedDateTime at = startedAt;
            return at != null && at.equals(start.timestamp()) && Objects.equals(meterStart, start.meterWh());
        }
    }

    /** Compared by identity: a stop given again after a start is another one. */
    private static final class PendingStop {
        private final int transactionId;
        /** 0 until it first left the queue; from then on it is only worth repeating for a while. */
        private volatile long sentAt;

        PendingStop(int transactionId, long sentAt) {
            this.transactionId = transactionId;
            this.sentAt = sentAt;
        }

        boolean isStale(long now) {
            return sentAt != 0 && now - sentAt > UNANSWERED_STOP_MILLIS;
        }
    }

    private record WaitingStart(int run, int outlet, int connector, int remaining, String tag, long dueAt) {
    }

    /** Everything a profile goes out with is taken under the lock, so a re-initialise cannot redirect it. */
    private record ProfileClaim(long lifecycle, long generation, int outletGeneration, String outlet, int connectorId,
            @Nullable Integer transactionId, @Nullable String remoteTransactionId, boolean forceTxDefault,
            boolean chargePointMax, ChargingRateUnitType wireUnit, double wireValue, double limitAmps,
            double limitWatts, boolean powerSourced, @Nullable Integer numberPhases, boolean paused) {

        /** A TxProfile lapses with its transaction; anything else lands in the charger's persistent default. */
        boolean persists() {
            return forceTxDefault || chargePointMax || transactionId == null;
        }

        ProfileClaim withoutPhases() {
            return new ProfileClaim(lifecycle, generation, outletGeneration, outlet, connectorId, transactionId,
                    remoteTransactionId, forceTxDefault, chargePointMax, wireUnit, wireValue, limitAmps, limitWatts,
                    powerSourced, null, paused);
        }
    }

    public OcppConnectorHandler(Thing thing) {
        super(thing);
    }

    @Override
    public void initialize() {
        OcppConnectorConfiguration config = getConfigAs(OcppConnectorConfiguration.class);
        OcppChargePointHandler parent = chargePointHandler();
        long run;
        boolean hadTransaction;
        boolean moved;
        Set<String> stops = Set.of();
        ThingUID bridgeUID = getThing().getBridgeUID();
        synchronized (published) {
            synchronized (lock) {
                run = ++lifecycle;
                disposed = false;
                ThingUID previousUID = chargePointUID;
                moved = previousUID != null && (connectorId != config.connectorId || !previousUID.equals(bridgeUID));
                if (moved) {
                    // Raised before the new connectorId can be read, which tells a command built from it apart.
                    outletGeneration++;
                    // Read before the outlet changes, as a plain "true" means the one before.
                    stops = rememberedStops();
                    rememberedStopUnchecked = true;
                    // Another outlet: neither what the old one was still owed nor what it was set to goes to it.
                    limitDeferred = false;
                    defaultSetHere = false;
                    currentLimitAmps = Double.NaN;
                    powerLimitWatts = Double.NaN;
                    numberPhasesRequested = 0;
                    paused = false;
                    limitKnown = false;
                    phasesKnown = false;
                    lastWireUnit = null;
                    pendingStop.set(null);
                    forgotten = null;
                    abandonRemoteStart();
                }
                adoptServer(parent);
                connectorId = config.connectorId;
                chargePointUID = bridgeUID;
                chargePointMax = PURPOSE_CHARGE_POINT_MAX.equalsIgnoreCase(config.profilePurpose.trim());
                externalEnergyItem = config.externalEnergyItem;
                externalMeterType = config.externalMeterType;
                forceTxDefaultProfile = config.forceTxDefaultProfile;
                disableSmartCharging = config.disableSmartCharging;
                profileMinIntervalMs = config.profileMinIntervalMs;
                startLimit = config.startLimit;
                hardwareMaxCurrentKey = config.hardwareMaxCurrentKey;
                remoteStartTag = config.remoteStartTag;
                refreshInterval = config.refreshInterval;
                stuckStateRecovery = config.stuckStateRecovery;
                nominalVoltage = config.nominalVoltage;
                phases = config.phases;
                remoteStartRetries = config.remoteStartRetries;
                stopRefusalLogged = false;
                secondCapLogged = false;
                lastAccepted = null;
                if (chargePointMax) {
                    // A stop left in the connector's default by the other mode is not overwritten by this one.
                    rememberedStopUnchecked = true;
                }
                // thingUpdated() is dispose() then initialize() on this same instance, so editing the config is the
                // user's way out of a backoff — and out of the warn latch, so a second refusal is reported again.
                smartChargingObservedUnsupported = false;
                smartChargingUnsupportedLogged = false;
                phaseCountRefused = false;
                compositeReadFailures.set(0);
                storedDefault = null;
                // Nor does a transaction of the old connectorId stay open here to be the one a stop or a TxProfile
                // names; the store says which one this connector has.
                hadTransaction = transaction != null;
                transaction = null;
                bareStatus = null;
                heldStatus = null;
                rebooted = false;
                capUnsupportedLogged = false;
                closedTransaction = null;
                limitHeldByTxProfile = false;
                cancel(pendingFlush);
                cancel(profileRetryTask);
                pendingFlush = null;
                profileRetryTask = null;
                chargePoint = parent;
                keepLimitWhereItServes();
                resumeWaitingStart();
            }
            published.clear();
            keepRememberedStops(moved ? stops : rememberedStops());
        }
        if (moved) {
            for (String channel : List.of(CHANNEL_METER_START, CHANNEL_METER_STOP, CHANNEL_SESSION_ENERGY,
                    CHANNEL_TIMESTAMP_START, CHANNEL_TIMESTAMP_STOP, CHANNEL_CHARGE_LIMIT, CHANNEL_POWER_LIMIT,
                    CHANNEL_NUMBER_PHASES)) {
                publish(run, channel, UnDefType.UNDEF);
            }
            publish(run, CHANNEL_PAUSE, OnOffType.OFF);
        }
        if (chargePointMax) {
            logger.info("Connector {} sends its charge cap as a ChargePointMaxProfile on connector 0", connectorId);
        }
        if (parent == null) {
            forgetTransactionChannel(run, hadTransaction);
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.BRIDGE_UNINITIALIZED);
            return;
        }
        if (!hardwareMaxCurrentKey.isBlank()) {
            ensureDynamicChannels(Set.of(CHANNEL_HARDWARE_MAX_CURRENT));
        }
        updateProperty(PROPERTY_UNIQUE_ID, uniqueConnectorId(parent.getChargePointId(), connectorId));
        updateStatus(ThingStatus.UNKNOWN);
        parent.registerConnector(connectorId, this);
        recoverTransaction(parent, run);
        forgetTransactionChannel(run, hadTransaction);
        startPolling();
        if (parent.isReady()) {
            requestStatus();
            onChargePointReady();
        }
    }

    boolean sendsChargePointMax(int connectorId) {
        synchronized (lock) {
            return chargePointMax && this.connectorId == connectorId;
        }
    }

    /** @return the item metering {@code connectorId} while this handler serves it, else null */
    OcppChargePointHandler.@Nullable ExternalMeter externalMeter(int connectorId) {
        synchronized (lock) {
            if (this.connectorId != connectorId || externalEnergyItem.isBlank()) {
                return null;
            }
            return new OcppChargePointHandler.ExternalMeter(externalEnergyItem, externalMeterType.startsWith("power"),
                    externalMeterType.contains("kw"));
        }
    }

    private void recoverTransaction(OcppChargePointHandler parent, long run) {
        Integer open = parent.recoverTransactionId(connectorId);
        if (open == null) {
            return;
        }
        String remoteId = parent.recoverRemoteId(open);
        Integer start = parent.recoverMeterStart(open);
        boolean recovered = inRun(run, () -> {
            // A start routed here since registerConnector is newer than what the store held when it was read, and
            // a stop routed meanwhile closed what it held.
            if (transaction != null || open.equals(closedTransaction)) {
                return false;
            }
            ForgottenTransaction late = forgotten;
            if (late != null && late.transactionId() == open) {
                forgotten = null;
            }
            transaction = new OpenTransaction(open, remoteId, start, true, false, null);
            if (start != null) {
                publish(run, CHANNEL_METER_START, new QuantityType<>(start, Units.WATT_HOUR));
            }
            publish(run, CHANNEL_TRANSACTION_ID, new DecimalType(open));
            return true;
        });
        if (recovered) {
            logger.debug("Recovered open transaction {} on connector {} after restart", open, connectorId);
        }
    }

    /** The old run's transaction stays on the channel when the store gives the new run the same one. */
    private void forgetTransactionChannel(long run, boolean hadTransaction) {
        if (hadTransaction) {
            inRun(run, () -> {
                if (transaction == null) {
                    publish(run, CHANNEL_TRANSACTION_ID, UnDefType.UNDEF);
                }
                return true;
            });
        }
    }

    private void startPolling() {
        synchronized (lock) {
            cancel(pollTask);
            pollTask = null;
            if (!disposed && refreshInterval > 0) {
                pollTask = pollScheduler.scheduleWithFixedDelay(this::pollMeterValues, refreshInterval, refreshInterval,
                        TimeUnit.SECONDS);
            }
        }
    }

    /** Every server counts its own transactions, so the same number is another charge there. */
    private void adoptServer(@Nullable OcppChargePointHandler parent) {
        ThingUID newServerUID = parent == null ? null : parent.getServerUID();
        if (newServerUID == null) {
            return;
        }
        synchronized (published) {
            synchronized (lock) {
                if (serverUID != null && !newServerUID.equals(serverUID)) {
                    pendingStop.set(null);
                    forgotten = null;
                }
                serverUID = newServerUID;
            }
        }
    }

    @Override
    public void bridgeStatusChanged(ThingStatusInfo bridgeStatusInfo) {
        // A charge point moved to another server re-initialises alone; its connectors only hear of it here.
        adoptServer(chargePointHandler());
        // Not super: re-register with the charge point; stop polling when offline.
        if (bridgeStatusInfo.getStatus() == ThingStatus.ONLINE) {
            boolean registered = false;
            while (!registered) {
                int outlet = outlet();
                OcppChargePointHandler parent = chargePointHandler();
                if (parent == null) {
                    return;
                }
                synchronized (lock) {
                    if (disposed) {
                        return;
                    }
                    // Else the Thing moved meanwhile, and this may be the charge point it left.
                    if (outlet == outletGeneration) {
                        this.chargePoint = parent;
                        // Under the lock, so a dispose() that follows unregisters what this registers.
                        parent.registerConnector(connectorId, this);
                        keepLimitWhereItServes();
                        registered = true;
                    }
                }
            }
            if (getThing().getStatus() != ThingStatus.ONLINE) {
                updateStatus(ThingStatus.UNKNOWN);
            }
            startPolling();
        } else {
            synchronized (lock) {
                if (disposed) {
                    return;
                }
                cancel(pollTask);
                cancel(stuckTask);
                if (pendingFlush != null) {
                    limitDeferred = true;
                }
                cancel(pendingFlush);
                pollTask = null;
                stuckTask = null;
                pendingFlush = null;
            }
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.BRIDGE_OFFLINE);
        }
    }

    @Override
    public void dispose() {
        OcppChargePointHandler parent;
        synchronized (published) {
            synchronized (lock) {
                // First, so nothing still running for this run can schedule or settle after the cancels below.
                lifecycle++;
                disposed = true;
                // A limit that has not landed, or that lapses with its TxProfile, goes out again from the next run.
                if (pendingFlush != null || profileGeneration > lastPublishedGeneration || limitHeldByTxProfile) {
                    limitDeferred = true;
                }
                profileGeneration++;
                lastPublishedGeneration = profileGeneration;
                cancel(stuckTask);
                cancel(pendingFlush);
                cancel(profileRetryTask);
                cancel(pollTask);
                cancel(remoteStartRetryTask);
                stuckTask = null;
                pendingFlush = null;
                profileRetryTask = null;
                remoteStartRetryTask = null;
                pollTask = null;
                parent = chargePoint;
                chargePoint = null;
            }
            published.clear();
            pendingPoll = null;
        }
        pendingStartTag = null;
        if (parent != null) {
            parent.unregisterConnector(connectorId, this);
        }
    }

    /** Runs {@code action} under the cache lock only while {@code run} is current, so a re-initialise waits for it. */
    private boolean inRun(long run, BooleanSupplier action) {
        synchronized (published) {
            return run == lifecycle && action.getAsBoolean();
        }
    }

    /**
     * @return the outlet to deliver a message of {@code sender} for {@code connectorId} to, else
     *         {@link #NOT_SERVING}; connector 1 of another charger is another outlet
     */
    int outletServing(int connectorId, OcppChargePointHandler sender) {
        synchronized (lock) {
            return !disposed && this.connectorId == connectorId && sender.equals(chargePoint) ? outletGeneration
                    : NOT_SERVING;
        }
    }

    /**
     * @return the current run if this handler still serves {@code outlet}, else {@link #NOT_SERVING}; a message is
     *         applied only under the run this returns when it is delivered, so one for an outlet the Thing has left is
     *         dropped while a re-initialise on the same outlet still gets it
     */
    long runAt(int outlet) {
        synchronized (published) {
            return !disposed && outlet == outletGeneration ? lifecycle : NOT_SERVING;
        }
    }

    private @Nullable OcppChargePointHandler chargePointHandler() {
        Bridge bridge = getBridge();
        if (bridge == null) {
            return null;
        }
        BridgeHandler handler = bridge.getHandler();
        return handler instanceof OcppChargePointHandler chargePointHandler ? chargePointHandler : null;
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        if (command instanceof RefreshType) {
            // Answered from what the channel last reported: core refreshes every linked channel at once, so
            // asking the charger would cost one TriggerMessage per channel.
            synchronized (published) {
                State last = published.get(channelUID.getId());
                if (last != null) {
                    updateState(channelUID.getId(), last);
                }
            }
            return;
        }
        long started = lifecycle;
        int outlet = outlet();
        switch (channelUID.getId()) {
            case CHANNEL_CHARGE_LIMIT:
                Double limit = toAmps(command);
                // charge-limit and power-limit are mutually exclusive; the last one commanded wins.
                if (limit != null && record(outlet, () -> {
                    currentLimitAmps = Math.max(0, limit);
                    powerLimitWatts = Double.NaN;
                    limitChanged();
                }) && !paused) {
                    applyCommandedLimit(outlet);
                }
                break;
            case CHANNEL_POWER_LIMIT:
                Double powerWatts = toWatts(command);
                if (powerWatts != null && record(outlet, () -> {
                    powerLimitWatts = Math.max(0, powerWatts);
                    limitChanged();
                }) && !paused) {
                    applyCommandedLimit(outlet);
                }
                break;
            case CHANNEL_CLEAR_LIMIT:
                if (command == OnOffType.ON) {
                    if (record(outlet, () -> {
                        currentLimitAmps = Double.NaN;
                        powerLimitWatts = Double.NaN;
                        limitChanged();
                    }) && !paused) {
                        applyCommandedLimit(outlet);
                    }
                    publish(started, CHANNEL_CLEAR_LIMIT, OnOffType.OFF);
                }
                break;
            case CHANNEL_NUMBER_PHASES:
                Integer phaseCount = toPhaseCount(command);
                if (phaseCount != null && record(outlet, () -> {
                    numberPhasesRequested = phaseCount;
                    phasesKnown = true;
                    if (!Double.isNaN(currentLimitAmps) || !Double.isNaN(powerLimitWatts)) {
                        rememberLimit();
                    }
                })) {
                    if (paused) {
                        break;
                    }
                    if (Double.isNaN(currentLimitAmps) && Double.isNaN(powerLimitWatts)) {
                        // The phase count travels in a charging profile, and without a limit there is none to send;
                        // a clear would drop the request rather than carry it.
                        logger.debug("Connector {}: number-phases {} goes out with the next charge-limit or "
                                + "power-limit", connectorId, phaseCount);
                        if (phaseCount == 0) {
                            publish(started, CHANNEL_NUMBER_PHASES, new DecimalType(0));
                        }
                    } else {
                        applyCommandedLimit(outlet);
                    }
                }
                break;
            case CHANNEL_PAUSE:
                // Recording a pause that never went out would leave the three limits above gated behind it for good,
                // since only a pause OFF command clears the flag.
                if (command instanceof OnOffType onOff && !smartChargingUnsupported() && record(outlet, () -> {
                    recallLimit();
                    paused = onOff == OnOffType.ON;
                })) {
                    applyCommandedLimit(outlet);
                }
                break;
            case CHANNEL_ID_TAG:
                if (command instanceof StringType tag && !tag.toString().isBlank()) {
                    pendingStartTag = tag.toString().trim();
                    publishStartTag(started);
                }
                break;
            case CHANNEL_CHARGING:
                if (command instanceof OnOffType onOff) {
                    if (onOff == OnOffType.ON) {
                        remoteStart(outlet);
                    } else {
                        remoteStop(outlet);
                    }
                }
                break;
            case CHANNEL_AVAILABILITY:
                if (command instanceof OnOffType onOff) {
                    changeAvailability(onOff == OnOffType.ON, outlet);
                }
                break;
            case CHANNEL_UNLOCK:
                if (command == OnOffType.ON) {
                    dispatchIfReady(commands().unlock(connectorId), "UnlockConnector", outlet);
                    publish(started, CHANNEL_UNLOCK, OnOffType.OFF);
                }
                break;
            case CHANNEL_HARDWARE_MAX_CURRENT:
                changeHardwareMaxCurrent(command, outlet);
                break;
            default:
                break;
        }
    }

    private int outlet() {
        // Not while a move is halfway, when the connectorId is still that of the previous outlet.
        synchronized (lock) {
            return outletGeneration;
        }
    }

    /** @return false when the Thing has moved on from the outlet the command was given for */
    private boolean record(int outlet, Runnable change) {
        synchronized (lock) {
            if (outlet != outletGeneration) {
                return false;
            }
            change.run();
            return true;
        }
    }

    /** Called under the lock for every limit asked for, sent or not: one set during a pause is due when it ends. */
    private void limitChanged() {
        if (sendsCap() && isStop()) {
            // Refused in this mode, so the cap in force stays the one to go back to.
            return;
        }
        limitKnown = true;
        rememberLimit();
    }

    /** The limit is kept per server and charge point, and either can have changed since it was given. */
    private void keepLimitWhereItServes() {
        if (limitKnown) {
            rememberLimit();
        }
    }

    private void rememberLimit() {
        OcppChargePointHandler cp = chargePoint;
        if (cp == null) {
            return;
        }
        boolean inWatts = !Double.isNaN(powerLimitWatts);
        double limit = inWatts ? powerLimitWatts : currentLimitAmps;
        cp.rememberLimit(connectorId, Double.isNaN(limit) ? null
                : (inWatts ? LIMIT_IN_WATTS : LIMIT_IN_AMPS) + limit + ";" + numberPhasesRequested);
    }

    /**
     * The charger keeps its limit over a restart of openHAB while this handler starts without one. A pause takes the
     * place of that limit, and a resume that knows none would lift the cap. Called under the lock.
     */
    private void recallLimit() {
        OcppChargePointHandler cp = chargePoint;
        if (cp == null || limitKnown || !Double.isNaN(currentLimitAmps) || !Double.isNaN(powerLimitWatts)) {
            return;
        }
        if (startLimit >= 0 && transaction == null) {
            currentLimitAmps = startLimit;
            limitChanged();
            return;
        }
        Matcher stored = STORED_LIMIT.matcher(Objects.requireNonNullElse(cp.rememberedLimit(connectorId), ""));
        if (!stored.matches()) {
            return;
        }
        double limit = Double.parseDouble(stored.group(2));
        if (LIMIT_IN_WATTS.equals(stored.group(1))) {
            powerLimitWatts = limit;
        } else {
            currentLimitAmps = limit;
        }
        if (!phasesKnown) {
            // The same number of amps or watts means another limit on another number of phases.
            numberPhasesRequested = Integer.parseInt(stored.group(3));
        }
        limitChanged();
    }

    private void applyCommandedLimit(int outlet) {
        applyLimit(CURRENT_RUN, outlet);
    }

    private void applyLimit(long run) {
        applyLimit(run, outletGeneration);
    }

    private void applyLimit(long run, int outlet) {
        if (smartChargingUnsupported()) {
            return;
        }
        if (!isReadyToSend()) {
            synchronized (lock) {
                if (outlet == outletGeneration && (disposed || run == CURRENT_RUN || run == lifecycle)) {
                    limitDeferred = true;
                    // An older limit still on its way is no longer the newest, so landing it leaves this one waiting.
                    profileGeneration++;
                }
            }
            // Ready by now: onChargePointReady() may have looked before the note above, and no other call follows.
            if (!isReadyToSend() || !limitDeferred) {
                return;
            }
        }
        coalesceProfile(run, outlet);
    }

    private boolean smartChargingUnsupported() {
        if (smartChargingObservedUnsupported) {
            return true;
        }
        if (disableSmartCharging) {
            return true;
        }
        OcppChargePointHandler cp = chargePoint;
        if (cp == null || !Boolean.FALSE.equals(cp.getCapabilities().supportsSmartCharging().orElse(null))) {
            return false;
        }
        warnSmartChargingOff("does not support OCPP SmartCharging");
        return true;
    }

    private boolean isCurrent(ProfileClaim claim) {
        synchronized (lock) {
            return claim.generation() > lastPublishedGeneration;
        }
    }

    /** Called under the cache lock for a current run. */
    private boolean observeSmartChargingUnsupported(long started) {
        synchronized (lock) {
            if (smartChargingObservedUnsupported) {
                return false;
            }
            smartChargingObservedUnsupported = true;
            // A profile coalesced before the latch armed is still due to flush, and it may be the pause.
            cancel(pendingFlush);
            pendingFlush = null;
            // Outranks every profile still in flight, so a late Accepted cannot publish a limit back over
            // the UNDEF below.
            lastPublishedGeneration = profileGeneration;
            // The pause channel goes UNDEF below, so the flag goes with it: left set it would gate
            // charge-limit, power-limit and number-phases with nothing on screen to explain why.
            paused = false;
        }
        // REFRESH answers from what was last reported, so leaving the accepted values there would have the
        // channels claim a limit the binding no longer maintains.
        publish(started, CHANNEL_CHARGE_LIMIT, UnDefType.UNDEF);
        publish(started, CHANNEL_POWER_LIMIT, UnDefType.UNDEF);
        publish(started, CHANNEL_NUMBER_PHASES, UnDefType.UNDEF);
        publish(started, CHANNEL_PAUSE, UnDefType.UNDEF);
        return true;
    }

    private void warnSmartChargingOff(String reason) {
        if (smartChargingUnsupportedLogged) {
            return;
        }
        smartChargingUnsupportedLogged = true;
        logger.warn(
                "Charger {} connector {} {}; charge-limit, power-limit, number-phases and pause have no "
                        + "effect and are not sent (some chargers stop charging on a profile)",
                chargePointId(), connectorId, reason);
    }

    private String chargePointId() {
        OcppChargePointHandler cp = chargePoint;
        return cp != null ? cp.getChargePointId() : "?";
    }

    /**
     * A genuine BootNotification: re-probe a charger that refused profiles, so firmware that has since gained
     * SmartCharging is tried again. A charger that only drops and reopens its socket does not reach here.
     */
    public void onChargerBooted() {
        smartChargingObservedUnsupported = false;
        smartChargingUnsupportedLogged = false;
        phaseCountRefused = false;
        compositeReadFailures.set(0);
        storedDefault = null;
        rememberedStopUnchecked = true;
        long run;
        boolean resend = false;
        synchronized (published) {
            run = lifecycle;
            bareStatus = null;
            heldStatus = null;
            if (transaction != null && commands().rebootEndsTransactions()) {
                sentPastReboot = false;
                rebooted = true;
                if (limitHeldByTxProfile) {
                    limitHeldByTxProfile = false;
                    limitDeferred = true;
                    // A charger that booted on a session already in use raises no further ready event.
                    resend = isReadyToSend();
                }
            }
        }
        if (resend) {
            applyLimit(run);
        }
    }

    /** A limit released before the charger reported its units may have gone out in one it rejects. */
    public void onCapabilitiesRead() {
        long run = lifecycle;
        ChargingRateUnitType unit = lastWireUnit;
        OcppChargePointHandler cp = chargePoint;
        if (unit == null || cp == null) {
            return;
        }
        ChargerCapabilities caps = cp.getCapabilities();
        Optional<Boolean> allowed = unit == ChargingRateUnitType.W ? caps.allowsPowerUnit() : caps.allowsCurrentUnit();
        if (Boolean.FALSE.equals(allowed.orElse(null))) {
            applyLimit(run);
        }
    }

    public void onChargePointReady() {
        long run = lifecycle;
        boolean send = inRun(run, () -> {
            boolean due;
            synchronized (lock) {
                profileRetries = 0;
                due = limitDeferred;
                limitDeferred = false;
            }
            if (startLimit >= 0 && transaction == null && !paused && Double.isNaN(currentLimitAmps)
                    && Double.isNaN(powerLimitWatts)) {
                // Nothing of this run's own yet, so the charger starts out where every charge is meant to.
                restartAtStartLimit();
                due = true;
            }
            return due;
        });
        if (send) {
            applyLimit(run);
        }
        dropRememberedStop(run);
        sendPendingStop();
    }

    /**
     * A 0 A profile stops a charge, and a TxDefaultProfile outlives the runtime that wrote it. So a session
     * that ended stopped leaves the charger holding a stop, openHAB restarts knowing nothing about it, and
     * every charge after that is suspended with nothing on screen to explain it — a rule that only writes on
     * change never lifts it. Whether what was left behind was a stop is kept in a Thing property, so the next
     * run can tell a stop from a cap: a stop is dropped and the limit it covered set again,
     * and a cap is left exactly where it is.
     */
    private void dropRememberedStop(long run) {
        if (!isReadyToSend() || smartChargingUnsupported()) {
            return;
        }
        int target;
        int outlet;
        synchronized (published) {
            if (run != lifecycle || !rememberedStopUnchecked) {
                return;
            }
            rememberedStopUnchecked = false;
            target = connectorId;
            outlet = outletGeneration;
            // This run has an intent of its own, and sending it already overwrote whatever was there.
            if (overwritesRememberedStop() || !isRememberedStop()) {
                return;
            }
            OcppChargePointHandler cp = chargePoint;
            if (cp != null && cp.holdsLimitOfAnother(target, getThing().getUID())) {
                // Overwritten while this Thing served another outlet; releasing it would lift that Thing's limit.
                rememberPersistedStop(outletKey(), false);
                return;
            }
        }
        OcppCommands commands = commands();
        OcppChargePointHandler releasing = chargePoint;
        dispatch(commands.clearDefaultChargingProfile(target), "ClearChargingProfile[remembered-stop]",
                () -> outlet == outletGeneration && !overwritesRememberedStop()).whenComplete((confirmation, ex) -> {
                    boolean released = ex == null && commands.isAccepted(confirmation);
                    if (released && releasing != null) {
                        releasing.defaultProfileWritten(target, getThing().getUID(), false);
                    }
                    boolean limitRecalled = false;
                    synchronized (published) {
                        if (outlet != outletGeneration) {
                            return;
                        }
                        if (released && disposed) {
                            // Being edited: the next run releases once more, and can then set the limit again.
                            rememberedStopUnchecked = true;
                            return;
                        }
                        if (released && !sendsCap() && !overwritesRememberedStop()) {
                            storedDefault = null;
                            limitRecalled = recallNonZeroLimit();
                            // Items restored from persistence may still say paused; a rule that only writes on
                            // change would then never send the pause it still wants.
                            publish(lifecycle, CHANNEL_CHARGE_LIMIT, UnDefType.UNDEF);
                            publish(lifecycle, CHANNEL_POWER_LIMIT, UnDefType.UNDEF);
                            publish(lifecycle, CHANNEL_PAUSE, OnOffType.OFF);
                        } else if (ex != null) {
                            // Worth another attempt on the next reconnect: until it lands the stop still binds.
                            rememberedStopUnchecked = true;
                        }
                        if (released) {
                            logger.info("Connector {} released a 0 A charging profile left by an earlier run; "
                                    + "it would have suspended every charge", target);
                            rememberPersistedStop(outletKey(), false);
                        }
                    }
                    if (limitRecalled) {
                        applyCommandedLimit(outlet);
                    }
                });
    }

    /** Released only after the clear: a charger that refuses the limit must not be left with the stop. */
    private boolean recallNonZeroLimit() {
        synchronized (lock) {
            if (hasOwnLimit()) {
                return false;
            }
            recallLimit();
            if (isStop()) {
                currentLimitAmps = Double.NaN;
                powerLimitWatts = Double.NaN;
            }
            limitChanged();
            return hasOwnLimit();
        }
    }

    /** Whether the limit asked for goes out as 0 after rounding. */
    private boolean isStop() {
        int conversionPhases = numberPhasesRequested > 0 ? numberPhasesRequested : phases;
        double amps = Double.isNaN(powerLimitWatts) ? currentLimitAmps
                : Math.floor(powerLimitWatts / (nominalVoltage * conversionPhases) * 10) / 10;
        return ChargingProfileBuilder.wireLimit(amps) == 0;
    }

    /** Takes no lock, as it is also asked while the queue is held. */
    private boolean overwritesRememberedStop() {
        return hasOwnLimit() && (paused || !limitRefused) && !sendsCap();
    }

    private boolean hasOwnLimit() {
        return paused || !Double.isNaN(currentLimitAmps) || !Double.isNaN(powerLimitWatts);
    }

    private boolean isRememberedStop() {
        return rememberedStops().contains(outletKey());
    }

    /** The charge point is named too, as connector 1 of another charger is another outlet. */
    private String outletKey() {
        synchronized (lock) {
            return chargePointUID + "#" + connectorId;
        }
    }

    /** @return the outlets that still hold a stop this Thing wrote; a plain "true" of an earlier version is this one */
    private Set<String> rememberedStops() {
        Set<String> outlets = new LinkedHashSet<>(stopOutlets);
        String stored = getThing().getProperties().get(PROPERTY_PERSISTED_STOP);
        if (stored != null && !stored.isBlank()) {
            for (String outlet : stored.split(",")) {
                outlets.add("true".equals(outlet) ? outletKey() : outlet);
            }
        }
        return outlets;
    }

    /**
     * Only whether a stop is persisted is worth remembering, not the value. A property update puts the Thing
     * through the registry, and on a connector that always writes the default profile every solar ramp step
     * would go through it; a stop arrives and leaves rarely, so only the transition is written.
     */
    private void rememberPersistedStop(String outlet, boolean stop) {
        synchronized (published) {
            Set<String> outlets = rememberedStops();
            if (stop ? outlets.add(outlet) : outlets.remove(outlet)) {
                stopOutlets = Set.copyOf(outlets);
                updateProperty(PROPERTY_PERSISTED_STOP, outlets.isEmpty() ? null : String.join(",", outlets));
            }
        }
    }

    private void keepRememberedStops(Set<String> outlets) {
        stopOutlets = Set.copyOf(outlets);
        if (!outlets.isEmpty()) {
            updateProperty(PROPERTY_PERSISTED_STOP, String.join(",", outlets));
        }
    }

    /**
     * The charger took the profile although the run or the outlet it was for is over. Answers arrive in order, so it is
     * what the outlet holds, and a stop in it is still to be released: the check may have run before it was known.
     */
    private void rememberStopLeftBehind(ProfileClaim claim) {
        synchronized (published) {
            rememberPersistedStop(claim.outlet(), claim.wireValue() == 0);
            rememberedStopUnchecked = true;
        }
    }

    private OcppCommands commands() {
        OcppChargePointHandler cp = chargePoint;
        return cp == null ? FALLBACK_COMMANDS : cp.commands();
    }

    /** The cap mode is 1.6 only: a 2.0.1 charger gets the ordinary profiles, which also stop a charge. */
    private boolean sendsCap() {
        if (!chargePointMax || commands().supportsChargePointMax()) {
            return chargePointMax;
        }
        if (!capUnsupportedLogged) {
            capUnsupportedLogged = true;
            logger.info("Connector {}: profilePurpose ChargePointMaxProfile applies to OCPP 1.6 only; this charger is "
                    + "on 2.0.1 and gets its limit as auto sends it", connectorId);
        }
        return false;
    }

    private boolean isReadyToSend() {
        OcppChargePointHandler cp = chargePoint;
        return cp != null && cp.isReady();
    }

    private void coalesceProfile(long run, int outlet) {
        ProfileClaim claim = null;
        synchronized (lock) {
            if (outlet != outletGeneration) {
                return;
            }
            if (disposed) {
                limitDeferred = true;
                return;
            }
            if (run != CURRENT_RUN && run != lifecycle) {
                return;
            }
            long owner = lifecycle;
            long elapsed = System.currentTimeMillis() - lastProfileSentAt;
            if (profileMinIntervalMs <= 0 || elapsed >= profileMinIntervalMs) {
                claim = claimSend();
            } else if (pendingFlush == null) {
                AtomicReference<@Nullable ScheduledFuture<?>> self = new AtomicReference<>();
                ScheduledFuture<?> flush = scheduler.schedule(() -> flushProfile(owner, self.get()),
                        profileMinIntervalMs - elapsed, TimeUnit.MILLISECONDS);
                self.set(flush);
                pendingFlush = flush;
            }
        }
        if (claim != null) {
            sendProfile(claim);
        }
    }

    private void flushProfile(long run, @Nullable ScheduledFuture<?> self) {
        ProfileClaim claim;
        synchronized (lock) {
            if (run != lifecycle) {
                if (Objects.equals(pendingFlush, self)) {
                    pendingFlush = null;
                }
                return;
            }
            claim = claimSend();
        }
        sendProfile(claim);
    }

    private ProfileClaim claimSend() {
        cancel(pendingFlush);
        pendingFlush = null;
        limitDeferred = false;
        limitRefused = false;
        lastProfileSentAt = System.currentTimeMillis();
        profileGeneration++;
        double amps = paused ? 0.0 : currentLimitAmps;
        double watts = powerLimitWatts;
        OcppChargePointHandler cp = chargePoint;
        ChargerCapabilities caps = cp != null ? cp.getCapabilities() : ChargerCapabilities.unknown();
        Optional<Boolean> powerUnit = caps.allowsPowerUnit();
        Optional<Boolean> currentUnit = caps.allowsCurrentUnit();
        boolean allowsPower = powerUnit.isEmpty() || powerUnit.get();
        boolean allowsCurrent = currentUnit.isEmpty() || currentUnit.get();
        Integer numberPhases = numberPhasesRequested > 0 && !phaseCountRefused ? numberPhasesRequested : null;
        int conversionPhases = numberPhasesRequested > 0 ? numberPhasesRequested : phases;
        if (numberPhases != null && Boolean.FALSE.equals(caps.phaseSwitchSupported().orElse(null))
                && !phaseSwitchWarningLogged) {
            phaseSwitchWarningLogged = true;
            logger.warn(
                    "Charger {} connector {} does not advertise phase switching (ConnectorSwitch3to1PhaseSupported); "
                            + "the requested {}-phase setting may be ignored",
                    cp != null ? cp.getChargePointId() : "?", connectorId, numberPhases);
        }
        boolean powerSourced = !Double.isNaN(watts) && !paused;
        ChargingRateUnitType wireUnit;
        double wireValue;
        if (powerSourced && allowsPower) {
            wireUnit = ChargingRateUnitType.W;
            wireValue = watts;
        } else if (powerSourced) {
            // Rounded down: a cap converted up would let the car draw past the power it was given.
            wireUnit = ChargingRateUnitType.A;
            wireValue = Math.floor(watts / (nominalVoltage * conversionPhases) * 10) / 10;
        } else if (!allowsCurrent && allowsPower) {
            wireUnit = ChargingRateUnitType.W;
            wireValue = amps * nominalVoltage * conversionPhases;
        } else {
            wireUnit = ChargingRateUnitType.A;
            wireValue = amps;
        }
        // Rounded here too, so a limit that goes out as 0 also counts as a stop.
        wireValue = ChargingProfileBuilder.wireLimit(wireValue);
        lastWireUnit = !paused && Double.isNaN(wireValue) ? null : wireUnit;
        boolean cap = sendsCap();
        // A TxProfile that names a transaction the reboot ended is refused, so it goes out as the default.
        OpenTransaction running = transaction;
        // Written before rebooted is read, so an update that clears it in between sees this and sends again.
        sentPastReboot = running != null;
        boolean ended = rebooted;
        sentPastReboot = running != null && ended;
        OpenTransaction open = ended ? null : running;
        if (open != null && !forceTxDefaultProfile && !cap) {
            limitHeldByTxProfile = true;
        }
        return new ProfileClaim(lifecycle, profileGeneration, outletGeneration, outletKey(), connectorId,
                open == null ? null : open.id(), open == null ? null : open.remoteId(), forceTxDefaultProfile, cap,
                wireUnit, wireValue, currentLimitAmps, watts, powerSourced, numberPhases, paused);
    }

    private boolean claimPublication(ProfileClaim claim) {
        synchronized (lock) {
            if (claim.generation() <= lastPublishedGeneration) {
                return false;
            }
            lastPublishedGeneration = claim.generation();
            return true;
        }
    }

    private void sendProfile(ProfileClaim claim) {
        if (smartChargingUnsupported()) {
            // The gate belongs here as well as in applyLimit(): a coalesced flush reaches the wire without
            // passing through applyLimit() at all.
            return;
        }
        if (claim.chargePointMax()) {
            OcppChargePointHandler cp = chargePoint;
            int holder = cp != null ? cp.otherChargePointMaxConnector(claim.connectorId()) : 0;
            if (holder != 0) {
                refuseSecondCap(claim, holder);
                return;
            }
        }
        if (claim.chargePointMax() && claim.wireValue() == 0) {
            refuseStop(claim);
        } else if (!claim.paused() && Double.isNaN(claim.wireValue())) {
            clearProfile(claim);
        } else {
            writeUnlessAlreadyApplied(claim);
        }
    }

    /**
     * A default profile is written into the charger's persistent storage, so a repeat of the one it last accepted
     * is read back first and skipped when the charger confirms it. Anything short of that is written.
     */
    private void writeUnlessAlreadyApplied(ProfileClaim claim) {
        OcppCommands commands = commands();
        boolean inWatts = claim.wireUnit() == ChargingRateUnitType.W;
        eu.chargetime.ocpp.model.Request read = claim.persists()
                && compositeReadFailures.get() < COMPOSITE_READ_FAILURE_LIMIT
                && StoredDefault.of(claim).equals(storedDefault)
                        ? commands.readCompositeSchedule(claim.connectorId(), inWatts)
                        : null;
        if (read == null) {
            setProfile(claim);
            return;
        }
        dispatch(read, "GetCompositeSchedule", () -> claim.lifecycle() == lifecycle)
                .whenComplete((confirmation, ex) -> {
                    OcppCommands.AppliedLimit applied = ex == null ? commands.appliedLimitOf(confirmation, inWatts)
                            : null;
                    // The outbound queue runs in order, so a newer claim reads after this one's write and decides
                    // itself.
                    boolean write = inRun(claim.lifecycle(), () -> {
                        if (!isNewest(claim)) {
                            return false;
                        }
                        if (applied != null) {
                            compositeReadFailures.set(0);
                        } else if (ex != null && unsupportedFeatureError(ex) != null) {
                            compositeReadFailures.set(COMPOSITE_READ_FAILURE_LIMIT);
                        } else {
                            compositeReadFailures.incrementAndGet();
                        }
                        if (applied != null && claim.persists() && StoredDefault.of(claim).equals(storedDefault)
                                && alreadyApplied(applied, claim)) {
                            logger.debug("Connector {} already applies {} {}; default profile not rewritten",
                                    claim.connectorId(), claim.wireValue(), claim.wireUnit());
                            if (landAccepted(claim, false) && !claim.chargePointMax()) {
                                rememberPersistedStop(claim.outlet(), claim.wireValue() == 0);
                            }
                            return false;
                        }
                        return true;
                    });
                    if (write) {
                        setProfile(claim);
                    }
                });
    }

    private record StoredDefault(ChargingRateUnitType unit, double value, @Nullable Integer numberPhases) {
        static StoredDefault of(ProfileClaim claim) {
            return new StoredDefault(claim.wireUnit(), claim.wireValue(), claim.numberPhases());
        }
    }

    /**
     * OCPP 1.6 carries one decimal, and an unstated phase count means three. The phase count is compared only when
     * the claim sets one: a single-phase charger reports 1 for a profile that never named a count.
     */
    private static boolean alreadyApplied(OcppCommands.AppliedLimit applied, ProfileClaim claim) {
        if (Math.abs(applied.limit() - claim.wireValue()) >= 0.05) {
            return false;
        }
        Integer reported = applied.numberPhases();
        Integer requested = claim.numberPhases();
        return requested == null || requested == (reported == null ? 3 : reported);
    }

    private boolean isNewest(ProfileClaim claim) {
        synchronized (lock) {
            return claim.generation() == profileGeneration;
        }
    }

    private void setProfile(ProfileClaim claim) {
        OcppCommands commands = commands();
        Integer requestedPhases = claim.numberPhases();
        boolean persists = claim.persists();
        if (persists) {
            // Unknown until this write is accepted: one that times out may still have been applied.
            storedDefault = null;
        }
        // Only a refusal of the plainest profile says the charger lacks SmartCharging: a TxProfile, a limit in
        // watts or a phase count can each be refused on their own by a charger that takes a current default.
        // The library puts three phases on a period that names none, so 3 is the plain form too.
        boolean plain = persists && !claim.chargePointMax() && claim.wireUnit() == ChargingRateUnitType.A
                && (requestedPhases == null || requestedPhases == 3);
        OcppChargePointHandler cp = chargePoint;
        AtomicBoolean sent = new AtomicBoolean();
        dispatch(commands.setChargingProfile(claim.connectorId(), claim.wireValue(),
                claim.wireUnit() == ChargingRateUnitType.W, requestedPhases == null ? 0 : requestedPhases,
                claim.forceTxDefault(), claim.transactionId(), claim.remoteTransactionId(), claim.chargePointMax()),
                "SetChargingProfile", () -> {
                    sent.set(claim.lifecycle() == lifecycle);
                    return sent.get();
                }).whenComplete((confirmation, ex) -> {
                    if (ex == null && commands.isAccepted(confirmation)) {
                        if (cp != null && persists && !claim.chargePointMax()) {
                            cp.defaultProfileWritten(claim.connectorId(), getThing().getUID(), claim.wireValue() == 0);
                        }
                        if (logger.isDebugEnabled()) {
                            logAppliedLimit(claim);
                        }
                        if (!inRun(claim.lifecycle(), () -> landAcceptedAndRemember(claim, persists))) {
                            if (persists && !claim.chargePointMax()) {
                                rememberStopLeftBehind(claim);
                                dropRememberedStop(lifecycle);
                            }
                            logger.debug("Stale SetChargingProfile confirmation on connector {} ignored", connectorId);
                        }
                    } else if (ex == null) {
                        if (commands.isFeatureUnsupported(confirmation)) {
                            onRefusedAsUnsupported(claim, plain, "NotSupported");
                        } else {
                            logger.debug("SetChargingProfile on connector {} not accepted: {}", connectorId,
                                    confirmation);
                            releaseStopBehindRefusal(claim);
                        }
                    } else {
                        String errorCode = unsupportedFeatureError(ex);
                        if (errorCode != null) {
                            onRefusedAsUnsupported(claim, plain, "CALL ERROR " + errorCode);
                        } else {
                            boolean mayHoldStop = sent.get() && persists && !claim.chargePointMax()
                                    && claim.wireValue() == 0 && !isCallError(ex);
                            if (mayHoldStop) {
                                // Only its answer was lost. Noted now, as a move may come before the retry.
                                if (cp != null) {
                                    cp.defaultProfileWritten(claim.connectorId(), getThing().getUID(), true);
                                }
                                synchronized (lock) {
                                    defaultSetHere |= claim.outletGeneration() == outletGeneration;
                                }
                                rememberStopLeftBehind(claim);
                            }
                            if (inRun(claim.lifecycle(), () -> deferAndRetry(claim))) {
                                return;
                            }
                            if (mayHoldStop) {
                                dropRememberedStop(lifecycle);
                            }
                            logger.debug("Stale SetChargingProfile failure on connector {} ignored", connectorId);
                        }
                    }
                });
    }

    /**
     * "Accepted" means stored, not applied: at DEBUG, read the composite schedule back and say what the charger
     * applies now (an EN+ charger on firmware V1.10.311 accepted a 0 A TxDefaultProfile and charged on at 16 A).
     */
    private void logAppliedLimit(ProfileClaim claim) {
        OcppCommands commands = commands();
        boolean inWatts = claim.wireUnit() == ChargingRateUnitType.W;
        eu.chargetime.ocpp.model.Request read = commands.readCompositeSchedule(claim.connectorId(), inWatts);
        if (read == null) {
            return;
        }
        String purpose = claim.chargePointMax() ? PURPOSE_CHARGE_POINT_MAX : "auto";
        dispatch(read, "GetCompositeSchedule[verify]").whenComplete((confirmation, ex) -> {
            OcppCommands.AppliedLimit applied = ex == null ? commands.appliedLimitOf(confirmation, inWatts) : null;
            String now = applied != null
                    ? applied.limit() + " " + claim.wireUnit()
                            + (applied.numberPhases() == null ? "" : " on " + applied.numberPhases() + " phases")
                    : "nothing readable (" + (ex != null ? ex.getMessage() : String.valueOf(confirmation)) + ")";
            logger.debug("Connector {}: sent {} {} ({}, transaction {}); the charger's composite schedule now says {}",
                    claim.connectorId(), claim.wireValue(), claim.wireUnit(), purpose, claim.transactionId(), now);
        });
    }

    private boolean landAcceptedAndRemember(ProfileClaim claim, boolean persists) {
        if (!landAccepted(claim, persists)) {
            return false;
        }
        if (persists && !claim.chargePointMax()) {
            defaultSetHere = true;
            rememberPersistedStop(claim.outlet(), claim.wireValue() == 0);
        }
        return true;
    }

    /** Settles an accepted profile; the caller holds the cache lock and has checked the run. */
    private boolean landAccepted(ProfileClaim claim, boolean persists) {
        if (!claimPublication(claim)) {
            return false;
        }
        profileLanded(claim);
        publishAcceptedLimit(claim);
        if (persists) {
            synchronized (lock) {
                // A newer write on its way makes what the charger will hold unknown again.
                if (claim.generation() == profileGeneration) {
                    storedDefault = StoredDefault.of(claim);
                }
            }
        }
        return true;
    }

    private boolean deferAndRetry(ProfileClaim claim) {
        if (!isCurrent(claim)) {
            return false;
        }
        limitDeferred = true;
        retryProfileLater(claim.lifecycle());
        return true;
    }

    private void onRefusedAsUnsupported(ProfileClaim claim, boolean plain, String answer) {
        if (plain) {
            if (inRun(claim.lifecycle(),
                    () -> isCurrent(claim) && observeSmartChargingUnsupported(claim.lifecycle()))) {
                warnSmartChargingOff("advertised SmartCharging but answered " + answer + " to a charging profile, "
                        + "and is sent no more until it reboots or its Thing configuration is edited");
            }
        } else if (claim.numberPhases() instanceof Integer phaseCount && phaseCount != 3) {
            if (!inRun(claim.lifecycle(), () -> isCurrent(claim) && refusePhaseCount(claim))) {
                return;
            }
            // Asked once more without the phase count, so a sticky number-phases setting cannot hide a charger
            // that refuses every profile.
            logger.warn(
                    "Charger {} connector {} answered {} to a profile with numberPhases {}; the phase count "
                            + "is not sent again until the charger reboots or the Thing configuration is edited",
                    chargePointId(), connectorId, answer, claim.numberPhases());
            setProfile(claim.withoutPhases());
        } else {
            logger.debug("SetChargingProfile on connector {} answered {}; smart charging left on", connectorId, answer);
        }
    }

    private boolean refusePhaseCount(ProfileClaim claim) {
        phaseCountRefused = true;
        publish(claim.lifecycle(), CHANNEL_NUMBER_PHASES, UnDefType.UNDEF);
        return true;
    }

    /**
     * A CALL that went unanswered leaves the session up, so waiting for the next connect could hold a stale
     * limit for days. Bounded, because a charger that keeps dropping this one CALL will not answer a retry either.
     */
    private void retryProfileLater(long run) {
        synchronized (lock) {
            if (run != lifecycle || profileRetries >= PROFILE_RETRY_LIMIT || profileRetryTask != null) {
                return;
            }
            profileRetries++;
            AtomicReference<@Nullable ScheduledFuture<?>> self = new AtomicReference<>();
            ScheduledFuture<?> retry = scheduler.schedule(() -> {
                synchronized (lock) {
                    // Whatever its run, or a retry that outlived it would hold off every later one.
                    if (Objects.equals(profileRetryTask, self.get())) {
                        profileRetryTask = null;
                    }
                }
                boolean due = inRun(run, () -> {
                    synchronized (lock) {
                        if (!limitDeferred || !isReadyToSend()) {
                            return false;
                        }
                        limitDeferred = false;
                        return true;
                    }
                });
                if (due) {
                    applyLimit(run);
                }
            }, profileRetryMillis, TimeUnit.MILLISECONDS);
            self.set(retry);
            profileRetryTask = retry;
        }
    }

    private void profileLanded(ProfileClaim claim) {
        synchronized (lock) {
            profileRetries = 0;
            if (claim.generation() != profileGeneration) {
                return;
            }
            limitDeferred = false;
            cancel(profileRetryTask);
            profileRetryTask = null;
        }
    }

    /**
     * Only for a stop an earlier run left. One this run set stays: releasing it for a limit the charger refused would
     * have the car charge without any. For the same reason none is released during a charge.
     */
    private void releaseStopBehindRefusal(ProfileClaim claim) {
        if (claim.persists() && claim.wireValue() != 0 && inRun(claim.lifecycle(), () -> {
            // In one go with the check, or a newer limit claimed in between would count as refused.
            synchronized (lock) {
                if (!isNewest(claim) || defaultSetHere) {
                    return false;
                }
                if (transaction != null) {
                    // Sent again once the charge is over, where a refusal can release the stop.
                    limitHeldByTxProfile = true;
                    return false;
                }
                limitRefused = true;
                rememberedStopUnchecked = true;
                return true;
            }
        })) {
            dropRememberedStop(claim.lifecycle());
        }
    }

    static boolean isCallError(Throwable ex) {
        return ex instanceof CallErrorException || ex.getCause() instanceof CallErrorException;
    }

    /** 2.0.1 has no NotSupported charging-profile status, so a station without SmartCharging refuses this way. */
    private static @Nullable String unsupportedFeatureError(Throwable ex) {
        Throwable unwrapped = ex.getCause();
        Throwable cause = ex instanceof CompletionException && unwrapped != null ? unwrapped : ex;
        if (!(cause instanceof CallErrorException callError)) {
            return null;
        }
        String errorCode = callError.getErrorCode();
        return "NotSupported".equalsIgnoreCase(errorCode) || "NotImplemented".equalsIgnoreCase(errorCode) ? errorCode
                : null;
    }

    private void publishAcceptedLimit(ProfileClaim claim) {
        if (claim.powerSourced()) {
            publish(claim.lifecycle(), CHANNEL_POWER_LIMIT, new QuantityType<>(claim.limitWatts(), Units.WATT));
        } else {
            publish(claim.lifecycle(), CHANNEL_CHARGE_LIMIT, Double.isNaN(claim.limitAmps()) ? UnDefType.UNDEF
                    : new QuantityType<>(claim.limitAmps(), Units.AMPERE));
        }
        Integer phaseCount = claim.numberPhases();
        if (phaseCount != null) {
            publish(claim.lifecycle(), CHANNEL_NUMBER_PHASES, new DecimalType(phaseCount));
        } else if (numberPhasesRequested == 0) {
            publish(claim.lifecycle(), CHANNEL_NUMBER_PHASES, new DecimalType(0));
        }
        publish(claim.lifecycle(), CHANNEL_PAUSE, OnOffType.from(claim.paused()));
        lastAccepted = claim;
    }

    /**
     * A ChargePointMaxProfile of 0 is no stop on the chargers this mode is for: one (EN+, firmware V1.10.311)
     * answered a 0 A one by applying its own 32 A maximum and the car charged on. A pause or a 0 limit sent that
     * way would lift the cap instead of stopping the charge, so nothing is sent: the cap in force stays, the
     * channels go back to it, and the log says how to stop instead.
     */
    private void refuseStop(ProfileClaim claim) {
        inRun(claim.lifecycle(), () -> refuseStopInRun(claim));
    }

    private boolean refuseStopInRun(ProfileClaim claim) {
        if (!claimPublication(claim)) {
            return false;
        }
        String what = claim.paused() ? "pause" : "a limit of 0";
        if (!stopRefusalLogged) {
            stopRefusalLogged = true;
            logger.warn("Connector {} sends its cap as a ChargePointMaxProfile, where 0 does not stop a charge; "
                    + "{} was not sent and the last limit stays. Use the charging channel to stop and start "
                    + "the charge.", connectorId, what);
        } else {
            logger.debug("Connector {}: {} not sent as a ChargePointMaxProfile", connectorId, what);
        }
        ProfileClaim last = lastAccepted;
        paused = false;
        currentLimitAmps = last != null ? last.limitAmps() : Double.NaN;
        powerLimitWatts = last != null && last.powerSourced() ? last.limitWatts() : Double.NaN;
        if (last != null) {
            rememberLimit();
            publishAcceptedLimit(last);
        } else {
            limitKnown = false;
            publish(claim.lifecycle(), CHANNEL_CHARGE_LIMIT, UnDefType.UNDEF);
            publish(claim.lifecycle(), CHANNEL_POWER_LIMIT, UnDefType.UNDEF);
            publish(claim.lifecycle(), CHANNEL_PAUSE, OnOffType.OFF);
        }
        return true;
    }

    /**
     * A second connector set to ChargePointMaxProfile on the same charger would overwrite the first one's cap, and
     * its clear-limit would clear both. Nothing it sends goes out: the lower connector keeps the cap, this one's
     * channels say it has none, and the log says to set the mode on one connector only.
     */
    private void refuseSecondCap(ProfileClaim claim, int holder) {
        inRun(claim.lifecycle(), () -> refuseSecondCapInRun(claim, holder));
    }

    private boolean refuseSecondCapInRun(ProfileClaim claim, int holder) {
        if (!claimPublication(claim)) {
            return false;
        }
        if (!secondCapLogged) {
            secondCapLogged = true;
            logger.warn("Connectors {} and {} are both set to profilePurpose ChargePointMaxProfile, but a charger has "
                    + "one such cap: connector {} keeps it and connector {} sends no limit. Set it on one connector "
                    + "only.", holder, connectorId, holder, connectorId);
        } else {
            logger.debug("Connector {}: limit not sent, connector {} holds the ChargePointMaxProfile", connectorId,
                    holder);
        }
        paused = false;
        currentLimitAmps = Double.NaN;
        powerLimitWatts = Double.NaN;
        publish(claim.lifecycle(), CHANNEL_CHARGE_LIMIT, UnDefType.UNDEF);
        publish(claim.lifecycle(), CHANNEL_POWER_LIMIT, UnDefType.UNDEF);
        publish(claim.lifecycle(), CHANNEL_PAUSE, OnOffType.OFF);
        return true;
    }

    private void clearProfile(ProfileClaim claim) {
        OcppCommands commands = commands();
        storedDefault = null;
        dispatch(commands.clearChargingProfile(claim.connectorId(), claim.chargePointMax()), "ClearChargingProfile",
                () -> claim.lifecycle() == lifecycle).whenComplete((confirmation, ex) -> {
                    if (ex == null && commands.isAccepted(confirmation)) {
                        if (!inRun(claim.lifecycle(), () -> landCleared(claim))) {
                            logger.debug("Stale ClearChargingProfile confirmation on connector {} ignored",
                                    connectorId);
                        }
                    } else if (ex == null) {
                        logger.debug("ClearChargingProfile on connector {} not accepted: {}", connectorId,
                                confirmation);
                    } else {
                        // Deliberately not the backoff: a charger can implement SetChargingProfile and only
                        // refuse ClearChargingProfile, and backing off would cost it its working charge limit.
                        inRun(claim.lifecycle(), () -> deferAndRetry(claim));
                    }
                });
    }

    private boolean landCleared(ProfileClaim claim) {
        if (!claimPublication(claim)) {
            return false;
        }
        profileLanded(claim);
        publish(claim.lifecycle(), CHANNEL_CHARGE_LIMIT, UnDefType.UNDEF);
        publish(claim.lifecycle(), CHANNEL_POWER_LIMIT, UnDefType.UNDEF);
        publish(claim.lifecycle(), CHANNEL_PAUSE, OnOffType.OFF);
        storedDefault = null;
        lastAccepted = null;
        if (!claim.chargePointMax()) {
            defaultSetHere = false;
            rememberPersistedStop(claim.outlet(), false);
        }
        return true;
    }

    private void remoteStart(int outlet) {
        pendingStop.set(null);
        int run = abandonRemoteStart();
        String chosen = pendingStartTag;
        String tag = chosen != null ? chosen : remoteStartTag;
        if (isReadyToSend()) {
            attemptRemoteStart(run, outlet, connectorId, remoteStartRetries, tag);
        } else {
            logger.debug("RemoteStart on connector {} not sent — charge point not ready", connectorId);
            retryRemoteStartLater(run, outlet, connectorId, remoteStartRetries, tag);
        }
    }

    /** @return the run a new start attempt belongs to */
    private int abandonRemoteStart() {
        synchronized (lock) {
            cancel(remoteStartRetryTask);
            remoteStartRetryTask = null;
            waitingStart = null;
            return remoteStartRun.incrementAndGet();
        }
    }

    private void publishStartTag(long started) {
        String pending = pendingStartTag;
        publish(started, CHANNEL_ID_TAG, new StringType(pending != null ? pending : remoteStartTag));
    }

    private void attemptRemoteStart(int run, int outlet, int connector, int remaining, String tag) {
        OcppChargePointHandler parent = chargePointHandler();
        TokenType type = parent == null ? TokenType.UNKNOWN : parent.tokenTypeOf(tag);
        long started = lifecycle;
        AtomicBoolean heldBack = new AtomicBoolean();
        dispatch(commands().remoteStart(connector, tag, type), "RemoteStart", () -> {
            // Held back while the Thing is away, as it may not come back; an edit takes it up again below.
            heldBack.set(disposed);
            return !heldBack.get() && outlet == outletGeneration && run == remoteStartRun.get();
        }).whenComplete((confirmation, ex) -> {
            if (ex == null && commands().isAccepted(confirmation)) {
                inRun(started, () -> {
                    if (tag.equals(pendingStartTag)) {
                        pendingStartTag = null;
                        publishStartTag(started);
                    }
                    return true;
                });
            }
            if (ex != null) {
                retryRemoteStartLater(run, outlet, connector, heldBack.get() ? remaining + 1 : remaining, tag);
            }
        });
    }

    /** A dropped connection uses up attempts too, so a start is never sent long after it was asked for. */
    private void retryRemoteStartLater(int run, int outlet, int connector, int remaining, String tag) {
        synchronized (lock) {
            if (remaining <= 0 || run != remoteStartRun.get() || startTaken()) {
                return;
            }
            logger.debug("RemoteStart on connector {} was not answered; retrying ({} attempt(s) left)", connector,
                    remaining);
            scheduleWaitingStart(new WaitingStart(run, outlet, connector, remaining, tag,
                    currentTimeMillis() + TimeUnit.SECONDS.toMillis(REMOTE_START_RETRY_DELAY_SECONDS)));
        }
    }

    /** Called under the lock. While the Thing is being edited the start only waits, for the next run to take up. */
    private void scheduleWaitingStart(WaitingStart waiting) {
        waitingStart = waiting;
        if (!disposed) {
            remoteStartRetryTask = startScheduler.schedule(() -> retryStart(waiting), REMOTE_START_RETRY_DELAY_SECONDS,
                    TimeUnit.SECONDS);
        }
    }

    /** Called under the lock. Time the Thing was away uses up attempts too. */
    private void resumeWaitingStart() {
        WaitingStart waiting = waitingStart;
        if (waiting == null) {
            return;
        }
        long late = Math.max(0, currentTimeMillis() - waiting.dueAt());
        long remaining = waiting.remaining() - late / TimeUnit.SECONDS.toMillis(REMOTE_START_RETRY_DELAY_SECONDS);
        waitingStart = null;
        if (remaining > 0) {
            scheduleWaitingStart(new WaitingStart(waiting.run(), waiting.outlet(), waiting.connector(), (int) remaining,
                    waiting.tag(), waiting.dueAt()));
        }
    }

    private void retryStart(WaitingStart waiting) {
        synchronized (lock) {
            if (!waiting.equals(waitingStart)) {
                return;
            }
            waitingStart = null;
            if (startTaken()) {
                return;
            }
        }
        int remaining = waiting.remaining() - 1;
        if (isReadyToSend()) {
            attemptRemoteStart(waiting.run(), waiting.outlet(), waiting.connector(), remaining, waiting.tag());
        } else {
            retryRemoteStartLater(waiting.run(), waiting.outlet(), waiting.connector(), remaining, waiting.tag());
        }
    }

    private boolean startTaken() {
        OpenTransaction open = transaction;
        return open != null && open.authorized() && !rebooted;
    }

    private void remoteStop(int outlet) {
        abandonRemoteStart();
        OpenTransaction open;
        synchronized (lock) {
            open = outlet == outletGeneration ? transaction : null;
        }
        if (open == null) {
            logger.debug("No active transaction to stop on connector {}", connectorId);
            return;
        }
        pendingStop.set(new PendingStop(open.id(), 0));
        sendPendingStop();
    }

    /** Names the transaction it was asked for, so it cannot stop a later one. */
    private void sendPendingStop() {
        PendingStop wanted = pendingStop.get();
        OpenTransaction open = transaction;
        if (wanted == null || open == null || wanted.transactionId != open.id()) {
            return;
        }
        if (wanted.isStale(currentTimeMillis())) {
            pendingStop.compareAndSet(wanted, null);
            return;
        }
        if (!isReadyToSend()) {
            logger.debug("RemoteStop on connector {} waits for the charge point", connectorId);
            return;
        }
        OcppCommands commands = commands();
        dispatch(commands.remoteStop(open.id(), open.remoteId()), "RemoteStop", () -> takeOffQueue(wanted))
                .whenComplete((confirmation, ex) -> {
                    // A refusal does not settle it: a charger still waiting for the id of its transaction knows none
                    // to stop.
                    if (ex == null && commands.isAccepted(confirmation)) {
                        pendingStop.compareAndSet(wanted, null);
                    }
                });
    }

    /** @return whether the stop is still to be sent now that its turn has come */
    private boolean takeOffQueue(PendingStop stop) {
        OpenTransaction open = transaction;
        long now = currentTimeMillis();
        if (!stop.equals(pendingStop.get()) || open == null || stop.transactionId != open.id() || stop.isStale(now)) {
            return false;
        }
        if (stop.sentAt == 0) {
            stop.sentAt = now;
        }
        return true;
    }

    long currentTimeMillis() {
        return System.currentTimeMillis();
    }

    private void changeAvailability(boolean operative, int outlet) {
        if (!isReadyToSend()) {
            logger.debug("ChangeAvailability on connector {} skipped — charge point not ready", connectorId);
            return;
        }
        OcppCommands commands = commands();
        long started = lifecycle;
        dispatch(commands.changeAvailability(connectorId, operative), "ChangeAvailability",
                () -> outlet == outletGeneration).whenComplete((confirmation, ex) -> {
                    if (ex == null && commands.isAccepted(confirmation)) {
                        publish(started, CHANNEL_AVAILABILITY, OnOffType.from(operative));
                    }
                });
    }

    private void changeHardwareMaxCurrent(Command command, int outlet) {
        if (hardwareMaxCurrentKey.isBlank()) {
            logger.debug("Connector {} has no hardwareMaxCurrentKey configured", connectorId);
            return;
        }
        if (!isReadyToSend()) {
            logger.debug("ChangeConfiguration[hardwareMax] on connector {} skipped — charge point not ready",
                    connectorId);
            return;
        }
        Double amps = toAmps(command);
        if (amps == null) {
            return;
        }
        int rounded = (int) Math.round(amps);
        eu.chargetime.ocpp.model.Request request = commands().setConfiguration(hardwareMaxCurrentKey,
                Integer.toString(rounded));
        if (request == null) {
            logger.debug("Connector {} cannot write {} on this protocol version", connectorId, hardwareMaxCurrentKey);
            return;
        }
        long started = lifecycle;
        dispatch(request, "ChangeConfiguration[hardwareMax]", () -> outlet == outletGeneration)
                .whenComplete((confirmation, ex) -> {
                    if (ex == null && commands().isAccepted(confirmation)) {
                        publish(started, CHANNEL_HARDWARE_MAX_CURRENT, new QuantityType<>(rounded, Units.AMPERE));
                    }
                });
    }

    private void pollMeterValues() {
        if (!isReadyToSend()) {
            return;
        }
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> previous = pendingPoll;
        if (previous != null && !previous.isDone()) {
            logger.debug("MeterValues poll on connector {} skipped — the previous poll is still outstanding",
                    connectorId);
            return;
        }
        long started = lifecycle;
        CompletableFuture<eu.chargetime.ocpp.model.Confirmation> poll = dispatch(
                commands().triggerMeterValues(connectorId), "TriggerMessage[MeterValues]").toCompletableFuture();
        synchronized (published) {
            if (started == lifecycle) {
                pendingPoll = poll;
            }
        }
    }

    public void requestStatus() {
        sendStatusRequest(null);
    }

    void requestStatusNow(OcppChargePointHandler.BootConfigRun run) {
        sendStatusRequest(run);
    }

    private void sendStatusRequest(OcppChargePointHandler.@Nullable BootConfigRun beforeReady) {
        OcppChargePointHandler cp = chargePoint;
        if (cp == null) {
            return;
        }
        OcppCommands commands = cp.commands();
        trigger(cp, commands.triggerStatusNotification(connectorId), "StatusNotification", beforeReady);
        eu.chargetime.ocpp.model.Request event = transaction == null ? null
                : commands.triggerTransactionEvent(connectorId);
        if (event != null) {
            trigger(cp, event, "TransactionEvent", beforeReady);
        }
    }

    private void trigger(OcppChargePointHandler cp, eu.chargetime.ocpp.model.Request request, String what,
            OcppChargePointHandler.@Nullable BootConfigRun beforeReady) {
        CompletionStage<eu.chargetime.ocpp.model.Confirmation> result = beforeReady != null
                ? cp.sendNow(request, beforeReady)
                : cp.send(request);
        result.whenComplete((confirmation, ex) -> {
            if (ex != null) {
                logger.debug("TriggerMessage[{}] on connector {} failed: {}", what, connectorId, ex.toString());
            }
        });
    }

    private void dispatchIfReady(eu.chargetime.ocpp.model.Request request, String name, int outlet) {
        if (isReadyToSend()) {
            dispatch(request, name, () -> outlet == outletGeneration);
        } else {
            logger.debug("{} on connector {} skipped — charge point not ready", name, connectorId);
        }
    }

    private CompletionStage<eu.chargetime.ocpp.model.Confirmation> dispatch(eu.chargetime.ocpp.model.Request request,
            String name) {
        return dispatch(request, name, null);
    }

    private CompletionStage<eu.chargetime.ocpp.model.Confirmation> dispatch(eu.chargetime.ocpp.model.Request request,
            String name, @Nullable BooleanSupplier wanted) {
        OcppChargePointHandler cp = chargePoint;
        if (cp == null) {
            logger.debug("Cannot send {} — connector {} has no charge point", name, connectorId);
            return CompletableFuture.failedFuture(new IllegalStateException("no charge point"));
        }
        return (wanted == null ? cp.send(request) : cp.send(request, wanted)).whenComplete((confirmation, ex) -> {
            if (ex != null) {
                Throwable unwrapped = ex.getCause();
                Throwable cause = ex instanceof CompletionException && unwrapped != null ? unwrapped : ex;
                if (cause instanceof IllegalStateException || "TriggerMessage[MeterValues]".equals(name)) {
                    logger.debug("{} on connector {} failed: {}", name, connectorId, cause.toString());
                } else {
                    logger.warn("{} on connector {} failed: {}", name, connectorId, cause.toString());
                }
            } else {
                logger.debug("{} on connector {} -> {}", name, connectorId, confirmation);
            }
        });
    }

    private @Nullable Double toAmps(Command command) {
        if (command instanceof QuantityType<?> quantity) {
            QuantityType<?> inAmperes = quantity.toUnit(Units.AMPERE);
            return inAmperes != null ? inAmperes.doubleValue() : null;
        }
        if (command instanceof DecimalType decimal) {
            return decimal.doubleValue();
        }
        return null;
    }

    private @Nullable Double toWatts(Command command) {
        if (command instanceof QuantityType<?> quantity) {
            QuantityType<?> inWatts = quantity.toUnit(Units.WATT);
            return inWatts != null ? inWatts.doubleValue() : null;
        }
        if (command instanceof DecimalType decimal) {
            return decimal.doubleValue();
        }
        return null;
    }

    private @Nullable Integer toPhaseCount(Command command) {
        int value;
        if (command instanceof QuantityType<?> quantity) {
            value = quantity.intValue();
        } else if (command instanceof DecimalType decimal) {
            value = decimal.intValue();
        } else {
            return null;
        }
        return value >= 0 && value <= 3 ? value : null;
    }

    /** Applied under the run serving {@code outlet} when it arrives, or dropped if none does. */
    public void onStatusNotification(int outlet, StatusInfo info) {
        long started;
        boolean resend;
        synchronized (published) {
            started = runAt(outlet);
            if (started == NOT_SERVING) {
                return;
            }
            resend = applyStatus(started, info);
            updateStatus(ThingStatus.ONLINE);
        }
        if (resend) {
            applyLimit(started);
        }
    }

    private boolean applyStatus(long started, StatusInfo info) {
        ConnectorStatus status = info.bare() ? refineBareStatus(started, info.status())
                : admitTransactionStatus(started, info.status());
        if (status == null) {
            return false;
        }
        publish(started, CHANNEL_STATUS, new StringType(status.label()));
        publish(started, CHANNEL_CABLE_CONNECTED, OnOffType.from(CABLE_PRESENT.contains(status)));
        if (status == ConnectorStatus.UNAVAILABLE) {
            publish(started, CHANNEL_AVAILABILITY, OnOffType.OFF);
        } else if (status != ConnectorStatus.FAULTED) {
            publish(started, CHANNEL_AVAILABILITY, OnOffType.ON);
        }
        if (status != ConnectorStatus.FAULTED) {
            publish(started, CHANNEL_CHARGING, OnOffType.from(CHARGING_ACTIVE.contains(status)));
        }
        // On 2.0.1 a transaction can outlast the cable, or open before it is plugged in, so there only its end closes
        // it.
        boolean resend = status == ConnectorStatus.AVAILABLE && !info.bare() && forgetOpenTransaction(started);
        armStuckWatchdog(started, status);
        return resend;
    }

    /**
     * A bare 2.0.1 Occupied says only that a vehicle is present; the open transaction's events say more. Called under
     * the cache lock for a current run.
     *
     * @return the status to show, or null to leave the one shown
     */
    private @Nullable ConnectorStatus refineBareStatus(long started, @Nullable ConnectorStatus status) {
        if (status == null) {
            return null;
        }
        boolean wasOut = isOutOfOrder(bareStatus);
        ConnectorStatus held = heldStatus;
        bareStatus = status;
        if (!isOutOfOrder(status)) {
            heldStatus = null;
        } else if (!wasOut && transaction != null && !rebooted) {
            // A later event repeats the charging state only if it changed.
            heldStatus = shownTransactionStatus();
        }
        if (status != ConnectorStatus.PREPARING || transaction == null || rebooted) {
            return status;
        }
        if (wasOut) {
            return held != null ? held : status;
        }
        State shown = published.get(CHANNEL_STATUS);
        if (shown != null && ConnectorStatus.AVAILABLE.label().equals(shown.toString())) {
            // The next car, or this one back, under a transaction whose end may never have arrived.
            return status;
        }
        if (shown == null) {
            // Recovered after a restart: the charging state is on its way, that a car is there is known now.
            publish(started, CHANNEL_CABLE_CONNECTED, OnOffType.ON);
            publish(started, CHANNEL_AVAILABILITY, OnOffType.ON);
        }
        return null;
    }

    private @Nullable ConnectorStatus shownTransactionStatus() {
        State shown = published.get(CHANNEL_STATUS);
        return shown == null ? null
                : Stream.of(ConnectorStatus.values()).filter(
                        status -> status != ConnectorStatus.AVAILABLE && status.label().equals(shown.toString()))
                        .findFirst().orElse(null);
    }

    /** Also every 1.6 status, which passes unchanged: only 2.0.1 sets a bare status. Called under the cache lock. */
    private @Nullable ConnectorStatus admitTransactionStatus(long started, @Nullable ConnectorStatus status) {
        if (isOutOfOrder(bareStatus)) {
            heldStatus = status;
            if (status != null) {
                publish(started, CHANNEL_CHARGING, OnOffType.from(CHARGING_ACTIVE.contains(status)));
            }
            return null;
        }
        // The cable was out before the transaction ended.
        return status == ConnectorStatus.FINISHING && bareStatus == ConnectorStatus.AVAILABLE
                ? ConnectorStatus.AVAILABLE
                : status;
    }

    private static boolean isOutOfOrder(@Nullable ConnectorStatus status) {
        return status == ConnectorStatus.FAULTED || status == ConnectorStatus.UNAVAILABLE;
    }

    /** Applied under the run serving {@code outlet} when it arrives, or dropped if none does. */
    public void onMeterValues(int outlet, MeterSample sample) {
        Map<String, State> states = meterValues.toStates(sample);
        synchronized (published) {
            long started = runAt(outlet);
            if (started != NOT_SERVING) {
                applyMeterValues(started, sample, states);
            }
        }
    }

    private void applyMeterValues(long started, MeterSample sample, Map<String, State> states) {
        ensureDynamicChannels(states.keySet());
        states.forEach((channelId, state) -> publish(started, channelId, state));
        Integer reported = sample.transactionId();
        // A charger replays its offline buffer after reconnecting, so a sample may belong to an earlier session.
        OpenTransaction open = transaction;
        if (reported == null || open != null && reported == open.id()) {
            publishSessionEnergy(started, states.get(CHANNEL_ENERGY_ACTIVE_IMPORT));
        }
        List<MeterSample.Block> blocks = sample.blocks();
        ZonedDateTime timestamp = null;
        for (int i = blocks.size() - 1; i >= 0 && timestamp == null; i--) {
            timestamp = blocks.get(i).timestamp();
        }
        if (timestamp != null) {
            publish(started, CHANNEL_TIMESTAMP, new DateTimeType(timestamp));
        }
        if (getThing().getStatus() != ThingStatus.ONLINE) {
            updateStatus(ThingStatus.ONLINE);
        }
        logger.trace("Connector {} applied {} metering states", connectorId, states.size());
    }

    private void publish(long started, String channelId, State state) {
        synchronized (published) {
            if (started == lifecycle) {
                published.put(channelId, state);
                updateState(channelId, state);
            }
        }
    }

    private void ensureDynamicChannels(Set<String> reportedChannelIds) {
        ThingBuilder builder = null;
        for (String channelId : reportedChannelIds) {
            DynamicChannel spec = DYNAMIC_CHANNELS.get(channelId);
            if (spec == null) {
                continue;
            }
            ChannelUID channelUID = new ChannelUID(getThing().getUID(), channelId);
            if (getThing().getChannel(channelUID) != null) {
                continue;
            }
            if (builder == null) {
                builder = editThing();
            }
            ChannelBuilder channelBuilder = ChannelBuilder.create(channelUID, spec.itemType())
                    .withType(new ChannelTypeUID(BINDING_ID, spec.channelTypeId()));
            String label = spec.label();
            if (label != null) {
                channelBuilder = channelBuilder.withLabel(label);
            }
            builder.withChannel(channelBuilder.build());
            logger.debug("Connector {} adding dynamic telemetry channel {}", connectorId, channelId);
        }
        if (builder != null) {
            updateThing(builder.build());
        }
    }

    public void onTransactionStarted(int outlet, TransactionEvent event) {
        int transactionId = event.transactionId();
        Integer meterStart = event.meterWh();
        long superseding;
        boolean resend;
        synchronized (published) {
            superseding = runAt(outlet);
            if (superseding == NOT_SERVING) {
                return;
            }
            OpenTransaction open = transaction;
            boolean repeated = open != null && open.isStartedBy(event);
            resend = closeSuperseded(transactionId, !repeated);
            PendingStop stop = pendingStop.get();
            if (repeated && open != null && stop != null && stop.transactionId == open.id()
                    && open.id() != transactionId) {
                pendingStop.compareAndSet(stop, new PendingStop(transactionId, stop.sentAt));
                // Not at once: the charger learns this id from the answer to the start being handled here.
                scheduler.schedule(this::sendPendingStop, REMOTE_START_RETRY_DELAY_SECONDS, TimeUnit.SECONDS);
            }
        }
        if (resend) {
            // Before the new transaction is known here, so it goes out as the default: the charger may refuse a
            // TxProfile for a transaction whose start has not been answered yet.
            applyLimit(superseding);
        }
        synchronized (published) {
            long started = runAt(outlet);
            if (started == NOT_SERVING) {
                return;
            }
            boolean authorized = event.idToken() != null;
            if (authorized) {
                startTokenUsed();
            }
            rebooted = false;
            transaction = new OpenTransaction(transactionId, event.remoteId(), meterStart, authorized,
                    meterStart == null, event.timestamp());
            publish(started, CHANNEL_TRANSACTION_ID, new DecimalType(transactionId));
            String idTag = event.idToken();
            if (idTag != null) {
                publish(started, CHANNEL_ID_TAG, new StringType(idTag));
            }
            if (meterStart != null) {
                publish(started, CHANNEL_METER_START, new QuantityType<>(meterStart, Units.WATT_HOUR));
            }
            publish(started, CHANNEL_SESSION_ENERGY,
                    meterStart != null ? new QuantityType<>(0, Units.WATT_HOUR) : UnDefType.UNDEF);
            ZonedDateTime timestamp = event.timestamp();
            if (timestamp != null) {
                publish(started, CHANNEL_TIMESTAMP_START, new DateTimeType(timestamp));
            }
        }
    }

    /**
     * The charger opened another transaction without ending this one. Called under the cache lock for a current run.
     *
     * @return whether the limit has to go out again
     */
    private boolean closeSuperseded(int startedId, boolean newCharge) {
        OpenTransaction open = transaction;
        if (open == null || open.id() == startedId) {
            return false;
        }
        forgotten = new ForgottenTransaction(open.id(), open.meterStart());
        transaction = null;
        heldStatus = null;
        return carryLimitPastTransaction(newCharge);
    }

    /** A cable-first 2.0.1 transaction has not used the chosen tag until one of its events carries a token. */
    private void startTokenUsed() {
        abandonRemoteStart();
        pendingStartTag = null;
    }

    public void onTransactionUpdated(int outlet, TransactionEvent event) {
        String remoteId = event.remoteId();
        long started;
        boolean resend = false;
        synchronized (published) {
            started = runAt(outlet);
            if (started == NOT_SERVING) {
                return;
            }
            ForgottenTransaction late = forgotten;
            if (late != null && late.transactionId() == event.transactionId()) {
                // An update queued behind the Available that ended it must not reopen the transaction.
                remoteId = null;
            }
            String idTag = event.idToken();
            if (remoteId != null) {
                boolean wasRebooted = rebooted;
                rebooted = false;
                resend = closeSuperseded(event.transactionId(), true);
                OpenTransaction known = transaction;
                // It outlived the boot, and may still run under a TxProfile that outranks the default sent meanwhile.
                resend |= known != null && wasRebooted && sentPastReboot;
                if (known == null) {
                    transaction = new OpenTransaction(event.transactionId(), remoteId, null, true, false, null);
                    publish(started, CHANNEL_TRANSACTION_ID, new DecimalType(event.transactionId()));
                } else {
                    if (idTag != null && !known.authorized()) {
                        startTokenUsed();
                    }
                    Integer register = known.awaitsRegister() ? event.meterWh() : null;
                    if (register != null) {
                        publish(started, CHANNEL_METER_START, new QuantityType<>(register, Units.WATT_HOUR));
                    }
                    transaction = new OpenTransaction(known.id(), remoteId,
                            register != null ? register : known.meterStart(), known.authorized() || idTag != null,
                            known.awaitsRegister() && register == null, known.startedAt());
                }
            }
            if (idTag != null) {
                publish(started, CHANNEL_ID_TAG, new StringType(idTag));
            }
        }
        if (resend) {
            applyLimit(started);
        }
    }

    private void publishSessionEnergy(long started, @Nullable State register) {
        OpenTransaction open = transaction;
        Integer start = open == null ? null : open.meterStart();
        if (start == null || !(register instanceof QuantityType<?> reading)) {
            return;
        }
        QuantityType<?> wh = reading.toUnit(Units.WATT_HOUR);
        if (wh != null && wh.intValue() >= start) {
            publish(started, CHANNEL_SESSION_ENERGY, new QuantityType<>(wh.intValue() - start, Units.WATT_HOUR));
        }
    }

    public void onTransactionEnded(int outlet, TransactionEvent event) {
        long started;
        boolean resend;
        synchronized (published) {
            started = runAt(outlet);
            if (started == NOT_SERVING) {
                return;
            }
            closedTransaction = event.transactionId();
            ForgottenTransaction late = forgotten;
            if (late != null && late.transactionId() == event.transactionId()) {
                forgotten = null;
                publishStopReading(started, event, late.meterStart(), transaction == null);
                publishStopTimestamp(started, event);
                return;
            }
            OpenTransaction open = transaction;
            publishStopReading(started, event, open == null ? null : open.meterStart(), true);
            publishStopTimestamp(started, event);
            // Both must land before transaction-id clears, or a rule triggered by the end reads the values of the
            // running session or the one before.
            transaction = null;
            rebooted = false;
            publish(started, CHANNEL_TRANSACTION_ID, UnDefType.UNDEF);
            resend = carryLimitPastTransaction(true);
        }
        if (resend) {
            applyLimit(started);
        }
    }

    private void publishStopReading(long started, TransactionEvent event, @Nullable Integer start,
            boolean sessionIdle) {
        Integer meterStop = event.meterWh();
        if (meterStop == null) {
            return;
        }
        publish(started, CHANNEL_METER_STOP, new QuantityType<>(meterStop, Units.WATT_HOUR));
        if (start != null) {
            int total = meterStop - start;
            // A meter that was reset or replaced mid-session runs backwards.
            if (sessionIdle) {
                publish(started, CHANNEL_SESSION_ENERGY,
                        total >= 0 ? new QuantityType<>(total, Units.WATT_HOUR) : UnDefType.UNDEF);
            }
            if (total >= 0) {
                publish(started, CHANNEL_LAST_SESSION_ENERGY, new QuantityType<>(total, Units.WATT_HOUR));
            }
        } else if (sessionIdle) {
            publish(started, CHANNEL_SESSION_ENERGY, UnDefType.UNDEF);
        }
    }

    private void publishStopTimestamp(long started, TransactionEvent event) {
        ZonedDateTime timestamp = event.timestamp();
        if (timestamp != null) {
            publish(started, CHANNEL_TIMESTAMP_STOP, new DateTimeType(timestamp));
        }
    }

    /**
     * Available means no transaction is running, so one still open here never had its StopTransaction. Called under
     * the cache lock for a current run.
     *
     * @return whether the limit has to go out again
     */
    private boolean forgetOpenTransaction(long started) {
        OpenTransaction stale = transaction;
        if (stale == null) {
            return false;
        }
        forgotten = new ForgottenTransaction(stale.id(), stale.meterStart());
        transaction = null;
        publish(started, CHANNEL_TRANSACTION_ID, UnDefType.UNDEF);
        OcppChargePointHandler cp = chargePoint;
        if (cp != null) {
            cp.transactionCompleted(stale.id());
        }
        return carryLimitPastTransaction(true);
    }

    /**
     * With the transaction gone, a re-send lands as the TxDefaultProfile the next transaction starts under. It stays
     * deferred until a profile is claimed, so a re-initialise before it goes out still sends it. Called under the
     * cache lock for a current run.
     *
     * @return whether the limit has to go out again
     */
    private boolean carryLimitPastTransaction(boolean chargeOver) {
        boolean restart = chargeOver && startLimit >= 0;
        boolean carry = restart || limitHeldByTxProfile;
        limitHeldByTxProfile = false;
        if (restart) {
            restartAtStartLimit();
        }
        if (carry) {
            limitDeferred = true;
        }
        return carry;
    }

    /** With a start limit set, every charge begins at it with pause off, whatever the last one ended on. */
    private void restartAtStartLimit() {
        synchronized (lock) {
            paused = false;
            currentLimitAmps = startLimit;
            powerLimitWatts = Double.NaN;
            limitChanged();
        }
    }

    /** Called under the cache lock for a current run. */
    private void armStuckWatchdog(long run, ConnectorStatus status) {
        if (!stuckStateRecovery) {
            return;
        }
        synchronized (lock) {
            cancel(stuckTask);
            stuckTask = null;
            if (TRANSIENT.contains(status)) {
                stuckTask = stuckScheduler.schedule(() -> onStuck(run, status), STUCK_STATE_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    private void onStuck(long run, ConnectorStatus status) {
        int stuck;
        synchronized (lock) {
            // A cancel does not stop a task that already started and waits here while the Thing re-initialises.
            if (run != lifecycle) {
                return;
            }
            stuck = connectorId;
        }
        logger.warn("Connector {} stuck in {} for over {}s; sending UnlockConnector", stuck, status,
                STUCK_STATE_SECONDS);
        dispatch(commands().unlock(stuck), "UnlockConnector[stuck-recovery]");
    }

    private static void cancel(@Nullable ScheduledFuture<?> task) {
        if (task != null) {
            task.cancel(false);
        }
    }

    private record ForgottenTransaction(int transactionId, @Nullable Integer meterStart) {
    }
}
