/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.Objects;
import java.util.regex.Pattern;

/** The constant metadata of a {@link ServerPlugin}: its id. */
public final class PluginDescriptor {

    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9-]*(\\.[a-z0-9][a-z0-9-]*)*");

    private final String id;

    private PluginDescriptor(String id) {
        this.id = id;
    }

    /**
     * @param id the plugin's id: stable, unique, lower case and dotted, beginning with the name of whoever owns
     *        it, such as {@code example.audit}. The id {@code app} is the application's own registrations.
     * @throws IllegalArgumentException if the id is not lower-case words of letters, digits and {@code -}
     *         separated by dots, or is {@code app}
     */
    public static Builder builder(String id) {
        Objects.requireNonNull(id, "id");
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("A plugin id is lower-case words of letters, digits and '-' "
                    + "separated by dots, such as example.audit: '" + id + "'");
        }
        if (id.equals("app")) {
            throw new IllegalArgumentException("The plugin id 'app' is the application's own registrations");
        }
        return () -> new PluginDescriptor(id);
    }

    /** Builds a descriptor. */
    public interface Builder {
        PluginDescriptor build();
    }

    public String id() {
        return id;
    }

    @Override
    public String toString() {
        return id;
    }
}
