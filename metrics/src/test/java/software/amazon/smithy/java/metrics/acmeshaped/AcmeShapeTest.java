/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Holds the test-only copy of the shape of Acme's metrics types to the real ones, so that a bridge proved
 * against the copy is a bridge to the real thing.
 *
 * <p>This repository cannot read Acme, so the real signatures are written down here, transcribed from
 * <pre>
 * AcmeMetrics/main/com/amazon/acme/metrics/Metrics.java
 *     SHA-256 f3b63433887a34ebaa90e508d1e34bc18ac982a6b9b8286153ee8accff3386bd
 * AcmeMetrics/main/com/amazon/acme/metrics/MetricsFactory.java
 *     SHA-256 9b3a335e8af4471b2f19ec8c90632ee1d0242300b12e7676aca62de3c26a13c3
 * </pre>
 * with {@code Unit<?>} written as {@code AcmeUnit}, {@code Group} as {@code AcmeGroup}, {@code Dimension} as
 * {@code AcmeDimension}, {@code Metrics} as {@code AcmeMetrics} and {@code MetricsFactory} as
 * {@code AcmeMetricsFactory}. If Acme's class changes, this list and the copy change with it.
 */
class AcmeShapeTest {

    /** Every public instance method of {@code com.example.acme.metrics.Metrics}, and whether it is abstract. */
    private static final List<String> METRICS = List.of(
            "abstract AcmeMetricsFactory getMetricsFactory()",
            "AcmeMetrics newMetrics()",
            "abstract AcmeMetrics newMetrics(AcmeGroup)",
            "boolean discard()",
            "abstract void close()",
            "abstract void addProperty(String, CharSequence)",
            "abstract void addDate(String, double)",
            "void addCount(String, boolean)",
            "void addCount(String, double, AcmeUnit)",
            "abstract void addCount(String, double, AcmeUnit, int)",
            "void addLevel(String, double, AcmeUnit)",
            "abstract void addLevel(String, double, AcmeUnit, int)",
            "void addTime(String, double, AcmeUnit)",
            "abstract void addTime(String, double, AcmeUnit, int)",
            "void addMetric(String, double, int, AcmeUnit, AcmeDimension[])",
            "void addMetric(String, double, AcmeUnit, AcmeDimension[])",
            "void addRatio(String, double, int, AcmeDimension[])");

    private static final List<String> FACTORY = List.of("abstract AcmeMetrics newMetrics()");

    @Test
    void theCopyHasExactlyThePublicMethodsOfAcmesMetrics() {
        assertThat(Modifier.isAbstract(AcmeMetrics.class.getModifiers())).isTrue();
        assertThat(AcmeMetrics.class.isInterface()).isFalse();
        assertThat(signatures(AcmeMetrics.class)).isEqualTo(new TreeSet<>(METRICS));
    }

    @Test
    void theCopyHasExactlyTheMethodOfAcmesMetricsFactory() {
        assertThat(AcmeMetricsFactory.class.isInterface()).isTrue();
        assertThat(signatures(AcmeMetricsFactory.class)).isEqualTo(new TreeSet<>(FACTORY));
    }

    private static TreeSet<String> signatures(Class<?> type) {
        var result = new TreeSet<String>();
        for (Method method : type.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers()) || Modifier.isStatic(method.getModifiers())
                    || method.isSynthetic()) {
                continue;
            }
            var parameters = new ArrayList<String>();
            for (Class<?> parameter : method.getParameterTypes()) {
                parameters.add(parameter.getSimpleName());
            }
            result.add((Modifier.isAbstract(method.getModifiers()) ? "abstract " : "")
                    + method.getReturnType().getSimpleName() + " " + method.getName()
                    + "(" + String.join(", ", parameters) + ")");
        }
        return result;
    }

    /** The concrete methods of Acme's class call the abstract ones exactly as these do. */
    @Test
    void theConveniencesDelegateAsAcmesDo() {
        var calls = new ArrayList<String>();
        AcmeMetrics metrics = new AcmeMetrics() {
            @Override
            public AcmeMetricsFactory getMetricsFactory() {
                return null;
            }

            @Override
            public AcmeMetrics newMetrics(AcmeGroup group) {
                calls.add("newMetrics " + (group == AcmeGroup.DEFAULT_GROUP ? "DEFAULT_GROUP" : group.name()));
                return this;
            }

            @Override
            public void close() {}

            @Override
            public void addProperty(String name, CharSequence value) {}

            @Override
            public void addDate(String name, double value) {}

            @Override
            public void addCount(String name, double value, AcmeUnit unit, int repeat) {
                calls.add("count " + name + " " + value + " '" + unit + "' x" + repeat);
            }

            @Override
            public void addLevel(String name, double value, AcmeUnit unit, int repeat) {
                calls.add("level " + name + " " + value + " '" + unit + "' x" + repeat);
            }

            @Override
            public void addTime(String name, double value, AcmeUnit unit, int repeat) {
                calls.add("time " + name + " " + value + " '" + unit + "' x" + repeat);
            }

            @Override
            public void addMetric(
                    String name,
                    double value,
                    int repeat,
                    AcmeUnit unit,
                    AcmeDimension... dimensions
            ) {
                calls.add("metric " + name + " " + value + " '" + unit + "' x" + repeat + " " + dimensions.length);
            }
        };

        metrics.newMetrics();
        metrics.addCount("A", true);
        metrics.addCount("A", false);
        metrics.addCount("B", 2, AcmeUnit.BYTE);
        metrics.addLevel("C", 3, AcmeUnit.PERCENT);
        metrics.addTime("D", 4, AcmeUnit.MILLISECOND);
        metrics.addMetric("E", 5, AcmeUnit.SECOND, new AcmeDimension("Store", "Hardline"));

        assertThat(calls).containsExactly(
                "newMetrics DEFAULT_GROUP",
                "count A 1.0 '' x1",
                "count A 0.0 '' x1",
                "count B 2.0 'B' x1",
                "level C 3.0 '%' x1",
                "time D 4.0 'ms' x1",
                "metric E 5.0 's' x1 1");
        assertThat(metrics.discard()).isFalse();

        // What a subclass does not have reaches the base class, which in Acme warns and drops.
        long before = AcmeMetrics.UNSUPPORTED.get();
        metrics.addRatio("F", 0.5, 10);
        assertThat(AcmeMetrics.UNSUPPORTED.get()).isEqualTo(before + 1);
    }
}
