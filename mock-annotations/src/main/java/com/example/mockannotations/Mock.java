package com.example.mockannotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a class or method for discovery by the mock platform Java agent.
 *
 * <p>The agent only reports class/method metadata. The annotation value is an
 * optional JSON payload used as the suggested return value; it is never
 * enabled automatically and must be confirmed on the platform.</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Mock {

    /**
     * Optional JSON return value. When blank, the platform generates a
     * placeholder value based on the method return type.
     */
    String value() default "";
}
