/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.TableScan;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralViewDefinition;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.TableType;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.CoralTypeKind;
import com.linkedin.coral.common.types.DecimalType;
import com.linkedin.coral.common.types.PrimitiveType;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;

import static org.testng.Assert.*;


/**
 * Metadata-only provider for native view tests. It implements qualified lookup and discovery,
 * counts reads per identity, injects provider failures, and records any use of the unqualified
 * legacy API so tests can prove the native path never routes through it.
 */
public class NativeViewTestCatalog implements CoralCatalog, Closeable {
  public static final String SPARK = "spark";

  private final Map<CoralObjectId, CoralTable> objects = new ConcurrentHashMap<>();
  private final Map<CoralObjectId, Throwable> failures = new ConcurrentHashMap<>();
  private final Map<CoralObjectId, AtomicInteger> reads = new ConcurrentHashMap<>();
  private final AtomicInteger unqualifiedCalls = new AtomicInteger();
  private final AtomicInteger closeCalls = new AtomicInteger();
  private volatile Consumer<CoralObjectId> onRead = id -> {
  };

  public NativeViewTestCatalog put(CoralObjectId id, CoralTable table) {
    objects.put(id, table);
    return this;
  }

  public NativeViewTestCatalog remove(CoralObjectId id) {
    objects.remove(id);
    return this;
  }

  /** Makes {@link #getTable(CoralObjectId)} throw {@code failure} for {@code id}. */
  public NativeViewTestCatalog failOn(CoralObjectId id, Throwable failure) {
    failures.put(id, failure);
    return this;
  }

  public NativeViewTestCatalog clearFailures() {
    failures.clear();
    return this;
  }

  public NativeViewTestCatalog onRead(Consumer<CoralObjectId> callback) {
    this.onRead = callback;
    return this;
  }

  public int reads(CoralObjectId id) {
    AtomicInteger count = reads.get(id);
    return count == null ? 0 : count.get();
  }

  public int unqualifiedCalls() {
    return unqualifiedCalls.get();
  }

  public int closeCalls() {
    return closeCalls.get();
  }

  @Override
  public CoralTable getTable(CoralObjectId id) throws InterruptedException {
    reads.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
    onRead.accept(id);
    Throwable failure = failures.get(id);
    if (failure instanceof InterruptedException) {
      throw (InterruptedException) failure;
    } else if (failure instanceof RuntimeException) {
      throw (RuntimeException) failure;
    } else if (failure instanceof Error) {
      throw (Error) failure;
    }
    return objects.get(id);
  }

  @Override
  public List<String> getCatalogNames() {
    Set<String> catalogs = new LinkedHashSet<>();
    for (CoralObjectId id : allIds()) {
      catalogs.add(id.getCatalog());
    }
    return new ArrayList<>(catalogs);
  }

  @Override
  public List<List<String>> getNamespaces(String catalog) {
    Set<List<String>> namespaces = new LinkedHashSet<>();
    for (CoralObjectId id : allIds()) {
      if (id.getCatalog().equals(catalog)) {
        namespaces.add(id.getNamespace());
      }
    }
    return new ArrayList<>(namespaces);
  }

  @Override
  public boolean namespaceExists(String catalog, List<String> namespace) {
    return getNamespaces(catalog).contains(namespace);
  }

  @Override
  public List<String> getTableNames(String catalog, List<String> namespace) {
    List<String> names = new ArrayList<>();
    for (CoralObjectId id : allIds()) {
      if (id.getCatalog().equals(catalog) && id.getNamespace().equals(namespace)) {
        names.add(id.getName());
      }
    }
    return names;
  }

  private Set<CoralObjectId> allIds() {
    Set<CoralObjectId> ids = new LinkedHashSet<>(objects.keySet());
    ids.addAll(failures.keySet());
    return ids;
  }

  @Override
  public CoralTable getTable(String namespace, String tableName) {
    unqualifiedCalls.incrementAndGet();
    return null;
  }

  @Override
  public boolean namespaceExists(String namespace) {
    unqualifiedCalls.incrementAndGet();
    return false;
  }

  @Override
  public List<String> getAllTables(String namespace) {
    unqualifiedCalls.incrementAndGet();
    return Collections.emptyList();
  }

  @Override
  public List<String> getAllNamespaces() {
    unqualifiedCalls.incrementAndGet();
    return Collections.emptyList();
  }

  @Override
  public void close() {
    closeCalls.incrementAndGet();
  }

  // ---------------------------------------------------------------------------------------------
  // Fixture builders
  // ---------------------------------------------------------------------------------------------

  /** {@code id("oh", "db", "t")} is catalog {@code oh}, namespace {@code [db]}, name {@code t}. */
  public static CoralObjectId id(String catalog, String... namespaceAndName) {
    List<String> parts = Arrays.asList(namespaceAndName);
    return CoralObjectId.of(catalog, parts.subList(0, parts.size() - 1), parts.get(parts.size() - 1));
  }

