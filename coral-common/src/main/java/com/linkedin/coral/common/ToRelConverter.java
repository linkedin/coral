/**
 * Copyright 2017-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.Supplier;

import javax.annotation.Nonnull;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.config.CalciteConnectionConfigImpl;
import org.apache.calcite.config.CalciteConnectionProperty;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.jdbc.Driver;
import org.apache.calcite.plan.RelTraitDef;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.validate.SqlNameMatchers;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql2rel.SqlRexConvertletTable;
import org.apache.calcite.sql2rel.SqlToRelConverter;
import org.apache.calcite.tools.FrameworkConfig;
import org.apache.calcite.tools.Frameworks;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.tools.RelBuilder;
import org.apache.calcite.util.Util;

import com.linkedin.coral.com.google.common.annotations.VisibleForTesting;
import com.linkedin.coral.common.catalog.CapturedIcebergTable;
import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralView;
import com.linkedin.coral.common.catalog.HiveTable;
import com.linkedin.coral.common.catalog.IcebergHiveTableConverter;
import com.linkedin.coral.common.catalog.IcebergTable;

import static com.google.common.base.Preconditions.checkNotNull;


/**
 * Public class to convert SQL dialects to Calcite relational algebra.
 * This class should serve as the main entry point for clients to convert
 * SQL queries.
 *
 * Supports both {@link com.linkedin.coral.common.catalog.CoralCatalog} (for unified
 * multi-format access to Hive/Iceberg tables) and {@link HiveMetastoreClient}
 * (for backward compatibility with Hive-only workflows).
 */
public abstract class ToRelConverter {

  static {
    // Turn off Rel simplification for every RelBuilder. Register the stateless hook once: registering it per
    // converter instance would add a handler per instance that is never removed.
    Hook.REL_BUILDER_SIMPLIFY.add(Hook.propertyJ(false));
  }

  private final CoralCatalog coralCatalog;
  private final boolean nativeViewsEnabled;
  // Views being expanded, innermost first. Scopes unqualified names and detects dependency cycles.
  private final Deque<NativeViewFrame> nativeViewFrames = new ArrayDeque<>();
  private final HiveMetastoreClient msc;
  private final FrameworkConfig config;
  private final SqlRexConvertletTable convertletTable = getConvertletTable();
  private CalciteCatalogReader catalogReader;
  private RelBuilder relBuilder;

  protected abstract SqlRexConvertletTable getConvertletTable();

  protected abstract SqlValidator getSqlValidator();

  protected abstract SqlOperatorTable getOperatorTable();

  protected abstract SqlToRelConverter getSqlToRelConverter();

  protected abstract SqlNode toSqlNode(String sql, org.apache.hadoop.hive.metastore.api.Table hiveView);

  /**
   * Constructor for backward compatibility with HiveMetastoreClient.
   * @deprecated Use {@link #ToRelConverter(CoralCatalog)} instead.
   * @param hiveMetastoreClient Hive metastore client
   */
  @Deprecated
  protected ToRelConverter(@Nonnull HiveMetastoreClient hiveMetastoreClient) {
    checkNotNull(hiveMetastoreClient);
    this.msc = hiveMetastoreClient;
    this.coralCatalog = null;
    this.nativeViewsEnabled = false;
    SchemaPlus schemaPlus = Frameworks.createRootSchema(false);
    schemaPlus.add(HiveSchema.ROOT_SCHEMA, new HiveSchema(hiveMetastoreClient));
    // this is to ensure that jdbc:calcite driver is correctly registered
    // before initializing framework (which needs it)
    // We don't want each engine to register the driver. It may not also load correctly
    // if the service uses its own service loader (see Trino)
    new Driver();
    config = Frameworks.newConfigBuilder().convertletTable(convertletTable).defaultSchema(schemaPlus)
        .typeSystem(new HiveTypeSystem()).traitDefs((List<RelTraitDef>) null).operatorTable(getOperatorTable())
        .programs(Programs.ofRules(Programs.RULE_SET)).build();
  }

