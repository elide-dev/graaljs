/*
 * Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.js.runtime.util;

import java.lang.ref.WeakReference;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.profiles.BranchProfile;
import com.oracle.truffle.api.profiles.ConditionProfile;
import com.oracle.truffle.api.profiles.InlinedConditionProfile;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.JSConfig;
import com.oracle.truffle.js.runtime.JSRuntime;
import com.oracle.truffle.js.runtime.Strings;

/**
 * ES6-compliant hash map implementation. A single node links each entry into both a hash bucket and
 * the insertion-order list. Removed nodes retain their order links so that live cursors can recover
 * from removal and clear operations.
 */
public final class JSHashMap {
    private static final int LINEAR_LOOKUP_THRESHOLD = 4;
    // Both table capacities must be powers of two because bucket indices use a bit mask.
    private static final int INITIAL_TABLE_CAPACITY = 8;
    private static final int MAXIMUM_TABLE_CAPACITY = 1 << 30;
    /** The 3/4 load threshold of the largest supported power-of-two bucket table. */
    private static final int MAX_ELEMENT_COUNT = MAXIMUM_TABLE_CAPACITY - (MAXIMUM_TABLE_CAPACITY >> 2);

    static {
        assert Integer.bitCount(INITIAL_TABLE_CAPACITY) == 1;
        assert Integer.bitCount(MAXIMUM_TABLE_CAPACITY) == 1;
    }

    public interface Cursor {
        /**
         * Advances to the next entry.
         *
         * @return {@code true} if a next entry exists, {@code false} if there is no next entry.
         */
        boolean advance();

        /**
         * Determines whether the current entry is valid.
         *
         * @return {@code true} if {@code advance()} has not been called yet or if the current entry
         *         is not valid anymore (i.e. has been removed), returns {@code false} otherwise.
         */
        boolean shouldAdvance();

        /**
         * The key of the current entry.
         */
        Object getKey();

        /**
         * The value of the current entry.
         */
        Object getValue();

        /**
         * Copies the cursor (including the current state/entry).
         */
        Cursor copy();
    }

    private int size;
    private @Nullable Node @Nullable [] table;
    private @Nullable Node head;
    private @Nullable Node tail;

    public JSHashMap() {
    }

    public int size() {
        return size;
    }

    /**
     * Insert new entry, if key does not already exist, otherwise update the existing entry's value.
     */
    @TruffleBoundary
    public void put(Object key, int hashCode, Object value) {
        assert key != null && value != null;
        int hash = mixHash(hashCode);
        Node node = find(key, hash);
        if (node == null) {
            putNewEntry(key, value, hash);
        } else {
            node.value = value;
        }
    }

    /**
     * Inserts a new entry if the key is absent.
     *
     * @return the existing value, or {@code null} if the new entry was inserted
     */
    @TruffleBoundary
    public @Nullable Object putIfAbsent(Object key, int hashCode, Object value) {
        assert key != null && value != null;
        int hash = mixHash(hashCode);
        Node node = find(key, hash);
        if (node == null) {
            putNewEntry(key, value, hash);
            return null;
        }
        assert node.value != null;
        return node.value;
    }

    @TruffleBoundary
    public Object getOrInsert(Object key, int hashCode, Object value) {
        assert key != null && value != null;
        int hash = mixHash(hashCode);
        Node node = find(key, hash);
        if (node == null) {
            putNewEntry(key, value, hash);
            return value;
        }
        assert node.value != null;
        return node.value;
    }

    private void putNewEntry(Object key, Object value, int hash) {
        if (size == MAX_ELEMENT_COUNT) {
            throw capacityExceededException();
        }
        ensureCapacityForInsertion(size + 1);
        Node node = Node.create(hash, key, value, tail);
        if (table != null) {
            int bucketIndex = hash & (table.length - 1);
            node.nextInBucket = table[bucketIndex];
            table[bucketIndex] = node;
        }
        if (tail == null) {
            head = node;
        } else {
            tail.nextInOrder = node;
        }
        tail = node;
        size++;
    }

