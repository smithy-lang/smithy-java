/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.context;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * A typed context map.
 */
public sealed interface Context permits ChunkedArrayStorageContext, OverlayContext, UnmodifiableContext {

    /**
     * A {@code Key} provides an identity-based, immutable token.
     *
     * <p>The token also contains a name used to describe the value.
     *
     * <p>Create dedicated keys that are stored in static final class properties.
     * <em>Do not</em> create ephemeral keys on demand as this will continually increase the size of every created
     * Context.
     */
    final class Key<T> extends ReadKey<T> {

        // Global registry of all keys for copyTo operations (CopyOnWriteArrayList for thread safety).
        @SuppressWarnings("rawtypes")
        static final List<Key> KEYS = new CopyOnWriteArrayList<>();

        // We still need a lock to atomically insert an ID into KEYS and get the ID.
        // Spotbugs warns against Synchronizing on KEYS, so using a dedicated lock.
        private static final Object KEYS_LOCK = new Object();

        private final String name;
        final int id;
        private final Function<T, T> copyFunction;
        // Created on first use. Not volatile: racing callers may each get their own equally valid read-only key.
        private ReadKey<T> readOnly;

        /**
         * @param name Name of the value.
         */
        private Key(String name, Function<T, T> copyFunction) {
            super(null);
            this.name = Objects.requireNonNull(name);
            this.copyFunction = Objects.requireNonNull(copyFunction);

            // Atomically assign our slot in the KEYS array.
            synchronized (KEYS_LOCK) {
                this.id = KEYS.size();
                KEYS.add(this);
            }
        }

        @Override
        public String toString() {
            return name;
        }

        /**
         * Given a value stored in a context key of this type, creates an independent copy of the value.
         *
         * @param value Value to copy.
         * @return the copied value.
         */
        public T copyValue(T value) {
            return copyFunction.apply(value);
        }

        /**
         * A key that reads the value of this key and cannot set it.
         *
         * <p>Keep this key private and publish the read-only one to let other code read a value that only the
         * owner of this key can set:
         *
         * <pre>{@code
         * private static final Context.Key<String> TENANT_KEY = Context.key("tenant");
         * public static final Context.ReadKey<String> TENANT = TENANT_KEY.readOnly();
         * }</pre>
         *
         * <p>The returned key is not a {@code Key}: casting it to one fails. Whoever can read a value can still
         * change the value itself if it is mutable, so store immutable values. A context that was created with
         * {@link Context#create()} can also be written without any key by copying another context into it; use
         * {@link Context#createGuarded()} where that must not happen.
         *
         * <p>Two calls can return different objects that read the same value, so do not compare read-only keys
         * to tell properties apart.
         *
         * @return the read-only key.
         */
        public ReadKey<T> readOnly() {
            ReadKey<T> result = readOnly;
            if (result == null) {
                result = new ReadKey.ReadOnly<>(this);
                readOnly = result;
            }
            return result;
        }
    }

    /**
     * A token that reads a value from a context. Every {@link Key} is one; {@link Key#readOnly()} gives one that
     * can do nothing else.
     *
     * @param <T> Value type associated with the key.
     */
    abstract sealed class ReadKey<T> permits Key, ReadKey.ReadOnly {

        // The key that this one reads with: itself if it is a Key. A field and not a method, so that a read with
        // either kind of key is the same load, with nothing to dispatch on.
        private final Key<T> writeKey;

        @SuppressWarnings("unchecked")
        private ReadKey(Key<T> writeKey) {
            this.writeKey = writeKey != null ? writeKey : (Key<T>) this;
        }

        private static final class ReadOnly<T> extends ReadKey<T> {
            private ReadOnly(Key<T> key) {
                super(key);
            }

            @Override
            public String toString() {
                return ((ReadKey<T>) this).writeKey.toString();
            }
        }
    }

    /**
     * Create a new identity-based key to store in the context.
     *
     * @param name Name of the key.
     * @return the created key.
     * @param <T> Value type associated with the key.
     */
    static <T> Key<T> key(String name) {
        return key(name, Function.identity());
    }

    /**
     * Create a new identity-based key to store in the context, and use a function to copy mutable values so they
     * can be independently copied into other contexts.
     *
     * @param name Name of the key.
     * @param copyFunction A function that takes the current value of a key and returns an independent copy of it.
     * @return the created key.
     * @param <T> Value type associated with the key.
     */
    static <T> Key<T> key(String name, Function<T, T> copyFunction) {
        return new Key<>(name, copyFunction);
    }

    /**
     * Set a Property. If it was already present, it is overridden.
     *
     * @param key   Property key.
     * @param value Value to set.
     * @param <T>   Value type.
     */
    <T> Context put(Key<T> key, T value);

    /**
     * Set a Property if not already present.
     *
     * @param key   Property key.
     * @param value Value to set.
     * @param <T>   Value type.
     */
    default <T> Context putIfAbsent(Key<T> key, T value) {
        if (get(key) == null) {
            put(key, value);
        }
        return this;
    }

    /**
     * Get a property.
     *
     * @param key Property key to get by exact reference identity.
     * @return    the value, or null if not present.
     * @param <T> Value type.
     */
    <T> T get(Key<T> key);

    /**
     * Get a property with a key that may only read it.
     *
     * @param key A key, or the read-only key of one. The property is that of the underlying key.
     * @return    the value, or null if not present.
     * @param <T> Value type.
     */
    default <T> T get(ReadKey<T> key) {
        return get(key.writeKey);
    }

