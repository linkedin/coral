/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import org.apache.avro.Schema;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelShuttleImpl;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.hadoop.hive.metastore.api.FieldSchema;
import org.apache.hadoop.hive.metastore.api.SerDeInfo;
import org.apache.hadoop.hive.metastore.api.StorageDescriptor;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.TableOperations;
import org.apache.iceberg.exceptions.CommitFailedException;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.io.LocationProvider;
import org.apache.iceberg.types.Types;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralCatalogSnapshot;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralView;
import com.linkedin.coral.common.catalog.HiveTable;
import com.linkedin.coral.common.catalog.IcebergTable;
import com.linkedin.coral.common.catalog.TableType;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.CoralTypeKind;
import com.linkedin.coral.common.types.PrimitiveType;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.common.types.VarcharType;
import com.linkedin.coral.hive.hive2rel.HiveToRelConverter;
import com.linkedin.coral.schema.avro.RelToAvroSchemaConverter;
import com.linkedin.coral.trino.trino2rel.parsetree.TrinoParserDriver;

import static org.testng.Assert.*;

import coral.shading.io.trino.sql.tree.AliasedRelation;
import coral.shading.io.trino.sql.tree.AllColumns;
import coral.shading.io.trino.sql.tree.ArithmeticBinaryExpression;
import coral.shading.io.trino.sql.tree.Cast;
import coral.shading.io.trino.sql.tree.CoalesceExpression;
import coral.shading.io.trino.sql.tree.ComparisonExpression;
import coral.shading.io.trino.sql.tree.DereferenceExpression;
import coral.shading.io.trino.sql.tree.Expression;
import coral.shading.io.trino.sql.tree.FunctionCall;
import coral.shading.io.trino.sql.tree.GroupingElement;
import coral.shading.io.trino.sql.tree.Identifier;
import coral.shading.io.trino.sql.tree.Join;
import coral.shading.io.trino.sql.tree.JoinOn;
import coral.shading.io.trino.sql.tree.Limit;
import coral.shading.io.trino.sql.tree.LogicalBinaryExpression;
import coral.shading.io.trino.sql.tree.LongLiteral;
import coral.shading.io.trino.sql.tree.Node;
import coral.shading.io.trino.sql.tree.OrderBy;
import coral.shading.io.trino.sql.tree.Query;
import coral.shading.io.trino.sql.tree.QuerySpecification;
import coral.shading.io.trino.sql.tree.Relation;
import coral.shading.io.trino.sql.tree.SelectItem;
import coral.shading.io.trino.sql.tree.SimpleGroupBy;
import coral.shading.io.trino.sql.tree.SingleColumn;
import coral.shading.io.trino.sql.tree.SortItem;
import coral.shading.io.trino.sql.tree.Statement;
import coral.shading.io.trino.sql.tree.StringLiteral;
import coral.shading.io.trino.sql.tree.Table;
import coral.shading.io.trino.sql.tree.TableSubquery;
import coral.shading.io.trino.sql.tree.Union;


/**
 * Small local fixtures for the OpenHouse (OH) native view tests: live in-memory Iceberg tables whose schema and
 * properties can be mutated in place, an instrumented {@link CoralCatalog} provider, and helpers that inspect the
 * observable outputs (Calcite scans, parsed Trino SQL, Avro field lists and exception cause chains).
 */
final class OpenHouseViewFixtures {

  private OpenHouseViewFixtures() {
  }

  // ---------------------------------------------------------------------------------------------
  // Live in-memory Iceberg tables
  // ---------------------------------------------------------------------------------------------

  /**
   * Creates a real Iceberg {@link org.apache.iceberg.Table} backed by in-memory {@link TableOperations}, so
   * {@code updateSchema()} and {@code updateProperties()} mutate the same live table object in place.
   */
  static org.apache.iceberg.Table liveIcebergTable(String db, String name, org.apache.iceberg.Schema schema,
      Map<String, String> properties) {
    return liveIcebergTable(db, name, schema, PartitionSpec.unpartitioned(), properties);
  }

  /**
   * A live partitioned table. The spec must be built for {@code schema}; {@code properties} may set
   * {@code format-version}, which decides whether a removed partition field stays as a {@code void} transform (v1).
   */
  static org.apache.iceberg.Table liveIcebergTable(String db, String name, org.apache.iceberg.Schema schema,
      PartitionSpec spec, Map<String, String> properties) {
    TableMetadata metadata =
        TableMetadata.newTableMetadata(schema, spec, "memory://" + db + "/" + name, new LinkedHashMap<>(properties));
    return new org.apache.iceberg.BaseTable(new InMemoryTableOperations(metadata), db + "." + name);
  }

  /**
   * Simulates a commit by another writer that lands while a reader is reading the live table: the next read of the
   * table's current metadata still returns the present generation, and every later read returns {@code next}. A reader
   * that takes schema, properties and partition spec from one metadata read sees one generation; a reader that
   * re-reads the live table for each fact mixes two.
   */
  static void commitAfterNextMetadataRead(org.apache.iceberg.Table table, TableMetadata next) {
    ((InMemoryTableOperations) ((org.apache.iceberg.HasTableOperations) table).operations()).switchAfterNextRead(next);
  }

  /** The live table's current metadata generation. */
  static TableMetadata currentMetadata(org.apache.iceberg.Table table) {
    return ((org.apache.iceberg.HasTableOperations) table).operations().current();
  }

  /**
   * Restores the live table to an earlier metadata generation (fixture setup only), so a later generation can be
   * prepared with the ordinary Iceberg update APIs and then installed by {@link #commitAfterNextMetadataRead}.
   */
  static void resetMetadata(org.apache.iceberg.Table table, TableMetadata metadata) {
    ((InMemoryTableOperations) ((org.apache.iceberg.HasTableOperations) table).operations()).current = metadata;
  }

