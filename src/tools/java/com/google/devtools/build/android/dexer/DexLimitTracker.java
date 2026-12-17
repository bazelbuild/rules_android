// Copyright 2017 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.android.dexer;

import com.android.dex.Dex;
import com.android.dex.FieldId;
import com.android.dex.MethodId;
import com.android.dex.ProtoId;
import com.android.dex.TypeList;
import com.google.common.collect.Sets;
import java.util.Collections;
import java.util.HashSet;

/**
 * Helper to track how many unique field, method, and type references we've seen in a given set of
 * .dex files.
 */
class DexLimitTracker {

  /**
   * Maximum number of type IDs allowed in a single DEX file.
   *
   * <p>Some Android 7.0 and 7.1 (API levels 24 and 25) devices have a dex2oat bug that crashes if
   * the number of type IDs in a DEX file exceeds 32,768 (see b/542922150). Capped unconditionally
   * because the target's actual minSdkVersion is not currently passed to DexFileSplitter or
   * DexFileMerger.
   */
  static final int MAX_TYPE_IDS_PER_DEX = 32768;

  /**
   * Upper bound for initial HashSet capacity. Avoids repeated resizing and rehashing cycles (from
   * the default capacity of 16) for typical multidex shards without prematurely allocating full
   * 64K-entry backing tables for smaller archives.
   */
  private static final int MAX_INITIAL_EXPECTED_SIZE = 8192;

  /**
   * Bounded direct-mapped array cache (lossy interner) to avoid WeakHashMap synchronization
   * and WeakReference allocation overhead in persistent worker threads.
   */
  private static final class BoundedInterner {
    private static final int CACHE_SIZE = 16384;
    private static final int CACHE_MASK = CACHE_SIZE - 1;
    private final String[] cache = new String[CACHE_SIZE];

    String intern(String s) {
      int hash = s.hashCode() & CACHE_MASK;
      String existing = cache[hash];
      if (existing != null && existing.equals(s)) {
        return existing;
      }
      cache[hash] = s;
      return s;
    }
  }

  private static final ThreadLocal<BoundedInterner> threadLocalInterner =
      ThreadLocal.withInitial(BoundedInterner::new);

  /**
   * Removes the thread-local interner instance for the current thread to prevent accumulation
   * across multiple builds in persistent worker processes.
   */
  public static void clearInterner() {
    threadLocalInterner.remove();
  }

  private final HashSet<String> fieldsSeen;
  private final HashSet<String> methodsSeen;
  private final HashSet<String> typesSeen;
  private final int maxNumberOfIdxPerDex;
  private final int maxNumberOfTypeIdxPerDex;

  public DexLimitTracker(int maxNumberOfIdxPerDex) {
    this(maxNumberOfIdxPerDex, Math.min(maxNumberOfIdxPerDex, MAX_TYPE_IDS_PER_DEX));
  }

  public DexLimitTracker(int maxNumberOfIdxPerDex, int maxNumberOfTypeIdxPerDex) {
    this.maxNumberOfIdxPerDex = maxNumberOfIdxPerDex;
    this.maxNumberOfTypeIdxPerDex = maxNumberOfTypeIdxPerDex;
    int initialCapacity = Math.min(maxNumberOfIdxPerDex, MAX_INITIAL_EXPECTED_SIZE);
    int initialTypeCapacity = Math.min(maxNumberOfTypeIdxPerDex, MAX_INITIAL_EXPECTED_SIZE);
    this.fieldsSeen = Sets.newHashSetWithExpectedSize(initialCapacity);
    this.methodsSeen = Sets.newHashSetWithExpectedSize(initialCapacity);
    this.typesSeen = Sets.newHashSetWithExpectedSize(initialTypeCapacity);
  }

  /**
   * Returns whether we're within limits.
   *
   * @return {@code true} if method, field or type references are outside limits, {@code false} if
   *     all are within limits.
   */
  public boolean outsideLimits() {
    return fieldsSeen.size() > maxNumberOfIdxPerDex
        || methodsSeen.size() > maxNumberOfIdxPerDex
        || typesSeen.size() > maxNumberOfTypeIdxPerDex;
  }

  public void clear() {
    fieldsSeen.clear();
    methodsSeen.clear();
    typesSeen.clear();
    threadLocalInterner.remove();
  }

  public void track(Dex dexFile) {
    track(DexTrackerInfo.create(dexFile));
  }

  public void track(DexTrackerInfo info) {
    Collections.addAll(fieldsSeen, info.fields);
    Collections.addAll(methodsSeen, info.methods);
    Collections.addAll(typesSeen, info.types);
  }

  static final class DexTrackerInfo {
    final String[] fields;
    final String[] methods;
    final String[] types;

    DexTrackerInfo(String[] fields, String[] methods, String[] types) {
      this.fields = fields;
      this.methods = methods;
      this.types = types;
    }

    static DexTrackerInfo create(Dex dexFile) {
      int stringCount = dexFile.getTableOfContents().stringIds.size;
      String[] stringCache = new String[stringCount];

      int typeCount = dexFile.typeIds().size();
      String[] types = new String[typeCount];
      for (int typeIndex = 0; typeIndex < typeCount; ++typeIndex) {
        int stringIndex = dexFile.typeIds().get(typeIndex);
        types[typeIndex] = getString(dexFile, stringIndex, stringCache);
      }

      int fieldCount = dexFile.fieldIds().size();
      String[] fields = new String[fieldCount];
      for (int fieldIndex = 0; fieldIndex < fieldCount; ++fieldIndex) {
        fields[fieldIndex] = fieldSignature(dexFile, fieldIndex, types, stringCache);
      }

      int methodCount = dexFile.methodIds().size();
      String[] methods = new String[methodCount];
      for (int methodIndex = 0; methodIndex < methodCount; ++methodIndex) {
        methods[methodIndex] = methodSignature(dexFile, methodIndex, types, stringCache);
      }

      return new DexTrackerInfo(fields, methods, types);
    }
  }

  private static String intern(String s) {
    return threadLocalInterner.get().intern(s);
  }

  private static String getString(Dex dex, int stringIndex, String[] stringCache) {
    String s = stringCache[stringIndex];
    if (s == null) {
      s = intern(dex.strings().get(stringIndex));
      stringCache[stringIndex] = s;
    }
    return s;
  }

  private static String fieldSignature(
      Dex dex, int fieldIndex, String[] typeCache, String[] stringCache) {
    FieldId field = dex.fieldIds().get(fieldIndex);
    String name = getString(dex, field.getNameIndex(), stringCache);
    String declaringClass = typeCache[field.getDeclaringClassIndex()];
    String type = typeCache[field.getTypeIndex()];
    return intern(declaringClass + "." + name + ":" + type);
  }

  private static String methodSignature(
      Dex dex, int methodIndex, String[] typeCache, String[] stringCache) {
    MethodId method = dex.methodIds().get(methodIndex);
    ProtoId proto = dex.protoIds().get(method.getProtoIndex());
    String name = getString(dex, method.getNameIndex(), stringCache);
    String declaringClass = typeCache[method.getDeclaringClassIndex()];
    String returnType = typeCache[proto.getReturnTypeIndex()];
    TypeList parameterTypeIndices = dex.readTypeList(proto.getParametersOffset());
    StringBuilder parameterTypes = new StringBuilder();
    for (short parameterTypeIndex : parameterTypeIndices.getTypes()) {
      parameterTypes.append(typeCache[parameterTypeIndex & 0xFFFF]);
    }
    return intern(declaringClass + "." + name + "(" + parameterTypes + ")" + returnType);
  }
}