    /**
     * Allocates or grows the bucket table before publishing a new entry.
     */
    private void ensureCapacityForInsertion(int newSize) {
        if (table == null) {
            if (newSize > LINEAR_LOOKUP_THRESHOLD) {
                rebuildTable(INITIAL_TABLE_CAPACITY);
            }
        } else if (newSize > table.length - (table.length >> 2)) {
            if (table.length == MAXIMUM_TABLE_CAPACITY) {
                throw capacityExceededException();
            }
            rebuildTable(table.length << 1);
        }
    }

    private static RuntimeException capacityExceededException() {
        return Errors.createRangeError("maximum size exceeded");
    }

    /**
     * Rebuilds bucket chains using cached hashes and therefore cannot invoke user callbacks.
     */
    private void rebuildTable(int newCapacity) {
        rebuildTable(new Node[newCapacity]);
    }

    private void rebuildTable(Node[] newTable) {
        int mask = newTable.length - 1;
        for (Node node = head; node != null; node = node.nextInOrder) {
            int bucketIndex = node.hash & mask;
            node.nextInBucket = newTable[bucketIndex];
            newTable[bucketIndex] = node;
        }
        table = newTable;
    }

    @TruffleBoundary
    public @Nullable Object get(Object key, int hashCode) {
        assert key != null;
        Node node = find(key, mixHash(hashCode));
        return node == null ? null : node.value;
    }

    @TruffleBoundary
    public @Nullable Object getOrDefault(Object key, int hashCode, @Nullable Object defaultValue) {
        assert key != null;
        Node node = find(key, mixHash(hashCode));
        return node == null ? defaultValue : node.value;
    }

    @TruffleBoundary
    public boolean has(Object key, int hashCode) {
        assert key != null;
        return find(key, mixHash(hashCode)) != null;
    }

    @TruffleBoundary
    public boolean remove(Object key, int hashCode) {
        assert key != null;
        Node node = find(key, mixHash(hashCode));
        if (node == null) {
            return false;
        }
        int newSize = size - 1;
        Node[] smallerTable = null;
        if (table != null && newSize > LINEAR_LOOKUP_THRESHOLD && newSize < (table.length >> 2)) {
            smallerTable = new Node[table.length >> 1];
        }
        if (table != null && smallerTable == null) {
            unlinkBucket(node);
        }
        unlinkOrder(node);
        node.key = null;
        node.value = null;
        node.nextInBucket = null;
        node.nextInOrder = null;
        // Intentionally retain prevInOrder so cursors can recover from a removed current entry.

        size = newSize;
        if (table != null && size <= LINEAR_LOOKUP_THRESHOLD) {
            table = null;
            for (Node current = head; current != null; current = current.nextInOrder) {
                current.nextInBucket = null;
            }
        } else if (smallerTable != null) {
            rebuildTable(smallerTable);
        }
        return true;
    }

    private void unlinkBucket(Node removed) {
        assert table != null;
        int bucketIndex = removed.hash & (table.length - 1);
        Node previous = null;
        Node node = table[bucketIndex];
        while (node != removed) {
            assert node != null;
            previous = node;
            node = node.nextInBucket;
        }
        if (previous == null) {
            table[bucketIndex] = removed.nextInBucket;
        } else {
            previous.nextInBucket = removed.nextInBucket;
        }
    }

    private void unlinkOrder(Node removed) {
        Node previous = removed.prevInOrder;
        Node next = removed.nextInOrder;
        if (previous == null) {
            head = next;
        } else {
            previous.nextInOrder = next;
        }
        if (next == null) {
            tail = previous;
        } else {
            next.prevInOrder = previous;
        }
    }

    @TruffleBoundary
    public void clear() {
        if (size == 0) {
            return;
        }
        Node oldHead = head;
        table = null;
        head = null;
        tail = null;
        size = 0;
        for (Node node = oldHead; node != null;) {
            Node next = node.nextInOrder;
            node.key = null;
            node.value = null;
            node.nextInBucket = null;
            node.nextInOrder = null;
            node = next;
        }
    }

