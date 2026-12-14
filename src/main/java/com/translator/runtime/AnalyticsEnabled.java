package com.translator.runtime;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.lang.annotation.*;

/** Keep experimental analytical dispatch and its dependencies out of the generator context.
 * @author navneet.prabhakar
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ConditionalOnProperty(name = "translator.analytics.enabled", havingValue = "true")
public @interface AnalyticsEnabled {}
