package com.oracle.truffle.js.typescript;

import java.lang.foreign.MemorySegment;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One reusable Oxc bump arena per Truffle context. Only an idle owner can
 * move between threads. Active parses, including nested parses, are exclusive.
 */
final class OxcWorkspace implements AutoCloseable {
    // null means empty. NULL is a permanent tombstone after context disposal.
    private final AtomicReference<MemorySegment> idle = new AtomicReference<>();

    private final AtomicReference<OxcNames> names = new AtomicReference<>();

    OxcNames borrowNames() {
        var table = names.getAndSet(null);
        return table == null ? new OxcNames() : table;
    }

    void returnNames(OxcNames table) {
        table.finish();
        names.compareAndSet(null, table);
    }

    MemorySegment take() {
        var previous = idle.get();
        if (previous == MemorySegment.NULL) {
            throw new IllegalStateException("Closed Oxc workspace");
        }
        return previous != null && idle.compareAndSet(previous, null) ? previous : MemorySegment.NULL;
    }

    void put(MemorySegment workspace) throws Throwable {
        if (!idle.compareAndSet(null, workspace)) {
            // Another parse filled the slot, or the context closed during this lease.
            TypeScript.Native.BINDINGS.dispose(workspace);
        }
    }

    @Override
    public void close() {
        var workspace = idle.getAndSet(MemorySegment.NULL);
        names.set(null);
        if (workspace != null && workspace != MemorySegment.NULL) {
            try {
                TypeScript.Native.BINDINGS.dispose(workspace);
            } catch (Throwable ex) {
                throw new IllegalStateException(ex);
            }
        }
    }
}
