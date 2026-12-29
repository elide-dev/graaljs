// Test host only. The hermetic archive hides its mi_* names behind malloc/free.
#include <mimalloc.h>

int ts_allocator_contains(const void *address) {
    return mi_any_heap_contains(address);
}
