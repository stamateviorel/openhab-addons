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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.ocpp.internal.config.OcppChargePointConfiguration;
import org.openhab.binding.ocpp.internal.config.OcppServerConfiguration;
import org.openhab.binding.ocpp.internal.transport.ChargerCapabilities;
import org.openhab.binding.ocpp.internal.transport.Measurands;
import org.openhab.binding.ocpp.internal.transport.Ocpp16Commands;
import org.openhab.binding.ocpp.internal.transport.Ocpp201Commands;
import org.openhab.binding.ocpp.internal.transport.OcppCommands;
import org.openhab.binding.ocpp.internal.transport.OcppTransport;
import org.openhab.binding.ocpp.internal.transport.event.BootInfo;
import org.openhab.binding.ocpp.internal.transport.event.MeterSample;
import org.openhab.binding.ocpp.internal.transport.event.OcppVersion;
import org.openhab.binding.ocpp.internal.transport.event.StatusInfo;
import org.openhab.binding.ocpp.internal.transport.event.TokenType;
import org.openhab.binding.ocpp.internal.transport.event.TransactionEvent;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.BaseBridgeHandler;
import org.openhab.core.thing.binding.BridgeHandler;
import org.openhab.core.types.Command;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import eu.chargetime.ocpp.model.Confirmation;
import eu.chargetime.ocpp.model.Request;
import eu.chargetime.ocpp.model.core.ChangeConfigurationConfirmation;
import eu.chargetime.ocpp.model.core.ConfigurationStatus;
import eu.chargetime.ocpp.model.core.GetConfigurationConfirmation;
import eu.chargetime.ocpp.model.core.GetConfigurationRequest;
import eu.chargetime.ocpp.v201.model.messages.DataTransferResponse;

