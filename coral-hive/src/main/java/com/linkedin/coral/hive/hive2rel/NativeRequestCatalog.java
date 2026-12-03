/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralViewDefinition;
import com.linkedin.coral.common.catalog.HiveTable;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Category;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage;
import com.linkedin.coral.common.catalog.TableType;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.CoralDataTypes;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.common.utils.NativeFailures;


/**
 * The request-private catalog behind a {@link NativeViewResolution}. It wraps the borrowed provider and captures each
 * object, or its absence, once per canonical identity. Captures are immutable snapshots, so a request keeps seeing the
 * metadata it first read even if the provider's objects change afterwards, while a new request starts empty.
 *
 * <p>Provider failures are never reported as absence and never retried: they surface as typed
 * {@link NativeViewResolutionException}s that carry the exact provider exception as their cause. Use is confined to
 * the thread that owns the request.
 */
final class NativeRequestCatalog implements CoralCatalog {
  private final CoralCatalog provider;
  private final Supplier<List<CoralObjectId>> activePath;
  private final Map<CoralObjectId, CoralTable> captured = new HashMap<>();
  // The first typed outcome of an identity whose capture failed: neither a snapshot nor an absence, and never retried.
  private final Map<CoralObjectId, NativeViewResolutionException> failed = new HashMap<>();
  private final Map<NamespaceKey, Boolean> namespaces = new HashMap<>();
  private final Map<NamespaceKey, List<String>> tableNames = new HashMap<>();
  private final Map<String, List<List<String>>> namespaceLists = new HashMap<>();
  private List<String> catalogNames;
  private boolean closed;

  NativeRequestCatalog(CoralCatalog provider, Supplier<List<CoralObjectId>> activePath) {
    this.provider = provider;
    this.activePath = activePath;
  }

  /**
   * Records the already captured root, so the provider is never asked for it. The root's accessors are read once,
   * here, and a failure of one is a provider failure of the root at {@code OPEN}.
   */
  CoralTable seed(CoralObjectId canonicalId, CoralTable root) {
    CoralTable snapshot = snapshot(canonicalId, root, Stage.OPEN);
    captured.put(canonicalId, snapshot);
    return snapshot;
  }

  /** The snapshot this request already holds for {@code id}, or null; the provider is never asked. */
  CoralTable captured(CoralObjectId id) {
    checkOpen();
    return captured.get(id);
  }

  /** Applies the provider's naming rules; a failing or nonconforming provider is a typed lookup failure. */
  CoralObjectId canonical(CoralObjectId id) {
    checkOpen();
    CoralObjectId canonical;
    try {
      canonical = provider.canonicalize(id);
    } catch (NativeViewResolutionException e) {
      throw e;
    } catch (RuntimeException e) {
      throw failure(Category.PROVIDER_FAILURE, Stage.LOOKUP, id, "provider failed to canonicalize an identity", e);
    }
    if (canonical == null) {
      throw failure(Category.INVALID_METADATA, Stage.LOOKUP, id, "provider returned no canonical identity", null);
    }
    return canonical;
  }

  /**
   * Returns the captured object for an already canonical identity, reading it from the provider the first time.
   * Returns null for a true absence, which is memoized like any other capture.
   */
  CoralTable lookup(CoralObjectId canonicalId) {
    checkOpen();
    if (captured.containsKey(canonicalId)) {
      return captured.get(canonicalId);
    }
    NativeViewResolutionException earlier = failed.get(canonicalId);
    if (earlier != null) {
      throw replay(earlier);
    }
    try {
      return capture(canonicalId);
    } catch (NativeViewResolutionException e) {
      failed.put(canonicalId, e);
      throw replay(e);
    }
  }

