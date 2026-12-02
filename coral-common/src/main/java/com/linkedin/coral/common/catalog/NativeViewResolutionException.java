/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;


/**
 * Typed failure of a native view resolution request. It carries the failure {@link Category}, the {@link Stage} in
 * which it originated, the root-to-failing-object identity path, and the original cause. Messages contain identities
 * and stages only, never authored SQL or credential-bearing artifact locations.
 */
public class NativeViewResolutionException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** What went wrong. */
  public enum Category {
    NOT_FOUND,
    INVALID_METADATA,
    UNSUPPORTED,
    CYCLE,
    PROVIDER_FAILURE,
    TRANSLATION,
    EMISSION,
    INFERENCE,
    INVALID_SQL,
    INTERRUPTED,
    RESOURCE_FAILURE
  }

  /** Where it happened. */
  public enum Stage {
    OPEN,
    LOOKUP,
    PARSE,
    EXPAND,
    RECONCILE,
    TRANSLATE,
    EMIT_SPARK,
    INFER,
    CLOSE
  }

  private final Category category;
  private final Stage stage;
  private final transient List<CoralObjectId> identityPath;

  public NativeViewResolutionException(Category category, Stage stage, List<CoralObjectId> identityPath, String detail,
      Throwable cause) {
    super(message(category, stage, identityPath, detail), cause);
    this.category = category;
    this.stage = stage;
    this.identityPath = Collections.unmodifiableList(new ArrayList<>(identityPath));
  }

  private static String message(Category category, Stage stage, List<CoralObjectId> path, String detail) {
    StringBuilder sb =
        new StringBuilder("Native view resolution failed: ").append(category).append(" at ").append(stage);
    if (!path.isEmpty()) {
      sb.append(" [");
      for (int i = 0; i < path.size(); i++) {
        sb.append(i == 0 ? "" : " -> ").append(path.get(i));
      }
      sb.append(']');
    }
    if (detail != null && !detail.isEmpty()) {
      sb.append(": ").append(detail);
    }
    return sb.toString();
  }

  public Category getCategory() {
    return category;
  }

  public Stage getStage() {
    return stage;
  }

  /** Root-to-failing-object path; for a cycle the repeated identity is last. */
  public List<CoralObjectId> getIdentityPath() {
    return identityPath;
  }
}
