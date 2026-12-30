/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

/** What can keep a part of a record from CloudWatch, or change it on the way. */
enum Problem {
    METRIC_NAME("A metric was left out: its name must be 1 to 255 printable ASCII characters and not blank"),
    SAME_NAME(
            "Two metrics of a record have the same name, for example a count and a level. Both were written, but if their "
                    + "units are equal CloudWatch cannot tell them apart"),
    VALUE("A value was left out: it is not a number, is infinite, or is beyond 2^360"),
    SAMPLES_CUT("A call with more than 100 samples was written as 100 values of its mean, so it weighs less than it "
            + "should. EmfPublish.VALUES_AND_COUNTS keeps the number of samples"),
    CALLS_NOT_KEPT("The record did not keep the single calls of a metric, so their mean was written for each. "
            + "Does a sink that wraps this one pass on wantsCalls()?"),
    DIMENSION("A dimension set was left out: the value of one of its dimensions must be 1 to 1024 printable ASCII "
            + "characters and not blank, and different from the name of the metric"),
    OWN_DIMENSIONS(
            "The metrics of a group, or an observation, were left out: its dimensions are not legal, are too many "
                    + "or too long, or one has the name of the metric"),
    PROPERTY_HIDDEN("A property was left out: a metric or another property of the event has the same name"),
    PROPERTY_RESERVED("A property was left out: the name _aws is reserved by the format"),
    PROPERTY_SIZE("A property was left out: the event would be larger than the limit"),
    TIMESTAMP("A record started more than 14 days ago or lies in the future, which CloudWatch does not accept. It "
            + "was written with the current time"),
    WRITE("An event could not be written"),
    FAILURE("A record could not be written");

    final String text;

    Problem(String text) {
        this.text = text;
    }
}
