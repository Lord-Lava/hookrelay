package com.hookrelay.config;

import com.hookrelay.outbox.OutboxProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds and validates {@code hookrelay.outbox.*} in every context, also when the publisher is
 * disabled, so an invalid outbox setting always fails startup.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OutboxProperties.class)
public class OutboxConfiguration {}
