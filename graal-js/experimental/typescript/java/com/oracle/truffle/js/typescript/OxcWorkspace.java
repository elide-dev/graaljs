package com.oracle.truffle.js.typescript;

import java.lang.foreign.MemorySegment;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

/**
 * One reusable Oxc bump arena per Truffle context. Only an idle owner can
 * move between threads. Active parses, including nested parses, are exclusive.
 */
final class OxcWorkspace implements AutoCloseable {
    // null means empty. NULL is a permanent tombstone after context disposal.
    private final AtomicReference<@Nullable MemorySegment> idle = new AtomicReference<>();

    private final AtomicReference<@Nullable OxcNames> names = new AtomicReference<>();

    private final boolean preinitializing;
    private boolean parsedDuringPreinit;

    OxcWorkspace() {
        this(false);
    }

    OxcWorkspace(boolean preinitializing) {
        this.preinitializing = preinitializing;
    }

    boolean parsedDuringPreinit() {
        return parsedDuringPreinit;
    }

    OxcNames borrowNames() {
        var table = names.getAndSet(null);
        return table == null ? new OxcNames() : table;
    }

    void returnNames(OxcNames table) {
        table.finish();
        if (!preinitializing) {
            names.compareAndSet(null, table);
        }
    }

    MemorySegment take() {
        if (preinitializing) {
            parsedDuringPreinit = true;
        }
        var previous = idle.get();
        if (MemorySegment.NULL.equals(previous)) {
            throw new IllegalStateException("Closed Oxc workspace");
        }
        return previous != null && idle.compareAndSet(previous, null) ? previous : MemorySegment.NULL;
    }

    void put(MemorySegment workspace) throws Throwable {
        if (!idle.compareAndSet(null, workspace)) {
            // Another parse filled the slot, or the context closed during this lease.
            OxcBindings.current().dispose(workspace);
        }
    }

    @Override
    public void close() {
        var workspace = idle.getAndSet(MemorySegment.NULL);
        names.set(null);
        if (workspace != null && !MemorySegment.NULL.equals(workspace)) {
            try {
                OxcBindings.current().dispose(workspace);
            } catch (Throwable ex) {
                throw new IllegalStateException(ex);
            }
        }
    }
}
