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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.apache.avro.Schema;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelShuttleImpl;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.metadata.RelColumnOrigin;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.hadoop.hive.metastore.api.FieldSchema;
import org.apache.hadoop.hive.metastore.api.SerDeInfo;
import org.apache.hadoop.hive.metastore.api.StorageDescriptor;
import org.apache.iceberg.BaseTable;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.TableOperations;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.io.LocationProvider;
import org.apache.iceberg.types.Types;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.HiveTable;
import com.linkedin.coral.common.catalog.IcebergTable;
import com.linkedin.coral.common.catalog.OpenHouseView;
import com.linkedin.coral.common.types.CoralTypeKind;
import com.linkedin.coral.common.types.PrimitiveType;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.common.types.TimestampType;
import com.linkedin.coral.common.types.VarcharType;
import com.linkedin.coral.hive.hive2rel.HiveToRelConverter;
import com.linkedin.coral.schema.avro.RelToAvroSchemaConverter;
import com.linkedin.coral.trino.trino2rel.parsetree.TrinoParserDriver;

import static org.testng.Assert.*;

import coral.shading.io.trino.sql.tree.AliasedRelation;
import coral.shading.io.trino.sql.tree.Cast;
import coral.shading.io.trino.sql.tree.CoalesceExpression;
import coral.shading.io.trino.sql.tree.ComparisonExpression;
import coral.shading.io.trino.sql.tree.DereferenceExpression;
import coral.shading.io.trino.sql.tree.FunctionCall;
import coral.shading.io.trino.sql.tree.Identifier;
import coral.shading.io.trino.sql.tree.JoinOn;
import coral.shading.io.trino.sql.tree.Node;
import coral.shading.io.trino.sql.tree.Query;
import coral.shading.io.trino.sql.tree.QuerySpecification;
import coral.shading.io.trino.sql.tree.SelectItem;
import coral.shading.io.trino.sql.tree.SingleColumn;
import coral.shading.io.trino.sql.tree.Statement;
import coral.shading.io.trino.sql.tree.Table;


/**
 * Small local fixtures for the OpenHouse (OH) native view tests: a plain map-backed {@link CoralCatalog} provider,
 * in-memory Iceberg tables, Spark-authored {@link OpenHouseView}s, and targeted helpers over the observable outputs
 * (Calcite plan, parsed Trino SQL and Avro).
 */
final class OpenHouseViewFixtures {

  private OpenHouseViewFixtures() {
  }

  // ---------------------------------------------------------------------------------------------
  // In-memory Iceberg tables and Coral types
  // ---------------------------------------------------------------------------------------------

  /** A real unpartitioned Iceberg {@link BaseTable} whose metadata is held in memory. */
  static IcebergTable icebergTable(String db, String name, org.apache.iceberg.Schema schema) {
    return new IcebergTable(liveIcebergTable(db, name, schema, PartitionSpec.unpartitioned(), Collections.emptyMap()));
  }

  /**
   * A real Iceberg {@link BaseTable} with the given partition spec over in-memory metadata: Iceberg's own
   * {@code updateSchema()} and {@code updateSpec()} commit a new metadata generation to the same table in place.
   * {@code properties} may set {@code format-version} (v1 keeps a removed partition field as a {@code void} transform).
   */
  static org.apache.iceberg.Table liveIcebergTable(String db, String name, org.apache.iceberg.Schema schema,
      PartitionSpec spec, Map<String, String> properties) {
    TableMetadata metadata =
        TableMetadata.newTableMetadata(schema, spec, "memory://" + db + "/" + name, new HashMap<>(properties));
    return new BaseTable(new InMemoryTableOperations(metadata), db + "." + name);
  }

  private static final class InMemoryTableOperations implements TableOperations {
    private TableMetadata metadata;

    InMemoryTableOperations(TableMetadata metadata) {
      this.metadata = metadata;
    }

    @Override
    public TableMetadata current() {
      return metadata;
    }

    @Override
    public TableMetadata refresh() {
      return metadata;
    }

    @Override
    public void commit(TableMetadata base, TableMetadata updated) {
      if (base != metadata) {
        throw new IllegalStateException("Stale fixture table metadata");
      }
      metadata = updated;
    }