  /** Builds a nullable struct from {@code name:type} pairs, e.g. {@code struct("x:int", "y:string")}. */
  public static StructType struct(String... columns) {
    List<StructField> fields = new ArrayList<>();
    for (String column : columns) {
      String[] parts = column.split(":", 2);
      fields.add(StructField.of(parts[0], type(parts[1])));
    }
    return StructType.of(fields, true);
  }

  public static CoralDataType type(String spec) {
    boolean nullable = !spec.endsWith(" not null");
    String base = spec.replace(" not null", "").trim().toLowerCase();
    if (base.startsWith("decimal(")) {
      String[] ps = base.substring("decimal(".length(), base.length() - 1).split(",");
      return DecimalType.of(Integer.parseInt(ps[0].trim()), Integer.parseInt(ps[1].trim()), nullable);
    }
    switch (base) {
      case "boolean":
        return PrimitiveType.of(CoralTypeKind.BOOLEAN, nullable);
      case "int":
        return PrimitiveType.of(CoralTypeKind.INT, nullable);
      case "bigint":
        return PrimitiveType.of(CoralTypeKind.BIGINT, nullable);
      case "float":
        return PrimitiveType.of(CoralTypeKind.FLOAT, nullable);
      case "double":
        return PrimitiveType.of(CoralTypeKind.DOUBLE, nullable);
      case "string":
        return PrimitiveType.of(CoralTypeKind.STRING, nullable);
      default:
        throw new IllegalArgumentException("Unsupported fixture type: " + spec);
    }
  }

  public static CoralTable table(CoralObjectId id, String... columns) {
    return new MetadataTable(id, struct(columns));
  }

  public static NativeCoralView view(CoralObjectId id, String sql, String defaultCatalog, List<String> defaultNamespace,
      StructType storedSchema, CoralViewUdf... udfs) {
    return view(id, sql, SPARK, defaultCatalog, defaultNamespace, storedSchema, udfs);
  }

  public static NativeCoralView view(CoralObjectId id, String sql, String dialect, String defaultCatalog,
      List<String> defaultNamespace, StructType storedSchema, CoralViewUdf... udfs) {
    return NativeCoralView.of(id, storedSchema, Collections.<String, String> emptyMap(),
        CoralViewDefinition.of(sql, dialect, defaultCatalog, defaultNamespace, Arrays.asList(udfs)));
  }

  /** A view whose defaults are its own catalog and namespace. */
  public static NativeCoralView localView(CoralObjectId id, String sql, StructType storedSchema, CoralViewUdf... udfs) {
    return view(id, sql, id.getCatalog(), id.getNamespace(), storedSchema, udfs);
  }

  /** Adds {@code view} to the provider under its own identity and returns it. */
  public NativeCoralView add(CoralObjectId id, NativeCoralView view) {
    put(id, view);
    return view;
  }

  /** Canonical base identities of every scan in {@code rel}, in depth-first order. */
  public static List<CoralObjectId> scanIds(NativeViewResolution request, RelNode rel) {
    List<CoralObjectId> ids = new ArrayList<>();
    new RelVisitor() {
      @Override
      public void visit(RelNode node, int ordinal, RelNode parent) {
        if (node instanceof TableScan) {
          ids.add(request.getBaseTableId((TableScan) node));
        }
        super.visit(node, ordinal, parent);
      }
    }.go(rel);
    return ids;
  }

  // ---------------------------------------------------------------------------------------------
  // Failure assertions (TestNG 6.4 has no expectThrows)
  // ---------------------------------------------------------------------------------------------

  public interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static Throwable expectThrowable(ThrowingRunnable action) {
    try {
      action.run();
    } catch (Throwable t) {
      return t;
    }
    fail("Expected a failure");
    return null;
  }

  public static NativeViewResolutionException expectNativeFailure(ThrowingRunnable action) {
    Throwable t = expectThrowable(action);
    if (!(t instanceof NativeViewResolutionException)) {
      throw new AssertionError("Expected NativeViewResolutionException but got " + t, t);
    }
    return (NativeViewResolutionException) t;
  }

  public static void assertFailure(NativeViewResolutionException e, NativeViewResolutionException.Category category,
      NativeViewResolutionException.Stage stage, CoralObjectId... identityPath) {
    assertEquals(e.getCategory(), category, "category of " + e);
    assertEquals(e.getStage(), stage, "stage of " + e);
    assertEquals(e.getIdentityPath(), Arrays.asList(identityPath), "identity path of " + e);
  }

  /** A metadata-only physical table: a stored row type and properties, no data access. */
  public static final class MetadataTable implements CoralTable {
    private final CoralObjectId id;
    private final CoralDataType schema;

    public MetadataTable(CoralObjectId id, CoralDataType schema) {
      this.id = id;
      this.schema = schema;
    }

    @Override
    public String name() {
      return String.join(".", id.getNamespace()) + "." + id.getName();
    }

    @Override
    public Map<String, String> properties() {
      return Collections.emptyMap();
    }

    @Override
    public TableType tableType() {
      return TableType.TABLE;
    }

    @Override
    public CoralDataType getSchema() {
      return schema;
    }
  }
}
