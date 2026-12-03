/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import software.amazon.smithy.java.server.Assembler.Instance;
import software.amazon.smithy.java.server.Assembler.TieKey;
import software.amazon.smithy.java.server.plugins.LifecycleBinding;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerLifecycle;
import software.amazon.smithy.java.server.plugins.ServerLifecycles;

/**
 * The order lifecycles start in: a graph of its own over the lifecycle contributions, with nothing to do with the
 * order of interceptors. A lifecycle starts after those it named with startAfter; what that leaves open is
 * decided by the tie key.
 */
final class Lifecycles {

    /** A lifecycle as a plugin contributed it. */
    static final class Declared implements LifecycleBinding {
        final String id;
        final Instance instance;
        final int index;
        final ServerLifecycle lifecycle;
        /** For each lifecycle it starts after, by id, whether that one may be absent. */
        final Map<String, Boolean> after = new TreeMap<>();
        private boolean closed;

        Declared(String id, Instance instance, int index, ServerLifecycle lifecycle) {
            this.id = id;
            this.instance = instance;
            this.index = index;
            this.lifecycle = lifecycle;
        }

        @Override
        public LifecycleBinding startAfter(String lifecycleContributionId) {
            return after(lifecycleContributionId, false);
        }

        @Override
        public LifecycleBinding startAfterIfPresent(String lifecycleContributionId) {
            return after(lifecycleContributionId, true);
        }

        private LifecycleBinding after(String other, boolean tolerant) {
            if (closed) {
                throw new IllegalStateException("A lifecycle is placed while its plugin's assemble runs, and not "
                        + "afterwards");
            }
            // A strict declaration is not weakened by a tolerant one of the same lifecycle.
            after.merge(Objects.requireNonNull(other, "lifecycleContributionId"),
                    tolerant,
                    (first, second) -> first && second);
            return this;
        }

        void close() {
            closed = true;
        }

        TieKey key() {
            var base = instance.key;
            return new TieKey(base.group(), base.position(), base.plugin(), base.instance(), index);
        }
    }

    final List<ServerLifecycles.Entry> entries = new ArrayList<>();
    final List<String> order = new ArrayList<>();

    /**
     * @param instances every instance, assembled, in any order
     */
    Lifecycles(List<Instance> instances) {
        Map<String, Declared> byId = new TreeMap<>();
        for (var instance : instances) {
            for (var declared : instance.lifecycles) {
                byId.put(declared.id, declared);
            }
        }
        Map<Declared, List<Declared>> next = new IdentityHashMap<>();
        Map<Declared, int[]> waiting = new IdentityHashMap<>();
        for (var declared : byId.values()) {
            next.put(declared, new ArrayList<>());
            waiting.put(declared, new int[1]);
        }
        for (var declared : byId.values()) {
            for (var after : declared.after.entrySet()) {
                var earlier = byId.get(after.getKey());
                if (earlier == null) {
                    if (after.getValue()) {
                        continue;
                    }
                    throw new ServerAssemblyException("Cannot build server: a lifecycle is to start after one that "
                            + "is not contributed\n  " + declared.id + "   startAfter(" + after.getKey() + ")   "
                            + String.join("; ", declared.instance.originTexts()) + "\n  Lifecycles contributed: "
                            + (byId.size() == 1 ? "no other" : String.join(", ", byId.keySet()))
                            + "\n  Naming a lifecycle activates nothing. Add the plugin that contributes it, or "
                            + "declare startAfterIfPresent\n  if the order only matters when it is there.");
                }
                if (earlier == declared) {
                    throw new ServerAssemblyException("Cannot build server: a lifecycle is to start after itself\n  "
                            + declared.id + "   startAfter(" + after.getKey() + ")");
                }
                next.get(earlier).add(declared);
                waiting.get(declared)[0]++;
            }
        }
        var ready = new PriorityQueue<Declared>(Comparator.comparing(Declared::key));
        for (var declared : byId.values()) {
            if (waiting.get(declared)[0] == 0) {
                ready.add(declared);
            }
        }
        Set<Declared> placed = Collections.newSetFromMap(new IdentityHashMap<>());
        while (!ready.isEmpty()) {
            var declared = ready.poll();
            placed.add(declared);
            entries.add(new ServerLifecycles.Entry(declared.id, declared.lifecycle));
            order.add(declared.id);
            for (var later : next.get(declared)) {
                if (--waiting.get(later)[0] == 0) {
                    ready.add(later);
                }
            }
        }
        if (placed.size() != byId.size()) {
            throw new ServerAssemblyException(cycle(byId, next, placed));
        }
    }

    /**
     * A witness, chosen as for the order of a point: of the lifecycles that could not be placed, in tie-key
     * order, the first that can reach itself, with the shortest path back to it.
     */
    private static String cycle(Map<String, Declared> byId, Map<Declared, List<Declared>> next, Set<Declared> placed) {
        var left = new ArrayList<Declared>();
        for (var declared : byId.values()) {
            if (!placed.contains(declared)) {
                left.add(declared);
            }
        }
        left.sort(Comparator.comparing(Declared::key));
        for (var start : left) {
            Map<Declared, Declared> via = new IdentityHashMap<>();
            var queue = new ArrayDeque<Declared>();
            queue.add(start);
            Declared closing = null;
            while (!queue.isEmpty() && closing == null) {
                var at = queue.poll();
                var later = new ArrayList<>(next.get(at));
                later.sort(Comparator.comparing(Declared::key));
                for (var to : later) {
                    if (placed.contains(to)) {
                        continue;
                    }
                    if (to == start) {
                        closing = at;
                        break;
                    }
                    if (via.putIfAbsent(to, at) == null) {
                        queue.add(to);
                    }
                }
            }
            if (closing == null) {
                continue;
            }
            var path = new ArrayDeque<Declared>();
            for (var at = closing; at != start; at = via.get(at)) {
                path.addFirst(at);
            }
            path.addFirst(start);
            var message = new StringBuilder("Cannot build server: the start order of lifecycles has a cycle\n");
            var members = new ArrayList<>(path);
            for (int i = 0; i < members.size(); i++) {
                var earlier = members.get(i);
                var later = members.get((i + 1) % members.size());
                message.append("  ").append(later.id).append(" starts after ").append(earlier.id).append('\n');
            }
            message.append("  These cannot all hold. One of the plugins has to drop its startAfter.");
            return message.toString();
        }
        throw new IllegalStateException("Lifecycles were left unplaced without a cycle");
    }
}