    @Override
    public FileIO io() {
      throw new UnsupportedOperationException("Metadata-only fixture table");
    }

    @Override
    public String metadataFileLocation(String fileName) {
      return "memory://metadata/" + fileName;
    }

    @Override
    public LocationProvider locationProvider() {
      throw new UnsupportedOperationException("Metadata-only fixture table");
    }
  }

  static org.apache.iceberg.Schema eventsSchema() {
    return new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()),
        Types.NestedField.optional(2, "label", Types.StringType.get()),
        Types.NestedField.optional(3, "region", Types.StringType.get()));
  }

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

  static StructField timestampField(String name) {
    return StructField.of(name, TimestampType.of(6, true));
  }

  /** A legacy Hive metastore view with the given expanded text and one stored BIGINT column per name. */
  static HiveTable hiveView(String db, String name, String expandedSql, String... columns) {
    org.apache.hadoop.hive.metastore.api.Table view = new org.apache.hadoop.hive.metastore.api.Table();
    view.setDbName(db);
    view.setTableName(name);
    view.setTableType("VIRTUAL_VIEW");
    view.setViewOriginalText(expandedSql);
    view.setViewExpandedText(expandedSql);
    List<FieldSchema> fieldSchemas = new ArrayList<>();
    for (String column : columns) {
      fieldSchemas.add(new FieldSchema(column, "bigint", null));
    }
    StorageDescriptor sd = new StorageDescriptor();
    sd.setCols(fieldSchemas);
    sd.setSerdeInfo(new SerDeInfo());
    view.setSd(sd);
    view.setPartitionKeys(Collections.emptyList());
    view.setParameters(new HashMap<>());
    return new HiveTable(view);
  }

  /** A Spark-authored view whose recorded default database is its own database. */
  static OpenHouseView.Builder sparkView(String db, String name, String sql, StructType storedSchema) {
    return OpenHouseView.builder(db, name).sql(sql).dialect("spark").schema(storedSchema)
        .defaultNamespace(Collections.singletonList(db));
  }

  // ---------------------------------------------------------------------------------------------
  // Provider
  // ---------------------------------------------------------------------------------------------

  /** A plain OH-like provider: tables and views by (database, name), case-insensitively, as supplied. */
  static final class FixtureCatalog implements CoralCatalog {
    private final Map<String, CoralTable> tables = new HashMap<>();
    private final Set<String> namespaces = new TreeSet<>();

    FixtureCatalog put(String db, String name, CoralTable table) {
      tables.put(key(db, name), table);
      namespaces.add(db.toLowerCase(Locale.ROOT));
      return this;
    }

    @Override
    public CoralTable getTable(String namespace, String tableName) {
      return tables.get(key(namespace, tableName));
    }

    @Override
    public boolean namespaceExists(String namespace) {
      return namespaces.contains(namespace.toLowerCase(Locale.ROOT));
    }

    @Override
    public List<String> getAllTables(String namespace) {
      String prefix = namespace.toLowerCase(Locale.ROOT) + "\u0000";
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
      return new ArrayList<>(namespaces);
    }

    private static String key(String db, String name) {
      return db.toLowerCase(Locale.ROOT) + "\u0000" + name.toLowerCase(Locale.ROOT);
    }
  }

  /**
   * Physical tables {@code tracking.events(id, label, region)} and {@code lookup.labels(label_id, name)}. Decoys with
   * the same shapes are {@code reports.events}, {@code default.events}, {@code sub.events} and {@code default.child};
   * reading any of them from {@code reports.root} is a scoping bug.
   *
   * <p>Views: {@code reports.root} (default database {@code reports}) reads unqualified {@code child} through a CTE
   * named {@code events}; {@code reports.child} records default database {@code tracking}, reads unqualified
   * {@code events} and explicit {@code lookup.labels}.
   */
  static FixtureCatalog standardProvider() {
    FixtureCatalog provider = new FixtureCatalog();
    provider.put("tracking", "events", icebergTable("tracking", "events", eventsSchema()));
    provider.put("lookup", "labels",
        icebergTable("lookup", "labels",
            new org.apache.iceberg.Schema(Types.NestedField.optional(1, "label_id", Types.LongType.get()),
                Types.NestedField.optional(2, "name", Types.StringType.get()))));
    provider.put("reports", "events", icebergTable("reports", "events", eventsSchema()));
    provider.put("default", "events", icebergTable("default", "events", eventsSchema()));
    provider.put("sub", "events", icebergTable("sub", "events", eventsSchema()));
    provider.put("default", "child",
        icebergTable("default", "child",
            new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()),
                Types.NestedField.optional(2, "label", Types.StringType.get()),
                Types.NestedField.optional(3, "label_name", Types.StringType.get()))));

    provider.put("reports", "root",
        sparkView("reports", "root",
            "WITH events AS (SELECT id, label, label_name FROM child WHERE id > 10) "
                + "SELECT events.id, concat(events.label, events.id) AS tag, events.label_name FROM events",
            struct(bigintField("id"), stringField("tag"), stringField("label_name"))).build());
    provider.put("reports", "child",
        OpenHouseView.builder("reports", "child")
            .sql("SELECT e.id, nvl(e.label, 'none') AS label, l.name AS label_name "
                + "FROM events e LEFT JOIN lookup.labels l ON e.id = l.label_id WHERE e.region = 'us'")
            .dialect("spark").schema(struct(bigintField("id"), stringField("label"), stringField("label_name")))
            .defaultNamespace(Collections.singletonList("tracking")).build());
    return provider;
  }

  // ---------------------------------------------------------------------------------------------
  // The caller flow and plan inspection
  // ---------------------------------------------------------------------------------------------

  /** One expansion, then Trino SQL and Avro from the same plan and catalog. */
  static final class Resolution {
    final RelNode rel;
    final String trinoSql;
    final Statement trino;
    final Schema avro;

    Resolution(RelNode rel, String trinoSql, Schema avro) {
      this.rel = rel;
      this.trinoSql = trinoSql;
      this.trino = TrinoParserDriver.parse(trinoSql);
      this.avro = avro;
    }
  }

  static Resolution resolve(CoralCatalog catalog, String db, String view) {
    RelNode rel = new HiveToRelConverter(catalog).convertView(db, view);
    return new Resolution(rel, new RelToTrinoConverter(catalog).convert(rel),
        new RelToAvroSchemaConverter(catalog).convert(rel, false, false));
  }

  /** The {@code db.table} of every scan, sorted. */
  static List<String> scannedTables(RelNode rel) {
    List<String> scans = new ArrayList<>();
    rel.accept(new RelShuttleImpl() {
      @Override
      public RelNode visit(TableScan scan) {
        scans.add(qualifiedTable(scan.getTable().getQualifiedName()));
        return scan;
      }
    });
    Collections.sort(scans);
    return scans;
  }

  /** Every scan as {@code db.table[its full row]}, sorted. */
  static List<String> scanRows(RelNode rel) {
    List<String> scans = new ArrayList<>();
    rel.accept(new RelShuttleImpl() {
      @Override
      public RelNode visit(TableScan scan) {
        scans.add(qualifiedTable(scan.getTable().getQualifiedName()) + scan.getRowType().getFieldNames());
        return scan;
      }
    });
    Collections.sort(scans);
    return scans;
  }

  private static String qualifiedTable(List<String> qualifiedName) {
    assertTrue(qualifiedName.size() >= 2, "Unexpected table name " + qualifiedName);
    return String.join(".", qualifiedName.subList(qualifiedName.size() - 2, qualifiedName.size()))
        .toLowerCase(Locale.ROOT);
  }

  /** Physical {@code db.table.column} origins of one field of {@code rel}. */
  static Set<String> columnOrigins(RelNode rel, int field) {
    Set<RelColumnOrigin> origins = RelMetadataQuery.instance().getColumnOrigins(rel, field);
    assertNotNull(origins, "Unknown origin of field " + field + " in\n" + RelOptUtil.toString(rel));
    Set<String> names = new TreeSet<>();
    for (RelColumnOrigin origin : origins) {
      names.add(qualifiedTable(origin.getOriginTable().getQualifiedName()) + "." + origin.getOriginTable().getRowType()
          .getFieldNames().get(origin.getOriginColumnOrdinal()).toLowerCase(Locale.ROOT));
    }
    return names;
  }

  /** Origins of every output field, in order. */
  static List<Set<String>> outputOrigins(RelNode rel) {
    List<Set<String>> origins = new ArrayList<>();
    for (int i = 0; i < rel.getRowType().getFieldCount(); i++) {
      origins.add(columnOrigins(rel, i));
    }
    return origins;
  }

  /** Every node of the plan, parents first. */
  private static List<RelNode> allRels(RelNode rel) {
    List<RelNode> rels = new ArrayList<>();
    rels.add(rel);
    for (RelNode input : rel.getInputs()) {
      rels.addAll(allRels(input));
    }
    return rels;
  }

  /**
   * Every join in the plan as {@code TYPE origins = origins}: its condition must be one binary equality of two column
   * references (operands sorted), so a different comparison or a constant condition cannot match.
   */
  static List<String> joins(RelNode rel) {
    List<String> joins = new ArrayList<>();
    for (RelNode node : allRels(rel)) {
      if (node instanceof Join) {
        Join join = (Join) node;
        RexNode condition = join.getCondition();
        assertTrue(condition.getKind() == SqlKind.EQUALS && ((RexCall) condition).getOperands().size() == 2,
            "Expected one equality join condition: " + condition);
        List<String> keys = new ArrayList<>();
        for (RexNode operand : ((RexCall) condition).getOperands()) {
          assertTrue(operand instanceof RexInputRef, "Expected a column reference: " + condition);
          keys.add(columnOrigins(join, ((RexInputRef) operand).getIndex()).toString());
        }
        Collections.sort(keys);
        joins.add(join.getJoinType() + " " + keys.get(0) + " = " + keys.get(1));
      }
    }
    return joins;
  }

  /**
   * Every filter conjunct of the plan of the shape {@code column op literal}, as {@code origin op value}, sorted. Any
   * other conjunct shape fails, so a filter cannot be silently ignored.
   */
  static List<String> filterConjuncts(RelNode rel) {
    List<String> conjuncts = new ArrayList<>();
    for (RelNode node : allRels(rel)) {
      if (node instanceof Filter) {
        Filter filter = (Filter) node;
        for (RexNode conjunct : RelOptUtil.conjunctions(filter.getCondition())) {
          assertTrue(conjunct instanceof RexCall && ((RexCall) conjunct).getOperands().size() == 2,
              "Unsupported filter " + conjunct);
          RexCall call = (RexCall) conjunct;
          RexNode left = call.getOperands().get(0);
          RexNode right = call.getOperands().get(1);
          assertTrue(left instanceof RexInputRef && right instanceof RexLiteral, "Unsupported filter " + conjunct);
          conjuncts.add(columnOrigins(filter.getInput(), ((RexInputRef) left).getIndex()) + " "
              + call.getOperator().getName() + " " + ((RexLiteral) right).getValue2());
        }
      }
    }
    Collections.sort(conjuncts);
    return conjuncts;
  }

  static List<SqlTypeName> relTypes(RelNode rel) {
    List<SqlTypeName> types = new ArrayList<>();
    for (RelDataTypeField field : rel.getRowType().getFieldList()) {
      types.add(field.getType().getSqlTypeName());
    }
    return types;
  }

  // ---------------------------------------------------------------------------------------------
  // Parsed Trino SQL
  // ---------------------------------------------------------------------------------------------

  static <T extends Node> List<T> nodesOfType(Node root, Class<T> type) {
    List<T> result = new ArrayList<>();
    if (type.isInstance(root)) {
      result.add(type.cast(root));
    }
    for (Node child : root.getChildren()) {
      result.addAll(nodesOfType(child, type));
    }
    return result;
  }

  /** Physical relation names referenced by the Trino SQL, each as its parts joined with '.', sorted. */
  static List<String> trinoTableNames(Node statement) {
    List<String> names = new ArrayList<>();
    for (Table table : nodesOfType(statement, Table.class)) {
      assertEquals(table.getName().getParts().size(), 2, "Expected a two-part Trino name: " + table.getName());
      names.add(String.join(".", table.getName().getParts()));
    }
    Collections.sort(names);
    return names;
  }

  /** Function names in the Trino SQL; Trino parses {@code coalesce} as its own node, reported as {@code coalesce}. */
  static Set<String> trinoFunctionNames(Statement statement) {
    Set<String> names = new TreeSet<>();
    for (FunctionCall call : nodesOfType(statement, FunctionCall.class)) {
      names.add(call.getName().toString().toLowerCase(Locale.ROOT));
    }
    if (!nodesOfType(statement, CoalesceExpression.class).isEmpty()) {
      names.add("coalesce");
    }
    return names;
  }

  /** Output column names of the top-level select, which must be explicit. */
  static List<String> topLevelOutputNames(Statement statement) {
    assertTrue(statement instanceof Query, "Expected a query: " + statement);
    Node body = ((Query) statement).getQueryBody();
    assertTrue(body instanceof QuerySpecification, "Expected a plain query specification: " + body);
    List<String> names = new ArrayList<>();
    for (SelectItem item : ((QuerySpecification) body).getSelect().getSelectItems()) {
      assertTrue(item instanceof SingleColumn, "Top-level select must be explicit: " + statement);
      SingleColumn column = (SingleColumn) item;
      if (column.getAlias().isPresent()) {
        names.add(column.getAlias().get().getValue());
      } else if (column.getExpression() instanceof DereferenceExpression) {
        names.add(((DereferenceExpression) column.getExpression()).getField().getValue());
      } else {
        assertTrue(column.getExpression() instanceof Identifier, "Unnamed output in " + statement);
        names.add(((Identifier) column.getExpression()).getValue());
      }
    }
    return names;
  }

  /**
   * Every top-level output of a Trino query over one physical table as {@code name=db.table.column}: each output must be
   * a plain column of that table, referenced bare or through a qualifier visible in the FROM scope, and must exist in
   * the table's current schema in {@code catalog}.
   */
  static List<String> trinoSingleTableOutputs(Statement statement, CoralCatalog catalog) {
    QuerySpecification query = (QuerySpecification) ((Query) statement).getQueryBody();
    VisibleTable relation = singleTable(query, catalog);
    List<String> names = topLevelOutputNames(statement);
    List<String> outputs = new ArrayList<>();
    for (int i = 0; i < names.size(); i++) {
      Node expression = ((SingleColumn) query.getSelect().getSelectItems().get(i)).getExpression();
      outputs.add(names.get(i) + "=" + relation.column(expression));
    }
    return outputs;
  }

  /** The WHERE of a Trino query over one physical table as {@code db.table.column op literal}, or none. */
  static List<String> trinoSingleTableWhere(Statement statement, CoralCatalog catalog) {
    QuerySpecification query = (QuerySpecification) ((Query) statement).getQueryBody();
    VisibleTable relation = singleTable(query, catalog);
    if (!query.getWhere().isPresent()) {
      return Collections.emptyList();
    }
    Node where = query.getWhere().get();
    assertTrue(where instanceof ComparisonExpression, "Expected one comparison: " + where);
    ComparisonExpression comparison = (ComparisonExpression) where;
    return Collections.singletonList(relation.column(comparison.getLeft()) + " " + comparison.getOperator().getValue()
        + " " + comparison.getRight());
  }

  /**
   * The single FROM relation, a two-part physical table. With an alias only the alias qualifies its columns (the
   * table's own name is hidden); without one, the table name or {@code db.table} does. A column-alias list renames the
   * columns, which these readers do not model, so it fails.
   */
  private static VisibleTable singleTable(QuerySpecification query, CoralCatalog catalog) {
    assertTrue(query.getFrom().isPresent(), "Expected a FROM: " + query);
    Node from = query.getFrom().get();
    Set<List<String>> qualifiers = new HashSet<>();
    if (from instanceof AliasedRelation) {
      AliasedRelation aliased = (AliasedRelation) from;
      assertTrue(aliased.getColumnNames() == null || aliased.getColumnNames().isEmpty(),
          "Column-alias lists are not supported: " + query);
      qualifiers.add(Collections.singletonList(canonical(aliased.getAlias())));
      from = aliased.getRelation();
    }
    assertTrue(from instanceof Table, "Expected one physical table: " + query);
    List<String> parts = ((Table) from).getName().getParts();
    assertEquals(parts.size(), 2, "Expected a two-part Trino name: " + parts);
    String db = parts.get(0).toLowerCase(Locale.ROOT);
    String name = parts.get(1).toLowerCase(Locale.ROOT);
    if (qualifiers.isEmpty()) {
      qualifiers.add(Collections.singletonList(name));
      qualifiers.add(Arrays.asList(db, name));
    }
    CoralTable table = catalog.getTable(db, name);
    assertNotNull(table, "Unknown Trino table " + db + "." + name);
    Set<String> columns = new HashSet<>();
    for (StructField field : ((StructType) table.getSchema()).getFields()) {
      columns.add(field.getName().toLowerCase(Locale.ROOT));
    }
    return new VisibleTable(db + "." + name, qualifiers, columns);
  }

  private static String canonical(Identifier identifier) {
    return identifier.getValue().toLowerCase(Locale.ROOT);
  }

  private static final class VisibleTable {
    private final String table;
    private final Set<List<String>> qualifiers;
    private final Set<String> columns;

    VisibleTable(String table, Set<List<String>> qualifiers, Set<String> columns) {
      this.table = table;
      this.qualifiers = qualifiers;
      this.columns = columns;
    }

    /** The {@code db.table.column} a bare or visibly qualified column reference denotes. */
    String column(Node expression) {
      List<String> qualifier = new ArrayList<>();
      Node column = expression;
      if (expression instanceof DereferenceExpression) {
        column = ((DereferenceExpression) expression).getField();
        for (Node base = ((DereferenceExpression) expression).getBase();; base =
            ((DereferenceExpression) base).getBase()) {
          if (base instanceof Identifier) {
            qualifier.add(0, canonical((Identifier) base));
            break;
          }
          assertTrue(base instanceof DereferenceExpression, "Expected a column reference: " + expression);
          qualifier.add(0, canonical(((DereferenceExpression) base).getField()));
        }
        assertTrue(qualifiers.contains(qualifier),
            "Qualifier " + qualifier + " of " + expression + " is not visible; visible: " + qualifiers);
      }
      assertTrue(column instanceof Identifier, "Expected a plain column: " + expression);
      String name = canonical((Identifier) column);
      assertTrue(columns.contains(name), "No column " + name + " in " + table + " for " + expression);
      return table + "." + name;
    }
  }

  /**
   * The single Trino join as {@code TYPE left right ON a = b}: each side must be one aliased physical table, and the
   * criterion one {@code =} of two {@code alias.column} references, rendered as {@code db.table.column} (sorted).
   */
  static String trinoJoin(Statement statement) {
    List<coral.shading.io.trino.sql.tree.Join> joins =
        nodesOfType(statement, coral.shading.io.trino.sql.tree.Join.class);
    assertEquals(joins.size(), 1, statement.toString());
    coral.shading.io.trino.sql.tree.Join join = joins.get(0);
    Map<String, String> aliases = new HashMap<>();
    aliases.putAll(aliasedTable(join.getLeft()));
    aliases.putAll(aliasedTable(join.getRight()));
    assertTrue(join.getCriteria().isPresent() && join.getCriteria().get() instanceof JoinOn, "Expected JOIN ON");
    Node criterion = ((JoinOn) join.getCriteria().get()).getExpression();
    assertTrue(
        criterion instanceof ComparisonExpression
            && ((ComparisonExpression) criterion).getOperator() == ComparisonExpression.Operator.EQUAL,
        "Expected one equality: " + criterion);
    List<String> keys = new ArrayList<>();
    for (Node operand : Arrays.asList(((ComparisonExpression) criterion).getLeft(),
        ((ComparisonExpression) criterion).getRight())) {
      assertTrue(
          operand instanceof DereferenceExpression && ((DereferenceExpression) operand).getBase() instanceof Identifier,
          "Expected alias.column: " + operand);
      DereferenceExpression reference = (DereferenceExpression) operand;
      String table = aliases.get(((Identifier) reference.getBase()).getValue());
      assertNotNull(table, "Unknown join alias in " + criterion);
      keys.add(table + "." + reference.getField().getValue());
    }
    Collections.sort(keys);
    return join.getType() + " " + trinoTableNames(join.getLeft()) + " " + trinoTableNames(join.getRight()) + " ON "
        + keys.get(0) + " = " + keys.get(1);
  }

  private static Map<String, String> aliasedTable(Node relation) {
    assertTrue(relation instanceof AliasedRelation && ((AliasedRelation) relation).getRelation() instanceof Table,
        "Expected an aliased physical table: " + relation);
    AliasedRelation aliased = (AliasedRelation) relation;
    return Collections.singletonMap(aliased.getAlias().getValue(),
        String.join(".", ((Table) aliased.getRelation()).getName().getParts()));
  }

  /**
   * Every {@code concat} call of the Trino SQL with its arguments: a column as its name and a cast as
   * {@code cast(column as type)} with the type's length dropped, for example {@code concat(label, cast(id as varchar))}.
   */
  static List<String> trinoConcatCalls(Statement statement) {
    List<String> calls = new ArrayList<>();
    for (FunctionCall call : nodesOfType(statement, FunctionCall.class)) {
      if (call.getName().toString().equalsIgnoreCase("concat")) {
        List<String> arguments = new ArrayList<>();
        for (Node argument : call.getArguments()) {
          arguments.add(columnOrCast(argument));
        }
        calls.add("concat(" + String.join(", ", arguments) + ")");
      }
    }
    return calls;
  }

  private static String columnOrCast(Node expression) {
    if (expression instanceof DereferenceExpression) {
      return ((DereferenceExpression) expression).getField().getValue();
    }
    if (expression instanceof Identifier) {
      return ((Identifier) expression).getValue();
    }
    assertTrue(expression instanceof Cast, "Unsupported concat argument " + expression);
    Cast cast = (Cast) expression;
    return "cast(" + columnOrCast(cast.getExpression()) + " as "
        + cast.getType().toString().toLowerCase(Locale.ROOT).replaceAll("\\(.*\\)", "") + ")";
  }

  // ---------------------------------------------------------------------------------------------
  // Avro field lists (record identity is intentionally ignored)
  // ---------------------------------------------------------------------------------------------

  static List<String> avroFieldNames(Schema record) {
    assertNotNull(record, "Avro inference returned no schema");
    List<String> names = new ArrayList<>();
    for (Schema.Field field : record.getFields()) {
      names.add(field.name());
    }
    return names;
  }

  static Map<String, Schema> avroFieldSchemas(Schema record) {
    Map<String, Schema> fields = new LinkedHashMap<>();
    for (Schema.Field field : record.getFields()) {
      fields.put(field.name(), field.schema());
    }
    return fields;
  }

  /** Names, order, types and nullability of the top-level fields; not record name or namespace. */
  static void assertSameAvroFieldLists(Schema actual, Schema expected) {
    assertEquals(avroFieldSchemas(actual), avroFieldSchemas(expected));
    assertEquals(avroFieldNames(actual), avroFieldNames(expected));
  }

  // ---------------------------------------------------------------------------------------------
  // Failures
  // ---------------------------------------------------------------------------------------------

  interface Action {
    void run() throws Exception;
  }

  static <T extends Throwable> T expectThrows(Class<T> type, Action action) {
    try {
      action.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        return type.cast(t);
      }
      throw new AssertionError("Expected " + type.getName() + " but got " + t, t);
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

  static String chainMessages(Throwable throwable) {
    StringBuilder messages = new StringBuilder();
    for (Throwable t : causeChain(throwable)) {
      messages.append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
    }
    return messages.toString();
  }

  /** Whether one message of the cause chain matches {@code regex} (class names never count). */
  static boolean anyMessageMatches(Throwable throwable, String regex) {
    java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(regex);
    for (Throwable t : causeChain(throwable)) {
      if (t.getMessage() != null && pattern.matcher(t.getMessage()).find()) {
        return true;
      }
    }
    return false;
  }
}
