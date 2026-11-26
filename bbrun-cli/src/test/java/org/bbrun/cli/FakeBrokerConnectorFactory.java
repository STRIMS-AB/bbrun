package org.bbrun.cli;

import dev.iconn.api.Resource;
import dev.iconn.api.ResourceDefinition;
import dev.iconn.api.queue.QueueResource;
import dev.iconn.api.spi.Connector;
import dev.iconn.api.spi.ConnectorFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A connector a project adds as a library: a real queue of engine {@code fakebroker}, which
 * iconn does not reach by itself. Its class is on the tests' classpath, but iconn finds it only
 * through the service file of the jar a test adds ({@code libraries}).
 */
public class FakeBrokerConnectorFactory implements ConnectorFactory {

    /** What was sent, by topic, across runs. */
    public static final Map<String, List<Object>> SENT = new LinkedHashMap<>();

    @Override
    public boolean supports(String type, String provider) {
        return "queue".equals(type) && "real".equals(provider);
    }

    @Override
    public Connector<? extends Resource> create(String type, String provider) {
        return new Connector<QueueResource>() {
            @Override
            public QueueResource start(ResourceDefinition definition) {
                if (!"fakebroker".equals(definition.getString("engine", null))) {
                    throw new dev.iconn.api.ResourceException("not a fakebroker queue");
                }
                String topic = definition.getString("topic", "?");
                List<Object> messages = SENT.computeIfAbsent(topic, t -> new ArrayList<>());
                return new QueueResource() {
                    @Override
                    public String name() {
                        return definition.name();
                    }

                    @Override
                    public Map<String, Object> send(Object message) {
                        messages.add(message);
                        return Map.of("topic", topic, "offset", messages.size() - 1);
                    }

                    @Override
                    public Object receive() {
                        return messages.isEmpty() ? null : messages.remove(0);
                    }

                    @Override
                    public Object peek() {
                        return messages.isEmpty() ? null : messages.get(0);
                    }

                    @Override
                    public int size() {
                        return messages.size();
                    }

                    @Override
                    public void clear() {
                        messages.clear();
                    }
                };
            }

            @Override
            public void stop() {
            }
        };
    }
}
