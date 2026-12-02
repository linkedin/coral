/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;


/**
 * Lives on the test (parent) classpath. Fixture UDFs loaded from a local artifact call {@link #record} with their
 * own class loader, so tests can observe whether Coral closed that loader. Recorded loaders are held strongly until
 * {@link #clear()}, so a close check can never pass merely because a loader was collected; callers that sample
 * memory must clear first.
 */
public final class UdfLoaderRecorder {
  /** Thrown by the fixture UDF whose initializer raises an {@link Error}. */
  public static final Error FIXTURE_ERROR = new FixtureError();
  /** Thrown, undeclared, by the fixture UDF whose initializer is interrupted. */
  public static final InterruptedException FIXTURE_INTERRUPTION = new InterruptedException("fixture interruption");

  private static final List<ClassLoader> LOADERS = new CopyOnWriteArrayList<>();

  private UdfLoaderRecorder() {
  }

  public static void record(ClassLoader loader) {
    LOADERS.add(loader);
  }

  /** How many times a fixture UDF was initialized since the last {@link #clear()}. */
  public static int recordedCount() {
    return LOADERS.size();
  }

  public static List<ClassLoader> loaders() {
    return new ArrayList<>(LOADERS);
  }

  public static void clear() {
    LOADERS.clear();
  }

  /** Throws {@code throwable} without declaring it, as reflection can surface a checked exception. */
  @SuppressWarnings("unchecked")
  public static <T extends Throwable> void sneakyThrow(Throwable throwable) throws T {
    throw (T) throwable;
  }

  private static final class FixtureError extends Error {
    private static final long serialVersionUID = 1L;

    private FixtureError() {
      super("fixture error");
    }
  }
}
