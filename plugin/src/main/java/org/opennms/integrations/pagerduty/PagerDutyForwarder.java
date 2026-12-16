/*******************************************************************************
 * This file is part of OpenNMS(R).
 *
 * Copyright (C) 2020 The OpenNMS Group, Inc.
 * OpenNMS(R) is Copyright (C) 1999-2020 The OpenNMS Group, Inc.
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

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import org.apache.commons.jexl3.JexlExpression;
import org.opennms.integration.api.v1.alarms.AlarmLifecycleListener;
import org.opennms.integration.api.v1.config.events.AlarmType;
import org.opennms.integration.api.v1.events.EventForwarder;
import org.opennms.integration.api.v1.model.Alarm;
import org.opennms.integration.api.v1.model.DatabaseEvent;
import org.opennms.integration.api.v1.model.EventParameter;
import org.opennms.integration.api.v1.model.IpInterface;
import org.opennms.integration.api.v1.model.Node;
import org.opennms.integration.api.v1.model.Severity;
import org.opennms.integration.api.v1.model.immutables.ImmutableEventParameter;
import org.opennms.integration.api.v1.model.immutables.ImmutableInMemoryEvent;
import org.opennms.pagerduty.client.api.PDClient;
import org.opennms.pagerduty.client.api.PDClientFactory;
import org.opennms.pagerduty.client.api.PDEvent;
import org.opennms.pagerduty.client.api.PDEventAction;
import org.opennms.pagerduty.client.api.PDEventPayload;
import org.opennms.pagerduty.client.api.PDEventSeverity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Strings;
import com.google.common.util.concurrent.ThreadFactoryBuilder;

public class PagerDutyForwarder implements AlarmLifecycleListener, Closeable {
    private static final Logger LOG = LoggerFactory.getLogger(PagerDutyForwarder.class);

    private static final String PD_UEI_PREFIX = "uei.opennms.org/pagerduty";
    private static final String SEND_EVENT_FAILED_UEI = PD_UEI_PREFIX + "/sendEventFailed";
    private static final String SEND_EVENT_SUCCESSFUL_UEI = PD_UEI_PREFIX + "/sendEventSuccessful";
    private static final int SUMMARY_MAX_LENGTH = 1024;
    private static final ObjectMapper mapper = new ObjectMapper().registerModule(new Jdk8Module());

    private EventForwarder eventForwarder;
    private final PDClient pdClient;
    private volatile PagerDutyPluginConfig pluginConfig;
    private volatile PagerDutyServiceConfig serviceConfig;
    private volatile JexlExpression jexlFilterExpression;
    private final DelayQueue<PagerDutyForwarderTask> taskQueue;
    private final ExecutorService executor;

    /**
     * Used to track alarms that were filtered and not forwarded to PD.
     */
    private final Set<Integer> alarmIdsFiltered = new ConcurrentSkipListSet<>();

    /**
     * The reduction keys of the alarms that were triggered in PD and not resolved yet. A later update of such an
     * alarm can be in the hold-down queue when the alarm clears, and PD must still get the resolve.
     */
    private final Set<String> triggeredKeys = new HashSet<>();

    public PagerDutyForwarder(EventForwarder eventForwarder, PDClientFactory pdClientFactory, PagerDutyPluginConfig pluginConfig, PagerDutyServiceConfig serviceConfig) {
        this.eventForwarder = Objects.requireNonNull(eventForwarder);
        this.pluginConfig = Objects.requireNonNull(pluginConfig);
        this.serviceConfig = Objects.requireNonNull(serviceConfig);
        // Compile first: an invalid filter must not leave a thread behind
        jexlFilterExpression = compileFilter(serviceConfig);
        pdClient = pdClientFactory.getClient();
        taskQueue = new DelayQueue<>();
        executor = Executors.newSingleThreadExecutor(new ThreadFactoryBuilder().setNameFormat("PagerDuty-Forwarder-" + serviceConfig.getPid() + "-%d").build());
        executor.submit(new TaskConsumer());
    }

    /**
     * Applies a new configuration, also to the alarms in the hold-down queue. These keep their
     * remaining delay, and leave the queue when the new filter does not match them.
     *
     * @throws JexlFilterEngine.FilterException if the filter is not valid. The old configuration stays in use.
     */
    public synchronized void reconfigure(PagerDutyPluginConfig newPluginConfig, PagerDutyServiceConfig newServiceConfig) {
        Objects.requireNonNull(newPluginConfig);
        Objects.requireNonNull(newServiceConfig);
        jexlFilterExpression = compileFilter(newServiceConfig);
        pluginConfig = newPluginConfig;
        serviceConfig = newServiceConfig;

        for (PagerDutyForwarderTask task : new ArrayList<>(taskQueue)) {
            taskQueue.remove(task);
            final Alarm alarm = task.getAlarm();
            final PDEvent pdEvent = processAlarm(alarm);
            if (pdEvent != null) {
                taskQueue.offer(new PagerDutyForwarderTask(task.getFireAfter(), alarm, pdEvent));
            }
        }
    }

    private static JexlExpression compileFilter(PagerDutyServiceConfig config) {
        return Strings.isNullOrEmpty(config.getJexlFilter()) ? null : JexlFilterEngine.compile(config.getJexlFilter());
    }

    private enum FilterResult {
        MATCHED,
        FILTERED,
        ERROR
    }

    private FilterResult shouldProcess(Alarm alarm) {
        if (alarm.getReductionKey().startsWith(PD_UEI_PREFIX)) {
            // Never forward alarms that the plugin itself creates
            return FilterResult.FILTERED;
        }
        if (jexlFilterExpression == null) {
            LOG.info("No JEXL expression found, not evaluating alarm.");
            return FilterResult.FILTERED;
        }
        try {
            return JexlFilterEngine.evaluate(jexlFilterExpression, alarm) ? FilterResult.MATCHED : FilterResult.FILTERED;
        } catch (JexlFilterEngine.FilterException e) {
            logFilterError(jexlFilterExpression, alarm, e);
            return FilterResult.ERROR;
        }
    }

    @Override
    public synchronized void handleNewOrUpdatedAlarm(Alarm alarm) {
        final PDEvent pdEvent = processAlarm(alarm);
        if (pdEvent == null) {
            return;
        }

        String reductionKey = alarm.getReductionKey();
        switch (pdEvent.getEventAction()) {
            case TRIGGER:
                enqueueTask(pdEvent, alarm);
                break;
            case ACKNOWLEDGE:
                ackEvent(pdEvent, reductionKey);
                break;
            case RESOLVE:
                resolveEvent(pdEvent, reductionKey);
                break;
        }
    }

    /**
     * Filters the alarm and builds its event. Returns null when there is nothing to send.
     */
    private PDEvent processAlarm(Alarm alarm) {
        switch (shouldProcess(alarm)) {
            case FILTERED:
                // Remember the alarms that were filtered & not processed, so that we can skip
                // the deletes as well when we get callbacks for these
                alarmIdsFiltered.add(alarm.getId());
                return null;
            case ERROR:
                // Skip this update, but leave the filtered state alone so that a later delete
                // still resolves an incident that was already triggered for this alarm
                return null;
            case MATCHED:
                break;
        }
        // We may of previously filtered the alarm, but decided to process it now
        alarmIdsFiltered.remove(alarm.getId());

        try {
            return toEvent(alarm);
        } catch (RuntimeException e) {
            // Alarmd logs and swallows listener exceptions, so raise the failure event ourselves
            LOG.warn("Building event for alarm with reduction-key: {} failed.", alarm.getReductionKey(), e);
            sendFailedEvent(alarm.getReductionKey(), serviceConfig.getRoutingKey(), e.toString());
            return null;
        }
    }

    private void enqueueTask(PDEvent pdEvent, Alarm alarm) {
        Duration holdDownDelay = serviceConfig.getHoldDownDelay();
        LOG.debug("Scheduling task to send event for alarm with reduction-key: {}, delay: {}", alarm.getReductionKey(), holdDownDelay);
        PagerDutyForwarderTask task = new PagerDutyForwarderTask(Instant.now().plus(holdDownDelay), alarm, pdEvent);
        taskQueue.offer(task);
        // Wake the consumer, because this task can be the first one that is due
        notifyAll();
    }

    private void resolveEvent(PDEvent pdEvent, String reductionKey) {
        LOG.debug("Resolving alarm with reduction-key: {}", reductionKey);
        final boolean triggered = triggeredKeys.remove(reductionKey);
        if (dequeueTasks(reductionKey) && !triggered) {
            return;
        }
        sendPDEvent(reductionKey, pdEvent);
    }

    private void ackEvent(PDEvent pdEvent, String reductionKey) {
        LOG.debug("Acknowledging alarm with reduction-key: {}", reductionKey);
        if (dequeueTasks(reductionKey) && !triggeredKeys.contains(reductionKey)) {
            return;
        }
        sendPDEvent(reductionKey, pdEvent);
    }

    private boolean dequeueTasks(String reductionKey) {
        if (taskQueue.removeIf(t -> t.getReductionKey().equals(reductionKey))) {
            LOG.debug("Task removed from queue for reduction-key: {}", reductionKey);
            return true;
        }
        return false;
    }

    private void sendPDEvent(String reductionKey, PDEvent pdEvent) {
        LOG.info("Sending event for alarm with reduction-key: {}", reductionKey);
        // The configuration can change before the request completes
        final String routingKey = pdEvent.getRoutingKey();
        if (pdEvent.getEventAction() == PDEventAction.TRIGGER) {
            triggeredKeys.add(reductionKey);
        }
        send(pdEvent).whenComplete((v, ex) -> {
           if (ex != null) {
               LOG.warn("Sending event for alarm with reduction-key: {} failed.", reductionKey, ex);
               sendFailedEvent(reductionKey, routingKey, ex.getMessage());
           } else {
               LOG.info("Event sent successfully for alarm with reduction-key: {}", reductionKey);
               eventForwarder.sendAsync(ImmutableInMemoryEvent.newBuilder()
                       .setUei(SEND_EVENT_SUCCESSFUL_UEI)
                       .setSource(PagerDutyForwarder.class.getName())
                       .addParameter(ImmutableEventParameter.newBuilder()
                               .setName("reductionKey")
                               .setValue(reductionKey)
                               .build())
                       .addParameter(ImmutableEventParameter.newBuilder()
                               .setName("routingKey")
                               .setValue(routingKey)
                               .build())
                       .addParameter(ImmutableEventParameter.newBuilder()
                               .setName("pid")
                               .setValue(serviceConfig.getPid())
                               .build())
                       .build());
           }
        });
    }

    private CompletableFuture<Void> send(PDEvent pdEvent) {
        try {
            return pdClient.sendEvent(pdEvent);
        } catch (RuntimeException e) {
            // For example when the event cannot be serialized. Report it like all other failures.
            return CompletableFuture.failedFuture(e);
        }
    }

    private void sendFailedEvent(String reductionKey, String routingKey, String message) {
        eventForwarder.sendAsync(ImmutableInMemoryEvent.newBuilder()
                .setUei(SEND_EVENT_FAILED_UEI)
                .setSource(PagerDutyForwarder.class.getName())
                // TODO: The API should make this be less verbose i.e.
                // .addParameter("reductionKey", alarm.getReductionKey())
                .addParameter(ImmutableEventParameter.newBuilder()
                        .setName("reductionKey")
                        .setValue(reductionKey)
                        .build())
                .addParameter(ImmutableEventParameter.newBuilder()
                        .setName("message")
                        .setValue(message)
                        .build())
                .addParameter(ImmutableEventParameter.newBuilder()
                        .setName("routingKey")
                        .setValue(routingKey)
                        .build())
                .addParameter(ImmutableEventParameter.newBuilder()
                        .setName("pid")
                        .setValue(serviceConfig.getPid())
                        .build())
                .build());
    }

    @Override
    public synchronized void handleDeletedAlarm(int alarmId, String reductionKey) {
        final boolean triggered = triggeredKeys.remove(reductionKey);
        if (alarmIdsFiltered.remove(alarmId)) {
            // This alarm was filtered out and not forwarded to PD, do not forward the delete
            return;
        }
        if (dequeueTasks(reductionKey) && !triggered) {
            return;
        }

        final PDEvent e = new PDEvent();
        e.setEventAction(PDEventAction.RESOLVE);
        e.setDedupKey(reductionKey);
        e.setRoutingKey(serviceConfig.getRoutingKey());
        LOG.info("Sending clear for deleted alarm with reduction-key: {}", reductionKey);
        send(e).whenComplete((v,ex) -> {
            if (ex != null) {
                LOG.warn("Sending event for alarm with reduction-key: {} failed.", reductionKey, ex);
            } else {
                LOG.info("Event sent successfully for alarm with reduction-key: {}", reductionKey);
            }
        });
    }

    @Override
    public void handleAlarmSnapshot(List<Alarm> alarms) {
        // TODO: Add snapshot handling support - we should add some persistent state handling before we do this though
    }

    public PDEvent toEvent(Alarm alarm) {
        final PDEvent e = new PDEvent();
        e.setClient(pluginConfig.getClient());
        e.setClientUrl(String.format(pluginConfig.getAlarmDetailsUrlPattern(), alarm.getId()));
        e.setRoutingKey(serviceConfig.getRoutingKey());
        e.setDedupKey(alarm.getReductionKey());

        return createPayload(alarm, e);
    }

    public static PDEvent createPayload(Alarm alarm, PDEvent pdEvent) {
        if (Severity.CLEARED.equals(alarm.getSeverity()) || AlarmType.RESOLUTION.equals(alarm.getType())) {
            pdEvent.setEventAction(PDEventAction.RESOLVE);
        } else if (alarm.isAcknowledged()) {
            pdEvent.setEventAction(PDEventAction.ACKNOWLEDGE);
        } else {
            pdEvent.setEventAction(PDEventAction.TRIGGER);
        }
        final PDEventPayload payload = new PDEventPayload();
        pdEvent.setPayload(payload);
        // Log message -> Summary
        // Maximum of 1024 characters in summary field
        if (alarm.getLogMessage().length() >= SUMMARY_MAX_LENGTH) {
            LOG.info("Alarm with key '{}' contains 'logmessage' longer than '{}' characters, truncating payload summary.", alarm.getReductionKey(), SUMMARY_MAX_LENGTH);
        }
        payload.setSummary(alarm.getLogMessage().trim(), SUMMARY_MAX_LENGTH);
        // Severity -> Severity
        payload.setSeverity(PDEventSeverity.fromOnmsSeverity(alarm.getSeverity()));
        // Use the node label as the source if available
        if (alarm.getNode() != null) {
            payload.setSource(alarm.getNode().getLabel());
        } else {
            payload.setSource("unknown");
        }
        if (!Strings.isNullOrEmpty(alarm.getManagedObjectType()) && !Strings.isNullOrEmpty(alarm.getManagedObjectInstance())) {
            // Use the MO type/instance if set
            payload.setComponent(String.format("%s - %s", alarm.getManagedObjectType(), alarm.getManagedObjectInstance()));
        }
        // Add all of the event parameters as custom details
        final DatabaseEvent dbEvent = alarm.getLastEvent();
        if (dbEvent != null) {
            payload.getCustomDetails().putAll(eparmsToMap(dbEvent.getParameters()));
        }
        final Node node = alarm.getNode();
        if (node != null) {
            // Add the event's nodelabel to details
            if (node.getLabel() != null && !payload.getCustomDetails().containsKey("nodeLabel")) {
                payload.getCustomDetails().put("nodeLabel", node.getLabel());
            }
            // Add categories
            if (node.getCategories() != null && !payload.getCustomDetails().containsKey("node_categories")) {
                payload.getCustomDetails().put("node_categories", node.getCategories().toString());
            }
            //Add the first IP address
            final List<IpInterface> ipInterfaces = node.getIpInterfaces();
            if (ipInterfaces != null && !ipInterfaces.isEmpty() && ipInterfaces.get(0).getIpAddress() != null
                    && !payload.getCustomDetails().containsKey("node_ipAddress")) {
                payload.getCustomDetails().put("node_ipAddress", ipInterfaces.get(0).getIpAddress().toString());
            }
        }
        //Add the entire alarm in its own field, overwriting the existing field if one exists
        JsonNode alarmJson = mapper.convertValue(alarm, JsonNode.class);
        payload.getCustomDetails().put("alarm_data", alarmJson);
        return pdEvent;
    }

    protected static Map<String, Object> eparmsToMap(List<EventParameter> eparms) {
        final Map<String, Object> map = new LinkedHashMap<>();
        if (eparms == null) {
            return map;
        }
        eparms.forEach(p -> map.put(p.getName(), p.getValue()));
        return map;
    }

    @Override
    public synchronized void close() {
        executor.shutdownNow();
        taskQueue.clear();
        try {
            pdClient.close();
        } catch (IOException e) {
            LOG.warn("Error while closing PagerDuty client. Resources may not be cleaned up properly.", e);
        }
    }

    private static void logFilterError(JexlExpression expression, Alarm alarm, JexlFilterEngine.FilterException e) {
        LOG.warn("Failed to evaluate JEXL expression '{}' for alarm with reduction-key: {}: {}",
                expression.getSourceText(), alarm.getReductionKey(), e.getMessage());
        LOG.debug("JEXL evaluation failure for alarm with reduction-key: {}", alarm.getReductionKey(), e);
    }

    /**
     * Waits for the next task that is due and sends it. The wait releases the lock. The removal and the
     * send hold it, so that a configuration change or an alarm update cannot come between them.
     */
    private synchronized void sendNextTask() throws InterruptedException {
        PagerDutyForwarderTask task;
        while ((task = taskQueue.poll()) == null) {
            final PagerDutyForwarderTask next = taskQueue.peek();
            if (next == null) {
                wait();
            } else {
                wait(Math.max(1, next.getDelay(TimeUnit.MILLISECONDS)));
            }
        }
        LOG.debug("Received PagerDutyForwarderTask: {}", task);
        sendPDEvent(task.getReductionKey(), task.getPdEvent());
    }

    private class TaskConsumer implements Runnable {

        @Override
        public void run() {
            while (true) {
                try {
                    LOG.debug("Waiting for a task to become available...");
                    sendNextTask();
                } catch (InterruptedException e) {
                    LOG.info("TaskConsumer interrupted. Stopping.");
                    break;
                } catch (RuntimeException e) {
                    LOG.error("Sending an alarm from the hold-down queue failed. Continuing with the next one.", e);
                }
            }
        }

    }

}