/**
 * Represents one physical charger: tracks its session and routes its OCPP messages to the connectors.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class OcppChargePointHandler extends BaseBridgeHandler {

    @FunctionalInterface
    private interface BootConfigStep {
        CompletableFuture<Confirmation> send();
    }

    record BootConfigRun(UUID session, int generation) {
    }

    /**
     * @param run the boot configuration the request belongs to, which a newer boot takes off the queue
     * @param wanted asked once the request's turn comes, as it can be withdrawn while it waits
     */
    private record PendingSend(UUID session, Request request, CompletableFuture<Confirmation> future,
            @Nullable BootConfigRun run, @Nullable BooleanSupplier wanted) {
    }

    /** {@code poll} is typed non-null through a non-null element type, though an empty queue returns null. */
    private static <T> @Nullable T poll(Queue<T> queue) {
        return queue.poll();
    }

    private static final long LIVENESS_FLOOR_SECONDS = 180;
    private static final long STATUS_FALLBACK_SECONDS = 25;
    private static final int MAX_BOOT_CONFIG_ATTEMPTS = 3;
    private static final long BOOT_READY_BACKSTOP_MILLIS = 1000;
    private static final int PENDING_SEND_LIMIT = 32;
    private static final long PENDING_SEND_TIMEOUT_SECONDS = 30;
    private static final int OUTBOUND_LIMIT = 64;

    private final Logger logger = LoggerFactory.getLogger(OcppChargePointHandler.class);
    private final Map<Integer, OcppConnectorHandler> connectors = new ConcurrentHashMap<>();
    private final Map<Integer, DefaultProfile> defaultProfiles = new ConcurrentHashMap<>();
    // Transaction id to the connector id it runs on.
    private final Map<Integer, Integer> transactions = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<PendingSend> pendingSends = new ConcurrentLinkedDeque<>();
    private final Object dispatchLock = new Object();
    private final Deque<PendingSend> outbound = new ArrayDeque<>();
    private boolean dispatching;
    private @Nullable PendingSend inFlight;
    private long dispatchEpoch;
    private final Object stateLock = new Object();

    private volatile String chargePointId = "";
    private volatile int configSettleSeconds;
    private volatile boolean meterless;
    private volatile List<String> extraConfig = List.of();
    private volatile int heartbeat;

    private volatile @Nullable OcppServerBridgeHandler server;
    private volatile @Nullable UUID session;
    private volatile OcppVersion version = OcppVersion.V1_6;
    private static final Gson GSON = new Gson();
    private static final OcppCommands COMMANDS_16 = new Ocpp16Commands();
    private static final OcppCommands COMMANDS_201 = new Ocpp201Commands();
    private volatile boolean operational;
    private final Map<String, String> acceptedMeasurands = new ConcurrentHashMap<>();
    private volatile ChargerCapabilities capabilities = ChargerCapabilities.unknown();
    // Kept over a read that fails: the boot before may have been withdrawn with its list still to be sent.
    private volatile boolean localAuthListSupported;
    private volatile List<String> localAuthList = List.of();
    private volatile @Nullable ScheduledFuture<?> bootConfigTask;
    private volatile @Nullable ScheduledFuture<?> livenessTask;
    private volatile @Nullable ScheduledFuture<?> statusFallbackTask;
    private volatile @Nullable ScheduledFuture<?> readyTask;
    private volatile boolean bootAccepted;
    private volatile boolean awaitingBootAnswer;
    private volatile @Nullable String appliedConfigFingerprint;
    private volatile @Nullable String attemptedConfigFingerprint;
    private final AtomicInteger bootConfigAttempts = new AtomicInteger();
    private final AtomicInteger bootConfigGeneration = new AtomicInteger();

    public OcppChargePointHandler(Bridge bridge) {
        super(bridge);
    }

    public void rememberLimit(int connectorId, @Nullable String limit) {
        OcppServerBridgeHandler server = serverHandler();
        if (server != null) {
            server.rememberLimit(chargePointId, connectorId, limit);
        }
    }

    public @Nullable String rememberedLimit(int connectorId) {
        OcppServerBridgeHandler server = serverHandler();
        return server == null ? null : server.rememberedLimit(chargePointId, connectorId);
    }

    public @Nullable ThingUID getServerUID() {
        return getThing().getBridgeUID();
    }

    public String getChargePointId() {
        return chargePointId;
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        if (CHANNEL_RESET.equals(channelUID.getId()) && command == OnOffType.ON) {
            if (isReady()) {
                send(commands().reset()).whenComplete((confirmation, ex) -> {
                    if (ex != null) {
                        logger.warn("Reset of {} failed: {}", chargePointId, ex.getMessage());
                    } else if (!commands().isAccepted(confirmation)) {
                        logger.warn("Charge point {} refused the reset: {}", chargePointId, confirmation);
                    } else {
                        logger.info("Charge point {} accepted the reset", chargePointId);
                    }
                });
            } else {
                logger.debug("Reset of {} skipped — charge point not ready", chargePointId);
            }
            updateState(CHANNEL_RESET, OnOffType.OFF);
        } else if (CHANNEL_LOCAL_AUTH_LIST.equals(channelUID.getId()) && command instanceof StringType text) {
            setLocalAuthList(parseTagList(text.toString()));
        } else if (CHANNEL_CUSTOM_MESSAGE.equals(channelUID.getId()) && command instanceof StringType text) {
            sendCustomMessage(text.toString());
        } else if (CHANNEL_DISPLAY_MESSAGE.equals(channelUID.getId()) && command instanceof StringType text) {
            sendDisplayMessage(text.toString());
        }
    }

    private void sendDisplayMessage(String text) {
        Request message = commands().displayMessage(text);
        if (message == null) {
            logger.warn("Charge point {} speaks {}; display messages are offered for 2.0.1 only", chargePointId,
                    version);
            return;
        }
        if (!isReady()) {
            logger.debug("Display message for {} skipped — charge point not ready", chargePointId);
            return;
        }
        OcppCommands commands = commands();
        send(message).whenComplete((confirmation, ex) -> {
            if (ex != null) {
                logger.warn("Display message to {} failed: {}", chargePointId, ex.getMessage());
            } else if (commands.isAccepted(confirmation)) {
                updateState(CHANNEL_DISPLAY_MESSAGE, new StringType(text));
            } else {
                logger.debug("Charge point {} refused the display message: {}", chargePointId, confirmation);
            }
        });
    }

    /**
     * Payload {@code {"vendorId":…,"messageId":…,"data":…}}; the DataTransfer answer is published back on the same
     * channel.
     */
    private void sendCustomMessage(String request) {
        JsonObject json;
        try {
            json = JsonParser.parseString(request).getAsJsonObject();
        } catch (RuntimeException e) {
            logger.warn("Custom message for {} is not a JSON object: {}", chargePointId, request);
            return;
        }
        JsonElement vendor = json.get("vendorId");
        if (vendor == null || !vendor.isJsonPrimitive()) {
            logger.warn("Custom message for {} needs a vendorId", chargePointId);
            return;
        }
        JsonElement messageId = json.get("messageId");
        JsonElement data = json.get("data");
        Request message = commands().customMessage(vendor.getAsString(),
                messageId == null || messageId.isJsonNull() ? null : messageId.getAsString(),
                data == null || data.isJsonNull() ? null : data);
        if (message == null) {
            logger.warn("Charge point {} speaks {}; custom messages are offered for 2.0.1 only", chargePointId,
                    version);
            return;
        }
        if (!isReady()) {
            logger.debug("Custom message for {} skipped — charge point not ready", chargePointId);
            return;
        }
        send(message).whenComplete((confirmation, ex) -> {
            if (ex != null) {
                logger.warn("Custom message to {} failed: {}", chargePointId, ex.getMessage());
                return;
            }
            updateState(CHANNEL_CUSTOM_MESSAGE, new StringType(describeCustomResponse(confirmation)));
        });
    }

    private static String describeCustomResponse(@Nullable Confirmation confirmation) {
        JsonObject answer = new JsonObject();
        if (confirmation instanceof DataTransferResponse response) {
            answer.addProperty("status", String.valueOf(response.getStatus()));
            Object data = response.getData();
            if (data != null) {
                answer.add("data", GSON.toJsonTree(data));
            }
        } else {
            answer.addProperty("status", String.valueOf(confirmation));
        }
        return answer.toString();
    }

    private void setLocalAuthList(List<String> tags) {
        localAuthList = tags;
        updateProperty(PROPERTY_LOCAL_AUTH_LIST, tags.isEmpty() ? null : String.join(",", tags));
        updateState(CHANNEL_LOCAL_AUTH_LIST, new StringType(String.join(",", tags)));
        if (isReady() && Boolean.TRUE.equals(capabilities.supportsLocalAuthList().orElse(false))) {
            provisionLocalAuthList(tags, null).whenComplete((confirmation, ex) -> {
                if (ex != null) {
                    logger.warn("SendLocalList to {} failed: {}", chargePointId, ex.getMessage());
                }
            });
        }
    }

    @Override
    public void initialize() {
        OcppChargePointConfiguration config = getConfigAs(OcppChargePointConfiguration.class);
        chargePointId = config.chargePointId;
        configSettleSeconds = config.configSettleSeconds;
        meterless = config.meterless;
        extraConfig = config.extraConfig;
        heartbeat = config.heartbeat;
        String savedAuthList = getThing().getProperties().get(PROPERTY_LOCAL_AUTH_LIST);
        if (savedAuthList != null && !savedAuthList.isBlank()) {
            localAuthList = parseTagList(savedAuthList);
            updateState(CHANNEL_LOCAL_AUTH_LIST, new StringType(String.join(",", localAuthList)));
        }
        if (chargePointId.isBlank()) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "@text/offline.configuration-error.missing-charge-point-id");
            return;
        }
        OcppServerBridgeHandler serverHandler = serverHandler();
        if (serverHandler == null) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.BRIDGE_UNINITIALIZED);
            return;
        }
        this.server = serverHandler;
        updateStatus(ThingStatus.UNKNOWN);
        serverHandler.registerChargePoint(chargePointId, this);
    }

    @Override
    public void bridgeStatusChanged(ThingStatusInfo bridgeStatusInfo) {
        // Not super: bridge re-init leaves its charge-point map empty; must re-register.
        if (bridgeStatusInfo.getStatus() == ThingStatus.ONLINE) {
            OcppServerBridgeHandler serverHandler = serverHandler();
            if (serverHandler != null && !chargePointId.isBlank()) {
                this.server = serverHandler;
                if (getThing().getStatus() != ThingStatus.ONLINE) {
                    updateStatus(ThingStatus.UNKNOWN);
                }
                serverHandler.registerChargePoint(chargePointId, this);
            }
        } else {
            cancelScheduledWork();
            synchronized (stateLock) {
                session = null;
                operational = false;
            }
            failPendingSends();
            updateState(CHANNEL_CONNECTED, OnOffType.OFF);
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.BRIDGE_OFFLINE);
        }
    }

    @Override
    public void dispose() {
        cancelScheduledWork();
        OcppServerBridgeHandler serverHandler = server;
        if (serverHandler != null) {
            serverHandler.unregisterChargePoint(chargePointId, this);
        }
        server = null;
        synchronized (stateLock) {
            session = null;
            operational = false;
        }
        failPendingSends();
        connectors.clear();
        transactions.clear();
    }

    private void cancelScheduledWork() {
        cancel(bootConfigTask);
        cancel(livenessTask);
        cancel(statusFallbackTask);
        cancel(readyTask);
        bootConfigTask = null;
        livenessTask = null;
        statusFallbackTask = null;
        readyTask = null;
    }

    private @Nullable OcppServerBridgeHandler serverHandler() {
        Bridge bridge = getBridge();
        if (bridge == null) {
            return null;
        }
        BridgeHandler handler = bridge.getHandler();
        return handler instanceof OcppServerBridgeHandler serverBridgeHandler ? serverBridgeHandler : null;
    }

    public void registerConnector(int connectorId, OcppConnectorHandler handler) {
        connectors.put(connectorId, handler);
    }

    public void unregisterConnector(int connectorId, OcppConnectorHandler connector) {
        connectors.remove(connectorId, connector);
    }

    private record DefaultProfile(ThingUID writer, boolean stop) {
    }

    void defaultProfileWritten(int connectorId, ThingUID connector, boolean stop) {
        defaultProfiles.put(connectorId, new DefaultProfile(connector, stop));
    }

    /** @return whether another Thing wrote the default profile of {@code connectorId} last, and it was no stop */
    boolean holdsLimitOfAnother(int connectorId, ThingUID connector) {
        DefaultProfile last = defaultProfiles.get(connectorId);
        return last != null && !last.stop() && !last.writer().equals(connector);
    }

    /**
     * A charger has one ChargePointMaxProfile, on connector 0. Two connectors sending their cap that way would
     * overwrite each other's, and a clear-limit on one would clear both, so the lowest-numbered connector in that
     * mode keeps it.
     *
     * @return that connector's id when it is not {@code connectorId}, else 0
     */
    public int otherChargePointMaxConnector(int connectorId) {
        int lowest = connectors.entrySet().stream().filter(e -> e.getValue().sendsChargePointMax(e.getKey()))
                .mapToInt(Map.Entry::getKey).min().orElse(connectorId);
        return lowest < connectorId ? lowest : 0;
    }

    public @Nullable ExternalMeter externalMeter(int connectorId) {
        OcppConnectorHandler connector = connectors.get(connectorId);
        return connector != null ? connector.externalMeter(connectorId) : null;
    }

    /**
     * An item metering a connector: {@code power} = integrate over the session, else cumulative; {@code kilo} =
     * k-prefixed unit.
     */
    public record ExternalMeter(String itemName, boolean power, boolean kilo) {
    }

    public CompletionStage<Confirmation> send(Request request) {
        return send(request, null, null);
    }

    /** @param wanted must not block or take a lock: it runs while the queue is held */
    CompletionStage<Confirmation> send(Request request, BooleanSupplier wanted) {
        return send(request, null, wanted);
    }

    private CompletionStage<Confirmation> send(Request request, BootConfigRun run) {
        return send(request, run, null);
    }

    private CompletionStage<Confirmation> send(Request request, @Nullable BootConfigRun run,
            @Nullable BooleanSupplier wanted) {
        UUID localSession = session;
        if (localSession == null) {
            return CompletableFuture
                    .failedFuture(new IllegalStateException("Charger " + chargePointId + " is offline"));
        }
        CompletableFuture<Confirmation> future = new CompletableFuture<>();
        PendingSend pending = new PendingSend(localSession, request, future, run, wanted);
        if (!operational) {
            if (pendingSends.size() >= PENDING_SEND_LIMIT) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Charger " + chargePointId + " not ready and its queue is full"));
            }
            pendingSends.add(pending);
            expireWhenNeverReady(pending);
            if (session == null) {
                if (pendingSends.remove(pending)) {
                    future.completeExceptionally(
                            new IllegalStateException("Charger " + chargePointId + " disconnected"));
                }
            } else if (operational && pendingSends.remove(pending)) {
                enqueue(pending);
            }
            return future;
        }
        enqueue(pending);
        return future;
    }

    private void expireWhenNeverReady(PendingSend pending) {
        scheduler.schedule(() -> {
            if (pendingSends.remove(pending)) {
                pending.future().completeExceptionally(new TimeoutException("Charger " + chargePointId
                        + " did not become ready within " + PENDING_SEND_TIMEOUT_SECONDS + "s"));
            }
        }, PENDING_SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /** Sends before the charger counts as ready, unless a newer boot than {@code run} arrives first. */
    CompletionStage<Confirmation> sendNow(Request request, BootConfigRun run) {
        UUID localSession = session;
        if (localSession == null) {
            return CompletableFuture
                    .failedFuture(new IllegalStateException("Charger " + chargePointId + " is offline"));
        }
        CompletableFuture<Confirmation> future = new CompletableFuture<>();
        enqueue(new PendingSend(localSession, request, future, run, null));
        return future;
    }

    private void enqueue(PendingSend pending) {
        boolean full = false;
        boolean startDrain = false;
        long epoch = 0;
        synchronized (dispatchLock) {
            if (outbound.size() >= OUTBOUND_LIMIT) {
                full = true;
            } else {
                outbound.add(pending);
                if (!dispatching) {
                    dispatching = true;
                    epoch = dispatchEpoch;
                    startDrain = true;
                }
            }
        }
        if (full) {
            pending.future().completeExceptionally(
                    new IllegalStateException("Charger " + chargePointId + " outbound queue is full"));
            return;
        }
        if (startDrain) {
            drainOutbound(epoch);
        }
    }

    private void drainOutbound(long epoch) {
        while (true) {
            PendingSend next;
            boolean superseded;
            boolean overtaken;
            boolean withdrawn;
            List<PendingSend> held = List.of();
            synchronized (dispatchLock) {
                if (epoch != dispatchEpoch) {
                    return;
                }
                next = poll(outbound);
                if (next == null) {
                    dispatching = false;
                    return;
                }
                UUID localSession = session;
                superseded = localSession == null || !next.session().equals(localSession);
                BootConfigRun run = next.run();
                overtaken = run != null && !isCurrent(run);
                BooleanSupplier wanted = next.wanted();
                if (!superseded && run == null && !operational) {
                    held = holdBack(next);
                }
                withdrawn = held.isEmpty() && !superseded && !overtaken && wanted != null && !wanted.getAsBoolean();
                if (held.isEmpty() && !superseded && !overtaken && !withdrawn) {
                    inFlight = next;
                }
            }
            if (!held.isEmpty()) {
                held.forEach(this::expireWhenNeverReady);
                // The boot may have been answered since, and then nobody else empties the queue.
                flushPendingSends(next.session());
                continue;
            }
            if (superseded) {
                next.future().completeExceptionally(
                        new IllegalStateException("Charger " + chargePointId + " reconnected; request superseded"));
                continue;
            }
            if (overtaken) {
                next.future().completeExceptionally(new CancellationException("a newer boot replaced the request"));
                continue;
            }
            if (withdrawn) {
                next.future().completeExceptionally(
                        new IllegalStateException("the request was withdrawn before it was sent"));
                continue;
            }
            PendingSend current = next;
            transmit(current.session(), current.request()).whenComplete((confirmation, ex) -> {
                boolean live;
                synchronized (dispatchLock) {
                    live = epoch == dispatchEpoch;
                    if (live) {
                        inFlight = null;
                    }
                }
                if (!live) {
                    return;
                }
                if (ex != null) {
                    current.future().completeExceptionally(ex);
                } else {
                    current.future().complete(confirmation);
                }
                drainOutbound(epoch);
            });
            return;
        }
    }

    /**
     * Takes what a boot overtook back off the outbound queue, ahead of anything asked for since, so that an older
     * limit does not end up overriding a newer one. Called with the dispatch lock held.
     */
    private List<PendingSend> holdBack(PendingSend first) {
        List<PendingSend> held = new ArrayList<>();
        held.add(first);
        outbound.stream().filter(pending -> pending.run() == null).forEach(held::add);
        outbound.removeIf(pending -> pending.run() == null);
        for (int i = held.size() - 1; i >= 0; i--) {
            pendingSends.addFirst(held.get(i));
        }
        return held;
    }

    private CompletionStage<Confirmation> transmit(UUID localSession, Request request) {
        OcppServerBridgeHandler serverHandler = server;
        OcppTransport transport = serverHandler != null ? serverHandler.getTransport() : null;
        if (transport == null) {
            return CompletableFuture
                    .failedFuture(new IllegalStateException("Charger " + chargePointId + " is offline"));
        }
        // OCPP 1.6 §4.6 lets a charger skip Heartbeat while other traffic flows (Alfen does), so a reply
        // counts as activity.
        return transport.send(localSession, request).whenComplete((confirmation, ex) -> {
            if (localSession.equals(session) && (ex == null || OcppConnectorHandler.isCallError(ex))) {
                recordActivity();
            }
        });
    }

    private void becomeReady(UUID expectedSession) {
        becomeReady(expectedSession, null);
    }

    /**
     * @param run the boot configuration this readiness belongs to, or null when it holds for whichever is current
     * @return false when a newer boot or session has taken over from {@code run}
     */
    boolean becomeReady(UUID expectedSession, @Nullable BootConfigRun run) {
        synchronized (stateLock) {
            if (!expectedSession.equals(session) || (run != null && !isCurrent(run))) {
                return false;
            }
            if (operational) {
                return true;
            }
            operational = true;
        }
        flushPendingSends(expectedSession);
        if (isReadyOn(expectedSession)) {
            connectors.values().forEach(OcppConnectorHandler::onChargePointReady);
        }
        return true;
    }

    private void flushPendingSends(UUID expectedSession) {
        PendingSend pending;
        // A boot arriving meanwhile shuts the queue again; what is left waits for its answer.
        while (isReadyOn(expectedSession) && (pending = poll(pendingSends)) != null) {
            enqueue(pending);
        }
    }

    private boolean isReadyOn(UUID expectedSession) {
        return operational && expectedSession.equals(session);
    }

    private void failPendingSends() {
        List<PendingSend> toFail = new ArrayList<>();
        PendingSend pending;
        while ((pending = poll(pendingSends)) != null) {
            toFail.add(pending);
        }
        synchronized (dispatchLock) {
            // Library never completes an in-flight request on session close; abandon it.
            dispatchEpoch++;
            PendingSend current = inFlight;
            if (current != null) {
                toFail.add(current);
                inFlight = null;
            }
            PendingSend queued;
            while ((queued = poll(outbound)) != null) {
                toFail.add(queued);
            }
            dispatching = false;
        }
        for (PendingSend p : toFail) {
            p.future().completeExceptionally(new IllegalStateException("Charger " + chargePointId + " disconnected"));
        }
    }

    public OcppCommands commands() {
        return version == OcppVersion.V2_0_1 ? COMMANDS_201 : COMMANDS_16;
    }

    public boolean isReady() {
        return session != null && operational;
    }

    public void onConnected(UUID session, OcppVersion version) {
        synchronized (stateLock) {
            bootAccepted = false;
            awaitingBootAnswer = false;
            operational = false;
            this.session = session;
            this.version = version;
            cancel(readyTask);
            readyTask = null;
        }
        failPendingSends();
        logger.debug("Charge point {} online on session {}", chargePointId, session);
        updateStatus(ThingStatus.ONLINE);
        updateState(CHANNEL_CONNECTED, OnOffType.ON);
        recordActivity();
        // OCPP 1.6 forbids any request before the BootNotification is accepted.
        synchronized (stateLock) {
            if (session.equals(this.session)) {
                cancel(statusFallbackTask);
                statusFallbackTask = scheduler.schedule(() -> reconnectedWithoutBoot(session), STATUS_FALLBACK_SECONDS,
                        TimeUnit.SECONDS);
            }
        }
    }

    private void requestConnectorStatuses() {
        for (OcppConnectorHandler connector : connectors.values()) {
            connector.requestStatus();
        }
        triggerUndiscoveredConnectors(null);
    }

    private void requestConnectorStatusesNow(BootConfigRun run) {
        for (OcppConnectorHandler connector : connectors.values()) {
            connector.requestStatusNow(run);
        }
        triggerUndiscoveredConnectors(run);
    }

    private void triggerUndiscoveredConnectors(@Nullable BootConfigRun beforeReady) {
        int count = capabilities.numberOfConnectors().orElse(0);
        for (int id = 1; id <= count; id++) {
            if (connectors.containsKey(id)) {
                continue;
            }
            int connectorId = id;
            Request request = commands().triggerStatusNotification(connectorId);
            CompletionStage<Confirmation> result = beforeReady != null ? sendNow(request, beforeReady) : send(request);
            result.whenComplete((confirmation, ex) -> {
                if (ex != null) {
                    logger.debug("TriggerMessage[StatusNotification] for undiscovered connector {} on {} failed: {}",
                            connectorId, chargePointId, ex.toString());
                }
            });
        }
    }

    public void onDisconnected(UUID closedSession) {
        synchronized (stateLock) {
            if (!closedSession.equals(session)) {
                return; // a stale session closing after a reconnect — the charger is still live
            }
            session = null;
            operational = false;
            // Not after the lock, where a session that connects meanwhile would lose the work it just scheduled.
            cancelScheduledWork();
        }
        failPendingSends();
        updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                "@text/offline.communication-error.charger-disconnected");
        updateState(CHANNEL_CONNECTED, OnOffType.OFF);
    }

    public void onBootNotification(BootInfo boot) {
        UUID bootSession;
        int generation;
        synchronized (stateLock) {
            // From here on an earlier run is overtaken, before anything below gives it time for another write.
            bootAccepted = true;
            awaitingBootAnswer = true;
            operational = false;
            generation = bootConfigGeneration.incrementAndGet();
            bootSession = session;
            cancel(statusFallbackTask);
            statusFallbackTask = null;
            if (bootSession != null) {
                armReadyBackstop(new BootConfigRun(bootSession, generation));
            }
        }
        setProperty(Thing.PROPERTY_VENDOR, boot.vendor());
        setProperty(Thing.PROPERTY_MODEL_ID, boot.model());
        setProperty(Thing.PROPERTY_FIRMWARE_VERSION, boot.firmwareVersion());
        setProperty(Thing.PROPERTY_SERIAL_NUMBER, boot.serialNumber());
        recordActivity();
        if (boot.reboot()) {
            connectors.values().forEach(OcppConnectorHandler::onChargerBooted);
        }
        if (bootSession == null) {
            return;
        }
        scheduleBootConfig(new BootConfigRun(bootSession, generation));
    }

    /** The charger can be addressed once its BootNotification answer has left the transport. */
    public void onBootConfirmationSent(UUID bootSession) {
        becomeReady(bootSession);
    }

    public void onStatusNotification(StatusInfo status) {
        touch();
        int connectorId = status.connectorId();
        if (connectorId <= 0) {
            return; // connectorId 0 is a charger-wide status; no per-connector channel for it
        }
        Route route = route(connectorId);
        if (route != null) {
            route.connector().onStatusNotification(route.outlet(), status);
        } else if (!connectors.containsKey(connectorId)) {
            OcppServerBridgeHandler serverHandler = server;
            if (serverHandler != null) {
                serverHandler.connectorDiscovered(chargePointId, connectorId);
            }
        }
    }

    public void onMeterValues(MeterSample sample) {
        touch();
        int connectorId = sample.connectorId();
        if (connectorId <= 0) {
            return;
        }
        Route route = route(connectorId);
        if (route != null) {
            route.connector().onMeterValues(route.outlet(), sample);
        } else {
            logger.debug("MeterValues for {} connector {} with no matching thing", chargePointId, connectorId);
        }
    }

    private record Route(OcppConnectorHandler connector, int outlet) {
    }

    /** The handler applies the message only if it still serves the connector when it arrives. */
    private @Nullable Route route(int connectorId) {
        OcppConnectorHandler connector = connectors.get(connectorId);
        if (connector == null) {
            return null;
        }
        int outlet = connector.outletServing(connectorId, this);
        if (outlet == OcppConnectorHandler.NOT_SERVING) {
            logger.debug("Dropped a message for {} connector {}: its thing moved to another connector", chargePointId,
                    connectorId);
            return null;
        }
        return new Route(connector, outlet);
    }

    public void onHeartbeat() {
        touch();
    }

    public int getHeartbeatOverride() {
        return heartbeat;
    }

    public ChargerCapabilities getCapabilities() {
        return capabilities;
    }

    public void onTransactionStarted(TransactionEvent event) {
        touch();
        Integer eventConnector = event.connectorId();
        int connectorId = eventConnector == null ? 0 : eventConnector;
        int transactionId = event.transactionId();
        Route route = route(connectorId);
        if (route != null) {
            transactions.values().remove(connectorId);
            transactions.put(transactionId, connectorId);
            route.connector().onTransactionStarted(route.outlet(), event);
        }
    }

    public void onTransactionUpdated(TransactionEvent event) {
        touch();
        int transactionId = event.transactionId();
        Integer known = transactions.get(transactionId);
        Integer eventConnector = event.connectorId();
        int connectorId = known != null ? known : eventConnector != null ? eventConnector : 0;
        Route route = route(connectorId);
        if (route == null) {
            return;
        }
        if (known == null) {
            transactions.values().remove(connectorId);
            transactions.put(transactionId, connectorId);
        }
        route.connector().onTransactionUpdated(route.outlet(), event);
    }

    public void onTransactionEnded(TransactionEvent event) {
        touch();
        int transactionId = event.transactionId();
        Integer connectorId = transactions.remove(transactionId);
        OcppServerBridgeHandler serverHandler = server;
        if (connectorId == null && serverHandler != null) {
            connectorId = serverHandler.transactionConnector(transactionId, chargePointId);
        }
        if (connectorId == null) {
            return;
        }
        // Released first, so a connector re-initialising meanwhile cannot recover the transaction this ends.
        if (serverHandler != null) {
            serverHandler.forgetTransaction(transactionId);
        }
        Route route = route(connectorId);
        if (route != null) {
            route.connector().onTransactionEnded(route.outlet(), event);
        }
    }

    public @Nullable Integer recoverMeterStart(int transactionId) {
        OcppServerBridgeHandler serverHandler = server;
        return serverHandler != null ? serverHandler.meterStartOf(transactionId, chargePointId) : null;
    }

    public @Nullable String recoverRemoteId(int transactionId) {
        OcppServerBridgeHandler serverHandler = server;
        return serverHandler != null ? serverHandler.remoteIdOf(transactionId, chargePointId) : null;
    }

    public @Nullable Integer recoverTransactionId(int connectorId) {
        OcppServerBridgeHandler serverHandler = server;
        return serverHandler != null ? serverHandler.openTransactionFor(chargePointId, connectorId) : null;
    }

    /** The route stays until the stop arrives or the connector starts another transaction. */
    public void transactionCompleted(int transactionId) {
        OcppServerBridgeHandler serverHandler = server;
        if (serverHandler != null) {
            serverHandler.releaseTransaction(transactionId);
        }
    }

    private void scheduleBootConfig(BootConfigRun run) {
        synchronized (stateLock) {
            if (!isCurrent(run)) {
                return; // the tasks are the newer boot's by now
            }
            armReadyBackstop(run);
            cancel(bootConfigTask);
            bootConfigTask = scheduler.schedule(() -> runBootConfig(run), Math.max(0, configSettleSeconds),
                    TimeUnit.SECONDS);
        }
    }

    private void armReadyBackstop(BootConfigRun run) {
        cancel(readyTask);
        readyTask = scheduler.schedule(() -> becomeReady(run.session(), run), BOOT_READY_BACKSTOP_MILLIS,
                TimeUnit.MILLISECONDS);
    }

    private void runBootConfig(BootConfigRun run) {
        if (superseded(run)) {
            return;
        }
        readCapabilities(run);
    }

    private boolean superseded(BootConfigRun run) {
        if (isCurrent(run)) {
            return false;
        }
        logger.debug("Boot config for {} abandoned — a newer session or boot replaced it", chargePointId);
        return true;
    }

    private boolean isCurrent(BootConfigRun run) {
        return run.session().equals(session) && run.generation() == bootConfigGeneration.get();
    }

    /** 2.0.1 answers GetBaseReport with NotifyReport messages, not in the response. */
    public void onCapabilities(Map<String, String> configurationKeys) {
        capabilities = ChargerCapabilities.fromKeys(configurationKeys);
        localAuthListSupported = Boolean.TRUE.equals(capabilities.supportsLocalAuthList().orElse(false));
        publishCapabilities(capabilities);
        connectors.values().forEach(OcppConnectorHandler::onCapabilitiesRead);
        UUID currentSession = session;
        if (currentSession != null) {
            reconcileLocalAuthList(new BootConfigRun(currentSession, bootConfigGeneration.get()));
        }
    }

    private void readCapabilities(BootConfigRun run) {
        if (version == OcppVersion.V2_0_1) {
            // The device model arrives as NotifyReport messages, so the burst cannot wait on this.
            OcppCommands commands = commands();
            send(commands.readCapabilities(), run).whenComplete((confirmation, ex) -> {
                if (ex != null || !commands.isAccepted(confirmation)) {
                    logger.debug("Capability read for {} failed: {}", chargePointId,
                            ex != null ? ex.getMessage() : confirmation);
                    // No report follows to do it.
                    if (isCurrent(run)) {
                        reconcileLocalAuthList(run);
                    }
                }
            });
            runBootConfigBurst(run, false);
            return;
        }
        send(new GetConfigurationRequest(), run).whenComplete((confirmation, ex) -> {
            if (superseded(run)) {
                return;
            }
            boolean read = applyCapabilities(confirmation, ex);
            if (read) {
                connectors.values().forEach(OcppConnectorHandler::onCapabilitiesRead);
            }
            reconcileLocalAuthList(run);
            runBootConfigBurst(run, !read);
        });
    }

    /**
     * A charger that stayed up across a binding restart sends no BootNotification; it is taken as ready and its config
     * re-read.
     */
    void reconnectedWithoutBoot(UUID connectedSession) {
        BootConfigRun run;
        synchronized (stateLock) {
            // Claimed together with the check, so a boot arriving now takes over from this run and not the reverse.
            if (bootAccepted || !connectedSession.equals(session)) {
                return;
            }
            run = new BootConfigRun(connectedSession, bootConfigGeneration.incrementAndGet());
        }
        logger.debug("Charge point {} reconnected without booting; treating it as ready", chargePointId);
        if (!becomeReady(connectedSession, run)) {
            return;
        }
        readCapabilities(run);
        requestConnectorStatusesNow(run);
    }

    /** @return whether the charger reported its configuration; what it reported before a reboot is not reused */
    private boolean applyCapabilities(@Nullable Confirmation confirmation, @Nullable Throwable ex) {
        if (!(confirmation instanceof GetConfigurationConfirmation reported)) {
            logger.debug("Charge point {} did not report its configuration ({}); continuing with defaults",
                    chargePointId, ex == null ? confirmation : ex.getMessage());
            capabilities = ChargerCapabilities.unknown();
            return false;
        }
        capabilities = ChargerCapabilities.from(reported);
        localAuthListSupported = Boolean.TRUE.equals(capabilities.supportsLocalAuthList().orElse(false));
        publishCapabilities(capabilities);
        return true;
    }

    private void publishCapabilities(ChargerCapabilities caps) {
        if (caps.isEmpty()) {
            logger.debug("Charge point {} reported no configuration", chargePointId);
            return;
        }
        logger.debug("Charge point {} capabilities: {}", chargePointId, caps.summary());
        if (logger.isDebugEnabled()) {
            caps.raw().forEach((key, value) -> logger.debug("  {} {} = {}{}", chargePointId, key, value,
                    caps.isWritable(key) ? "" : "  (read-only)"));
        }
        caps.featureProfiles()
                .ifPresent(profiles -> updateProperty("ocppSupportedFeatureProfiles", String.join(", ", profiles)));
        caps.allowedChargingRateUnits()
                .ifPresent(units -> updateProperty("ocppChargingRateUnit", String.join(", ", units)));
        caps.heartbeatIntervalSeconds().ifPresent(seconds -> updateProperty("ocppHeartbeatInterval", seconds + " s"));
    }

    /**
     * @param readFailed the charger's configuration could not be read, so a fingerprint match cannot be taken as
     *            proof that it still holds its settings
     */
    private void runBootConfigBurst(BootConfigRun run, boolean readFailed) {
        if (superseded(run)) {
            return;
        }
        OcppServerBridgeHandler serverHandler = server;
        if (serverHandler == null) {
            return;
        }
        OcppServerConfiguration config = serverHandler.getServerConfig();
        Map<String, String> extra = extraConfigEntries(config);
        String fingerprint = configFingerprint(config, extra);
        if (!fingerprint.equals(attemptedConfigFingerprint)) {
            attemptedConfigFingerprint = fingerprint;
            bootConfigAttempts.set(0);
            acceptedMeasurands.clear();
        }
        if (fingerprint.equals(appliedConfigFingerprint)) {
            if (!readFailed && stillSetOnCharger(config, extra)) {
                logger.debug("Boot config for {} already applied; skipping", chargePointId);
                requestConnectorStatuses();
                return;
            }
            logger.debug("Boot config for {} cannot be confirmed as still set; sending it again", chargePointId);
            appliedConfigFingerprint = null;
            bootConfigAttempts.set(0);
        }
        if (bootConfigAttempts.get() >= MAX_BOOT_CONFIG_ATTEMPTS) {
            logger.debug("Boot config for {} not attempted again after {} failed tries", chargePointId,
                    MAX_BOOT_CONFIG_ATTEMPTS);
            requestConnectorStatuses();
            return;
        }
        List<BootConfigStep> steps = new ArrayList<>();
        if (meterless) {
            addConfigStep(steps, run, "ClockAlignedDataInterval", "0");
        } else {
            if (config.meterValueSampleInterval >= 0) {
                addConfigStep(steps, run, "MeterValueSampleInterval",
                        Integer.toString(config.meterValueSampleInterval));
            }
            if (!config.meterValuesData.isBlank()) {
                addMeasurandStep(steps, run, "MeterValuesSampledData",
                        startingMeasurands(config, "MeterValuesSampledData"));
                addMeasurandStep(steps, run, "MeterValuesAlignedData",
                        startingMeasurands(config, "MeterValuesAlignedData"));
            }
            if (config.clockAlignedDataInterval >= 0) {
                addConfigStep(steps, run, "ClockAlignedDataInterval",
                        Integer.toString(config.clockAlignedDataInterval));
            }
        }
        if (config.disableRemoteTxAuthorization) {
            addConfigStep(steps, run, "AuthorizeRemoteTxRequests", "false");
        }
        extra.forEach((key, value) -> addConfigStep(steps, run, key, value));
        runBootConfigStep(steps, 0, fingerprint, run, new AtomicBoolean(true));
    }

    /** A setting the negotiated OCPP version cannot express is skipped, not queued as a step that can only fail. */
    private void addConfigStep(List<BootConfigStep> steps, BootConfigRun run, String key, String value) {
        Request request = commands().setConfiguration(key, value);
        if (request == null) {
            logger.debug("Charge point {} has no {} setting on {}", chargePointId, key, version);
            return;
        }
        steps.add(() -> send(request, run).toCompletableFuture());
    }

    private void addMeasurandStep(List<BootConfigStep> steps, BootConfigRun run, String key, String value) {
        if (commands().setConfiguration(key, value) == null) {
            logger.debug("Charge point {} has no {} setting on {}", chargePointId, key, version);
            return;
        }
        steps.add(() -> negotiateMeasurand(run, key, value));
    }

    /**
     * Whether the charger still reports the settings it accepted. A charger that resets them when it
     * reboots reports something else, and a setting it does not report at all cannot be confirmed.
     */
    private boolean stillSetOnCharger(OcppServerConfiguration config, Map<String, String> extra) {
        Map<String, String> reported = capabilities.raw();
        if (reported.isEmpty()) {
            return true;
        }
        Map<String, String> wanted = new LinkedHashMap<>();
        if (meterless) {
            wanted.put("ClockAlignedDataInterval", "0");
        } else {
            if (config.meterValueSampleInterval >= 0) {
                wanted.put("MeterValueSampleInterval", Integer.toString(config.meterValueSampleInterval));
            }
            if (config.clockAlignedDataInterval >= 0) {
                wanted.put("ClockAlignedDataInterval", Integer.toString(config.clockAlignedDataInterval));
            }
        }
        if (config.disableRemoteTxAuthorization) {
            wanted.put("AuthorizeRemoteTxRequests", "false");
        }
        wanted.putAll(extra);
        for (Map.Entry<String, String> entry : wanted.entrySet()) {
            if (!entry.getValue().equalsIgnoreCase(reported.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    private String configFingerprint(OcppServerConfiguration config, Map<String, String> extra) {
        return chargePointId + "|" + meterless + "|" + config.meterValueSampleInterval + "|"
                + config.clockAlignedDataInterval + "|" + config.meterValuesData + "|"
                + config.disableRemoteTxAuthorization + "|" + extra;
    }

    /** The server's entries first, then the charge point's, so a key in both is sent once with the latter's value. */
    private Map<String, String> extraConfigEntries(OcppServerConfiguration config) {
        Map<String, String> entries = new LinkedHashMap<>();
        for (List<String> source : List.of(config.extraConfig, extraConfig)) {
            for (String pair : source) {
                int equals = pair.indexOf('=');
                String key = equals < 0 ? "" : pair.substring(0, equals).trim();
                if (key.isEmpty()) {
                    logger.debug("Ignoring extraConfig entry '{}' for {}: not key=value", pair, chargePointId);
                } else {
                    entries.put(key, pair.substring(equals + 1).trim());
                }
            }
        }
        return entries;
    }

    /**
     * The boot configuration is skipped once applied, so the list is reconciled on every connect instead: a list
     * edited while the charger was offline would otherwise never reach it.
     */
    private void reconcileLocalAuthList(BootConfigRun run) {
        if (!localAuthListSupported) {
            return;
        }
        List<String> tags = localAuthList;
        OcppServerBridgeHandler bridge = serverHandler();
        if (tags.isEmpty() && (bridge == null || !bridge.hasProvisionedLocalAuthList(chargePointId))) {
            return;
        }
        provisionLocalAuthList(tags, run).whenComplete((confirmation, ex) -> {
            if (ex != null && ex.getCause() instanceof CancellationException) {
                logger.debug("Local authorization list for {} left to a newer boot", chargePointId);
            } else if (ex != null) {
                logger.warn("SendLocalList to {} failed: {}", chargePointId, ex.getMessage());
            }
        });
    }

    /** @param run the boot the list is sent for, or null for a changed list, which a newer boot does not withdraw */
    private CompletableFuture<Confirmation> provisionLocalAuthList(List<String> tags, @Nullable BootConfigRun run) {
        OcppServerBridgeHandler server = serverHandler();
        int version = server == null ? 1 : server.localAuthListVersion(chargePointId, tags);
        OcppCommands commands = commands();
        return send(commands.readLocalListVersion(), run, null).thenCompose(current -> {
            Integer reported = commands.localListVersionOf(current);
            boolean installed = server != null && server.isLocalAuthListInstalled(chargePointId, version);
            // OCPP reports an emptied list as version 0, not the version that emptied it.
            if ((installed && Integer.valueOf(version).equals(reported))
                    || (tags.isEmpty() && Integer.valueOf(0).equals(reported))) {
                return CompletableFuture.completedFuture(current);
            }
            Map<String, TokenType> tokens = new LinkedHashMap<>();
            tags.forEach(tag -> tokens.put(tag, tokenTypeOf(tag)));
            return send(commands.sendLocalList(version, tokens), run, null).thenApply(result -> {
                logger.info("Local authorization list sent to {}: version {}, {} tag(s), {}", chargePointId, version,
                        tags.size(), result);
                if (server != null && commands.isAccepted(result)) {
                    server.localAuthListInstalled(chargePointId, version);
                }
                return result;
            });
        }).toCompletableFuture();
    }

    public TokenType tokenTypeOf(String token) {
        OcppServerBridgeHandler server = serverHandler();
        return server == null ? TokenType.UNKNOWN : server.tokenTypeOf(token);
    }

    private static List<String> parseTagList(String csv) {
        return java.util.stream.Stream.of(csv.split(",")).map(String::trim).filter(tag -> !tag.isEmpty()).toList();
    }

    private String startingMeasurands(OcppServerConfiguration config, String key) {
        return acceptedMeasurands.getOrDefault(key, config.meterValuesData);
    }

    private void runBootConfigStep(List<BootConfigStep> steps, int index, String fingerprint, BootConfigRun run,
            AtomicBoolean allSucceeded) {
        if (superseded(run)) {
            // A charger that drops the connection on every burst, or boots again out of one that is failing, must not
            // be offered it forever.
            if (!run.session().equals(session) || !allSucceeded.get()) {
                bootConfigAttempts.incrementAndGet();
            }
            return;
        }
        if (index >= steps.size()) {
            if (allSucceeded.get()) {
                appliedConfigFingerprint = fingerprint;
                bootConfigAttempts.set(0);
                if (!steps.isEmpty()) {
                    logger.debug("Boot config for {} complete ({} steps)", chargePointId, steps.size());
                }
            } else if (bootConfigAttempts.incrementAndGet() < MAX_BOOT_CONFIG_ATTEMPTS) {
                logger.warn("Boot config for {} did not fully land; will retry on its next boot", chargePointId);
            } else {
                logger.warn(
                        "Boot config for {} did not fully land after {} attempts; giving up until it is "
                                + "reconfigured or reconnects with different settings",
                        chargePointId, MAX_BOOT_CONFIG_ATTEMPTS);
            }
            requestConnectorStatuses();
            return;
        }
        steps.get(index).send().handle((confirmation, ex) -> {
            if (ex instanceof CancellationException) {
                logger.debug("Boot config step {}/{} for {} not finished — a newer boot replaced it", index + 1,
                        steps.size(), chargePointId);
            } else if (ex != null) {
                allSucceeded.set(false);
                logger.warn("Boot config step {}/{} for {} failed: {}", index + 1, steps.size(), chargePointId,
                        ex.getMessage());
            } else if (!isConfigApplied(confirmation)) {
                allSucceeded.set(false);
                logger.warn("Boot config step {}/{} for {} not applied: {}", index + 1, steps.size(), chargePointId,
                        configStatusOf(confirmation));
            }
            return null;
        }).thenRun(() -> runBootConfigStep(steps, index + 1, fingerprint, run, allSucceeded));
    }

    private boolean isConfigApplied(@Nullable Confirmation confirmation) {
        if (confirmation instanceof ChangeConfigurationConfirmation change
                && change.getStatus() == ConfigurationStatus.RebootRequired) {
            logger.warn("Boot config for {} accepted but needs a charger reboot to take effect", chargePointId);
        }
        return commands().isAccepted(confirmation) || commands().isNotApplicable(confirmation);
    }

    private String configStatusOf(@Nullable Confirmation confirmation) {
        return commands().describe(confirmation);
    }

    private CompletableFuture<Confirmation> negotiateMeasurand(BootConfigRun run, String key, String value) {
        CompletableFuture<Confirmation> result = new CompletableFuture<>();
        attemptMeasurand(run, key, value, result);
        return result;
    }

    private void attemptMeasurand(BootConfigRun run, String key, String value, CompletableFuture<Confirmation> result) {
        Request request = commands().setConfiguration(key, value);
        if (request == null) {
            logger.debug("Charge point {} has no {} setting to write on {}", chargePointId, key, version);
            result.completeExceptionally(new UnsupportedOperationException(key + " is not settable"));
            return;
        }
        send(request, run).whenComplete((confirmation, ex) -> {
            if (ex != null) {
                result.completeExceptionally(ex);
                return;
            }
            if (commands().isAccepted(confirmation)) {
                acceptedMeasurands.put(key, value);
            } else if (commands().isValueRejected(confirmation)) {
                String shorter = Measurands.dropLast(value);
                if (!shorter.isEmpty() && !shorter.equals(value)) {
                    if (!isCurrent(run)) {
                        // Not a failure: the shorter list was never tried.
                        result.completeExceptionally(
                                new CancellationException("a newer boot replaced the negotiation"));
                        return;
                    }
                    logger.debug("Charger {} rejected {}={}, retrying with {}", chargePointId, key, value, shorter);
                    attemptMeasurand(run, key, shorter, result);
                    return;
                }
            }
            result.complete(confirmation);
        });
    }

    private void touch() {
        if (!operational) {
            UUID currentSession = session;
            if (currentSession != null) {
                scheduler.execute(() -> readyUnlessBooting(currentSession));
            }
        }
        recordActivity();
    }

    /** A message says nothing about a boot that is still to be answered. */
    private void readyUnlessBooting(UUID currentSession) {
        BootConfigRun run;
        synchronized (stateLock) {
            if (awaitingBootAnswer) {
                return;
            }
            run = new BootConfigRun(currentSession, bootConfigGeneration.get());
        }
        becomeReady(currentSession, run);
    }

    private void recordActivity() {
        if (session == null) {
            return;
        }
        if (getThing().getStatus() != ThingStatus.ONLINE) {
            updateStatus(ThingStatus.ONLINE);
        }
        updateState(CHANNEL_LAST_SEEN, new DateTimeType());
        rearmLiveness();
    }

    private void rearmLiveness() {
        synchronized (stateLock) {
            cancel(livenessTask);
            livenessTask = scheduler.schedule(this::onLivenessTimeout, livenessThresholdSeconds(), TimeUnit.SECONDS);
        }
    }

    private long livenessThresholdSeconds() {
        OcppServerBridgeHandler serverHandler = server;
        int serverDefault = serverHandler != null ? serverHandler.getServerConfig().heartbeatInterval : 300;
        return livenessThreshold(heartbeat, capabilities.heartbeatIntervalSeconds(), serverDefault);
    }

    static long livenessThreshold(int heartbeatOverride, OptionalInt reportedHeartbeat, int serverDefault) {
        // A charger may beat at its own reported interval rather than the negotiated one; size from the
        // longer.
        int negotiated = heartbeatOverride > 0 ? heartbeatOverride : serverDefault;
        int effective = Math.max(negotiated, reportedHeartbeat.orElse(0));
        if (effective <= 0) {
            effective = 300;
        }
        return Math.max(LIVENESS_FLOOR_SECONDS, 2L * effective + 60L);
    }

    private void onLivenessTimeout() {
        UUID localSession = session;
        if (localSession == null) {
            return;
        }
        logger.debug("Charge point {} silent beyond {}s; forcing a reconnect", chargePointId,
                livenessThresholdSeconds());
        OcppServerBridgeHandler serverHandler = server;
        OcppTransport transport = serverHandler != null ? serverHandler.getTransport() : null;
        synchronized (stateLock) {
            if (!localSession.equals(session)) {
                return; // already reconnected on a newer session — leave it live
            }
            session = null;
            operational = false;
        }
        failPendingSends();
        if (transport != null) {
            transport.closeSession(localSession);
        }
        updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                "@text/offline.communication-error.liveness-timeout");
        updateState(CHANNEL_CONNECTED, OnOffType.OFF);
    }

    private static void cancel(@Nullable ScheduledFuture<?> task) {
        if (task != null) {
            task.cancel(false);
        }
    }

    private void setProperty(String name, @Nullable String value) {
        if (value != null && !value.isBlank()) {
            updateProperty(name, value);
        }
    }
}