  /** The terminal failure to throw, on its first throw and on every replay, restoring an interrupt it carried. */
  static NativeViewResolutionException replay(NativeViewResolutionException outcome) {
    Throwable t = outcome;
    for (int depth = 0; t != null && depth < 32; depth++, t = t.getCause()) {
      if (isInterruptEvidence(t)) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    return outcome;
  }

  /**
   * Whether {@code t} itself shows that the caller was interrupted or cancelled. Interrupted I/O is that only as itself:
   * its subclasses, such as timeouts, are not, whichever client raised them, and the walk goes on past them so that
   * a real interruption deeper in the chain still counts.
   */
  private static boolean isInterruptEvidence(Throwable t) {
    if (t instanceof java.io.InterruptedIOException) {
      return t.getClass() == java.io.InterruptedIOException.class;
    }
    return NativeFailures.isInterruption(t);
  }

  private CoralTable capture(CoralObjectId canonicalId) {
    CoralTable table;
    try {
      table = provider.getTable(canonicalId);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw failure(Category.PROVIDER_FAILURE, Stage.LOOKUP, canonicalId, "provider lookup was interrupted", e);
    } catch (NativeViewResolutionException e) {
      throw e;
    } catch (RuntimeException e) {
      throw failure(Category.PROVIDER_FAILURE, Stage.LOOKUP, canonicalId, "provider lookup failed", e);
    }
    CoralTable snapshot = table == null ? null : snapshot(canonicalId, table, Stage.LOOKUP);
    captured.put(canonicalId, snapshot);
    return snapshot;
  }

  @Override
  public CoralObjectId canonicalize(CoralObjectId id) {
    return canonical(id);
  }

  @Override
  public CoralTable getTable(CoralObjectId id) {
    return lookup(canonical(id));
  }

  @Override
  public List<String> getCatalogNames() {
    checkOpen();
    if (catalogNames == null) {
      catalogNames = immutableCopy(discover(() -> provider.getCatalogNames(), "catalog discovery"));
    }
    return catalogNames;
  }

  @Override
  public List<List<String>> getNamespaces(String catalog) {
    checkOpen();
    List<List<String>> known = namespaceLists.get(catalog);
    if (known == null) {
      List<List<String>> namespaces = discover(() -> provider.getNamespaces(catalog), "namespace discovery");
      List<List<String>> copy = new ArrayList<>();
      for (List<String> namespace : namespaces) {
        copy.add(Collections.unmodifiableList(new ArrayList<>(namespace)));
      }
      known = Collections.unmodifiableList(copy);
      namespaceLists.put(catalog, known);
    }
    return known;
  }

  @Override
  public boolean namespaceExists(String catalog, List<String> namespace) {
    checkOpen();
    NamespaceKey key = new NamespaceKey(catalog, namespace);
    Boolean known = namespaces.get(key);
    if (known == null) {
      known = discover(() -> provider.namespaceExists(catalog, key.namespace), "namespace discovery");
      namespaces.put(key, known);
    }
    return known;
  }

  /**
   * Whether {@code namespace} can be traversed: it exists, or it is a proper prefix of a namespace the provider
   * lists, as {@code ns1} is for {@code ns1.ns2}.
   */
  boolean isAddressable(String catalog, List<String> namespace) {
    if (namespaceExists(catalog, namespace)) {
      return true;
    }
    for (List<String> candidate : getNamespaces(catalog)) {
      if (candidate.size() > namespace.size() && candidate.subList(0, namespace.size()).equals(namespace)) {
        return true;
      }
    }
    return false;
  }

  @Override
  public List<String> getTableNames(String catalog, List<String> namespace) {
    checkOpen();
    NamespaceKey key = new NamespaceKey(catalog, namespace);
    List<String> names = tableNames.get(key);
    if (names == null) {
      names = immutableCopy(discover(() -> provider.getTableNames(catalog, key.namespace), "table discovery"));
      tableNames.put(key, names);
    }
    return names;
  }

  // The unqualified API deliberately exposes nothing: a native request never bridges to it.
  @Override
  public CoralTable getTable(String namespace, String tableName) {
    return null;
  }

  @Override
  public boolean namespaceExists(String namespace) {
    return false;
  }

  @Override
  public List<String> getAllTables(String namespace) {
    return Collections.emptyList();
  }

  @Override
  public List<String> getAllNamespaces() {
    return Collections.emptyList();
  }

  void close() {
    closed = true;
    captured.clear();
    failed.clear();
    namespaces.clear();
    namespaceLists.clear();
    tableNames.clear();
    catalogNames = null;
  }

  private void checkOpen() {
    if (closed) {
      throw new IllegalStateException("The native view resolution request is closed");
    }
  }

  private interface Discovery<T> {
    T run() throws InterruptedException;
  }

  private <T> T discover(Discovery<T> discovery, String what) {
    try {
      return discovery.run();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw failure(Category.PROVIDER_FAILURE, Stage.LOOKUP, null, "provider " + what + " was interrupted", e);
    } catch (NativeViewResolutionException e) {
      throw e;
    } catch (RuntimeException e) {
      throw failure(Category.PROVIDER_FAILURE, Stage.LOOKUP, null, "provider " + what + " failed", e);
    }
  }

  /** Builds a failure whose path is the active view chain followed by {@code id}, when known. */
  NativeViewResolutionException failure(Category category, Stage stage, CoralObjectId id, String detail,
      Throwable cause) {
    List<CoralObjectId> path = new ArrayList<>(activePath.get());
    if (id != null) {
      path.add(id);
    }
    return new NativeViewResolutionException(category, stage, path, detail, cause);
  }

  /**
   * Reads each accessor of {@code table} once and keeps what it returned, detached from the provider's object. A
   * provider object may load its metadata lazily, so an accessor that throws is a failure of the provider for this
   * object, with the exact cause, and metadata that cannot be a stored row type is invalid metadata.
   */
  private CoralTable snapshot(CoralObjectId id, CoralTable table, Stage stage) {
    if (table instanceof NativeCoralView) {
      // Immutable by construction: its stored schema was detached when it was created.
      rejectDuplicateStoredNames(id, ((NativeCoralView) table).getSchema(), stage);
      return table;
    }
    String name;
    CoralDataType schema;
    TableType type;
    Map<String, String> properties;
    java.util.Optional<CoralViewDefinition> definition;
    org.apache.hadoop.hive.metastore.api.Table hiveCopy = null;
    try {
      // The original object decides what it is: a native view definition is read from it before any normalization
      // that is only for physical Hive tables, so an adapter that supplies one is never replaced by a plain copy.
      definition = table.getNativeViewDefinition();
      if (definition != null && !definition.isPresent() && table instanceof HiveTable) {
        // Owned deep copy of the whole metastore object, so that the capture keeps the SerDe and table parameters
        // that Hive scan enrichment reads and the provider's object is never retained.
        hiveCopy = new org.apache.hadoop.hive.metastore.api.Table(((HiveTable) table).getHiveTable());
        // A table without a SerDe descriptor, or without parameters, has no such metadata: say so explicitly.
        if (hiveCopy.getSd() == null) {
          hiveCopy.setSd(new org.apache.hadoop.hive.metastore.api.StorageDescriptor());
        }
        if (hiveCopy.getSd().getCols() == null) {
          hiveCopy.getSd().setCols(new ArrayList<org.apache.hadoop.hive.metastore.api.FieldSchema>());
        }
        if (hiveCopy.getPartitionKeys() == null) {
          hiveCopy.setPartitionKeys(new ArrayList<org.apache.hadoop.hive.metastore.api.FieldSchema>());
        }
        if (hiveCopy.getSd().getSerdeInfo() == null) {
          hiveCopy.getSd().setSerdeInfo(new org.apache.hadoop.hive.metastore.api.SerDeInfo());
        }
        if (hiveCopy.getParameters() == null) {
          hiveCopy.setParameters(new HashMap<String, String>());
        }
        table = new HiveTable(hiveCopy);
      }
      name = table.name();
      schema = table.getSchema();
      type = table.tableType();
      properties = table.properties();
    } catch (NativeViewResolutionException e) {
      throw e;
    } catch (RuntimeException e) {
      if (NativeFailures.isInterruption(e)) {
        Thread.currentThread().interrupt();
      }
      throw failure(Category.PROVIDER_FAILURE, stage, id, "the provider object failed to load its metadata", e);
    }
    if (!(schema instanceof StructType) || type == null || definition == null) {
      throw failure(Category.INVALID_METADATA, stage, id,
          "the captured metadata is incomplete or its row type is not a struct", null);
    }
    StructType detached = CoralDataTypes.detach((StructType) schema);
    Map<String, String> copy =
        Collections.unmodifiableMap(properties == null ? new HashMap<String, String>() : new HashMap<>(properties));
    if (definition.isPresent()) {
      rejectDuplicateStoredNames(id, detached, stage);
      return NativeCoralView.of(id, detached, copy, definition.get());
    }
    if (hiveCopy != null && !definition.isPresent()) {
      return new CapturedHiveTable(hiveCopy, copy, detached);
    }
    return new CapturedTable(name, copy, type, detached);
  }

  /**
   * A native view's stored top-level names identify its output columns, and a name repeated, exactly or in case only,
   * cannot be kept: the later column is rejected, rather than renamed when a row type is built.
   */
  private void rejectDuplicateStoredNames(CoralObjectId id, StructType stored, Stage stage) {
    java.util.Set<String> seen = new java.util.HashSet<>();
    List<StructField> fields = stored.getFields();
    for (int i = 0; i < fields.size(); i++) {
      if (!seen.add(fields.get(i).getName().toLowerCase(java.util.Locale.ROOT))) {
        throw failure(Category.INVALID_METADATA, stage, id,
            "the stored row type repeats a column name at stored column " + i, null);
      }
    }
  }

  /**
   * Whether the object with canonical identity {@code id} is confirmed to be absent: the provider said so when it
   * was looked up, or its namespace cannot be traversed, so it was never asked for. Nothing is read from the provider
   * again for an object it was already asked about.
   */
  boolean isConfirmedAbsent(CoralObjectId id) {
    checkOpen();
    if (captured.containsKey(id)) {
      return captured.get(id) == null;
    }
    if (failed.containsKey(id)) {
      return false;
    }
    return !id.getNamespace().isEmpty() && !isAddressable(id.getCatalog(), id.getNamespace());
  }

  private static List<String> immutableCopy(List<String> values) {
    return Collections.unmodifiableList(new ArrayList<>(values));
  }

  private static final class NamespaceKey {
    private final String catalog;
    private final List<String> namespace;

    private NamespaceKey(String catalog, List<String> namespace) {
      this.catalog = catalog;
      this.namespace = Collections.unmodifiableList(new ArrayList<>(namespace));
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof NamespaceKey)) {
        return false;
      }
      NamespaceKey other = (NamespaceKey) o;
      return catalog.equals(other.catalog) && namespace.equals(other.namespace);
    }

