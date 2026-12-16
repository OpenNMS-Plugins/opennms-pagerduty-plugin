/*******************************************************************************
 * This file is part of OpenNMS(R).
 *
 * Copyright (C) 2026-2026 The OpenNMS Group, Inc.
 * OpenNMS(R) is Copyright (C) 1999-2026 The OpenNMS Group, Inc.
 *
 * OpenNMS(R) is a registered trademark of The OpenNMS Group, Inc.
 *
 * OpenNMS(R) is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License,
 * or (at your option) any later version.
 *
 * OpenNMS(R) is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with OpenNMS(R).  If not, see:
 *      http://www.gnu.org/licenses/
 *
 * For more information contact:
 *     OpenNMS(R) Licensing <license@opennms.org>
 *     http://www.opennms.org/
 *     http://www.opennms.com/
 *******************************************************************************/

package org.opennms.integrations.pagerduty;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Proxy;
import java.util.Dictionary;
import java.util.Hashtable;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.opennms.integration.api.v1.alarms.AlarmLifecycleListener;
import org.opennms.integration.api.v1.config.events.AlarmType;
import org.opennms.integration.api.v1.events.EventForwarder;
import org.opennms.integration.api.v1.model.Alarm;
import org.opennms.integration.api.v1.model.InMemoryEvent;
import org.opennms.integration.api.v1.model.Severity;
import org.opennms.integration.api.v1.model.immutables.ImmutableAlarm;
import org.opennms.pagerduty.client.api.PDClient;
import org.opennms.pagerduty.client.api.PDEvent;
import org.opennms.pagerduty.client.api.PDEventAction;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;

public class PagerDutyServiceManagerTest {

    private static final String MATCH_ALL = "true";

    // A pid of its own for each test, so that the threads of other tests do not count
    private final String pid = "test-" + UUID.randomUUID();
    private final List<PDEvent> sent = new CopyOnWriteArrayList<>();
    private final List<AlarmLifecycleListener> listeners = new CopyOnWriteArrayList<>();
    private final List<InMemoryEvent> events = new CopyOnWriteArrayList<>();
    private BundleContext bundleContext;
    private volatile CompletableFuture<Void> response = CompletableFuture.completedFuture(null);
    private PagerDutyServiceManager manager;

