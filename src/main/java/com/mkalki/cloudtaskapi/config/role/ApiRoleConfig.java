package com.mkalki.cloudtaskapi.config.role;

import com.mkalki.cloudtaskapi.queue.RedisKeys;
import com.mkalki.cloudtaskapi.realtime.JobEventBridge;
import com.mkalki.cloudtaskapi.realtime.RealtimeProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * The {@code api} role: REST API and WebSocket. Besides the controllers (which carry the profile themselves), it
 * binds cloudtask.realtime.* and starts the Redis subscription that feeds the WebSocket (F6). Events published while
 * the subscription is down are lost; the dashboard repairs that by re-reading over REST.
 *
 * <p>One container with one listener per instance: each event is handed to the local broker once, and the local
 * broker knows only this instance's sessions, so a user connected to several instances gets one copy per session.
 */
@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties(RealtimeProperties.class)
public class ApiRoleConfig {

    @Bean
    RedisMessageListenerContainer jobEventListenerContainer(
            RedisConnectionFactory connectionFactory, JobEventBridge bridge) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(bridge, new ChannelTopic(RedisKeys.JOB_EVENTS));
        return container;
    }
}
