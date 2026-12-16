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
package org.openhab.binding.aquatemp.internal.handler;

import static org.openhab.binding.aquatemp.internal.AquatempBindingConstants.*;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.client.HttpClient;
import org.openhab.binding.aquatemp.internal.AquatempDiscoveryService;
import org.openhab.binding.aquatemp.internal.api.AquatempApi;
import org.openhab.binding.aquatemp.internal.api.AquatempApiType;
import org.openhab.binding.aquatemp.internal.api.AquatempCommunicationException;
import org.openhab.binding.aquatemp.internal.config.BridgeConfiguration;
import org.openhab.binding.aquatemp.internal.dto.device.DataDTO;
import org.openhab.binding.aquatemp.internal.dto.device.DataObjectResult;
import org.openhab.binding.aquatemp.internal.dto.device.DeviceDTO;
import org.openhab.binding.aquatemp.internal.dto.device.DeviceStatusDTO;
import org.openhab.binding.aquatemp.internal.dto.device.ErrorDTO;
import org.openhab.binding.aquatemp.internal.dto.device.ObjectResult;
import org.openhab.binding.aquatemp.internal.util.AquatempUtil;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.storage.Storage;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.binding.BaseBridgeHandler;
import org.openhab.core.thing.binding.ThingHandler;
import org.openhab.core.thing.binding.ThingHandlerService;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.link.ItemChannelLink;
import org.openhab.core.thing.link.ItemChannelLinkRegistry;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.thing.util.ThingHandlerHelper;
import org.openhab.core.types.Command;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonSyntaxException;

/**
 * The {@link AquatempBridgeHandler} is responsible for handling the api connection.
 *
 * @author Ronny Grun - Initial contribution
 * @author Ronny Grun - Preserve channel and link metadata during migration
 */
@NonNullByDefault
public class AquatempBridgeHandler extends BaseBridgeHandler {
    private final Logger logger = LoggerFactory.getLogger(this.getClass());

    private final Storage<String> stateStorage;

    private static final String STORED_API_CALLS = "apiCalls";

    private final HttpClient httpClient;

    private @NonNullByDefault({}) AquatempApi api;

    protected @Nullable AquatempDiscoveryService discoveryService;

    private int apiCalls;
    private final Object apiCounterLock = new Object();
    private final Set<DeviceHandler> activeDeviceQueries = ConcurrentHashMap.newKeySet();
    private int pollingInterval = 90;
    private boolean countReset = true;

    private @Nullable ScheduledFuture<?> aquatempBridgePollingJob;

    private @Nullable ScheduledFuture<?> initJob;
    private volatile boolean disposed = false;
    private final Object pollingLock = new Object();
    private volatile long lifecycle;

    private volatile List<ObjectResult> deviceStatuses = List.of();
    private volatile Map<String, String> deviceNames = Map.of();

    private BridgeConfiguration config = new BridgeConfiguration();

    private final ItemChannelLinkRegistry linkRegistry;

    public AquatempBridgeHandler(Bridge bridge, Storage<String> stateStorage, HttpClient httpClient,
            ItemChannelLinkRegistry linkRegistry) {
        super(bridge);
        this.stateStorage = stateStorage;
        this.httpClient = httpClient;
        this.linkRegistry = linkRegistry;
    }

    public Map<String, String> getDeviceNameMap() {
        return deviceNames;
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        if (channelUID.getId().equals(CHANNEL_RUN_QUERY_ONCE) && OnOffType.ON.equals(command)) {
            logger.debug("Received command: CHANNEL_RUN_QUERY_ONCE");
            pollingDevices();
            updateState(CHANNEL_RUN_QUERY_ONCE, OnOffType.OFF);
        }
    }

    @Override
    public void dispose() {
        synchronized (pollingLock) {
            disposed = true;
            lifecycle++;
            stopAquatempBridgePolling();
            ScheduledFuture<?> currentInitJob = initJob;
            if (currentInitJob != null) {
                currentInitJob.cancel(true);
                initJob = null;
            }
        }
    }

    @Override
    public Collection<Class<? extends ThingHandlerService>> getServices() {
        return Set.of(AquatempDiscoveryService.class);
    }