  /**
   * Constructor accepting CoralCatalog for unified catalog access.
   *
   * <p>This constructor uses the modern {@link CoralRootSchema} adapter for CoralCatalog integration,
   * which supports multiple table formats (Hive, Iceberg, etc.) through the unified catalog interface.
   *
   * @param coralCatalog Coral catalog providing access to table metadata
   */
  protected ToRelConverter(@Nonnull CoralCatalog coralCatalog) {
    checkNotNull(coralCatalog);
    this.coralCatalog = coralCatalog;
    this.nativeViewsEnabled = coralCatalog.resolutionSnapshot().isPresent();
    this.msc = null;
    SchemaPlus schemaPlus = Frameworks.createRootSchema(false);
    schemaPlus.add(CoralRootSchema.ROOT_SCHEMA, new CoralRootSchema(coralCatalog));
    // this is to ensure that jdbc:calcite driver is correctly registered
    // before initializing framework (which needs it)
    // We don't want each engine to register the driver. It may not also load correctly
    // if the service uses its own service loader (see Trino)
    new Driver();
    config = Frameworks.newConfigBuilder().convertletTable(convertletTable).defaultSchema(schemaPlus)
        .typeSystem(new HiveTypeSystem()).traitDefs((List<RelTraitDef>) null).operatorTable(getOperatorTable())
        .programs(Programs.ofRules(Programs.RULE_SET)).build();

  }

  protected ToRelConverter(Map<String, Map<String, List<String>>> localMetaStore) {
    this.coralCatalog = null;
    this.nativeViewsEnabled = false;
    this.msc = null;
    SchemaPlus schemaPlus = Frameworks.createRootSchema(false);
    schemaPlus.add(HiveSchema.ROOT_SCHEMA, new LocalMetastoreHiveSchema(localMetaStore));
    // this is to ensure that jdbc:calcite driver is correctly registered
    // before initializing framework (which needs it)
    // We don't want each engine to register the driver. It may not also load correctly
    // if the service uses its own service loader (see Trino)
    new Driver();
    config = Frameworks.newConfigBuilder().convertletTable(convertletTable).defaultSchema(schemaPlus)
        .typeSystem(new HiveTypeSystem()).traitDefs((List<RelTraitDef>) null).operatorTable(getOperatorTable())
        .programs(Programs.ofRules(Programs.RULE_SET)).build();

  }

  /**
   * Converts input Hive SQL query to Calcite {@link RelNode}.
   *
   * This method resolves all the database, table and field names using the catalog
   * information provided by hive configuration during initialization. The input
   * sql parameter should not refer to dali functions since those can not be resolved.
   * The sql can, however, refer to dali views whose definitions include dali functions.
   *
   * @param sql Hive sql string to convert to Calcite RelNode
   * @return Calcite RelNode representation of input hive sql
   */
  public RelNode convertSql(String sql) {
    return toRel(toSqlNode(sql));
  }

  /**
   * Similar to {@link #convertSql(String)} but converts hive view definition stored
   * in the hive metastore to corresponding {@link RelNode} implementation.
   * This sets up the initial context for resolving Dali function names using table parameters.
   * @param hiveDbName hive database name
   * @param hiveViewName hive view name whose definition to convert.  Table name is allowed.
   * @return Calcite {@link RelNode} representation of hive view definition
   */
  public RelNode convertView(String hiveDbName, String hiveViewName) {
    if (coralCatalog == null) {
      return toRel(processView(hiveDbName, hiveViewName));
    }
    CoralTable coralTable = lookupCoralTable(hiveDbName, hiveViewName);
    if (coralTable instanceof CoralView) {
      return expandNativeView(requireNativeViewsEnabled((CoralView) coralTable)).rel;
    }
    return toRel(processCoralTable(hiveDbName, hiveViewName, coralTable));
  }

  // TODO change back to protected once the relevant tests move to the common package
  @VisibleForTesting
  public SqlNode toSqlNode(String sql) {
    return toSqlNode(sql, null);
  }