    @TruffleBoundary
    @Override
    public String toString() {
        if (size == 0) {
            return "{}";
        }
        StringBuilder sb = new StringBuilder("{");
        String separator = "";
        for (Node node = head; node != null; node = node.nextInOrder) {
            sb.append(separator).append(node.key).append('=').append(node.value);
            separator = ", ";
        }
        return sb.append('}').toString();
    }

    public Cursor getEntries() {
        return new CursorImpl(this);
    }

    @TruffleBoundary
    public JSHashMap copy() {
        JSHashMap result = new JSHashMap();
        if (size > LINEAR_LOOKUP_THRESHOLD) {
            result.table = new Node[tableCapacityForSize(size)];
        }
        Node previous = null;
        for (Node node = head; node != null; node = node.nextInOrder) {
            assert node.key != null && node.value != null;
            Node copy = Node.create(node.hash, node.key, node.value, previous);
            if (previous == null) {
                result.head = copy;
            } else {
                previous.nextInOrder = copy;
            }
            if (result.table != null) {
                int bucketIndex = copy.hash & (result.table.length - 1);
                copy.nextInBucket = result.table[bucketIndex];
                result.table[bucketIndex] = copy;
            }
            previous = copy;
        }
        result.tail = previous;
        result.size = size;
        return result;
    }

    private static int tableCapacityForSize(int size) {
        int capacity = INITIAL_TABLE_CAPACITY;
        while (size > capacity - (capacity >> 2)) {
            capacity <<= 1;
        }
        return capacity;
    }

    /**
     * String lookup without interop. A Java null requests a normal call before the first mixed
     * hash collision, since a foreign key's identity check may invoke guest code.
     */
    public static final class StringLookupNode extends com.oracle.truffle.api.nodes.Node {
        private static final int CACHE_SIZE = 8;
        private static final int MIN_NATIVE_CACHE_LENGTH = 384;
        @Child private TruffleString.HashCodeNode hashNode = TruffleString.HashCodeNode.create();
        @Child private TruffleString.EqualNode equalNode = TruffleString.EqualNode.create();
        private final ConditionProfile linear = ConditionProfile.create();
        private final BranchProfile possibleMatch = BranchProfile.create();
        private final BranchProfile linearCollision = BranchProfile.create();
        @CompilationFinal private boolean seenLinearIdentity;
        @CompilationFinal(dimensions = 0) private volatile EqualKeys @Nullable [] equalKeys;

        private StringLookupNode() {
        }

        public static StringLookupNode create() {
            return new StringLookupNode();
        }

        // Both strings may be views of much larger buffers. Keep neither alive, and remember
        // only immutable string equality, never a collection entry or a value.
        private static final class EqualKeys extends WeakReference<TruffleString> {
            private final WeakReference<TruffleString> stored;

            EqualKeys(TruffleString key, TruffleString stored) {
                super(key);
                this.stored = new WeakReference<>(stored);
            }

            boolean matches(TruffleString key, TruffleString storedKey) {
                if (JSConfig.SubstrateVM) {
                    // Native Image can inline get() with the collector's read barrier. Each
                    // refersTo() would call out of compiled guest code on every cache hit.
                    return get() == key && stored.get() == storedKey;
                }
                return refersTo(key) && stored.refersTo(storedKey);
            }
        }