    @Override
    public void initialize() {
        logger.debug("Initialize Aquatemp Accountservice");

        this.config = getConfigAs(BridgeConfiguration.class);
        synchronized (apiCounterLock) {
            String storedApiCalls = stateStorage.get(STORED_API_CALLS);
            apiCalls = storedApiCalls == null ? 0 : Integer.parseInt(storedApiCalls);
        }
        final long generation;
        synchronized (pollingLock) {
            disposed = false;
            generation = ++lifecycle;
            stopAquatempBridgePolling();
        }

        int thingTypeVersion = AquatempUtil.getThingTypeVersion(thing);
        if (thingTypeVersion < BRIDGE_THING_TYPE_VERSION) {
            migrateChannelIds();
        }

        AquatempApiType apiType;
        try {
            apiType = AquatempApiType.fromConfig(this.config.cloudApi);
        } catch (IllegalArgumentException e) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, e.getMessage());
            return;
        }
        api = new AquatempApi(this, httpClient, this.config.user, this.config.password, apiType,
                this.config.productIds);
        Runnable initializeBridge = () -> {
            if (!isCurrent(generation)) {
                return;
            }
            try {
                if (getAllDevices() && isCurrent(generation)) {
                    updateBridgeStatus(ThingStatus.ONLINE);
                }
            } catch (Exception e) {
                if (isCurrent(generation)) {
                    updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, e.getMessage());
                }
            } finally {
                if (isCurrent(generation)) {
                    startAquatempBridgePolling(getPollingInterval(), 1, generation);
                }
            }
        };
        synchronized (pollingLock) {
            if (isCurrent(generation)) {
                initJob = scheduleInitialization(initializeBridge);
            }
        }
    }

    ScheduledFuture<?> scheduleInitialization(Runnable task) {
        return scheduler.schedule(task, 0, TimeUnit.SECONDS);
    }

    void migrateChannelIds() {
        List<Channel> oldChannels = thing.getChannels();
        List<Channel> newChannels = new ArrayList<>(oldChannels.size());

        Map<ChannelUID, ChannelUID> renameMap = new LinkedHashMap<>();

        for (Channel channel : oldChannels) {
            String oldId = channel.getUID().getId();
            String newId = AquatempUtil.camelToHyphen(oldId);
            boolean updateChannelType = false;
            if (channel.getChannelTypeUID() == null) {
                newChannels.add(channel);
                continue;
            }
            String channelType = AquatempUtil
                    .camelToHyphen(Objects.requireNonNull(channel.getChannelTypeUID()).toString());
            channelType = channelType.replace(BINDING_ID + ":", "");

            if (channelType.contains("type-")) {
                channelType = channelType.replace("type-", "");
                updateChannelType = true;
            }

            if (!newId.equals(oldId) || updateChannelType) {
                logger.info("Migrating channel '{}' -> '{}'", oldId, newId);

                ChannelUID oldUid = channel.getUID();
                ChannelUID newUid = new ChannelUID(thing.getUID(), newId);

                ChannelTypeUID channelTypeUID = new ChannelTypeUID(BINDING_ID, channelType);
                if (!oldUid.equals(newUid)
                        && oldChannels.stream().anyMatch(existing -> existing.getUID().equals(newUid))) {
                    renameMap.put(oldUid, newUid);
                    continue;
                }
                Channel newChannel = ChannelBuilder.create(newUid, channel.getAcceptedItemType())
                        .withLabel(Objects.requireNonNullElse(channel.getLabel(), ""))
                        .withDescription(Objects.requireNonNullElse(channel.getDescription(), ""))
                        .withType(channelTypeUID).withProperties(channel.getProperties())
                        .withConfiguration(channel.getConfiguration()).withDefaultTags(channel.getDefaultTags())
                        .withKind(channel.getKind()).withAutoUpdatePolicy(channel.getAutoUpdatePolicy()).build();

                newChannels.add(newChannel);
                renameMap.put(oldUid, newUid);
            } else {
                newChannels.add(channel);
            }
        }

        if (renameMap.isEmpty()) {
            return;
        }

        updateThing(editThing().withChannels(newChannels).build());

        for (Map.Entry<ChannelUID, ChannelUID> e : renameMap.entrySet()) {
            ChannelUID oldUid = e.getKey();
            ChannelUID newUid = e.getValue();
            if (oldUid.equals(newUid)) {
                continue;
            }

            Collection<ItemChannelLink> links = new ArrayList<>(linkRegistry.getLinks(oldUid));

            for (ItemChannelLink link : links) {
                String item = link.getItemName();
                try {
                    linkRegistry.remove(link.getUID());
                } catch (Exception ex) {
                    logger.warn("Could not remove old link {} -> {}: {}", item, oldUid, ex.getMessage());
                }

                linkRegistry.add(new ItemChannelLink(item, newUid, link.getConfiguration()));
                logger.info("Re-linked item '{}' from '{}' to '{}'", item, oldUid.getId(), newUid.getId());
            }
        }
        updateProperty("thingTypeVersion", Integer.toString(BRIDGE_THING_TYPE_VERSION));
    }

    public boolean getAllDevices() {
        long generation = lifecycle;
        logger.trace("Loading Device List from Aquatemp Bridge");
        try {
            DeviceDTO devices = api.getAllDevices();
            if (!isCurrent(generation)) {
                return false;
            }
            countApiCalls();
            if (devices != null) {
                @Nullable
                List<ObjectResult> currentDevices = devices.objectResult;
                if (currentDevices == null) {
                    logger.warn("Device list is empty.");
                } else {
                    Map<String, String> names = new LinkedHashMap<>();
                    List<ObjectResult> statuses = new ArrayList<>();
                    for (ObjectResult deviceData : currentDevices) {
                        if (deviceData == null) {
                            continue;
                        }
                        String deviceId = deviceData.getIdentifier();
                        String deviceNickName = deviceData.getDisplayName();
                        if (deviceId != null && !deviceId.isBlank()) {
                            names.put(deviceId,
                                    deviceNickName == null || deviceNickName.isBlank() ? deviceId : deviceNickName);
                            statuses.add(deviceData);
                        }
                        logger.trace("Device ID: {} Nickname: {}", deviceId, deviceNickName);
                    }
                    deviceStatuses = List.copyOf(statuses);
                    deviceNames = Map.copyOf(names);
                }
                return true;
            }
        } catch (AquatempCommunicationException e) {
            if (isCurrent(generation)) {
                updateBridgeStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                        "Installation not reachable");
            }
        } catch (JsonSyntaxException | IllegalStateException e) {
            logger.warn("Parsing Aquatemp response fails: {}", e.getMessage());
        }
        return false;
    }

    public void getDeviceError(DeviceHandler handler) {
        long generation = lifecycle;
        if (!api.supportsFaultData()) {
            return;
        }
        String deviceId = handler.getDeviceId();
        logger.trace("Loading error-list from Aquatemp DeviceID: {}", deviceId);
        try {
            if (api.supportsDeviceFaultStatus()) {
                DeviceStatusDTO deviceStatus = api.getDeviceStatus(deviceId);
                if (!isCurrent(generation)) {
                    return;
                }
                countApiCalls();
                Boolean isFault = deviceStatus == null || deviceStatus.objectResult == null ? null
                        : deviceStatus.objectResult.isFault;
                if (isFault == null) {
                    logger.warn("Device fault status is missing for DeviceID: {}", deviceId);
                    return;
                }
                handler.handleDeviceFaultStatus(isFault);
                if (!isFault) {
                    return;
                }
            }
            ErrorDTO errors = api.getErrorsByDevice(deviceId);
            if (!isCurrent(generation)) {
                return;
            }
            countApiCalls();
            logger.trace("Errors:{}", errors);
            if (errors != null) {
                if (!api.supportsDeviceFaultStatus()
                        || (errors.objectResult != null && !errors.objectResult.isEmpty())) {
                    handler.handleUpdateError(errors);
                }
            }
        } catch (AquatempCommunicationException e) {
            if (isCurrent(generation)) {
                handler.updateThingStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                        "Device not reachable");
            }
            logger.trace("Device not reachable | {}", e.getMessage());
        } catch (JsonSyntaxException | IllegalStateException e) {
            logger.warn("Parsing Aquatemp response fails: {}", e.getMessage());
        }
    }

    public void controlDevice(String deviceCode, Map<String, String> parameters) throws AquatempCommunicationException {
        api.controlDevice(deviceCode, parameters);
    }

    public void controlTargetTemperature(String deviceCode, String value, String mode)
            throws AquatempCommunicationException {
        api.controlTargetTemperature(deviceCode, value, mode);
    }

    public void controlSilentMode(String deviceCode, String value) throws AquatempCommunicationException {
        api.controlSilentMode(deviceCode, value);
    }

    public void controlMode(String deviceCode, String mode, String currentTargetTemperature)
            throws AquatempCommunicationException {
        api.controlMode(deviceCode, mode, currentTargetTemperature);
    }

    private Integer getPollingInterval() {
        if (this.config.pollingInterval > 0) {
            return this.config.pollingInterval;
        } else {
            int availableApiCalls = this.config.apiCallLimit - this.config.bufferApiCommands;
            int activeDevices = Math.max(1, getAllActiveDevices());
            if (availableApiCalls <= 0) {
                logger.warn("API call limit ({}) must be greater than the command buffer ({})",
                        this.config.apiCallLimit, this.config.bufferApiCommands);
                return pollingInterval;
            }

            int calculatedInterval = (86400 / availableApiCalls * activeDevices) + 1;

            if (calculatedInterval < 60) {
                calculatedInterval = 60;
            }
            return calculatedInterval;
        }
    }

    private void countApiCalls() {
        String apiCallsAsString;
        synchronized (apiCounterLock) {
            apiCallsAsString = String.valueOf(++apiCalls);
            stateStorage.put(STORED_API_CALLS, apiCallsAsString);
        }
        updateState(COUNT_API_CALLS, DecimalType.valueOf(apiCallsAsString));
    }

    private void checkResetApiCalls() {
        synchronized (apiCounterLock) {
            resetApiCallsIfNeeded();
        }
    }

    private void resetApiCallsIfNeeded() {
        LocalTime time = LocalTime.now();
        if (time.isAfter(LocalTime.of(0, 0, 1)) && (time.isBefore(LocalTime.of(1, 0, 0)))) {
            if (countReset) {
                logger.debug("Resetting API call counts");
                apiCalls = 0;
                stateStorage.put(STORED_API_CALLS, "0");
                countReset = false;
            }
        } else {
            countReset = true;
        }
    }

    private void pollingDevices() {
        pollingDevices(lifecycle);
    }

    private void pollingDevices(long generation) {
        if (!isCurrent(generation)) {
            return;
        }
        if (getAllDevices() && isCurrent(generation)) {
            updateBridgeStatus(ThingStatus.ONLINE);
        }
        List<Thing> children = getThing().getThings().stream().filter(Thing::isEnabled).toList();
        for (Thing child : children) {
            if (!isCurrent(generation)) {
                return;
            }
            ThingHandler childHandler = child.getHandler();
            if (childHandler instanceof DeviceHandler deviceHandler
                    && ThingHandlerHelper.isHandlerInitialized(deviceHandler)) {
                pollDevice(deviceHandler, generation);
            }
        }
    }

    void pollDevice(DeviceHandler handler, long generation) {
        if (!isCurrent(generation) || !activeDeviceQueries.add(handler)) {
            return;
        }
        try {
            queryDevice(handler, generation);
        } finally {
            activeDeviceQueries.remove(handler);
        }
    }

    public void requestDeviceRefresh(DeviceHandler handler) {
        long generation = lifecycle;
        if (!isCurrent(generation) || !activeDeviceQueries.add(handler)) {
            return;
        }
        try {
            scheduler.execute(() -> {
                try {
                    if (handler.getThing().getHandler() == handler) {
                        queryDevice(handler, generation);
                    }
                } finally {
                    activeDeviceQueries.remove(handler);
                }
            });
        } catch (RejectedExecutionException e) {
            activeDeviceQueries.remove(handler);
            logger.debug("Could not schedule AquaTemp device refresh", e);
        }
    }

    private void queryDevice(DeviceHandler handler, long generation) {
        if (isCurrent(generation) && updateAllDataOfDevice(handler) && isCurrent(generation)) {
            checkDeviceStatus(handler);
            if (isCurrent(generation)) {
                getDeviceError(handler);
            }
        }
    }

    private Integer getAllActiveDevices() {
        Integer activeDevices = 0;
        List<Thing> bridgeChildren = getThing().getThings().stream().filter(Thing::isEnabled).toList();
        for (Thing bridgeChild : bridgeChildren) {
            ThingHandler childHandler = bridgeChild.getHandler();
            if (childHandler instanceof DeviceHandler) {
                activeDevices++;
            }
        }
        return activeDevices;
    }

    public boolean updateAllDataOfDevice(DeviceHandler handler) {
        long generation = lifecycle;
        String deviceId = handler.getDeviceId();
        logger.debug("Loading data from Device ID: {}", deviceId);
        try {
            DataDTO allData = api.getDataByCode(deviceId);
            if (!isCurrent(generation)) {
                return false;
            }
            countApiCalls();
            if (allData != null && allData.objectResult != null && !allData.objectResult.isEmpty()) {
                for (DataObjectResult dataObjectResult : allData.objectResult) {
                    String value = dataObjectResult.value;
                    String code = dataObjectResult.code;
                    logger.trace("DataObject: Code: {} | Value: {} ", code, value);
                }
                handler.handleUpdate(allData);
                return true;
            } else {
                handler.updateThingStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                        "Device data is unavailable");
            }
        } catch (AquatempCommunicationException e) {
            if (isCurrent(generation)) {
                handler.updateThingStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                        "Device not reachable");
            }
            logger.trace("Device not reachable | {}", e.getMessage());
        } catch (JsonSyntaxException | IllegalStateException e) {
            if (isCurrent(generation)) {
                handler.updateThingStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                        "Invalid device data received");
            }
            logger.debug("Parsing AquaTemp device data failed: {}", e.getMessage());
        }
        return false;
    }

    private void checkDeviceStatus(DeviceHandler handler) {
        logger.debug("Checking device status");
        String deviceId = handler.getDeviceId();
        for (ObjectResult deviceData : deviceStatuses) {
            if (deviceId.equals(deviceData.getIdentifier())) {
                if (!"ONLINE".equals(deviceData.deviceStatus)) {
                    handler.updateThingStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                            "Device not reachable");
                    logger.trace("Device not reachable | OFFLINE");
                }
            }
        }
    }

    private boolean isCurrent(long generation) {
        return !disposed && lifecycle == generation;
    }

    private void startAquatempBridgePolling(int pollingIntervalS, int initialDelay, long generation) {
        synchronized (pollingLock) {
            if (isCurrent(generation)) {
                schedulePolling(pollingIntervalS, initialDelay, generation);
            }
        }
        if (isCurrent(generation)) {
            updateProperty("pollingInterval [s]", String.valueOf(pollingIntervalS));
        }
    }

    private void schedulePolling(int pollingIntervalS, int initialDelay, long generation) {
        ScheduledFuture<?> currentPollingJob = aquatempBridgePollingJob;
        if (currentPollingJob == null) {
            pollingInterval = pollingIntervalS;
            aquatempBridgePollingJob = schedulePoll(() -> {
                if (!isCurrent(generation)) {
                    return;
                }
                try {
                    api.checkExpiringToken();
                    if (!isCurrent(generation)) {
                        return;
                    }
                    checkResetApiCalls();
                    if (!config.disablePolling) {
                        logger.debug("Running refresh job scheduled every {} seconds for '{}'", pollingIntervalS,
                                getThing().getUID());
                        pollingDevices(generation);
                        if (!isCurrent(generation)) {
                            return;
                        }
                        int newPollingInterval = getPollingInterval();
                        if (newPollingInterval != pollingInterval) {
                            updateBridgePollingInterval(newPollingInterval, generation);
                        }
                    }
                } catch (RuntimeException e) {
                    logger.warn("Unexpected error while polling AquaTemp devices; polling will continue: {}",
                            e.getMessage(), e);
                }
            }, initialDelay, pollingIntervalS);
        }
    }

    ScheduledFuture<?> schedulePoll(Runnable task, int initialDelay, int interval) {
        return scheduler.scheduleWithFixedDelay(task, initialDelay, interval, TimeUnit.SECONDS);
    }

    private void stopAquatempBridgePolling() {
        ScheduledFuture<?> currentPollingJob = aquatempBridgePollingJob;
        if (currentPollingJob != null) {
            currentPollingJob.cancel(true);
            aquatempBridgePollingJob = null;
        }
    }

    private void updateBridgePollingInterval(int interval, long generation) {
        synchronized (pollingLock) {
            if (!isCurrent(generation)) {
                return;
            }
            stopAquatempBridgePolling();
            schedulePolling(interval, interval, generation);
        }
        if (isCurrent(generation)) {
            updateProperty("pollingInterval [s]", String.valueOf(interval));
        }
    }

    public void updateBridgeStatus(ThingStatus status) {
        if (!disposed) {
            updateStatus(status);
        }
    }

    public void updateBridgeStatus(ThingStatus status, ThingStatusDetail statusDetail, String statusMessage) {
        if (!disposed) {
            updateStatus(status, statusDetail, statusMessage);
        }
    }
}
