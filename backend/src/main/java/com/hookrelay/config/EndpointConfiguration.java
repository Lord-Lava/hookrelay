package com.hookrelay.config;

import com.hookrelay.endpoint.application.EndpointProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Binds and validates {@code hookrelay.endpoints.*}. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EndpointProperties.class)
public class EndpointConfiguration {}
