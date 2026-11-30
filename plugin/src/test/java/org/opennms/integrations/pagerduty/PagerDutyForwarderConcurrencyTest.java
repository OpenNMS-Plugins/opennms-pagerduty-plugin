/*******************************************************************************
 * This file is part of OpenNMS(R).
 *
 * Copyright (C) 2017-2017 The OpenNMS Group, Inc.
 * OpenNMS(R) is Copyright (C) 1999-2017 The OpenNMS Group, Inc.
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
import static org.hamcrest.Matchers.empty;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import org.junit.Test;
import org.opennms.integration.api.v1.config.events.AlarmType;
import org.opennms.integration.api.v1.model.Alarm;
import org.opennms.integration.api.v1.model.Severity;
import org.opennms.integration.api.v1.model.immutables.ImmutableAlarm;
import org.opennms.integration.api.v1.model.immutables.ImmutableIpInterface;
import org.opennms.integration.api.v1.model.immutables.ImmutableNode;
import org.opennms.pagerduty.client.api.PDEvent;

public class PagerDutyForwarderConcurrencyTest {

    private static final int ITERATIONS = 50;
    private static final int THREADS = 8;

    /**
     * PNNMS-19: alarmd calls the forwarder from several threads. If the first payloads are built concurrently,
     * none of them - nor any payload built afterwards - may fail to serialize the node's IP interfaces.
     *
     * The JSON mapper is static, so each iteration loads its own copy of the forwarder to get a "first use".
     */
    @Test
    public void buildsPayloadsWhenFirstUseIsConcurrent() throws Exception {
        final List<Throwable> failures = new CopyOnWriteArrayList<>();
        for (int i = 0; i < ITERATIONS; i++) {
            final Method createPayload = freshForwarderClass().getMethod("createPayload", Alarm.class, PDEvent.class);
            final CountDownLatch start = new CountDownLatch(1);
            final Thread[] threads = new Thread[THREADS];
            for (int t = 0; t < THREADS; t++) {
                final Alarm alarm = alarm(t);
                threads[t] = new Thread(() -> {
                    try {
                        start.await();
                        createPayload.invoke(null, alarm, new PDEvent());
                    } catch (Throwable e) {
                        failures.add(e);
                    }
                });
                threads[t].start();
            }
            start.countDown();
            for (Thread thread : threads) {
                thread.join();
            }
            try {
                createPayload.invoke(null, alarm(THREADS), new PDEvent());
            } catch (Throwable e) {
                failures.add(e);
            }
        }
        assertThat(failures, empty());
    }

    /**
     * Loads PagerDutyForwarder in its own class loader, so that it has its own, unused, static state.
     */
    private static Class<?> freshForwarderClass() throws ClassNotFoundException {
        final String forwarder = PagerDutyForwarder.class.getName();
        final ClassLoader parent = PagerDutyForwarder.class.getClassLoader();
        final ClassLoader isolated = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(forwarder) && !name.startsWith(forwarder + "$")) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> clazz = findLoadedClass(name);
                    if (clazz == null) {
                        try (InputStream in = parent.getResourceAsStream(name.replace('.', '/') + ".class")) {
                            final byte[] bytes = in.readAllBytes();
                            clazz = defineClass(name, bytes, 0, bytes.length);
                        } catch (IOException e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                    return clazz;
                }
            }
        };
        return Class.forName(forwarder, true, isolated);
    }

    private static Alarm alarm(int id) throws Exception {
        return ImmutableAlarm.newBuilder()
                .setId(id)
                .setReductionKey("uei.opennms.org/nodes/nodeDown::" + id)
                .setSeverity(Severity.MAJOR)
                .setType(AlarmType.PROBLEM)
                .setLogMessage("Node is down")
                .setNode(ImmutableNode.newBuilder()
                        .setId(id)
                        .setForeignSource("Requisition-A")
                        .setForeignId(Integer.toString(id))
                        .setLabel("node" + id)
                        .setLocation("Default")
                        .addIpInterface(ImmutableIpInterface.newBuilder()
                                .setIpAddress(InetAddress.getByName("10.0.0.1"))
                                .build())
                        .build())
                .build();
    }
}