        @SuppressWarnings("TruffleCompilationFinalWrite") // The cache is invalidated before entering atomic().
        private boolean matches(TruffleString key, TruffleString stored, int hash, boolean linearLookup) {
            if (key == stored) {
                // Equal-but-distinct probes and misses can use the hash scan alone. Only add
                // the early identity checks at sites that actually see stored keys.
                if (linearLookup && !seenLinearIdentity) {
                    CompilerDirectives.transferToInterpreterAndInvalidate();
                    seenLinearIdentity = true;
                }
                return true;
            }
            int slot = hash & (CACHE_SIZE - 1);
            EqualKeys[] cache = equalKeys;
            EqualKeys pair = cache == null ? null : cache[slot];
            if (pair != null && pair.matches(key, stored)) {
                return true;
            }
            if (!Strings.equals(equalNode, key, stored)) {
                if (linearLookup) {
                    linearCollision.enter();
                }
                return false;
            }
            // In Native Image direct comparison of short keys costs less than checking two
            // weak references. Apply the cutoff on insertion so cache hits need no length check.
            if (JSConfig.SubstrateVM && Strings.length(key) < MIN_NATIVE_CACHE_LENGTH) {
                return true;
            }
            if (cache == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                atomic(() -> {
                    if (equalKeys == null) {
                        equalKeys = new EqualKeys[CACHE_SIZE];
                    }
                });
                cache = equalKeys;
            }
            // Do not replace a live pair on every fresh probe or colliding hash. Shared call
            // sites can race to fill a slot since every hit checks both identities.
            if (pair == null || pair.refersTo(null) || pair.stored.refersTo(null)) {
                assert cache != null;
                remember(cache, slot, key, stored);
            }
            return true;
        }

        @TruffleBoundary
        private static void remember(EqualKeys[] cache, int slot, TruffleString key, TruffleString stored) {
            cache[slot] = new EqualKeys(key, stored);
        }
    }

    public @Nullable Object tryGetString(TruffleString key, Object defaultValue, StringLookupNode lookup) {
        assert defaultValue != null;
        return tryLookupString(key, lookup, defaultValue, false);
    }

    public @Nullable Boolean tryHasString(TruffleString key, StringLookupNode lookup) {
        return (Boolean) tryLookupString(key, lookup, Boolean.FALSE, true);
    }

    private @Nullable Object tryLookupString(TruffleString key, StringLookupNode lookup, Object defaultValue, boolean membership) {
        boolean linear = lookup.linear.profile(table == null);
        if (linear) {
            if (head == null || (head.nextInOrder == null && head.key instanceof TruffleString stored && Strings.length(key) != Strings.length(stored))) {
                return defaultValue;
            }
        } else {
            assert table != null;
        }
        int hash = mixHash(lookup.hashNode.execute(key, TruffleString.Encoding.UTF_16));
        if (linear && lookup.seenLinearIdentity && head != null && head.key instanceof TruffleString) {
            // Resolve repeated identities without scanning. Never skip a non-string entry, since
            // an interop comparison may have observable effects.
            if (head.key == key && head.hash == hash) {
                return membership ? Boolean.TRUE : head.value;
            }
            Node next = head.nextInOrder;
            if (next != null && next.key == key && next.hash == hash) {
                return membership ? Boolean.TRUE : next.value;
            }
        }
        Node start;
        if (linear) {
            assert head != null;
            start = firstMatchingHash(head, hash);
        } else {
            assert table != null;
            start = table[hash & (table.length - 1)];
        }
        if (start == null) {
            return defaultValue;
        }
        lookup.possibleMatch.enter();
        for (Node node = start; node != null; node = linear ? node.nextInOrder : node.nextInBucket) {
            if (node.hash != hash) {
                continue;
            }
            if (!(node.key instanceof TruffleString stored)) {
                return null;
            }
            if (lookup.matches(key, stored, hash, linear)) {
                return membership ? Boolean.TRUE : node.value;
            }
        }
        return defaultValue;
    }

    // Unroll only hash rejection, keeping one copy of string equality even when hashes collide.
    @ExplodeLoop
    private static @Nullable Node firstMatchingHash(Node start, int hash) {
        Node node = start;
        for (int i = 0; i < LINEAR_LOOKUP_THRESHOLD; i++) {
            if (node == null || node.hash == hash) {
                return node;
            }
            node = node.nextInOrder;
        }
        assert node == null;
        return null;
    }

