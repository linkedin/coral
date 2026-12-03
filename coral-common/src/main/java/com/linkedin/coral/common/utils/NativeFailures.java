/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.utils;

import java.io.InterruptedIOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.channels.ClosedByInterruptException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

import org.apache.calcite.runtime.CalciteContextException;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;


/**
 * Maps a failure raised by a stage of native view resolution to a {@link NativeViewResolutionException}.
 *
 * <p>A typed failure that already carries its category, stage and path passes through unchanged, including when
 * Calcite has wrapped it. An {@link Error}, such as {@code OutOfMemoryError}, is rethrown as is. An interruption or
 * cancellation restores the thread's interrupt flag and becomes an
 * {@link NativeViewResolutionException.Category#INTERRUPTED} failure that keeps the original exception as its cause.
 * Anything else becomes a failure of the category the stage assigns to untyped errors.
 */
public final class NativeFailures {
  private static final int MAX_CAUSE_DEPTH = 32;

  private NativeFailures() {
  }

  /**
   * @param failure the failure to map
   * @param untypedCategory the category for a failure that is not already typed or an interruption
   * @param stage the stage in which the failure occurred
   * @param path the identity path of the failing object
   * @return the failure to throw; an {@link Error} is thrown instead of returned
   */
  public static NativeViewResolutionException classify(Throwable failure,
      NativeViewResolutionException.Category untypedCategory, NativeViewResolutionException.Stage stage,
      List<CoralObjectId> path) {
    NativeViewResolutionException typed = findTyped(failure);
    if (typed != null) {
      return typed;
    }
    Throwable cause = unwrapCalcite(failure);
    Throwable hidden = hiddenTerminal(failure);
    if (hidden != null) {
      cause = hidden;
    }
    if (cause instanceof Error) {
      throw (Error) cause;
    }
    if (isInterruption(cause)) {
      Thread.currentThread().interrupt();
      return new NativeViewResolutionException(NativeViewResolutionException.Category.INTERRUPTED, stage,
          new ArrayList<>(path), "interrupted", cause);
    }
    return new NativeViewResolutionException(untypedCategory, stage, new ArrayList<>(path), null, failure);
  }

  /**
   * Finds an {@link Error} or an interruption that a reflective call hid in an {@link InvocationTargetException},
   * which callers usually wrap again. Returns null if there is none.
   */
  public static Throwable hiddenTerminal(Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
      if (current instanceof InvocationTargetException) {
        Throwable target = ((InvocationTargetException) current).getTargetException();
        if (target instanceof Error || isInterruption(target)) {
          return target;
        }
      }
    }
    return null;
  }

  public static boolean isInterruption(Throwable t) {
    return t instanceof InterruptedException || t instanceof InterruptedIOException
        || t instanceof ClosedByInterruptException || t instanceof CancellationException;
  }

  private static NativeViewResolutionException findTyped(Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
      if (current instanceof NativeViewResolutionException) {
        return (NativeViewResolutionException) current;
      }
    }
    return null;
  }

  private static Throwable unwrapCalcite(Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; depth < MAX_CAUSE_DEPTH && current instanceof CalciteContextException
        && current.getCause() != null; depth++) {
      current = current.getCause();
    }
    return current;
  }
}