  /**
   * An {@link org.apache.iceberg.Table} wrapper that forwards to {@code delegate} but does not expose
   * {@link org.apache.iceberg.HasTableOperations}: its schema and spec are not known to come from one metadata
   * generation.
   */
  static org.apache.iceberg.Table withoutTableOperations(org.apache.iceberg.Table delegate) {
    return (org.apache.iceberg.Table) java.lang.reflect.Proxy.newProxyInstance(
        OpenHouseViewFixtures.class.getClassLoader(), new Class<?>[] { org.apache.iceberg.Table.class },
        (proxy, method, args) -> {
          try {
            return method.invoke(delegate, args);
          } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
          }
        });
  }

  static IcebergTable icebergTable(String db, String name, org.apache.iceberg.Schema schema) {
    return new IcebergTable(liveIcebergTable(db, name, schema, Collections.emptyMap()));
  }

  private static final class InMemoryTableOperations implements TableOperations {
    private volatile TableMetadata current;
    private volatile TableMetadata afterNextRead;

    InMemoryTableOperations(TableMetadata metadata) {
      this.current = metadata;
    }

    synchronized void switchAfterNextRead(TableMetadata next) {
      afterNextRead = next;
    }

    @Override
    public synchronized TableMetadata current() {
      TableMetadata read = current;
      if (afterNextRead != null) {
        current = afterNextRead;
        afterNextRead = null;
      }
      return read;
    }

    @Override
    public TableMetadata refresh() {
      return current;
    }

    @Override
    public synchronized void commit(TableMetadata base, TableMetadata metadata) {
      if (base != current) {
        throw new CommitFailedException("Stale in-memory table metadata");
      }
      current = metadata;
    }

    @Override
    public FileIO io() {
      throw new UnsupportedOperationException("Metadata-only fixture has no FileIO");
    }

    @Override
    public String metadataFileLocation(String fileName) {
      return "memory://metadata/" + fileName;
    }

    @Override
    public LocationProvider locationProvider() {
      throw new UnsupportedOperationException("Metadata-only fixture has no LocationProvider");
    }
  }

  /**
   * Evolves a live {@code [id, x]} table in place to {@code [id, inserted, x, appended]}.
   * The new columns use types no stored column has, so binding a stored column to them changes the output type.
   */
  static void evolveInsertAndAppend(org.apache.iceberg.Table table) {
    table.updateSchema().addColumn("inserted", Types.DoubleType.get()).moveAfter("inserted", "id")
        .addColumn("appended", Types.BooleanType.get()).commit();
  }

  static HiveTable hiveTable(String db, String name) {
    org.apache.hadoop.hive.metastore.api.Table table = new org.apache.hadoop.hive.metastore.api.Table();
    table.setDbName(db);
    table.setTableName(name);
    table.setTableType("MANAGED_TABLE");
    StorageDescriptor sd = new StorageDescriptor();
    sd.setCols(Collections.singletonList(new FieldSchema("id", "bigint", null)));
    sd.setSerdeInfo(new SerDeInfo());
    table.setSd(sd);
    table.setPartitionKeys(Collections.emptyList());
    table.setParameters(new HashMap<>());
    return new HiveTable(table);
  }

  // ---------------------------------------------------------------------------------------------
  // Native views and the standard provider
  // ---------------------------------------------------------------------------------------------

  /** A token that must never appear as a catalog qualifier in emitted SQL. */
  static final String OWNING_CATALOG = "openhouse";

  /**
   * A captured Spark-authored view whose recorded default database is its own database. It records no Iceberg
   * default catalog, which means the catalog the provider is bound to.
   */
  static CoralView.Builder sparkView(String db, String name, String sql, StructType storedSchema) {
    return CoralView.builder(db, name).sql(sql).dialect("spark").schema(storedSchema)
        .defaultNamespace(Collections.singletonList(db));
  }

  static org.apache.iceberg.Schema eventsSchema() {
    return new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()),
        Types.NestedField.optional(2, "label", Types.StringType.get()),
        Types.NestedField.optional(3, "region", Types.StringType.get()));
  }

  /**
   * The provider used by the integration and soak tests.
   *
   * <p>Physical tables: {@code tracking.events(id, label, region)}, {@code lookup.labels(label_id, name)} (join
   * columns intentionally have distinct names: the existing Avro join inference rejects duplicate field names) and
   * the live {@code tracking.evolving(id, label)} with property {@code owner=team-a}. Decoys with the same shapes are
   * {@code reports.events}, {@code default.events} and {@code default.child}; resolving any of them is a scoping bug.
   *
   * <p>Views: {@code reports.root} (default database {@code reports}) reads unqualified {@code child} through a CTE
   * named {@code events}; {@code reports.child} records default database {@code tracking}, reads unqualified
   * {@code events} and explicit {@code lookup.labels}. {@code reports.diamond} reads {@code left_v} and
   * {@code right_v}, which both read {@code shared_v}.
   */
  static final class StandardFixture {
    final FixtureCatalog provider;
    final org.apache.iceberg.Table evolving;
    /** Live unpartitioned base {@code tracking.titled(id, title)}. */
    final org.apache.iceberg.Table titled;

    StandardFixture() {
      this(null);
    }

    StandardFixture(ExecutorService lookupExecutor) {
      provider = new FixtureCatalog(lookupExecutor);
      provider.put(icebergTable("tracking", "events", eventsSchema()));
      provider.put(icebergTable("lookup", "labels",
          new org.apache.iceberg.Schema(Types.NestedField.optional(1, "label_id", Types.LongType.get()),
              Types.NestedField.optional(2, "name", Types.StringType.get()))));
      Map<String, String> evolvingProperties = new HashMap<>();
      evolvingProperties.put("owner", "team-a");
      evolving = liveIcebergTable("tracking", "evolving",
          new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()),
              Types.NestedField.optional(2, "label", Types.StringType.get())),
          evolvingProperties);
      provider.put(new IcebergTable(evolving));
      titled = liveIcebergTable("tracking", "titled",
          new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()),
              Types.NestedField.optional(2, "title", Types.StringType.get())),
          Collections.emptyMap());
      provider.put(new IcebergTable(titled));

      // Decoys: same shapes as the real inputs.
      provider.put(icebergTable("reports", "events", eventsSchema()));
      provider.put(icebergTable("default", "events", eventsSchema()));
      provider.put(icebergTable("default", "child",
          new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()),
              Types.NestedField.optional(2, "label", Types.StringType.get()),
              Types.NestedField.optional(3, "label_name", Types.StringType.get()))));

      provider.put(sparkView("reports", "root",
          "WITH events AS (SELECT id, label, label_name FROM child WHERE id > 10) "
              + "SELECT events.id, concat(events.label, events.id) AS tag, events.label_name FROM events",
          struct(bigintField("id"), stringField("tag"), stringField("label_name"))).build());
      provider.put(CoralView.builder("reports", "child")
          .sql("SELECT e.id, nvl(e.label, 'none') AS label, l.name AS label_name "
              + "FROM events e LEFT JOIN lookup.labels l ON e.id = l.label_id WHERE e.region = 'us'")
          .dialect("spark").schema(struct(bigintField("id"), stringField("label"), stringField("label_name")))
          .defaultNamespace(Collections.singletonList("tracking")).build());

      provider.put(sparkView("reports", "diamond",
          "SELECT l.id, concat(l.label, r.rid) AS tag FROM left_v l JOIN right_v r ON l.id = r.rid",
          struct(bigintField("id"), stringField("tag"))).build());
      provider.put(sparkView("reports", "left_v", "SELECT id, label FROM shared_v",
          struct(bigintField("id"), stringField("label"))).build());
      provider.put(
          sparkView("reports", "right_v", "SELECT id AS rid FROM shared_v WHERE id > 0", struct(bigintField("rid")))
              .build());
      provider.put(sparkView("reports", "shared_v", "SELECT id, label FROM tracking.events",
          struct(bigintField("id"), stringField("label"))).build());

      provider.put(sparkView("reports", "star_root", "SELECT * FROM tracking.evolving",
          struct(bigintField("id"), stringField("label"))).build());
    }

    StandardFixture with(CoralTable table) {
      provider.put(table);
      return this;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Snapshots and live tables
  // ---------------------------------------------------------------------------------------------

  /**
   * Opens a snapshot with the existing factories when {@code aliases} is null, otherwise with the caller-attested
   * same-provider aliases for recorded catalogs.
   */
  static CoralCatalogSnapshot openSnapshot(CoralCatalog delegate, CoralView seededRoot, java.util.Set<String> aliases) {
    if (aliases == null) {
      return seededRoot == null ? CoralCatalogSnapshot.open(delegate) : CoralCatalogSnapshot.open(delegate, seededRoot);
    }
    return CoralCatalogSnapshot.open(delegate, seededRoot, aliases);
  }

  /**
   * Adds a live unpartitioned Iceberg table. Columns named {@code id} or ending in {@code _id} are BIGINT, all others
   * STRING.
   */
  static org.apache.iceberg.Table addLiveTable(StandardFixture fixture, String db, String name, String... columns) {
    org.apache.iceberg.Table table = liveIcebergTable(db, name, schemaOf(columns), Collections.emptyMap());
    fixture.provider.put(db, name, new IcebergTable(table));
    return table;
  }

  static org.apache.iceberg.Schema schemaOf(String... columns) {
    List<Types.NestedField> fields = new ArrayList<>();
    int id = 1;
    for (String column : columns) {
      boolean bigint = column.equals("id") || column.endsWith("_id");
      fields.add(Types.NestedField.optional(id++, column, bigint ? Types.LongType.get() : Types.StringType.get()));
    }
    return new org.apache.iceberg.Schema(fields);
  }

  /** A legacy metastore view (stored columns from {@code cols}, name to Hive type) for the Hive parity oracle. */
  static HiveTable legacyHiveView(String db, String name, String expandedSql, Map<String, String> cols) {
    org.apache.hadoop.hive.metastore.api.Table view = new org.apache.hadoop.hive.metastore.api.Table();
    view.setDbName(db);
    view.setTableName(name);
    view.setTableType("VIRTUAL_VIEW");
    view.setViewOriginalText(expandedSql);
    view.setViewExpandedText(expandedSql);
    StorageDescriptor sd = new StorageDescriptor();
    List<FieldSchema> fieldSchemas = new ArrayList<>();
    for (Map.Entry<String, String> col : cols.entrySet()) {
      fieldSchemas.add(new FieldSchema(col.getKey(), col.getValue(), null));
    }
    sd.setCols(fieldSchemas);
    sd.setSerdeInfo(new SerDeInfo());
    view.setSd(sd);
    view.setPartitionKeys(Collections.emptyList());
    view.setParameters(new HashMap<>());
    return new HiveTable(view);
  }

  /** The text of every message in the cause chain, without exception class names. */
  static String messagesOnly(Throwable throwable) {
    StringBuilder messages = new StringBuilder();
    for (Throwable t : causeChain(throwable)) {
      if (t.getMessage() != null) {
        messages.append(t.getMessage()).append('\n');
      }
    }
    return messages.toString();
  }

  /** Whether a single message in the cause chain matches; class names and other messages cannot combine. */
  static boolean anyMessageMatches(Throwable throwable, String regex) {
    java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(regex);
    for (Throwable t : causeChain(throwable)) {
      if (t.getMessage() != null && pattern.matcher(t.getMessage()).find()) {
        return true;
      }
    }
    return false;
  }

  /** Tokens planted in authored SQL comments and properties; diagnostics must not echo them. */
  static final List<String> PLANTED_SECRETS = Arrays.asList("sqlsecret", "propsecret");

  static void assertNoEcho(Throwable failure) {
    String text = chainMessages(failure).toLowerCase(Locale.ROOT);
    for (String secret : PLANTED_SECRETS) {
      assertFalse(text.contains(secret), "Diagnostic echoes authored SQL or properties:\n" + text);
    }
  }

  /** For every scan in the plan, {@code db.table} and the scan's full row field names. */
  static List<String> scanRows(RelNode rel) {
    List<String> scans = new ArrayList<>();
    rel.accept(new RelShuttleImpl() {
      @Override
      public RelNode visit(TableScan scan) {
        List<String> name = scan.getTable().getQualifiedName();
        scans.add(String.join(".", name.subList(name.size() - 2, name.size())).toLowerCase(Locale.ROOT)
            + scan.getRowType().getFieldNames());
        return scan;
      }
    });
    java.util.Collections.sort(scans);
    return scans;
  }

  /** The outputs of one resolution request: the expanded plan, its Trino SQL and the Avro inferred from the plan. */
  static final class Resolution {
    final RelNode rel;
    final String trinoSql;
    final Statement trino;
    final Schema avro;

    Resolution(RelNode rel, String trinoSql, Schema avro) {
      this.rel = rel;
      this.trinoSql = trinoSql;
      this.trino = parseTrino(trinoSql);
      this.avro = avro;
    }
  }

  /** The planned caller flow: expand once, then emit Trino and infer Avro from the same plan and catalog. */
  static Resolution resolve(CoralCatalog catalog, String db, String view) {
    Resolution expansion = expand(catalog, db, view);
    Schema avro = new RelToAvroSchemaConverter(catalog).convert(expansion.rel, false, false);
    return new Resolution(expansion.rel, expansion.trinoSql, avro);
  }

  /** Expansion and Trino emission only, so binding outcomes are not coupled to Avro name validation. */
  static Resolution expand(CoralCatalog catalog, String db, String view) {
    RelNode rel = new HiveToRelConverter(catalog).convertView(db, view);
    String trinoSql = new RelToTrinoConverter(catalog).convert(rel);
    return new Resolution(rel, trinoSql, null);
  }

  /** Physical {@code db.table.column} origins of one output field, through any projections, sorts or set ops. */
  static java.util.SortedSet<String> columnOrigins(RelNode rel, int field) {
    java.util.Set<org.apache.calcite.rel.metadata.RelColumnOrigin> origins =
        org.apache.calcite.rel.metadata.RelMetadataQuery.instance().getColumnOrigins(rel, field);
    assertNotNull(origins,
        "Unknown origin of field " + field + " in\n" + org.apache.calcite.plan.RelOptUtil.toString(rel));
    java.util.SortedSet<String> names = new java.util.TreeSet<>();
    for (org.apache.calcite.rel.metadata.RelColumnOrigin origin : origins) {
      List<String> table = origin.getOriginTable().getQualifiedName();
      names.add(String.join(".", table.subList(table.size() - 2, table.size())).toLowerCase(Locale.ROOT) + "." + origin
          .getOriginTable().getRowType().getFieldNames().get(origin.getOriginColumnOrdinal()).toLowerCase(Locale.ROOT));
    }
    return names;
  }

  /** Origins of every output field, in order. */
  static List<java.util.SortedSet<String>> outputOrigins(RelNode rel) {
    List<java.util.SortedSet<String>> origins = new ArrayList<>();
    for (int i = 0; i < rel.getRowType().getFieldCount(); i++) {
      origins.add(columnOrigins(rel, i));
    }
    return origins;
  }

  /** For every {@code Aggregate} in the plan, the origins of each of its group keys. */
  static List<List<java.util.SortedSet<String>>> aggregateGroupOrigins(RelNode rel) {
    List<List<java.util.SortedSet<String>>> groupings = new ArrayList<>();
    rel.accept(new RelShuttleImpl() {
      @Override
      public RelNode visit(RelNode other) {
        if (other instanceof org.apache.calcite.rel.core.Aggregate) {
          org.apache.calcite.rel.core.Aggregate aggregate = (org.apache.calcite.rel.core.Aggregate) other;
          List<java.util.SortedSet<String>> keys = new ArrayList<>();
          for (int key : aggregate.getGroupSet()) {
            keys.add(columnOrigins(aggregate.getInput(), key));
          }
          groupings.add(keys);
        }
        return super.visit(other);
      }

      @Override
      public RelNode visit(org.apache.calcite.rel.logical.LogicalAggregate aggregate) {
        return visit((RelNode) aggregate);
      }
    });
    return groupings;
  }

  /**
   * For every {@code Sort} in the plan: the origins, direction and null direction of each key, its offset and fetch,
   * for example {@code keys=[[tracking.titled.title] ASCENDING FIRST] offset=null fetch=1}.
   */
  static List<String> sortKeyOrigins(RelNode rel) {
    List<String> sorts = new ArrayList<>();
    rel.accept(new RelShuttleImpl() {
      @Override
      public RelNode visit(org.apache.calcite.rel.logical.LogicalSort sort) {
        List<String> keys = new ArrayList<>();
        for (org.apache.calcite.rel.RelFieldCollation collation : sort.getCollation().getFieldCollations()) {
          keys.add(columnOrigins(sort.getInput(), collation.getFieldIndex()) + " " + collation.direction + " "
              + collation.nullDirection);
        }
        sorts.add("keys=" + keys + " offset=" + sort.offset + " fetch=" + sort.fetch);
        return super.visit(sort);
      }
    });
    return sorts;
  }

  /** Every set operation in the plan, for example {@code UNION ALL} or {@code UNION}. */
  static List<String> setOperations(RelNode rel) {
    List<String> operations = new ArrayList<>();
    rel.accept(new RelShuttleImpl() {
      @Override
      public RelNode visit(RelNode other) {
        if (other instanceof org.apache.calcite.rel.core.SetOp) {
          org.apache.calcite.rel.core.SetOp setOp = (org.apache.calcite.rel.core.SetOp) other;
          operations.add(setOp.kind + (setOp.all ? " ALL" : "") + "/" + setOp.getInputs().size());
        }
        return super.visit(other);
      }

      @Override
      public RelNode visit(org.apache.calcite.rel.logical.LogicalUnion union) {
        return visit((RelNode) union);
      }
    });
    return operations;
  }

  static List<SqlTypeName> relTypes(RelNode rel) {
    List<SqlTypeName> types = new ArrayList<>();
    for (RelDataTypeField field : rel.getRowType().getFieldList()) {
      types.add(field.getType().getSqlTypeName());
    }
    return types;
  }

  // ---------------------------------------------------------------------------------------------
  // Coral types
  // ---------------------------------------------------------------------------------------------

  static StructType struct(StructField... fields) {
    List<StructField> list = new ArrayList<>();
    Collections.addAll(list, fields);
    return StructType.of(list, true);
  }

  static StructField bigintField(String name) {
    return StructField.of(name, PrimitiveType.of(CoralTypeKind.BIGINT, true));
  }

  static StructField stringField(String name) {
    return StructField.of(name, VarcharType.of(Integer.MAX_VALUE, true));
  }

  static StructField field(String name, CoralDataType type) {
    return StructField.of(name, type);
  }

  // ---------------------------------------------------------------------------------------------
  // Instrumented provider
  // ---------------------------------------------------------------------------------------------

  /** Action run by the provider in place of a lookup; it is expected to throw. */
  interface LookupFailure {
    void fail();
  }

  /**
   * In-memory OH-like provider. It counts every {@link #getTable} call per canonical {@code db.name}, can inject
   * failures, tracks lookup "handles" opened and closed per call, optionally performs lookups on a shared executor
   * owned by the fixture (like a provider's shared client pool) and records whether anybody closed it.
   */
  static final class FixtureCatalog implements CoralCatalog, AutoCloseable {
    private final Map<String, CoralTable> tables = new ConcurrentHashMap<>();
    private final Map<String, LookupFailure> failures = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> lookups = new ConcurrentHashMap<>();
    private final java.util.Set<String> namespaces = ConcurrentHashMap.newKeySet();
    private final AtomicInteger openHandles = new AtomicInteger();
    private final AtomicInteger closeCalls = new AtomicInteger();
    private final ExecutorService lookupExecutor;

    FixtureCatalog() {
      this(null);
    }

    FixtureCatalog(ExecutorService lookupExecutor) {
      this.lookupExecutor = lookupExecutor;
    }

    /**
     * Registers a table under its own components: a view's database and view names, otherwise its {@code db.table}
     * name split at the first dot.
     */
    FixtureCatalog put(CoralTable table) {
      if (table instanceof CoralView) {
        return put(((CoralView) table).getDatabaseName(), ((CoralView) table).getViewName(), table);
      }
      String name = table.name();
      int dot = name.indexOf('.');
      return put(name.substring(0, dot), name.substring(dot + 1), table);
    }

    FixtureCatalog put(String db, String name, CoralTable table) {
      tables.put(key(db, name), table);
      namespaces.add(canonical(db));
      return this;
    }

    FixtureCatalog failOn(String db, String name, LookupFailure failure) {
      failures.put(key(db, name), failure);
      namespaces.add(canonical(db));
      return this;
    }

    FixtureCatalog clearFailure(String db, String name) {
      failures.remove(key(db, name));
      return this;
    }

    int lookups(String db, String name) {
      AtomicInteger count = lookups.get(key(db, name));
      return count == null ? 0 : count.get();
    }

    void resetLookups() {
      lookups.clear();
    }

    int openHandles() {
      return openHandles.get();
    }

    int closeCalls() {
      return closeCalls.get();
    }

    /** Current top-level column names of every physical table, keyed by {@link #key} (database, table). */
    Map<String, List<String>> physicalColumns() {
      Map<String, List<String>> columns = new HashMap<>();
      for (Map.Entry<String, CoralTable> table : tables.entrySet()) {
        if (table.getValue().tableType() == TableType.TABLE) {
          List<String> names = new ArrayList<>();
          for (StructField field : ((StructType) table.getValue().getSchema()).getFields()) {
            names.add(field.getName());
          }
          columns.put(table.getKey(), names);
        }
      }
      return columns;
    }

    @Override
    public CoralTable getTable(String namespace, String tableName) {
      String key = key(namespace, tableName);
      lookups.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
      openHandles.incrementAndGet();
      try {
        LookupFailure failure = failures.get(key);
        if (failure != null) {
          failure.fail();
        }
        if (lookupExecutor == null) {
          return tables.get(key);
        }
        Future<CoralTable> result = lookupExecutor.submit(() -> tables.get(key));
        try {
          return result.get();
        } catch (InterruptedException e) {
          result.cancel(true);
          Thread.currentThread().interrupt();
          throw new IllegalStateException("Interrupted while looking up " + key, e);
        } catch (ExecutionException e) {
          throw new IllegalStateException("Lookup failed for " + key, e.getCause());
        }
      } finally {
        openHandles.decrementAndGet();
      }
    }

    @Override
    public boolean namespaceExists(String namespace) {
      return namespaces.contains(canonical(namespace));
    }

    @Override
    public List<String> getAllTables(String namespace) {
      String prefix = canonical(namespace) + KEY_SEPARATOR;
      List<String> names = new ArrayList<>();
      for (String key : new TreeSet<>(tables.keySet())) {
        if (key.startsWith(prefix)) {
          names.add(key.substring(prefix.length()));
        }
      }
      return names;
    }

    @Override
    public List<String> getAllNamespaces() {
      return new ArrayList<>(new TreeSet<>(namespaces));
    }

    @Override
    public void close() {
      closeCalls.incrementAndGet();
    }

    private static String canonical(String name) {
      return name.toLowerCase(Locale.ROOT);
    }

    /**
     * A structured (database, table) key: components may contain dots, so {@code ("tracking", "titled.dot")} and
     * {@code ("tracking.titled", "dot")} are different tables, as in the two-component provider API.
     */
    static String key(String db, String name) {
      return canonical(db) + KEY_SEPARATOR + canonical(name);
    }

    static final String KEY_SEPARATOR = "\u0000";
  }

  /**
   * Forwards everything to its delegate except {@link #getTable} for one table, which throws the sentinel. Used to
   * fail Trino type derivation at an intended base-table lookup while listings and other lookups keep working.
   */
  static final class TableLookupFailingCatalog implements CoralCatalog {
    private final CoralCatalog delegate;
    private final String failingKey;
    private final RuntimeException sentinel;
    private final AtomicInteger injected = new AtomicInteger();

    TableLookupFailingCatalog(CoralCatalog delegate, String db, String table, RuntimeException sentinel) {
      this.delegate = delegate;
      this.failingKey = (db + "." + table).toLowerCase(Locale.ROOT);
      this.sentinel = sentinel;
    }

    int injectedFailures() {
      return injected.get();
    }

    @Override
    public CoralTable getTable(String namespace, String tableName) {
      if ((namespace + "." + tableName).toLowerCase(Locale.ROOT).equals(failingKey)) {
        injected.incrementAndGet();
        throw sentinel;
      }
      return delegate.getTable(namespace, tableName);
    }

    @Override
    public boolean namespaceExists(String namespace) {
      return delegate.namespaceExists(namespace);
    }

    @Override
    public List<String> getAllTables(String namespace) {
      return delegate.getAllTables(namespace);
    }

    @Override
    public List<String> getAllNamespaces() {
      return delegate.getAllNamespaces();
    }
  }

  /**
   * Builds an already expanded {@code reports.root} plan in the open snapshot, then emits it with a catalog that fails
   * only the {@code tracking.events} lookup needed by {@code concat} type derivation. Returns the emission failure.
   */
  static RuntimeException emitRootWithFailingTypeDerivation(CoralCatalog snapshot, FixtureCatalog provider,
      RuntimeException sentinel) {
    RelNode rel = new HiveToRelConverter(snapshot).convertView("reports", "root");
    TableLookupFailingCatalog failing = new TableLookupFailingCatalog(provider, "tracking", "events", sentinel);
    RuntimeException failure =
        expectThrows(RuntimeException.class, () -> new RelToTrinoConverter(failing).convert(rel));
    assertTrue(failing.injectedFailures() > 0, "The intended tracking.events lookup was not reached");
    assertTrue(chainHas(failure, t -> t == sentinel), chainMessages(failure));
    return failure;
  }

  // ---------------------------------------------------------------------------------------------
  // Calcite plan inspection
  // ---------------------------------------------------------------------------------------------

  /** Returns the {@code db.table} of every scan in the plan, in visiting order (duplicates retained). */
  static List<String> scannedTables(RelNode rel) {
    List<String> scans = new ArrayList<>();
    rel.accept(new RelShuttleImpl() {
      @Override
      public RelNode visit(TableScan scan) {
        List<String> qualifiedName = scan.getTable().getQualifiedName();
        assertTrue(qualifiedName.size() >= 2, "Unexpected scan name " + qualifiedName);
        scans.add(String.join(".", qualifiedName.subList(qualifiedName.size() - 2, qualifiedName.size()))
            .toLowerCase(Locale.ROOT));
        return scan;
      }
    });
    return scans;
  }

  // ---------------------------------------------------------------------------------------------
  // Trino SQL inspection (parsed with the Trino parser, not string matching)
  // ---------------------------------------------------------------------------------------------

  static Statement parseTrino(String sql) {
    return TrinoParserDriver.parse(sql);
  }

  static List<Node> allNodes(Node root) {
    List<Node> nodes = new ArrayList<>();
    collect(root, nodes);
    return nodes;
  }

  private static void collect(Node node, List<Node> nodes) {
    nodes.add(node);
    for (Node child : node.getChildren()) {
      collect(child, nodes);
    }
  }

  static <T extends Node> List<T> nodesOfType(Node root, Class<T> type) {
    List<T> result = new ArrayList<>();
    for (Node node : allNodes(root)) {
      if (type.isInstance(node)) {
        result.add(type.cast(node));
      }
    }
    return result;
  }

  /** Physical relation names referenced by the Trino SQL, each as its original parts joined with '.'. */
  static List<String> trinoTableNames(Node statement) {
    List<String> names = new ArrayList<>();
    for (Table table : nodesOfType(statement, Table.class)) {
      assertEquals(table.getName().getParts().size(), 2, "Expected a two-part db.table name: " + table);
      names.add(String.join(".", table.getName().getParts()));
    }
    return names;
  }

  static List<Table> trinoTables(Statement statement) {
    return nodesOfType(statement, Table.class);
  }

  static List<String> trinoFunctionNames(Statement statement) {
    List<String> names = new ArrayList<>();
    for (FunctionCall call : nodesOfType(statement, FunctionCall.class)) {
      names.add(call.getName().toString().toLowerCase(Locale.ROOT));
    }
    return names;
  }

  /** The top-level select items of the emitted query. */
  static List<SelectItem> topLevelSelectItems(Statement statement) {
    assertTrue(statement instanceof Query, "Expected a query but was " + statement);
    Node body = ((Query) statement).getQueryBody();
    assertTrue(body instanceof QuerySpecification, "Expected a plain query specification but was " + body);
    return ((QuerySpecification) body).getSelect().getSelectItems();
  }

  /**
   * Output column names of the top-level select. Fails when the top-level select is {@code *}: the caller uses this
   * when the output must be pinned explicitly.
   */
  static List<String> topLevelOutputNames(Statement statement) {
    List<String> names = new ArrayList<>();
    for (SelectItem item : topLevelSelectItems(statement)) {
      assertFalse(item instanceof AllColumns, "Top-level select must not be a wildcard: " + statement);
      SingleColumn column = (SingleColumn) item;
      if (column.getAlias().isPresent()) {
        names.add(column.getAlias().get().getValue());
      } else {
        names.add(implicitName(column.getExpression()));
      }
    }
    return names;
  }

  /**
   * Resolves emitted Trino SQL back to physical columns, tolerating aliases and subqueries. Expressions are rendered
   * canonically with physical {@code db.table.column} references, for example
   * {@code concat(coalesce(tracking.events.label, 'none'), cast(tracking.events.id as varchar(65535)))}. Wildcards are
   * expanded from the given physical column lists.
   *
   * <p>This is intentionally limited to the shapes Coral emits for these fixtures. It fails, rather than guessing, on
   * an unresolved or ambiguous column, an unknown or ambiguous relation alias, a column alias list whose arity differs
   * from its relation, and any unsupported expression node. A quoted dotted identifier such as
   * {@code "tracking.events.id"} is one identifier and therefore does not resolve.
   */
  static final class TrinoLineage {
    /** Display key for an unaliased computed output; it is never bindable by name. */
    static final String ANONYMOUS = "<anonymous #%d>";

    private final Map<String, List<String>> physicalColumns;
    /** When set, each physical table node is a distinct occurrence rendered as {@code db.table#n}. */
    private final java.util.IdentityHashMap<Table, Integer> occurrences;

    TrinoLineage(Map<String, List<String>> physicalColumns) {
      this(physicalColumns, null);
    }

    private TrinoLineage(Map<String, List<String>> physicalColumns,
        java.util.IdentityHashMap<Table, Integer> occurrences) {
      this.physicalColumns = physicalColumns;
      this.occurrences = occurrences;
    }

    /**
     * The same oracle for one statement, but each physical table node of that statement is a distinct occurrence
     * {@code db.table#n} (1-based, in syntax order), so the two sides of a self-join stay distinguishable.
     */
    TrinoLineage withOccurrences(Statement statement) {
      java.util.IdentityHashMap<Table, Integer> numbered = new java.util.IdentityHashMap<>();
      for (Table table : nodesOfType(statement, Table.class)) {
        numbered.put(table, numbered.size() + 1);
      }
      return new TrinoLineage(physicalColumns, numbered);
    }

    /** Ordered output columns; a {@code null} name is an anonymous output reachable only by position. */
    private static final class Columns {
      final List<String> names = new ArrayList<>();
      final List<String> values = new ArrayList<>();

      void add(String name, String value, Node context) {
        if (name != null) {
          for (String existing : names) {
            assertFalse(name.equalsIgnoreCase(existing == null ? "" : existing) && existing != null,
                "Duplicate output " + name + " in " + context);
          }
        }
        names.add(name);
        values.add(value);
      }

      int size() {
        return values.size();
      }

      LinkedHashMap<String, String> display() {
        LinkedHashMap<String, String> display = new LinkedHashMap<>();
        for (int i = 0; i < size(); i++) {
          display.put(names.get(i) != null ? names.get(i) : String.format(ANONYMOUS, i + 1), values.get(i));
        }
        return display;
      }
    }

    /** A relation in scope; a {@code null} alias (an unaliased subquery) cannot be referenced by name. */
    private static final class Source {
      final String alias;
      final Columns columns;

      Source(String alias, Columns columns) {
        this.alias = alias;
        this.columns = columns;
      }
    }

    /**
     * Ordered output name to canonical expression of the statement's top-level query. Anonymous outputs are shown as
     * {@link #ANONYMOUS}; set operations render each column as {@code UNION ALL[arm1 | arm2]} or {@code UNION[...]}.
     */
    LinkedHashMap<String, String> outputs(Statement statement) {
      assertTrue(statement instanceof Query, "Expected a query: " + statement);
      return outputs((Query) statement).display();
    }

    private Columns outputs(Query query) {
      assertFalse(query.getWith().isPresent(), "Unexpected WITH in emitted SQL");
      return bodyOutputs(query.getQueryBody());
    }

    /** Outputs of a query body. {@code UNION} arms are aligned by position and names come from the first arm. */
    private Columns bodyOutputs(Node body) {
      if (body instanceof TableSubquery) {
        return outputs(((TableSubquery) body).getQuery());
      }
      if (body instanceof Union) {
        Union union = (Union) body;
        String operator = union.isDistinct() ? "UNION" : "UNION ALL";
        List<Columns> arms = new ArrayList<>();
        for (Relation arm : union.getRelations()) {
          arms.add(bodyOutputs(arm));
        }
        assertTrue(arms.size() >= 2, "UNION needs two arms: " + body);
        Columns merged = new Columns();
        for (int i = 0; i < arms.get(0).size(); i++) {
          List<String> values = new ArrayList<>();
          for (Columns arm : arms) {
            assertEquals(arm.size(), arms.get(0).size(), "UNION arms differ in arity: " + body);
            values.add(arm.values.get(i));
          }
          merged.add(arms.get(0).names.get(i), operator + "[" + String.join(" | ", values) + "]", body);
        }
        return merged;
      }
      assertTrue(body instanceof QuerySpecification, "Unsupported query body " + body);
      return specOutputs((QuerySpecification) body);
    }

    private List<Source> fromScope(QuerySpecification spec) {
      return spec.getFrom().isPresent() ? sources(spec.getFrom().get()) : new ArrayList<>();
    }

    private Columns specOutputs(QuerySpecification spec) {
      List<Source> scope = fromScope(spec);
      Columns outputs = new Columns();
      for (SelectItem item : spec.getSelect().getSelectItems()) {
        if (item instanceof AllColumns) {
          AllColumns all = (AllColumns) item;
          List<Source> selected = scope;
          if (all.getTarget().isPresent()) {
            // A qualified wildcard names a relation, not a column.
            assertTrue(all.getTarget().get() instanceof Identifier, "Unsupported wildcard target " + all);
            selected = Collections.singletonList(relation(scope, ((Identifier) all.getTarget().get()).getValue(), all));
          }
          assertTrue(all.getAliases() == null || all.getAliases().isEmpty(), "Unsupported wildcard aliases " + all);
          for (Source source : selected) {
            for (int i = 0; i < source.columns.size(); i++) {
              outputs.add(source.columns.names.get(i), source.columns.values.get(i), all);
            }
          }
        } else {
          SingleColumn column = (SingleColumn) item;
          String name;
          if (column.getAlias().isPresent()) {
            name = column.getAlias().get().getValue();
          } else if (column.getExpression() instanceof Identifier
              || column.getExpression() instanceof DereferenceExpression) {
            name = implicitName(column.getExpression());
          } else {
            // An unaliased computed output has no name; it can only be referenced by position.
            name = null;
          }
          outputs.add(name, render(column.getExpression(), scope), column);
        }
      }
      return outputs;
    }

    private List<Source> sources(Relation relation) {
      List<Source> sources = new ArrayList<>();
      if (relation instanceof Join) {
        sources.addAll(sources(((Join) relation).getLeft()));
        sources.addAll(sources(((Join) relation).getRight()));
      } else if (relation instanceof AliasedRelation) {
        AliasedRelation aliased = (AliasedRelation) relation;
        List<Source> inner = sources(aliased.getRelation());
        assertEquals(inner.size(), 1, "Aliased relation must have one source: " + relation);
        Columns columns = inner.get(0).columns;
        if (aliased.getColumnNames() != null && !aliased.getColumnNames().isEmpty()) {
          assertEquals(aliased.getColumnNames().size(), columns.size(),
              "Column alias list arity differs from its relation: " + relation);
          Columns renamed = new Columns();
          for (int i = 0; i < columns.size(); i++) {
            renamed.add(aliased.getColumnNames().get(i).getValue(), columns.values.get(i), relation);
          }
          columns = renamed;
        }
        sources.add(new Source(aliased.getAlias().getValue(), columns));
      } else if (relation instanceof Table) {
        List<String> parts = ((Table) relation).getName().getParts();
        // Two actual identifier parts; a single quoted "db.table" identifier is not a two-part name.
        assertEquals(parts.size(), 2, "Expected a two-part db.table name: " + relation);
        List<String> names = physicalColumns.get(FixtureCatalog.key(parts.get(0), parts.get(1)));
        // Rendered db.table; a component that itself contains a dot is quoted with backticks so the tuple is visible.
        String physical =
            (displayComponent(parts.get(0)) + "." + displayComponent(parts.get(1))).toLowerCase(Locale.ROOT);
        assertNotNull(names, "Unknown physical table " + physical);
        String occurrence = physical;
        if (occurrences != null) {
          Integer number = occurrences.get(relation);
          assertNotNull(number, "Table node outside the tagged statement: " + relation);
          occurrence = physical + "#" + number;
        }
        Columns columns = new Columns();
        for (String name : names) {
          columns.add(name, occurrence + "." + name.toLowerCase(Locale.ROOT), relation);
        }
        sources.add(new Source(parts.get(parts.size() - 1), columns));
      } else if (relation instanceof TableSubquery) {
        sources.add(new Source(null, outputs(((TableSubquery) relation).getQuery())));
      } else {
        fail("Unsupported relation in emitted SQL: " + relation);
      }
      return sources;
    }

    /**
     * Every top-N site of the statement: each {@code ORDER BY} (query or specification level) rendered together with
     * the {@code OFFSET}/{@code LIMIT} of that same query or specification, for example
     * {@code order=[tracking.titled.title ASCENDING FIRST] limit=1}. A bare name or ordinal refers to the
     * specification's named outputs first, as in Trino; anonymous outputs are reachable only by ordinal.
     */
    List<String> topN(Statement statement) {
      List<String> sites = new ArrayList<>();
      for (Query query : nodesOfType(statement, Query.class)) {
        if (query.getOrderBy().isPresent()) {
          assertTrue(query.getQueryBody() instanceof QuerySpecification, "Unsupported ORDER BY over " + query);
          sites.add(site(query.getOrderBy().get(), (QuerySpecification) query.getQueryBody(), query.getOffset(),
              query.getLimit()));
        } else {
          assertFalse(query.getLimit().isPresent(), "LIMIT without ORDER BY: " + query);
          assertFalse(query.getOffset().isPresent(), "OFFSET without ORDER BY: " + query);
        }
      }
      for (QuerySpecification spec : nodesOfType(statement, QuerySpecification.class)) {
        if (spec.getOrderBy().isPresent()) {
          sites.add(site(spec.getOrderBy().get(), spec, spec.getOffset(), spec.getLimit()));
        } else {
          assertFalse(spec.getLimit().isPresent(), "LIMIT without ORDER BY: " + spec);
          assertFalse(spec.getOffset().isPresent(), "OFFSET without ORDER BY: " + spec);
        }
      }
      return sites;
    }

    private String site(OrderBy orderBy, QuerySpecification spec, java.util.Optional<? extends Node> offset,
        java.util.Optional<Node> limit) {
      Columns outputs = specOutputs(spec);
      List<String> keys = new ArrayList<>();
      for (SortItem item : orderBy.getSortItems()) {
        keys.add(orderKey(item.getSortKey(), outputs, spec) + " " + item.getOrdering() + " " + item.getNullOrdering());
      }
      String rendered = "order=" + keys;
      if (offset.isPresent()) {
        rendered += " offset=" + offset.get();
      }
      if (limit.isPresent()) {
        assertTrue(limit.get() instanceof Limit, "Unsupported row limit " + limit.get());
        rendered += " limit=" + render(((Limit) limit.get()).getRowCount(), new ArrayList<>());
      }
      return rendered;
    }

    private String orderKey(Expression key, Columns outputs, QuerySpecification spec) {
      if (key instanceof LongLiteral) {
        long ordinal = ((LongLiteral) key).getValue();
        assertTrue(ordinal >= 1 && ordinal <= outputs.size(),
            "ORDER BY ordinal " + ordinal + " is outside 1.." + outputs.size() + " in " + spec);
        return outputs.values.get((int) (ordinal - 1));
      }
      if (key instanceof Identifier) {
        String byOutput = null;
        for (int i = 0; i < outputs.size(); i++) {
          String name = outputs.names.get(i);
          if (name != null && name.equalsIgnoreCase(((Identifier) key).getValue())) {
            assertNull(byOutput, "Ambiguous ORDER BY output " + key);
            byOutput = outputs.values.get(i);
          }
        }
        if (byOutput != null) {
          return byOutput;
        }
      }
      return render(key, fromScope(spec));
    }

    /**
     * Canonical de-duplication keys of every specification that groups or selects {@code DISTINCT}: its {@code GROUP
     * BY} expressions, or its outputs for {@code SELECT DISTINCT}.
     */
    List<List<String>> groupingKeys(Statement statement) {
      List<List<String>> groupings = new ArrayList<>();
      for (QuerySpecification spec : nodesOfType(statement, QuerySpecification.class)) {
        if (spec.getSelect().isDistinct()) {
          groupings.add(new ArrayList<>(specOutputs(spec).values));
        }
        if (spec.getGroupBy().isPresent()) {
          List<String> keys = new ArrayList<>();
          for (GroupingElement element : spec.getGroupBy().get().getGroupingElements()) {
            assertTrue(element instanceof SimpleGroupBy, "Unsupported grouping " + element);
            for (Expression expression : ((SimpleGroupBy) element).getExpressions()) {
              keys.add(render(expression, fromScope(spec)));
            }
          }
          groupings.add(keys);
        }
      }
      return groupings;
    }

    /**
     * Outputs, with their exact (case-sensitive) names, of the one query specification that reads the given
     * two-part physical table directly, such as one {@code UNION ALL} arm.
     */
    LinkedHashMap<String, String> outputsOver(Statement statement, String table) {
      List<QuerySpecification> matches = new ArrayList<>();
      for (QuerySpecification spec : nodesOfType(statement, QuerySpecification.class)) {
        Relation from = spec.getFrom().orElse(null);
        if (from instanceof AliasedRelation) {
          from = ((AliasedRelation) from).getRelation();
        }
        if (from instanceof Table && String.join(".", ((Table) from).getName().getParts()).equalsIgnoreCase(table)) {
          matches.add(spec);
        }
      }
      assertEquals(matches.size(), 1, "Expected one query specification reading " + table + " in " + statement);
      return specOutputs(matches.get(0)).display();
    }

    private static String displayComponent(String component) {
      return component.contains(".") ? "`" + component + "`" : component;
    }

    /** Canonical join condition for a join, rendered in the join's own scope. */
    String joinCondition(Join join) {
      assertTrue(join.getCriteria().isPresent() && join.getCriteria().get() instanceof JoinOn, "Expected JOIN ON");
      List<Source> scope = sources(join);
      return render(((JoinOn) join.getCriteria().get()).getExpression(), scope);
    }

    /** Canonical, AND-split WHERE conjuncts of every query specification in the statement. */
    List<String> whereConjuncts(Statement statement) {
      List<String> conjuncts = new ArrayList<>();
      for (QuerySpecification spec : nodesOfType(statement, QuerySpecification.class)) {
        if (spec.getWhere().isPresent()) {
          addConjuncts(spec.getWhere().get(), fromScope(spec), conjuncts);
        }
      }
      return conjuncts;
    }

    private void addConjuncts(Expression expression, List<Source> scope, List<String> conjuncts) {
      if (expression instanceof LogicalBinaryExpression
          && ((LogicalBinaryExpression) expression).getOperator() == LogicalBinaryExpression.Operator.AND) {
        addConjuncts(((LogicalBinaryExpression) expression).getLeft(), scope, conjuncts);
        addConjuncts(((LogicalBinaryExpression) expression).getRight(), scope, conjuncts);
      } else {
        conjuncts.add(render(expression, scope));
      }
    }

    private String render(Expression expression, List<Source> scope) {
      if (expression instanceof DereferenceExpression
          && ((DereferenceExpression) expression).getBase() instanceof Identifier) {
        String alias = ((Identifier) ((DereferenceExpression) expression).getBase()).getValue();
        String field = ((DereferenceExpression) expression).getField().getValue();
        String resolved = lookup(relation(scope, alias, expression), field, expression);
        assertNotNull(resolved, "Unknown column " + field + " of " + alias + " in " + expression);
        return resolved;
      }
      if (expression instanceof Identifier) {
        // An unqualified column must match exactly one column of exactly one relation in scope.
        String name = ((Identifier) expression).getValue();
        List<String> matches = new ArrayList<>();
        for (Source source : scope) {
          String resolved = lookup(source, name, expression);
          if (resolved != null) {
            matches.add(resolved);
          }
        }
        assertEquals(matches.size(), 1, "Column " + name + " must resolve to exactly one column in " + expression);
        return matches.get(0);
      }
      if (expression instanceof FunctionCall) {
        FunctionCall call = (FunctionCall) expression;
        return String.join(".", call.getName().getParts()).toLowerCase(Locale.ROOT) + "("
            + renderAll(call.getArguments(), scope) + ")";
      }
      if (expression instanceof CoalesceExpression) {
        return "coalesce(" + renderAll(((CoalesceExpression) expression).getOperands(), scope) + ")";
      }
      if (expression instanceof Cast) {
        Cast cast = (Cast) expression;
        return "cast(" + render(cast.getExpression(), scope) + " as "
            + cast.getType().toString().toLowerCase(Locale.ROOT).replace(" ", "") + ")";
      }
      if (expression instanceof ComparisonExpression) {
        ComparisonExpression comparison = (ComparisonExpression) expression;
        return render(comparison.getLeft(), scope) + " " + comparison.getOperator().getValue() + " "
            + render(comparison.getRight(), scope);
      }
      if (expression instanceof LogicalBinaryExpression) {
        LogicalBinaryExpression logical = (LogicalBinaryExpression) expression;
        return "(" + render(logical.getLeft(), scope) + " " + logical.getOperator().name().toLowerCase(Locale.ROOT)
            + " " + render(logical.getRight(), scope) + ")";
      }
      if (expression instanceof StringLiteral) {
        return "'" + ((StringLiteral) expression).getValue() + "'";
      }
      if (expression instanceof LongLiteral) {
        return String.valueOf(((LongLiteral) expression).getValue());
      }
      if (expression instanceof ArithmeticBinaryExpression) {
        ArithmeticBinaryExpression arithmetic = (ArithmeticBinaryExpression) expression;
        return render(arithmetic.getLeft(), scope) + " " + arithmetic.getOperator().getValue() + " "
            + render(arithmetic.getRight(), scope);
      }
      fail("Unsupported expression in emitted SQL: " + expression.getClass().getSimpleName() + " " + expression);
      return null;
    }

    private String renderAll(List<Expression> expressions, List<Source> scope) {
      List<String> rendered = new ArrayList<>();
      for (Expression expression : expressions) {
        rendered.add(render(expression, scope));
      }
      return String.join(", ", rendered);
    }

    /** The single relation in scope with this alias. */
    private static Source relation(List<Source> scope, String alias, Node context) {
      List<Source> matches = new ArrayList<>();
      for (Source source : scope) {
        if (source.alias != null && source.alias.equalsIgnoreCase(alias)) {
          matches.add(source);
        }
      }
      assertEquals(matches.size(), 1, "Relation " + alias + " must match exactly one relation in " + context);
      return matches.get(0);
    }

    /** The relation's single column with this name, or null when it has none; more than one match fails. */
    private static String lookup(Source source, String name, Node context) {
      String resolved = null;
      for (int i = 0; i < source.columns.size(); i++) {
        String column = source.columns.names.get(i);
        if (column != null && column.equalsIgnoreCase(name)) {
          assertNull(resolved, "Column " + name + " is ambiguous in relation " + source.alias + " for " + context);
          resolved = source.columns.values.get(i);
        }
      }
      return resolved;
    }
  }

  /** Lineage over the provider's current physical columns. */
  /**
   * The lineage oracle over the physical schemas a snapshot captured for the given {@code (db, table)} pairs, so an
   * emitted {@code *} is expanded with the columns the resolution actually saw rather than the live table's.
   */
  static TrinoLineage capturedLineage(CoralCatalog snapshot, String... dbTablePairs) {
    Map<String, List<String>> columns = new HashMap<>();
    for (int i = 0; i < dbTablePairs.length; i += 2) {
      List<String> names = new ArrayList<>();
      for (StructField field : ((StructType) snapshot.getTable(dbTablePairs[i], dbTablePairs[i + 1]).getSchema())
          .getFields()) {
        names.add(field.getName());
      }
      columns.put(FixtureCatalog.key(dbTablePairs[i], dbTablePairs[i + 1]), names);
    }
    return new TrinoLineage(columns);
  }

  static TrinoLineage lineage(FixtureCatalog provider) {
    return new TrinoLineage(provider.physicalColumns());
  }

  private static String implicitName(Expression expression) {
    if (expression instanceof Identifier) {
      return ((Identifier) expression).getValue();
    }
    if (expression instanceof DereferenceExpression) {
      return ((DereferenceExpression) expression).getField().getValue();
    }
    fail("Top-level expression has no output name: " + expression);
    return null;
  }

  /** Lower-cased identifier parts, including the field of each dereference ({@code t.id} yields {@code t, id}). */
  static List<String> identifierValues(Node root) {
    List<String> values = new ArrayList<>();
    for (Node node : allNodes(root)) {
      if (node instanceof Identifier) {
        values.add(((Identifier) node).getValue().toLowerCase(Locale.ROOT));
      } else if (node instanceof DereferenceExpression) {
        values.add(((DereferenceExpression) node).getField().getValue().toLowerCase(Locale.ROOT));
      }
    }
    return values;
  }

  // ---------------------------------------------------------------------------------------------
  // Avro field lists (record identity is intentionally ignored)
  // ---------------------------------------------------------------------------------------------

  /** Field names of a successful inference; a missing schema is a failure, never a vacuous match. */
  static List<String> avroFieldNames(Schema record) {
    assertNotNull(record, "Avro inference returned no schema");
    List<String> names = new ArrayList<>();
    for (Schema.Field field : record.getFields()) {
      names.add(field.name());
    }
    return names;
  }

  /** Compares names, order, types and nullability of the top-level fields; not record name or namespace. */
  static void assertSameAvroFieldLists(Schema actual, Schema expected) {
    assertEquals(avroFieldNames(actual), avroFieldNames(expected), "Avro field names/order differ");
    for (int i = 0; i < expected.getFields().size(); i++) {
      Schema.Field e = expected.getFields().get(i);
      Schema.Field a = actual.getFields().get(i);
      assertEquals(a.schema(), e.schema(), "Avro type/nullability differs for field " + e.name());
    }
  }

  /** {@code name:TYPE:nullable|required} for each top-level field of a successful (non-null) inference. */
  static List<String> avroFieldSignatures(Schema record) {
    assertNotNull(record, "Avro inference returned no schema");
    List<String> signatures = new ArrayList<>();
    for (Schema.Field field : record.getFields()) {
      Schema schema = field.schema();
      if (schema.getType() != Schema.Type.UNION) {
        signatures.add(field.name() + ":" + schema.getType() + ":required");
        continue;
      }
      List<Schema> nonNull = new ArrayList<>();
      for (Schema branch : schema.getTypes()) {
        if (branch.getType() != Schema.Type.NULL) {
          nonNull.add(branch);
        }
      }
      // Only [null, T] is "T:nullable"; any other union renders in full so it cannot match a simple expectation.
      signatures.add(nonNull.size() == 1 && schema.getTypes().size() == 2
          ? field.name() + ":" + nonNull.get(0).getType() + ":nullable" : field.name() + ":" + schema);
    }
    return signatures;
  }

  static Schema.Type avroNonNullType(Schema.Field field) {
    Schema schema = field.schema();
    if (schema.getType() == Schema.Type.UNION) {
      for (Schema branch : schema.getTypes()) {
        if (branch.getType() != Schema.Type.NULL) {
          return branch.getType();
        }
      }
    }
    return schema.getType();
  }

  // ---------------------------------------------------------------------------------------------
  // Failures
  // ---------------------------------------------------------------------------------------------

  interface Action {
    void run() throws Exception;
  }

  /** TestNG 6.4 has no {@code Assert.expectThrows}. */
  static <T extends Throwable> T expectThrows(Class<T> type, Action action) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (type.isInstance(thrown)) {
        return type.cast(thrown);
      }
      throw new AssertionError("Expected " + type.getName() + " but got " + thrown, thrown);
    }
    throw new AssertionError("Expected " + type.getName() + " but nothing was thrown");
  }

  static List<Throwable> causeChain(Throwable throwable) {
    List<Throwable> chain = new ArrayList<>();
    for (Throwable t = throwable; t != null && !chain.contains(t); t = t.getCause()) {
      chain.add(t);
    }
    return chain;
  }

  static boolean chainHas(Throwable throwable, Predicate<Throwable> predicate) {
    for (Throwable t : causeChain(throwable)) {
      if (predicate.test(t)) {
        return true;
      }
    }
    return false;
  }

  static boolean chainHasType(Throwable throwable, Class<? extends Throwable> type) {
    return chainHas(throwable, type::isInstance);
  }

  static String chainMessages(Throwable throwable) {
    StringBuilder messages = new StringBuilder();
    for (Throwable t : causeChain(throwable)) {
      messages.append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
    }
    return messages.toString();
  }

  static void assertChainMentions(Throwable throwable, String text) {
    assertTrue(chainMessages(throwable).toLowerCase(Locale.ROOT).contains(text.toLowerCase(Locale.ROOT)),
        "Expected the failure to identify '" + text + "' but was:\n" + chainMessages(throwable));
  }

  /** Asserts that the given texts appear in the cause-chain messages in order (for example an ordered cycle). */
  static void assertChainMentionsInOrder(Throwable throwable, String... texts) {
    String messages = chainMessages(throwable).toLowerCase(Locale.ROOT);
    boolean found = false;
    for (String line : messages.split("\n")) {
      int from = 0;
      boolean all = true;
      for (String text : texts) {
        int at = line.indexOf(text.toLowerCase(Locale.ROOT), from);
        if (at < 0) {
          all = false;
          break;
        }
        from = at + text.length();
      }
      if (all) {
        found = true;
        break;
      }
    }
    assertTrue(found, "Expected one failure message to list " + String.join(" -> ", texts) + " in order but was:\n"
        + chainMessages(throwable));
  }
}