    @ExplodeLoop
    private @Nullable Object getIntLinear(int key, int hash, @Nullable Object defaultValue) {
        Node node = head;
        for (int i = 0; i < LINEAR_LOOKUP_THRESHOLD; i++) {
            if (node == null) {
                return defaultValue;
            }
            if (node.hash == hash && node.key instanceof Integer stored && stored == key) {
                return node.value;
            }
            node = node.nextInOrder;
        }
        assert node == null;
        return defaultValue;
    }

    public @Nullable Object getIntOrDefault(int key, @Nullable Object defaultValue) {
        int hash = mixHash(Integer.hashCode(key));
        if (table == null) {
            return getIntLinear(key, hash, defaultValue);
        }
        for (Node node = table[hash & (table.length - 1)]; node != null; node = node.nextInBucket) {
            if (node.hash == hash && node.key instanceof Integer stored && stored == key) {
                return node.value;
            }
        }
        return defaultValue;
    }

    @ExplodeLoop
    private @Nullable Object getDoubleLinear(double key, int hash, @Nullable Object defaultValue) {
        Node node = head;
        for (int i = 0; i < LINEAR_LOOKUP_THRESHOLD; i++) {
            if (node == null) {
                return defaultValue;
            }
            if (node.hash == hash && node.key instanceof Double stored && Double.doubleToLongBits(stored) == Double.doubleToLongBits(key)) {
                return node.value;
            }
            node = node.nextInOrder;
        }
        assert node == null;
        return defaultValue;
    }

    /** Return Java null if this is not a single normalized double entry. */
    public @Nullable Boolean tryHasSingletonDouble(double key, com.oracle.truffle.api.nodes.@Nullable Node node, InlinedConditionProfile singleton) {
        // A monomorphic one-entry Set needs neither the dummy value nor a tail probe.
        if (singleton.profile(node, size == 1 && head instanceof DoubleKeyNode)) {
            return ((DoubleKeyNode) head).matches(key);
        }
        return null;
    }

    /** Return Java null to request a normal numeric lookup. */
    public @Nullable Object tryGetDouble(double key, Object defaultValue, com.oracle.truffle.api.nodes.@Nullable Node node, InlinedConditionProfile tiny, InlinedConditionProfile doubleHead) {
        assert defaultValue != null;
        // Profile each guard separately so bucket and integer sites can omit the comparisons.
        if (tiny.profile(node, size <= 2) && doubleHead.profile(node, head instanceof DoubleKeyNode)) {
            if (((DoubleKeyNode) head).matches(key)) {
                return head.value;
            }
            if (size == 1) {
                return defaultValue;
            }
            if (tail instanceof DoubleKeyNode second) {
                return second.matches(key) ? tail.value : defaultValue;
            }
        }
        return null;
    }

    public @Nullable Object getDoubleOrDefault(double key, @Nullable Object defaultValue) {
        // Mirror JSCollectionsNormalizeNode.normalizeDouble, including both signed zeros.
        if ((int) key == key) {
            return getIntOrDefault((int) key, defaultValue);
        }
        // Double.hashCode and doubleToLongBits canonicalize all NaN payloads.
        int hash = mixHash(Double.hashCode(key));
        if (table == null) {
            return getDoubleLinear(key, hash, defaultValue);
        }
        for (Node node = table[hash & (table.length - 1)]; node != null; node = node.nextInBucket) {
            if (node.hash == hash && node.key instanceof Double stored && Double.doubleToLongBits(stored) == Double.doubleToLongBits(key)) {
                return node.value;
            }
        }
        return defaultValue;
    }

    private @Nullable Node find(Object key, int hash) {
        if (table == null) {
            return findLinear(key, hash);
        }
        for (Node node = table[hash & (table.length - 1)]; node != null; node = node.nextInBucket) {
            assert node.key != null;
            if (node.hash == hash && compareKeys(key, node.key)) {
                return node;
            }
        }
        return null;
    }