  /**
   * Creates a parse tree for a table/view using either CoralCatalog or HiveMetastoreClient.
   * Dispatches to the appropriate method based on which catalog source was provided during initialization.
   * 
   * @param dbName database name
   * @param tableName table/view name
   * @return Calcite SqlNode representing the parse tree
   */
  @VisibleForTesting
  public SqlNode processView(String dbName, String tableName) {
    if (coralCatalog != null) {
      return processViewWithCoralCatalog(dbName, tableName);
    } else if (msc != null) {
      return processViewWithMsc(dbName, tableName);
    } else {
      throw new RuntimeException("Cannot process view without catalog or msc: " + dbName + "." + tableName);
    }
  }

  /**
   * Processes a table/view using CoralCatalog (supports Hive and Iceberg tables).
   */
  private SqlNode processViewWithCoralCatalog(String dbName, String tableName) {
    return processCoralTable(dbName, tableName, lookupCoralTable(dbName, tableName));
  }

  /**
   * Looks the table/view up in the {@link CoralCatalog} this converter was created with.
   *
   * @throws RuntimeException if the catalog does not have it
   */
  protected final CoralTable lookupCoralTable(String dbName, String tableName) {
    CoralTable coralTable = coralCatalog.getTable(dbName, tableName);
    if (coralTable == null) {
      throw new RuntimeException("Table/view not found: " + dbName + "." + tableName);
    }
    return coralTable;
  }

  /**
   * Creates the parse tree for an already looked up table/view. A catalog-native view is only parsed here; its
   * published columns are produced by {@link #expandNativeView(CoralView)}.
   */
  protected final SqlNode processCoralTable(String dbName, String tableName, CoralTable coralTable) {
    String stringViewExpandedText;
    org.apache.hadoop.hive.metastore.api.Table table;

    if (coralTable instanceof CapturedIcebergTable) {
      // Metadata-only physical table captured by a snapshot: no live table and no Hive UDF context.
      return toSqlNode("SELECT * FROM " + dbName + "." + tableName, null);
    } else if (coralTable instanceof CoralView) {
      CoralView view = requireNativeViewsEnabled((CoralView) coralTable);
      return toSqlNode(view.getSql(), null);
    } else if (coralTable instanceof HiveTable) {
      // Hive coral table: can be TABLE or VIEW
      HiveTable hiveTable = (HiveTable) coralTable;
      table = hiveTable.getHiveTable();

      if (table.getTableType().equals("VIRTUAL_VIEW")) {
        // It's a view - use expanded view text
        stringViewExpandedText = table.getViewExpandedText();
      } else {
        // It's a Hive table
        stringViewExpandedText = "SELECT * FROM " + dbName + "." + tableName;
      }
    } else if (coralTable instanceof IcebergTable) {
      // Iceberg coral table: always a table (Iceberg doesn't have views)
      IcebergTable icebergTable = (IcebergTable) coralTable;

      // Convert Iceberg coral table to minimal Hive Table for backward compatibility
      // This is needed because downstream code (ParseTreeBuilder, HiveFunctionResolver)
      // expects a Hive Table object for Dali UDF resolution
      // In the future: As part of <a href="https://github.com/linkedin/coral/issues/575">issue #575</a>,
      // this conversion will no longer be needed and should be removed
      table = IcebergHiveTableConverter.toHiveTable(icebergTable);
      stringViewExpandedText = "SELECT * FROM " + dbName + "." + tableName;
    } else {
      throw new RuntimeException("Unsupported coral table type for: " + dbName + "." + tableName);
    }

    return toSqlNode(stringViewExpandedText, table);
  }

  /**
   * Rejects a catalog-native view unless the converter's catalog opted in to resolving it through a
   * {@link com.linkedin.coral.common.catalog.CoralCatalogSnapshot}.
   */
  private CoralView requireNativeViewsEnabled(CoralView view) {
    if (!nativeViewsEnabled) {
      throw new IllegalStateException(nativeViewRequiresSnapshotMessage(view.name()));
    }
    return view;
  }

