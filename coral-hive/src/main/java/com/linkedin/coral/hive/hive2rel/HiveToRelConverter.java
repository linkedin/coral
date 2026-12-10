/**
 * Copyright 2017-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.volcano.VolcanoPlanner;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.ChainedSqlOperatorTable;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql2rel.SqlRexConvertletTable;
import org.apache.calcite.sql2rel.SqlToRelConverter;
import org.apache.hadoop.hive.metastore.api.Table;

import com.linkedin.coral.common.FuzzyUnionSqlRewriter;
import com.linkedin.coral.common.HiveMetastoreClient;
import com.linkedin.coral.common.HiveRelBuilder;
import com.linkedin.coral.common.ToRelConverter;
import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralView;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.hive.hive2rel.functions.HiveFunctionResolver;
import com.linkedin.coral.hive.hive2rel.functions.StaticHiveFunctionRegistry;
import com.linkedin.coral.hive.hive2rel.parsetree.ParseTreeBuilder;

import static com.linkedin.coral.hive.hive2rel.HiveSqlConformance.HIVE_SQL;


/**
 * Public class to convert Hive SQL to Calcite relational algebra.
 * This class should serve as the main entry point for clients to convert
 * Hive queries.
 */
/*
 * We provide this class as a public interface by providing a thin wrapper
 * around HiveSqlToRelConverter. Directly using HiveSqlToRelConverter will
 * expose public methods from SqlToRelConverter. Use of SqlToRelConverter
 * is likely to change in the future if we want more control over the
 * conversion process. This class abstracts that out.
 */
public class HiveToRelConverter extends ToRelConverter {
  private static final String SPARK_DIALECT = "spark";

  private final ParseTreeBuilder parseTreeBuilder;
  private SqlToRelConverter sqlToRelConverter;
  private final HiveFunctionResolver functionResolver =
      new HiveFunctionResolver(new StaticHiveFunctionRegistry(), new ConcurrentHashMap<>());
  private final
  // The validator must be reused
  SqlValidator sqlValidator = new HiveSqlValidator(getOperatorTable(), getCalciteCatalogReader(),
      ((JavaTypeFactory) getRelBuilder().getTypeFactory()), HIVE_SQL);

  /**
   * Constructor accepting HiveMetastoreClient for backward compatibility.
   * @param hiveMetastoreClient Hive metastore client
   * @deprecated Use {@link #HiveToRelConverter(CoralCatalog)} instead.
   */
  @Deprecated
  public HiveToRelConverter(HiveMetastoreClient hiveMetastoreClient) {
    super(hiveMetastoreClient);
    this.parseTreeBuilder = new ParseTreeBuilder(functionResolver);
  }

  /**
   * Constructor accepting CoralCatalog for unified catalog access.
   * This allows using Iceberg and other catalog implementations.
   *
   * @param catalog Coral catalog providing unified access to tables
   */
  public HiveToRelConverter(CoralCatalog catalog) {
    super(catalog);
    this.parseTreeBuilder = new ParseTreeBuilder(functionResolver);
  }

  public HiveToRelConverter(Map<String, Map<String, List<String>>> localMetaStore) {
    super(localMetaStore);
    this.parseTreeBuilder = new ParseTreeBuilder(functionResolver);
  }

  public HiveFunctionResolver getFunctionResolver() {
    return functionResolver;
  }

  @Override
  protected SqlRexConvertletTable getConvertletTable() {
    return new CoralConvertletTable();
  }

  @Override
  public SqlValidator getSqlValidator() {
    return sqlValidator;
  }

  @Override
  protected SqlOperatorTable getOperatorTable() {
    return ChainedSqlOperatorTable.of(SqlStdOperatorTable.instance(), new DaliOperatorTable(functionResolver));
  }

  @Override
  protected SqlToRelConverter getSqlToRelConverter() {
    if (sqlToRelConverter == null) {
      sqlToRelConverter =
          new HiveSqlToRelConverter(new HiveViewExpander(this), getSqlValidator(), getCalciteCatalogReader(),
              RelOptCluster.create(new VolcanoPlanner(), new HiveRexBuilder(getRelBuilder().getTypeFactory())),
              getConvertletTable(),
              SqlToRelConverter.configBuilder().withRelBuilderFactory(HiveRelBuilder.LOGICAL_BUILDER).build());
    }
    return sqlToRelConverter;
  }

