// SPDX-License-Identifier: GPL-3.0-or-later
// ART metadata approach based on JingMatrix/Vector PR #821 (03f9e63).
// Additional guard: inspect the mapping before reading/writing; no mprotect.
#include <jni.h>
#include <cstdint>
#include <cstdio>
#include <cinttypes>
#include <cstring>

static bool writable_range(uintptr_t addr, size_t length) {
    if (addr < 4096 || addr % alignof(uint32_t) || addr > UINTPTR_MAX - length) return false;
    FILE *maps = fopen("/proc/self/maps", "r");
    if (!maps) return false;
    char line[1024], perm[5];
    uintptr_t lo, hi;
    bool result = false;
    while (fgets(line, sizeof(line), maps)) {
        if (sscanf(line, "%" SCNxPTR "-%" SCNxPTR " %4s", &lo, &hi, perm) != 3) continue;
        if (addr >= lo && addr + length <= hi) {
            // Only write private, readable, writable mappings.
            result = perm[0] == 'r' && perm[1] == 'w' && perm[3] == 'p';
            break;
        }
    }
    fclose(maps);
    return result;
}

static bool clear_final(uintptr_t raw, uint32_t modifiers) {
    if ((modifiers & 0x0008u) == 0 || !writable_range(raw, 8)) return false;
    auto *flags = reinterpret_cast<uint32_t *>(raw + 4);
    const uint32_t old = __atomic_load_n(flags, __ATOMIC_RELAXED);
    if ((old & 0xffffu) != modifiers) return false;
    if ((old & 0x10u) == 0) return true;
    uint32_t expected = old;
    return __atomic_compare_exchange_n(flags, &expected, old & ~0x10u, false,
                                       __ATOMIC_SEQ_CST, __ATOMIC_RELAXED) || expected == (old & ~0x10u);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_parallelc_micts_BuildSpoof27_makeWritable(JNIEnv *env, jclass, jobject field, jint modifiers) {
    if (!field || (modifiers & 0x0008) == 0) return JNI_FALSE;
    const auto raw = reinterpret_cast<uintptr_t>(env->FromReflectedField(field));
    if (env->ExceptionCheck()) return JNI_FALSE;
    return clear_final(raw, static_cast<uint32_t>(modifiers)) ? JNI_TRUE : JNI_FALSE;
}
