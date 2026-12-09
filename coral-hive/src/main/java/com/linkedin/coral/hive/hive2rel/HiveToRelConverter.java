/**
 * Copyright 2017-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.volcano.VolcanoPlanner;
import org.apache.calcite.rel.RelRoot;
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
  private HiveSqlToRelConverter sqlToRelConverter;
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
    return hiveSqlToRelConverter();
  }

  private HiveSqlToRelConverter hiveSqlToRelConverter() {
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
   * Expands the view or table that a Calcite view expansion names, as the nested step of
   * {@link HiveViewExpander}.
   */
  RelRoot expandViewRoot(String dbName, String tableName) {
    SqlNode sqlNode;
    if (getCoralCatalog() == null) {
      sqlNode = processView(dbName, tableName);
    } else {
      CoralTable coralTable = lookupCoralTable(dbName, tableName);
      if (coralTable instanceof CoralView) {
        return expandNativeView((CoralView) coralTable);
      }
      sqlNode = processCoralTable(dbName, tableName, coralTable);
    }
    return getSqlToRelConverter().convertQuery(sqlNode.accept(new FuzzyUnionSqlRewriter(tableName, this)), true, true);
  }

  /**
   * Expands a Spark-authored catalog-native view. The authored SQL goes through the same parse tree builder,
   * validator, planner and convertlets as any other Hive-dialect query, and the result publishes the stored column
   * names and order.
   */
  @Override
  protected RelRoot expandNativeView(CoralView view) {
    return withNativeViewFrame(view, () -> {
      try {
        if (!SPARK_DIALECT.equalsIgnoreCase(view.getDialect())) {
          throw new UnsupportedOperationException("The " + view.getDialect() + " dialect of the view " + view.name()
              + " is not supported; only " + SPARK_DIALECT + " views can be resolved");
        }
        SqlNode parsed = parseTreeBuilder.processWithoutLoggingSql(trimParenthesis(view.getSql()));
        SqlNode sqlNode = parsed.accept(new HiveSqlNodeToCoralSqlNodeConverter(getSqlValidator(), parsed));
        return hiveSqlToRelConverter().convertNativeView(sqlNode, view);
      } catch (RuntimeException e) {
        throw new RuntimeException("Failed to expand the view " + view.name(), e);
      }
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
