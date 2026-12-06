package com.hookrelay.delivery.repository;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a test (or every test of a class) of an {@link AbstractDeliveryIntegrationTest} subclass
 * that runs on a private copy of a seeded fixture: the base class then creates no schema of its own
 * for it, and the test calls {@link AbstractDeliveryIntegrationTest#useFixture} before it touches
 * the database.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface UsesSeededFixture {}
