/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel.functions;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.testng.annotations.Test;

import static org.testng.Assert.*;


/**
 * The ownership boundary that {@link HiveFunctionResolver#close()} delegates to. Every owned resource is closed even
 * when another fails, newest first; the first failure is thrown with later ones suppressed on it, and resources are
 * released once, so a repeated close retries nothing.
 */
public class HiveFunctionResolverCloseTest {

  @Test
  public void testEveryOwnedResourceIsClosedOnceDespiteFailures() {
    List<String> closed = new ArrayList<>();
    IllegalStateException newestFailure = new IllegalStateException("newest close failed");
    IllegalStateException olderFailure = new IllegalStateException("older close failed");
    List<AutoCloseable> owned = new ArrayList<>(Arrays.<AutoCloseable> asList(() -> {
      closed.add("oldest");
    }, () -> {
      closed.add("older");
      throw olderFailure;
    }, () -> {
      closed.add("newest");
      throw newestFailure;
    }));

    try {
      HiveFunctionResolver.closeAll(owned);
      fail("expected the first close failure");
    } catch (IllegalStateException e) {
      assertSame(e, newestFailure);
      assertEquals(Arrays.asList(e.getSuppressed()), Arrays.asList(olderFailure));
    }
    assertEquals(closed, Arrays.asList("newest", "older", "oldest"));

    HiveFunctionResolver.closeAll(owned);
    assertEquals(closed, Arrays.asList("newest", "older", "oldest"), "a repeated close must not retry");
  }
}
