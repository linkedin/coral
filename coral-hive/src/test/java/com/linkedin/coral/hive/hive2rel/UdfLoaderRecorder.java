/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;


/**
 * Lives on the test (parent) classpath. Fixture UDFs loaded from a local artifact call {@link #record} with their
 * own class loader, so tests can observe whether Coral closed that request-owned loader.
 */
public final class UdfLoaderRecorder {
  private static final List<ClassLoader> LOADERS = new CopyOnWriteArrayList<>();

  private UdfLoaderRecorder() {
  }

  public static void record(ClassLoader loader) {
    LOADERS.add(loader);
  }

  public static List<ClassLoader> loaders() {
    return LOADERS;
  }

  public static void clear() {
    LOADERS.clear();
  }
}
