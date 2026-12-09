/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import javax.annotation.Nullable;

import static com.google.common.base.Preconditions.checkNotNull;


/**
 * Scopes one resolution (view expansion, Trino emission and Avro inference) over a borrowed {@link CoralCatalog}.
 *
 * <p>The first access to a table captures it under its canonical (database, name). Later accesses return the same
 * captured value, even if the delegate or the live table has changed, so every phase of a resolution sees the same
 * inputs and each object is read at most once. A genuine miss is captured as absent; a failure is propagated
 * unchanged, never captured, and never turned into a miss.
 *
 * <p>Physical Iceberg tables are captured as detached {@link CapturedIcebergTable}s and {@link CoralView}s are
 * immutable. A mutable {@link HiveTable} is rejected rather than mixing the Hive metastore lifecycle into the
 * snapshot. Namespace and table listings are forwarded to the delegate.
 *
 * <p>Passing a snapshot (or a decorator that forwards {@link #resolutionSnapshot()}) to a converter is the explicit
 * opt-in to {@link CoralView} resolution. Open one per resolution request and close it with try-with-resources;
 * translated SQL and schemas are per-resolution outputs and are not cached by Coral. Closing clears the captured
 * state and never closes the delegate, which stays owned by the caller. A snapshot is not meant to be shared across
 * requests.
 */
public final class CoralCatalogSnapshot implements CoralCatalog, AutoCloseable {

  private final CoralCatalog delegate;
  // Keyed by the structured (database, name) pair, each component folded to lower case; never by a joined string,
  // so ('a', 'b.c') and ('a.b', 'c') stay different relations.
  private final Map<List<String>, CoralTable> captured = new HashMap<>();
  private final Set<String> verifiedAliases;
  private boolean closed;

  private CoralCatalogSnapshot(CoralCatalog delegate, Set<String> verifiedAliases) {
    this.delegate = checkNotNull(delegate, "delegate cannot be null");
    this.verifiedAliases = verifiedAliases;
  }

  /**
   * Opens a snapshot over {@code delegate}.
   */
  public static CoralCatalogSnapshot open(CoralCatalog delegate) {
    return open(delegate, null, Collections.<String> emptySet());
  }

  /**
   * Opens a snapshot over {@code delegate} seeded with an already loaded root view, which is then not read again.
   */
  public static CoralCatalogSnapshot open(CoralCatalog delegate, CoralView preloadedRoot) {
    checkNotNull(preloadedRoot, "preloadedRoot cannot be null");
    return open(delegate, preloadedRoot, Collections.<String> emptySet());
  }

  /**
   * Opens a snapshot over {@code delegate}, optionally seeded with an already loaded root view, for a caller that
   * attests the given catalog aliases name {@code delegate} in every view's authoring context.
   *
   * <p>A view that records no default catalog belongs to the provider this snapshot is bound to. A view that records
   * one is admitted only if the name equals, exactly, one of the verified aliases; otherwise it is rejected with an
   * {@link UnsupportedOperationException} naming the view and the catalog, never treated as a miss, routed to another
   * provider or read with a guessed default. The check runs for the seeded root here and for every other definition
   * on first load, before it is captured, so a rejected definition reads none of its dependencies. The caller must
   * attest that each alias names {@code delegate} in the authoring context of every view resolved in this snapshot,
   * including nested definitions; omit an alias that may name a different provider in any of them. The set is copied
   * when the snapshot is opened.
   *
   * @param verifiedSameProviderAliases exact alias names; null or blank entries are rejected
   */
  public static CoralCatalogSnapshot open(CoralCatalog delegate, @Nullable CoralView preloadedRoot,
      Set<String> verifiedSameProviderAliases) {
    checkNotNull(verifiedSameProviderAliases, "verifiedSameProviderAliases cannot be null");
    Set<String> aliases = new HashSet<>();
    for (String alias : verifiedSameProviderAliases) {
      if (alias == null || alias.trim().isEmpty()) {
        throw new IllegalArgumentException("A verified catalog alias cannot be null or blank");
      }
      aliases.add(alias);
    }
    CoralCatalogSnapshot snapshot = new CoralCatalogSnapshot(delegate, Collections.unmodifiableSet(aliases));
    if (preloadedRoot != null) {
      snapshot.admit(preloadedRoot);
      snapshot.captured.put(key(preloadedRoot.getDatabaseName(), preloadedRoot.getViewName()), preloadedRoot);
    }
    return snapshot;
  }

  @Override
  public synchronized CoralTable getTable(String namespace, String tableName) {
    checkOpen();
    List<String> key = key(namespace, tableName);
    if (captured.containsKey(key)) {
      return captured.get(key);
    }
    CoralTable table = delegate.getTable(namespace, tableName);
    CoralTable frozen = table == null ? null : freeze(namespace, tableName, table);
    if (frozen instanceof CoralView) {
      admit((CoralView) frozen);
    }
    captured.put(key, frozen);
    return frozen;
  }

  @Override
  public boolean namespaceExists(String namespace) {
    checkOpen();
    return delegate.namespaceExists(namespace);
  }

  @Override
  public List<String> getAllTables(String namespace) {
    checkOpen();
    return delegate.getAllTables(namespace);
  }

  @Override
  public List<String> getAllNamespaces() {
    checkOpen();
    return delegate.getAllNamespaces();
  }

  @Override
  public Optional<CoralCatalogSnapshot> resolutionSnapshot() {
    return Optional.of(this);
  }

  /**
   * Clears the captured state. The delegate is borrowed and is not closed.
   */
  @Override
  public synchronized void close() {
    closed = true;
    captured.clear();
  }

  private synchronized void checkOpen() {
    if (closed) {
      throw new IllegalStateException("The catalog snapshot is closed");
    }
  }

  /** Rejects a view that records a default catalog the caller has not verified as this snapshot's provider. */
  private void admit(CoralView view) {
    Optional<String> catalog = view.getDefaultCatalog();
    if (catalog.isPresent() && !verifiedAliases.contains(catalog.get())) {
      throw new UnsupportedOperationException("The view " + view.name() + " records the default catalog '"
          + catalog.get() + "', which is not verified as the catalog of this provider (unsupported default catalog)");
    }
  }

  private static CoralTable freeze(String namespace, String tableName, CoralTable table) {
    if (table instanceof CoralView || table instanceof CapturedIcebergTable) {
      return table;
    } else if (table instanceof IcebergTable) {
      return CapturedIcebergTable.capture((IcebergTable) table);
    } else if (table instanceof HiveTable) {
      throw new UnsupportedOperationException("A catalog snapshot does not capture the mutable Hive table " + namespace
          + "." + tableName + "; resolve Hive tables and views without a CoralCatalogSnapshot");
    }
    throw new UnsupportedOperationException("A catalog snapshot cannot capture " + namespace + "." + tableName
        + " of unsupported type " + table.getClass().getName());
  }

  private static List<String> key(String namespace, String tableName) {
    return Arrays.asList(namespace.toLowerCase(Locale.ROOT), tableName.toLowerCase(Locale.ROOT));
  }
}
