/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

/** Stands for {@code com.example.acme.metrics.Group}: a named part of a metrics record. */
public record AcmeGroup(String name) {
    /** {@code GroupBuilder.DEFAULT_GROUP}. */
    public static final AcmeGroup DEFAULT_GROUP = new AcmeGroup("");
}