    @Override
    public int hashCode() {
      return 31 * catalog.hashCode() + namespace.hashCode();
    }
  }

  /** A physical table's name, properties and row type, copied when the table was first read. */
  /**
   * A captured physical Hive table. It stays a {@link HiveTable}, so that Avro scan enrichment applies the Hive rules
   * for partner schemas, over metadata the request owns. Consumers receive a copy of the metastore object: they may
   * adjust it, and must not be able to change what the request captured.
   */
  private static final class CapturedHiveTable extends HiveTable {
    private final org.apache.hadoop.hive.metastore.api.Table owned;
    private final Map<String, String> properties;
    private final StructType schema;

    private CapturedHiveTable(org.apache.hadoop.hive.metastore.api.Table owned, Map<String, String> properties,
        StructType schema) {
      super(owned);
      this.owned = owned;
      this.properties = properties;
      this.schema = schema;
    }

    @Override
    public Map<String, String> properties() {
      return properties;
    }

    @Override
    public StructType getSchema() {
      return schema;
    }

    @Override
    public org.apache.hadoop.hive.metastore.api.Table getHiveTable() {
      return new org.apache.hadoop.hive.metastore.api.Table(owned);
    }
  }

  private static final class CapturedTable implements CoralTable {
    private final String name;
    private final Map<String, String> properties;
    private final TableType type;
    private final StructType schema;

    private CapturedTable(String name, Map<String, String> properties, TableType type, StructType schema) {
      this.name = name;
      this.properties = properties;
      this.type = type;
      this.schema = schema;
    }

    @Override
    public String name() {
      return name;
    }

    @Override
    public Map<String, String> properties() {
      return properties;
    }

    @Override
    public TableType tableType() {
      return type;
    }

    @Override
    public StructType getSchema() {
      return schema;
    }
  }
}