  static String nativeViewRequiresSnapshotMessage(String viewName) {
    return "Cannot resolve the catalog-native view " + viewName + " without a CoralCatalogSnapshot: "
        + "open one with CoralCatalogSnapshot.open(catalog) and pass it to the converter";
  }

  /**
   * Processes a table/view using HiveMetastoreClient (backward compatible, Hive-only path).
   */
  private SqlNode processViewWithMsc(String dbName, String tableName) {
    org.apache.hadoop.hive.metastore.api.Table hiveTable = msc.getTable(dbName, tableName);
    if (hiveTable == null) {
      throw new RuntimeException("Table/view not found: " + dbName + "." + tableName);
    }

    String stringViewExpandedText;
    if (hiveTable.getTableType().equals("VIRTUAL_VIEW")) {
      // It's a view - use expanded view text
      stringViewExpandedText = hiveTable.getViewExpandedText();
    } else {
      // It's a Hive table
      stringViewExpandedText = "SELECT * FROM " + dbName + "." + tableName;
    }

    return toSqlNode(stringViewExpandedText, hiveTable);
  }

  @VisibleForTesting
  protected RelNode toRel(SqlNode sqlNode) {
    RelRoot root = getSqlToRelConverter().convertQuery(sqlNode, true, true);
    return root.rel;
  }

  /**
   * Gets {@link RelBuilder} object for generating relational algebra.
   *
   * @return the rel builder
   */
  protected RelBuilder getRelBuilder() {
    // Rel simplification is turned off by the hook registered in this class's static initializer. Rel
    // simplification can statically interpret boolean conditions in OR, AND, CASE clauses and simplify those.
    // This has two problems:
    // 1. Our type system is not perfect replication of Hive so this can be incorrect
    // 2. Converted expression is harder to validate for correctness(because it appears different from input)
    if (relBuilder == null) {
      relBuilder = HiveRelBuilder.create(config);
    }
    return relBuilder;
  }

  /**
   * This class allows CalciteCatalogReader to have multiple schemaPaths, for example:
   * ["hive", "default"], ["hive"], and []
   */
  static class MultiSchemaPathCalciteCatalogReader extends CalciteCatalogReader {

    // Schema paths of the catalog-native view being expanded, or null outside any such view.
    private final Supplier<List<List<String>>> activeSchemaPaths;

    public MultiSchemaPathCalciteCatalogReader(CalciteSchema rootSchema, List<List<String>> schemaPathList,
        RelDataTypeFactory typeFactory, CalciteConnectionConfig config) {
      this(rootSchema, schemaPathList, typeFactory, config, () -> null);
    }

    MultiSchemaPathCalciteCatalogReader(CalciteSchema rootSchema, List<List<String>> schemaPathList,
        RelDataTypeFactory typeFactory, CalciteConnectionConfig config,
        Supplier<List<List<String>>> activeSchemaPaths) {
      super(rootSchema, SqlNameMatchers.withCaseSensitive(config != null && config.caseSensitive()),
          Util.immutableCopy(schemaPathList), typeFactory, config);
      this.activeSchemaPaths = activeSchemaPaths;
    }

    @Override
    public List<List<String>> getSchemaPaths() {
      List<List<String>> active = activeSchemaPaths.get();
      return active != null ? active : super.getSchemaPaths();
    }
  }

