/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.lang.reflect.Field;
import java.util.List;

import org.apache.calcite.runtime.Hook;


/**
 * Read-only test access to Calcite 1.21's process-wide {@link Hook#REL_BUILDER_SIMPLIFY} handler list.
 * Used only by the fresh-JVM planner tests.
 */
final class SimplifyHookInspector {
  private SimplifyHookInspector() {
  }

  static int globalHandlerCount() {
    try {
      Field handlers = Hook.class.getDeclaredField("handlers");
      handlers.setAccessible(true);
      return ((List<?>) handlers.get(Hook.REL_BUILDER_SIMPLIFY)).size();
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("Calcite Hook layout changed", e);
    }
  }
}
