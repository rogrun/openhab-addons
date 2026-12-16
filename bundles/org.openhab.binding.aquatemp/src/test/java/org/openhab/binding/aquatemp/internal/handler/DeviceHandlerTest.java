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

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.http.HttpCookieStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openhab.binding.aquatemp.internal.AquatempStateDescriptionProvider;
import org.openhab.binding.aquatemp.internal.dto.device.DataDTO;
import org.openhab.binding.aquatemp.internal.dto.device.DataObjectResult;
import org.openhab.binding.aquatemp.internal.dto.device.ErrorObjectResult;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.items.Item;
import org.openhab.core.items.ManagedItemProvider;
import org.openhab.core.storage.Storage;
import org.openhab.core.test.java.JavaTest;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.thing.binding.builder.BridgeBuilder;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.thing.link.ItemChannelLink;
import org.openhab.core.thing.link.ItemChannelLinkRegistry;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.RefreshType;

/**
 * Tests for API data mappings in {@link DeviceHandler}.
 *
 * @author Ronny Grun - Initial contribution
 * @author Ronny Grun - Migration and polling lifecycle regression tests
 */
@NonNullByDefault
class DeviceHandlerTest extends JavaTest {

    @Test
    @SuppressWarnings("unchecked")
    void refreshDuringPollIsCoalescedAndLaterPollStillRuns() {
        var bridge = BridgeBuilder.create(new ThingTypeUID("aquatemp", "bridge"), "test").build();
        var device = mock(DeviceHandler.class);
        var queries = new ArrayList<DeviceHandler>();
        var handler = new AquatempBridgeHandler(bridge, mock(Storage.class), mock(HttpClient.class),
                mock(ItemChannelLinkRegistry.class)) {
            @Override
            public boolean updateAllDataOfDevice(DeviceHandler child) {
                queries.add(child);
                requestDeviceRefresh(child);
                pollDevice(child, 0);
                return false;
            }
        };

        handler.pollDevice(device, 0);
        assertThat(queries, is(List.of(device)));

        handler.pollDevice(device, 0);
        assertThat(queries, is(List.of(device, device)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedDevicePollSkipsFollowUpUntilDeviceDataRecovers() {
        var bridge = BridgeBuilder.create(new ThingTypeUID("aquatemp", "bridge"), "test").build();
        var device = mock(DeviceHandler.class);
        var dataAvailable = new AtomicBoolean();
        var faultQueries = new ArrayList<DeviceHandler>();
        var handler = new AquatempBridgeHandler(bridge, mock(Storage.class), mock(HttpClient.class),
                mock(ItemChannelLinkRegistry.class)) {
            @Override
            public boolean updateAllDataOfDevice(DeviceHandler child) {
                child.updateThingStatus(dataAvailable.get() ? org.openhab.core.thing.ThingStatus.ONLINE
                        : org.openhab.core.thing.ThingStatus.OFFLINE);
                return dataAvailable.get();
            }

            @Override
            public void getDeviceError(DeviceHandler child) {
                faultQueries.add(child);
            }
        };

        handler.pollDevice(device, 0);
        verify(device).updateThingStatus(org.openhab.core.thing.ThingStatus.OFFLINE);
        assertThat(faultQueries.isEmpty(), is(true));

        dataAvailable.set(true);
        handler.pollDevice(device, 0);
        verify(device).updateThingStatus(org.openhab.core.thing.ThingStatus.ONLINE);
        assertThat(faultQueries, is(List.of(device)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void disposedPollCannotPublishOrScheduleAfterReinitialization() throws Exception {
        var bridge = BridgeBuilder.create(new ThingTypeUID("aquatemp", "bridge"), "test").build();
        bridge.setProperty("thingTypeVersion", "4");
        var initializationTasks = new ArrayList<Runnable>();
        var pollingTasks = new ArrayList<Runnable>();
        var statuses = new ArrayList<org.openhab.core.thing.ThingStatus>();
        var disposeDuringLookup = new AtomicBoolean();
        var client = mock(HttpClient.class);
        var request = mock(Request.class, RETURNS_SELF);
        var response = mock(ContentResponse.class);
        when(client.newRequest(anyString())).thenReturn(request);
        when(client.getHttpCookieStore()).thenReturn(new HttpCookieStore.Default());
        when(request.send()).thenReturn(response);
        when(response.getStatus()).thenReturn(204);
        var handler = new AquatempBridgeHandler(bridge, mock(Storage.class), client,
                mock(ItemChannelLinkRegistry.class)) {
            @Override
            ScheduledFuture<?> scheduleInitialization(Runnable task) {
                initializationTasks.add(task);
                return mock(ScheduledFuture.class);
            }

            @Override
            ScheduledFuture<?> schedulePoll(Runnable task, int initialDelay, int interval) {
                pollingTasks.add(task);
                return mock(ScheduledFuture.class);
            }

            @Override
            public boolean getAllDevices() {
                if (disposeDuringLookup.getAndSet(false)) {
                    dispose();
                    initialize();
                }
                return true;
            }

            @Override
            public void updateBridgeStatus(org.openhab.core.thing.ThingStatus status) {
                statuses.add(status);
            }
        };
        handler.setCallback(mock(ThingHandlerCallback.class));
        handler.initialize();
        initializationTasks.getFirst().run();
        assertThat(pollingTasks.size(), is(1));
        disposeDuringLookup.set(true);

        pollingTasks.getFirst().run();

        assertThat(initializationTasks.size(), is(2));
        assertThat(statuses.size(), is(1));
        assertThat(pollingTasks.size(), is(1));
        initializationTasks.getLast().run();
        assertThat(pollingTasks.size(), is(2));
        handler.dispose();
    }

    @Test
    void migrationKeepsUnchangedChannelsAndLinkConfiguration() {
        var thingUid = new org.openhab.core.thing.ThingUID("aquatemp:device:test");
        ChannelUID oldUid = new ChannelUID(thingUid, "powerState");
        ChannelUID newUid = new ChannelUID(thingUid, "power-state");
        var oldChannel = ChannelBuilder.create(oldUid, "Switch")
                .withType(new ChannelTypeUID("aquatemp", "type-boolean")).build();
        var unchanged = ChannelBuilder.create(new ChannelUID(thingUid, "flow-switch"), "Switch")
                .withType(new ChannelTypeUID("aquatemp", "boolean-read-only")).build();
        Thing thing = ThingBuilder.create(new ThingTypeUID("aquatemp", "device"), thingUid)
                .withChannels(List.of(oldChannel, unchanged)).build();
        var configuration = new Configuration(Map.of("profile", "system:follow"));
        var link = new ItemChannelLink("PoolPower", oldUid, configuration);
        var registry = mock(ItemChannelLinkRegistry.class);
        when(registry.getLinks(oldUid)).thenReturn(Set.of(link));
        var itemProvider = mock(ManagedItemProvider.class);
        var item = mock(Item.class);
        when(item.getName()).thenReturn("PoolPower");
        when(itemProvider.getAll()).thenReturn(List.of(item));
        var updated = new java.util.concurrent.atomic.AtomicReference<Thing>();
        var handler = new DeviceHandler(thing, registry, itemProvider, mock(AquatempStateDescriptionProvider.class)) {
            @Override
            protected void updateThing(Thing updatedThing) {
                updated.set(updatedThing);
            }
        };

        handler.migrateChannelIds();

        assertThat(updated.get().getChannels().stream().map(channel -> channel.getUID()).toList(),
                is(List.of(newUid, unchanged.getUID())));
        var migratedLink = ArgumentCaptor.forClass(ItemChannelLink.class);
        verify(registry).add(migratedLink.capture());
        assertThat(migratedLink.getValue().getLinkedUID(), is(newUid));
        assertThat(migratedLink.getValue().getConfiguration(), is(configuration));
    }

    @Test
    void selectsModeSpecificTargetTemperatureCode() {
        assertThat(DeviceHandler.getTargetTemperatureCode("0"), is("SetCoolTargetTemp"));
        assertThat(DeviceHandler.getTargetTemperatureCode("1"), is("SetHeatTargetTemp"));
        assertThat(DeviceHandler.getTargetTemperatureCode("2"), is("SetAutoTargetTemp"));
        assertThat(DeviceHandler.getTargetTemperatureCode("unknown"), is("SetCurrentTemp"));
    }

    @Test
    void formatsCompleteAndPartialFaultInformation() {
        ErrorObjectResult fault = new ErrorObjectResult();
        fault.setFaultCode("E01");
        fault.setDescription("Sensor fault");
        assertThat(DeviceHandler.formatError(fault), is("E01 - Sensor fault"));

        fault.setFaultCode(null);
        assertThat(DeviceHandler.formatError(fault), is("Sensor fault"));

        fault.setDescription(null);
        assertThat(DeviceHandler.formatError(fault), is(""));
    }

    @Test
    void findsValueUsingGoHeatingAlias() {
        DataObjectResult result = new DataObjectResult();
        result.code = "Sys1CompWorkingFreq";
        result.value = "35";
        DataDTO data = new DataDTO();
        data.objectResult = java.util.List.of(result);

        assertThat(DeviceHandler.findValueByCode(data, "O07", "Sys1CompWorkingFreq"), is("35"));
        assertThat(DeviceHandler.findValueByCode(data, "O08", "CompressorCurrentDetect"), is(""));
    }

    @Test
    void refreshCommandRequestsCurrentState() {
        AtomicBoolean refreshed = new AtomicBoolean();
        DeviceHandler handler = new DeviceHandler(mock(Thing.class), mock(ItemChannelLinkRegistry.class),
                mock(ManagedItemProvider.class), mock(AquatempStateDescriptionProvider.class)) {
            @Override
            public void initChannelState() {
                refreshed.set(true);
            }
        };

        handler.handleCommand(mock(ChannelUID.class), RefreshType.REFRESH);

        assertThat(refreshed.get(), is(true));
    }

    @Test
    void mapsNegativeFlowSwitchLogic() {
        assertThat(DeviceHandler.toFlowSwitchState("0"), is(org.openhab.core.library.types.OnOffType.ON));
        assertThat(DeviceHandler.toFlowSwitchState("1"), is(org.openhab.core.library.types.OnOffType.OFF));
    }

    @Test
    void formatsOperatingStateValues() {
        assertThat(DeviceHandler.formatOperatingState("Heat"), is("Heating"));
        assertThat(DeviceHandler.formatOperatingState("Cool"), is("Cooling"));
        assertThat(DeviceHandler.formatOperatingState("1"), is(""));
        assertThat(DeviceHandler.formatOperatingMode("1"), is("Heating"));
        assertThat(DeviceHandler.formatCompressorState("0"), is("Idle"));
    }

    @Test
    void determinesOperatingStateFromCompressorAndFourWayValve() {
        assertThat(DeviceHandler.determineOperatingState("0", "1", "35", "0", "", "2"), is("Idle"));
        assertThat(DeviceHandler.determineOperatingState("1", "0", "35", "1", "", "2"), is("Idle"));
        assertThat(DeviceHandler.determineOperatingState("1", "1", "0.0", "1", "", "2"), is("Idle"));
        assertThat(DeviceHandler.determineOperatingState("1", "1", "35", "0", "", "2"), is("Heating"));
        assertThat(DeviceHandler.determineOperatingState("1", "1", "35", "1", "", "2"), is("Cooling"));
        assertThat(DeviceHandler.determineOperatingState("1", "1", "35", "0.0", "", "2"), is("Heating"));
        assertThat(DeviceHandler.determineOperatingState("1", "1", "35", "1.0", "", "2"), is("Cooling"));
        assertThat(DeviceHandler.determineOperatingState("1", "1", "35", " 1.00 ", "", "2"), is("Cooling"));
    }

    @Test
    void fallsBackWhenFourWayValveIsUnavailable() {
        assertThat(DeviceHandler.determineOperatingState("1", "", "", "", "Cooling", "2"), is("Cooling"));
        assertThat(DeviceHandler.determineOperatingState("1", "1", "52", "", "0", "1"), is("Cooling"));
        assertThat(DeviceHandler.determineOperatingState("1", "1", "95", "", "1", "1"), is("Heating"));
        assertThat(DeviceHandler.determineOperatingState("1", "", "", "", "1", "1"), is("Heating"));
    }
}