  /**
   * Gets calcite catalog reader.
   *
   * @return the calcite catalog reader
   */
  protected CalciteCatalogReader getCalciteCatalogReader() {
    CalciteConnectionConfig connectionConfig;
    if (config.getContext() != null) {
      connectionConfig = config.getContext().unwrap(CalciteConnectionConfig.class);
    } else {
      Properties properties = new Properties();
      properties.setProperty(CalciteConnectionProperty.CASE_SENSITIVE.camelName(), String.valueOf(false));
      connectionConfig = new CalciteConnectionConfigImpl(properties);
    }
    if (catalogReader == null) {
      // Use CoralRootSchema constants if using CoralCatalog, otherwise use HiveSchema constants
      String rootSchemaName = coralCatalog != null ? CoralRootSchema.ROOT_SCHEMA : HiveSchema.ROOT_SCHEMA;
      String defaultDb = coralCatalog != null ? CoralRootSchema.DEFAULT_DB : HiveSchema.DEFAULT_DB;

      catalogReader = new MultiSchemaPathCalciteCatalogReader(config.getDefaultSchema().unwrap(CalciteSchema.class),
          ImmutableList.of(ImmutableList.of(rootSchemaName, defaultDb), ImmutableList.of(rootSchemaName),
              ImmutableList.of()),
          getRelBuilder().getTypeFactory(), connectionConfig, this::activeNativeViewSchemaPaths);
    }
    return catalogReader;
  }

  /**
   * Returns the catalog-backed lookup this converter was created with, or null when it was not created with a
   * {@link CoralCatalog}.
   */
  protected final CoralCatalog getCoralCatalog() {
    return coralCatalog;
  }

  /**
   * Expands a captured catalog-native view into a plan whose top-level column names and order are the stored
   * ones, for the named root or a nested reference alike. Only a converter that supports the view's source dialect
   * overrides this; it should run its conversion through {@link #withNativeViewFrame(CoralView, Supplier)}.
   */
  protected RelRoot expandNativeView(CoralView view) {
    throw new UnsupportedOperationException(
        getClass().getSimpleName() + " cannot resolve the catalog-native view " + view.name());
  }

  /**
   * Runs {@code expansion} for {@code view} as the innermost active native view.
   *
   * <p>While it runs, unqualified relation names resolve in the view's recorded default database ahead of the
   * synthetic {@code hive} root and the root schema, and the converter's usual default database is not consulted.
   * A view that is already being expanded is a dependency cycle and fails with the ordered path. The previous
   * frame is restored when the expansion returns or throws.
   */
  protected final <T> T withNativeViewFrame(CoralView view, Supplier<T> expansion) {
    List<String> key = canonicalViewName(view);
    List<String> cycle = null;
    for (Iterator<NativeViewFrame> outerFirst = nativeViewFrames.descendingIterator(); outerFirst.hasNext();) {
      NativeViewFrame frame = outerFirst.next();
      if (cycle == null && frame.key.equals(key)) {
        cycle = new ArrayList<>();
      }
      if (cycle != null) {
        cycle.add(frame.displayName);
      }
    }
    if (cycle != null) {
      cycle.add(view.name());
      throw new IllegalStateException("Cyclic view dependency: " + String.join(" -> ", cycle));
    }

    nativeViewFrames.push(new NativeViewFrame(key, view.name(), schemaPathsFor(view)));
    try {
      return expansion.get();
    } finally {
      nativeViewFrames.pop();
    }
  }

  private List<List<String>> activeNativeViewSchemaPaths() {
    NativeViewFrame frame = nativeViewFrames.peek();
    return frame == null ? null : frame.schemaPaths;
  }

  private static List<List<String>> schemaPathsFor(CoralView view) {
    String root = CoralRootSchema.ROOT_SCHEMA;
    ImmutableList.Builder<List<String>> paths = ImmutableList.builder();
    view.getDefaultDatabase().ifPresent(db -> paths.add(ImmutableList.of(root, db)));
    return paths.add(ImmutableList.of(root)).add(ImmutableList.<String> of()).build();
  }

  // Structured (database, name), so views whose components flatten to the same dotted text stay different.
  private static List<String> canonicalViewName(CoralView view) {
    return Arrays.asList(view.getDatabaseName().toLowerCase(Locale.ROOT), view.getViewName().toLowerCase(Locale.ROOT));
  }

  private static final class NativeViewFrame {
    private final List<String> key;
    private final String displayName;
    private final List<List<String>> schemaPaths;

    private NativeViewFrame(List<String> key, String displayName, List<List<String>> schemaPaths) {
      this.key = key;
      this.displayName = displayName;
      this.schemaPaths = schemaPaths;
    }
  }
}