    @Before
    @SuppressWarnings("unchecked")
    public void setUp() {
        bundleContext = mock(BundleContext.class);
        when(bundleContext.registerService(eq(AlarmLifecycleListener.class), any(AlarmLifecycleListener.class), any()))
                .thenAnswer(invocation -> {
                    AlarmLifecycleListener listener = invocation.getArgument(1);
                    listeners.add(listener);
                    ServiceRegistration<AlarmLifecycleListener> registration = mock(ServiceRegistration.class);
                    doAnswer(i -> listeners.remove(listener)).when(registration).unregister();
                    return registration;
                });
        PDClient client = mock(PDClient.class);
        when(client.sendEvent(any())).thenAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return response;
        });
        EventForwarder eventForwarder = mock(EventForwarder.class);
        doAnswer(invocation -> events.add(invocation.getArgument(0))).when(eventForwarder).sendAsync(any());
        manager = new PagerDutyServiceManager(bundleContext, eventForwarder, () -> client);
    }

    @After
    public void tearDown() {
        manager.destroy();
    }

    @Test
    public void keepsOneThreadAfterManyChanges() throws Exception {
        for (int i = 0; i < 10; i++) {
            manager.updated(pid, service("key-" + i, MATCH_ALL, "PT1H"));
        }

        assertThat(threads(), equalTo(1L));
        assertThat(listeners, hasSize(1));
    }

    @Test
    public void stopsTheThreadOnDelete() throws Exception {
        manager.updated(pid, service("key", MATCH_ALL, "PT0.5S"));
        listeners.get(0).handleNewOrUpdatedAlarm(alarm(1));

        manager.deleted(pid);

        assertThat(listeners, empty());
        await(() -> threads() == 0);
        // The alarm in the hold-down queue is gone
        Thread.sleep(800);
        assertThat(sent, empty());
    }

    @Test
    public void stopsAllThreadsOnDestroy() throws Exception {
        manager.updated(pid, service("key", MATCH_ALL, "PT1H"));

        manager.destroy();

        assertThat(listeners, empty());
        await(() -> threads() == 0);
    }

    @Test
    public void invalidConfigurationLeavesNoThread() throws Exception {
        manager.updated(pid, service("key", "alarm.severity == ==", null));
        assertThat(listeners, empty());
        assertThat(threads(), equalTo(0L));
    }

    @Test
    public void invalidChangeKeepsThePreviousServiceConfiguration() throws Exception {
        manager.updated(pid, service("old", MATCH_ALL, "PT0.5S"));
        listeners.get(0).handleNewOrUpdatedAlarm(alarm(1));

        for (Dictionary<String, String> invalid : List.of(
                service("new", "alarm.severity == ==", null),
                service("new", MATCH_ALL, "5 minutes"),
                service(null, MATCH_ALL, null))) {
            manager.updated(pid, invalid);
            assertThat(listeners, hasSize(1));
            assertThat(threads(), equalTo(1L));
        }

        // The alarm in hold-down is still sent, and its incident is resolved
        await(() -> sent.size() == 1);
        listeners.get(0).handleDeletedAlarm(1, key(1));
        assertThat(sent.stream().map(PDEvent::getEventAction).collect(Collectors.toList()),
                contains(PDEventAction.TRIGGER, PDEventAction.RESOLVE));
        assertThat(sent.stream().map(PDEvent::getRoutingKey).collect(Collectors.toList()), everyItem(equalTo("old")));
    }

    @Test
    public void invalidUrlPatternKeepsThePreviousGlobalConfiguration() throws Exception {
        manager.updated(global("First", "https://onms.example.com/%d"));
        manager.updated(pid, service("key", MATCH_ALL, "PT0.5S"));
        listeners.get(0).handleNewOrUpdatedAlarm(alarm(1));

        manager.updated(global("Second", "https://onms.example.com/a%2Fb/%d"));
        await(() -> !sent.isEmpty());

        assertThat(sent.get(0).getClient(), equalTo("First"));
        assertThat(sent.get(0).getClientUrl(), equalTo("https://onms.example.com/1"));
        assertThat(events.stream().map(InMemoryEvent::getUei).collect(Collectors.toList()), everyItem(endsWith("/sendEventSuccessful")));
    }

    @Test
    public void appliesTheNewConfigurationToTheHoldDownQueue() throws Exception {
        manager.updated(pid, service("old", MATCH_ALL, "PT1S"));
        AlarmLifecycleListener listener = listeners.get(0);
        listener.handleNewOrUpdatedAlarm(alarm(1));
        listener.handleNewOrUpdatedAlarm(alarm(2));
        listener.handleNewOrUpdatedAlarm(alarm(3));

        // The longer delay applies to new alarms only
        manager.updated(pid, service("new", "alarm.id != 2", "PT1H"));
        manager.updated(global("New client", "https://onms.example.com/%d"));
        assertThat(sent, empty());

        // Alarm 3 clears in the hold-down time, so PagerDuty gets nothing for it
        listeners.get(0).handleDeletedAlarm(3, key(3));
        await(() -> !sent.isEmpty());
        Thread.sleep(500);

        assertThat(sent, hasSize(1));
        PDEvent event = sent.get(0);
        assertThat(event.getEventAction(), equalTo(PDEventAction.TRIGGER));
        assertThat(event.getDedupKey(), equalTo(key(1)));
        assertThat(event.getRoutingKey(), equalTo("new"));
        assertThat(event.getClient(), equalTo("New client"));
        assertThat(event.getClientUrl(), equalTo("https://onms.example.com/1"));
    }

    @Test
    public void doesNotSendWithTheOldConfigurationDuringAChange() throws Exception {
        manager.updated(pid, service("old", MATCH_ALL, "PT0.5S"));
        AlarmLifecycleListener listener = listeners.get(0);
        // The change stops at alarm 1 until alarm 2, which is next in the queue, is due
        AtomicBoolean slow = new AtomicBoolean();
        listener.handleNewOrUpdatedAlarm(slowAlarm(1, slow));
        listener.handleNewOrUpdatedAlarm(alarm(2));
        slow.set(true);

        manager.updated(pid, service("new", MATCH_ALL, "PT0.5S"));
        slow.set(false);
        await(() -> sent.size() == 2);

        assertThat(sent.stream().map(PDEvent::getRoutingKey).collect(Collectors.toList()), everyItem(equalTo("new")));
    }

    @Test
    public void resultEventsHaveTheRoutingKeyOfTheRequest() throws Exception {
        for (boolean success : new boolean[] {true, false}) {
            sent.clear();
            events.clear();
            response = new CompletableFuture<>();
            manager.updated(pid, service("old", MATCH_ALL, null));
            listeners.get(0).handleNewOrUpdatedAlarm(alarm(1));
            await(() -> !sent.isEmpty());

            manager.updated(pid, service("new", MATCH_ALL, null));
            if (success) {
                response.complete(null);
            } else {
                response.completeExceptionally(new Exception("refused"));
            }
            await(() -> !events.isEmpty());

            assertThat(events.get(0).getUei(), endsWith(success ? "/sendEventSuccessful" : "/sendEventFailed"));
            assertThat(events.get(0).getParameterValue("routingKey").orElse(null), equalTo("old"));
        }
    }

    @Test
    public void failedRegistrationLeavesNoThread() throws Exception {
        when(bundleContext.registerService(eq(AlarmLifecycleListener.class), any(AlarmLifecycleListener.class), any()))
                .thenThrow(new IllegalStateException("The bundle context is not valid"));

        manager.updated(pid, service("key", MATCH_ALL, null));

        await(() -> threads() == 0);
    }

    @Test
    public void usesTheDefaultsWithoutGlobalConfiguration() throws Exception {
        manager.updated(null);
        manager.updated(pid, service("key", MATCH_ALL, null));
        listeners.get(0).handleNewOrUpdatedAlarm(alarm(1));
        await(() -> !sent.isEmpty());

        assertThat(sent.get(0).getClient(), equalTo("OpenNMS"));
        assertThat(sent.get(0).getClientUrl(), equalTo("http://127.0.0.1:8980/opennms/alarm/detail.htm?id=1"));
    }

    private long threads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("PagerDuty-Forwarder-" + pid))
                .count();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition not met in time");
            }
            Thread.sleep(20);
        }
    }

    private static Dictionary<String, String> global(String client, String alarmDetailsUrlPattern) {
        Hashtable<String, String> properties = new Hashtable<>();
        properties.put("client", client);
        properties.put("alarmDetailsUrlPattern", alarmDetailsUrlPattern);
        return properties;
    }

    private static Dictionary<String, String> service(String routingKey, String filter, String holdDownDelay) {
        Hashtable<String, String> properties = new Hashtable<>();
        if (routingKey != null) {
            properties.put("routingKey", routingKey);
        }
        properties.put("jexlFilter", filter);
        if (holdDownDelay != null) {
            properties.put("holdDownDelay", holdDownDelay);
        }
        return properties;
    }

    private static String key(int id) {
        return "uei.opennms.org/nodes/nodeDown::" + id;
    }

    /** An alarm that needs one second to give its reduction key while the flag is set. */
    private static Alarm slowAlarm(int id, AtomicBoolean slow) {
        Alarm alarm = alarm(id);
        return (Alarm) Proxy.newProxyInstance(Alarm.class.getClassLoader(), new Class<?>[] {Alarm.class}, (proxy, method, args) -> {
            if (method.getName().equals("getReductionKey") && slow.compareAndSet(true, false)) {
                Thread.sleep(1000);
            }
            return method.invoke(alarm, args);
        });
    }

    private static Alarm alarm(int id) {
        return ImmutableAlarm.newBuilder()
                .setId(id)
                .setReductionKey(key(id))
                .setSeverity(Severity.MAJOR)
                .setType(AlarmType.PROBLEM)
                .setLogMessage("Node is down")
                .build();
    }
}