    private @Nullable Node findLinear(Object key, int hash) {
        for (Node node = head; node != null; node = node.nextInOrder) {
            assert node.key != null;
            if (node.hash == hash && compareKeys(key, node.key)) {
                return node;
            }
        }
        return null;
    }

    private static boolean compareKeys(Object key, Object entryKey) {
        if (key == entryKey) {
            return true;
        }
        if (key instanceof TruffleString string && entryKey instanceof TruffleString other) {
            return string.equals(other);
        }
        if (JSRuntime.isForeignObject(key) || JSRuntime.isForeignObject(entryKey)) {
            InteropLibrary keyInterop = InteropLibrary.getUncached(key);
            InteropLibrary entryKeyInterop = InteropLibrary.getUncached(entryKey);
            return keyInterop.isIdentical(key, entryKey, entryKeyInterop);
        }
        return key.equals(entryKey);
    }

    private static int mixHash(int hashCode) {
        int hash = hashCode;
        hash ^= hash >>> 13;
        hash ^= hash << 17;
        return hash ^ (hash >>> 5);
    }

    private static class Node {
        private final int hash;
        private @Nullable Object key;
        private @Nullable Object value;
        private @Nullable Node nextInBucket;
        private @Nullable Node prevInOrder;
        private @Nullable Node nextInOrder;

        private static Node create(int hash, Object key, Object value, @Nullable Node prevInOrder) {
            // Direct callers can supply unnormalized doubles or a noncanonical hash. Only
            // normalized entries with the expected hash can safely bypass both lookup checks.
            if (key instanceof Double d && (int) d.doubleValue() != d && hash == mixHash(d.hashCode())) {
                return new DoubleKeyNode(hash, d, value, prevInOrder);
            }
            return new Node(hash, key, value, prevInOrder);
        }

        private Node(int hash, Object key, Object value, @Nullable Node prevInOrder) {
            this.hash = hash;
            this.key = key;
            this.value = value;
            this.prevInOrder = prevInOrder;
        }

        @Override
        public String toString() {
            return "Node [key=" + key + ", value=" + value + "]";
        }
    }

    // Encode the key invariant in the node type without adding a field to every entry.
    private static final class DoubleKeyNode extends Node {
        private DoubleKeyNode(int hash, Double key, Object value, @Nullable Node prevInOrder) {
            super(hash, key, value, prevInOrder);
        }

        private boolean matches(double probe) {
            assert super.key != null;
            double stored = (double) super.key;
            return stored == probe || (Double.isNaN(probe) && Double.isNaN(stored));
        }
    }

    private static final class CursorImpl implements Cursor {
        /** {@code null} after exhaustion. */
        private @Nullable JSHashMap owner;
        private @Nullable Node current;

        private CursorImpl(JSHashMap owner) {
            this.owner = owner;
        }

        private CursorImpl(@Nullable JSHashMap owner, @Nullable Node current) {
            this.owner = owner;
            this.current = current;
        }

        @Override
        public boolean advance() {
            if (owner == null) {
                return false;
            }
            Node next;
            if (current == null) {
                next = owner.head;
            } else {
                Node rewound = current;
                while (rewound.key == null && rewound.prevInOrder != null) {
                    rewound = rewound.prevInOrder;
                }
                next = rewound.key == null ? owner.head : rewound.nextInOrder;
            }
            if (next == null) {
                current = null;
                owner = null;
                return false;
            }
            assert next.key != null;
            current = next;
            return true;
        }

        @Override
        public boolean shouldAdvance() {
            return owner != null && (current == null || current.key == null);
        }

        @Override
        public Object getKey() {
            assert current != null && current.key != null;
            return current.key;
        }

        @Override
        public Object getValue() {
            assert current != null && current.value != null;
            return current.value;
        }

        @Override
        public Cursor copy() {
            return new CursorImpl(owner, current);
        }

        @Override
        public String toString() {
            return "Cursor [current=" + current + "]";
        }
    }
}