    /**
     * Get a property with a key that may only read it, or return a default value if not found.
     *
     * @param key A key, or the read-only key of one. The property is that of the underlying key.
     * @param defaultValue Value to return if the property isn't found.
     * @return the value, or the default if not present.
     * @param <T> Value type.
     */
    default <T> T getOrDefault(ReadKey<T> key, T defaultValue) {
        return getOrDefault(key.writeKey, defaultValue);
    }

    /**
     * Get a property with a key that may only read it, and throw if it isn't present.
     *
     * @param key A key, or the read-only key of one. The property is that of the underlying key.
     * @return the value
     * @throws NullPointerException if the property isn't found.
     * @param <T> Value type.
     */
    default <T> T expect(ReadKey<T> key) {
        return expect(key.writeKey);
    }

    /**
     * Get a property from the context, or return a default value if not found.
     *
     * @param key Property key to get by exact reference identity.
     * @param defaultValue Value to return if the property isn't found.
     * @return the value, or null if not present.
     * @param <T> Value type.
     */
    default <T> T getOrDefault(Key<T> key, T defaultValue) {
        var result = get(key);
        return result == null ? defaultValue : result;
    }

    /**
     * Get a property and throw if it isn't present.
     *
     * @param key Property key to get by exact reference identity.
     * @return the value
     * @throws NullPointerException if the property isn't found.
     * @param <T> Value type.
     */
    default <T> T expect(Key<T> key) {
        T value = get(key);
        if (value == null) {
            throw new NullPointerException("Missing required context property: " + key);
        }
        return value;
    }

    /**
     * Get a property or set and get a default if not present.
     *
     * <p>The mapping function should not modify the context during computation.
     *
     * @param key Property key to get by exact reference identity.
     * @param mappingFunction A function that computes a value for this key if the value is not assigned.
     * @return the value assigned to the key.
     * @param <T> Value type.
     */
    default <T> T computeIfAbsent(Key<T> key, Function<Key<T>, ? extends T> mappingFunction) {
        var result = get(key);
        if (result == null) {
            result = mappingFunction.apply(key);
            put(key, result);
        }
        return result;
    }

    /**
     * Copy this context into the target context, overwriting any existing keys.
     *
     * @param target Context to copy to.
     * @throws UnsupportedOperationException if the target is unmodifiable or {@linkplain #createGuarded() guarded}.
     */
    void copyTo(Context target);

    /**
     * Merges this context with {@code other}, returning <strong>a new context instance</strong>.
     *
     * @param other The context to merge. Keys from this context overwrite keys from this context.
     * @return the created and merged context.
     */
    default Context merge(Context other) {
        Context result = Context.create();
        copyTo(result);
        other.copyTo(result);
        return result;
    }

    /**
     * Get an empty and unmodifiable Context.
     *
     * <p>Always returns the same instance.
     *
     * @return the empty and unmodifiable context.
     */
    static Context empty() {
        return UnmodifiableContext.EMPTY;
    }

    /**
     * Creates an empty Context.
     *
     * @return the created context.
     */
    static Context create() {
        return new ChunkedArrayStorageContext();
    }

    /**
     * Creates an empty Context that can be written only one key at a time: copying another context into it
     * throws {@link UnsupportedOperationException} and changes nothing.
     *
     * <p>In a context like this, a value can be set or replaced only by code that holds its {@link Key}, so a
     * value published under a {@linkplain Key#readOnly() read-only key} stays the owner's. Copying out of the
     * context works as for any other, and the copies are ordinary contexts.
     *
     * @return the created context.
     */
    static Context createGuarded() {
        return new ChunkedArrayStorageContext(true);
    }

    /**
     * Get a modifiable copy of the Context.
     *
     * @return a modifiable copy of the Context.
     */
    static Context modifiableCopy(Context context) {
        Context copy = Context.create();
        context.copyTo(copy);
        return copy;
    }

    /**
     * Create a modifiable, copy-on-write context that reads through to {@code parent} and writes into a
     * small lazily-allocated overlay, instead of eagerly deep-copying {@code parent} like
     * {@link #modifiableCopy(Context)}.
     *
     * <p>Intended for short-lived per-request contexts layered over an immutable, shared parent (e.g. a
     * client's config context): writes shadow the parent for this instance only and never mutate it, so
     * the parent's entries are read by reference rather than copied. This avoids the per-request chunk
     * allocation + array copy of an eager copy when the caller writes only a few keys and reads many.
     *
     * <p>The parent must be treated as immutable for the lifetime of the returned context (a value
     * written into the parent after this call would become visible through reads that miss the overlay).
     * Like {@link #create()}, the returned context is not safe for concurrent writes.
     *
     * @param parent the read-through parent context; must not be mutated while the overlay is in use
     * @return a copy-on-write context layered over {@code parent}
     */
    static Context perCallOverlay(Context parent) {
        return new OverlayContext(parent);
    }

    /**
     * Get an unmodifiable copy of the Context.
     *
     * @return an unmodifiable copy of the Context.
     */
    static Context unmodifiableCopy(Context context) {
        return unmodifiableView(modifiableCopy(context));
    }

    /**
     * Get an unmodifiable view of the Context.
     *
     * @return an unmodifiable view of the Context.
     */
    static Context unmodifiableView(Context context) {
        if (context instanceof UnmodifiableContext) {
            return context;
        } else {
            return new UnmodifiableContext(context);
        }
    }
}
