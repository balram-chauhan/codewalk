package com.example.shop;

import java.util.Map;

/** Publishes to the message broker. Codewalk intercepts it, so nothing is sent. */
public class EventPublisher {
    public void publish(String topic, Map<String, Object> payload) {
        throw new IllegalStateException("tried to really publish to " + topic + " during a walkthrough");
    }
}