  /**
   * Converts a view or table. A catalog-native {@link CoralView} supplied by the {@link CoralCatalog} is expanded from
   * its authored SQL; everything else keeps the existing conversion.
   */
  @Override
  public RelNode convertView(String hiveDbName, String hiveViewName) {
    if (getCoralCatalog() == null) {
      return super.convertView(hiveDbName, hiveViewName);
    }
    CoralTable coralTable = lookupCoralTable(hiveDbName, hiveViewName);
    if (coralTable instanceof CoralView) {
      return expandNativeView((CoralView) coralTable).rel;
    }
    return toRel(processCoralTable(hiveDbName, hiveViewName, coralTable));
  }

  /**
   * The nested expansion {@link HiveViewExpander} requests for a view referenced from a query: a native view expands
   * exactly as a named root does; any other view or table keeps the existing expansion.
   */
  RelRoot expandViewRoot(String dbName, String tableName) {
    if (getCoralCatalog() == null) {
      return convertLegacyView(processView(dbName, tableName), tableName);
    }
    CoralTable coralTable = lookupCoralTable(dbName, tableName);
    if (coralTable instanceof CoralView) {
      return expandNativeView((CoralView) coralTable);
    }
    // A Hive view reached from a native view resolves under the converter's own default database, as it does
    // anywhere else; outside a native view this changes nothing.
    return withoutViewDefaultDatabase(
        () -> convertLegacyView(processCoralTable(dbName, tableName, coralTable), tableName));
  }

  /** An explicit projection of every output of {@code rel}, in order, under its own names. */
  private static RelNode visibleProject(RelNode rel) {
    List<RexNode> refs = new ArrayList<>();
    for (int i = 0; i < rel.getRowType().getFieldCount(); i++) {
      refs.add(rel.getCluster().getRexBuilder().makeInputRef(rel, i));
    }
    return LogicalProject.create(rel, refs, rel.getRowType().getFieldNames());
  }

  private RelRoot convertLegacyView(SqlNode viewSqlNode, String tableName) {
    SqlNode sqlNode = viewSqlNode.accept(new FuzzyUnionSqlRewriter(tableName, this));
    return getSqlToRelConverter().convertQuery(sqlNode, true, true);
  }

  /**
   * Expands a Spark-authored native view through the existing parser, validator and converter, with its unqualified
   * names resolving in its recorded default database. The visible outputs are published under the view's published
   * names by position: the count must match, and a rename is added only when the names differ. Computed types are
   * kept.
   */
  private RelRoot expandNativeView(CoralView view) {
    if (!SPARK_DIALECT.equalsIgnoreCase(view.getDialect())) {
      throw new UnsupportedOperationException("The view " + view.name() + " is authored in the '" + view.getDialect()
          + "' dialect; only the " + SPARK_DIALECT + " dialect is supported (unsupported dialect)");
    }
    return withViewDefaultDatabase(view.getDefaultDatabase(), () -> {
      RelRoot root = getSqlToRelConverter().convertQuery(toSqlNode(view.getSql(), null), true, true);
      List<String> publishedNames = new ArrayList<>();
      for (StructField field : view.getSchema().getFields()) {
        publishedNames.add(field.getName());
      }
      if (root.fields.size() != publishedNames.size()) {
        throw new IllegalStateException("The view " + view.name() + " outputs " + root.fields.size()
            + " columns but its stored schema has " + publishedNames.size());
      }
      RelNode rel = root.project();
      if (!rel.getRowType().getFieldNames().equals(publishedNames)) {
        // An explicit projection first: createRename returns an Aggregate or DISTINCT root unchanged, which would
        // drop the published names.
        rel = RelOptUtil.createRename(visibleProject(rel), publishedNames);
      }
      return RelRoot.of(rel, root.kind);
    });
  }

  @Override
  public SqlNode toSqlNode(String sql, Table hiveView) {
    final SqlNode sqlNode = parseTreeBuilder.process(trimParenthesis(sql), hiveView);
    if (hiveView != null) {
      sqlNode.accept(new FuzzyUnionSqlRewriter(hiveView.getTableName(), this));
    }
    return sqlNode.accept(new HiveSqlNodeToCoralSqlNodeConverter(getSqlValidator(), sqlNode));
  }

  private static String trimParenthesis(String value) {
    String str = value.trim();
    if (str.startsWith("(") && str.endsWith(")")) {
      return trimParenthesis(str.substring(1, str.length() - 1));
    }
    return str;
  }

}
