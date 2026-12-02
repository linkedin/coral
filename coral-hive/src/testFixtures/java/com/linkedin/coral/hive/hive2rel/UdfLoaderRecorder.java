/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;


/**
 * Fixture UDFs loaded from a local artifact call {@link #record} with their own class loader. Loaders are held weakly,
 * so the recorder never keeps a loader alive: tests can check whether Coral closed it, or whether it became
 * unreachable.
 */
public final class UdfLoaderRecorder {
  private static final List<WeakReference<ClassLoader>> LOADERS = new CopyOnWriteArrayList<>();

  private UdfLoaderRecorder() {
  }

  public static void record(ClassLoader loader) {
    LOADERS.add(new WeakReference<>(loader));
  }

  /** How many times a fixture UDF was initialized since the last {@link #clear()}. */
  public static int recordedCount() {
    return LOADERS.size();
  }

  /** The recorded loaders that are still reachable. */
  public static List<ClassLoader> loaders() {
    List<ClassLoader> live = new ArrayList<>();
    for (WeakReference<ClassLoader> reference : LOADERS) {
      ClassLoader loader = reference.get();
      if (loader != null) {
        live.add(loader);
      }
    }
    return live;
  }

  public static void clear() {
    LOADERS.clear();
  }
}
