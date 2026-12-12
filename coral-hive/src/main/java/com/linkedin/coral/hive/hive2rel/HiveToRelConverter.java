/**
 * Copyright 2017-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.volcano.VolcanoPlanner;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.ChainedSqlOperatorTable;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql.validate.SqlValidatorNamespace;
import org.apache.calcite.sql.validate.SqlValidatorTable;
import org.apache.calcite.sql.validate.SqlValidatorUtil;
import org.apache.calcite.sql2rel.SqlRexConvertletTable;
import org.apache.calcite.sql2rel.SqlToRelConverter;
import org.apache.hadoop.hive.metastore.api.Table;

import com.linkedin.coral.common.FuzzyUnionSqlRewriter;
import com.linkedin.coral.common.HiveMetastoreClient;
import com.linkedin.coral.common.HiveRelBuilder;
import com.linkedin.coral.common.IcebergCalciteTableAdapter;
import com.linkedin.coral.common.ToRelConverter;
import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.OpenHouseView;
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
   * Converts a view or table. A catalog-native {@link OpenHouseView} supplied by the {@link CoralCatalog} is expanded from
   * its authored SQL; everything else keeps the existing conversion.
   */
  @Override
  public RelNode convertView(String hiveDbName, String hiveViewName) {
    if (getCoralCatalog() == null) {
      return super.convertView(hiveDbName, hiveViewName);
    }
    CoralTable coralTable = lookupCoralTable(hiveDbName, hiveViewName);
    if (coralTable instanceof OpenHouseView) {
      return expandNativeView((OpenHouseView) coralTable).rel;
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
    if (coralTable instanceof OpenHouseView) {
      return expandNativeView((OpenHouseView) coralTable);
    }
    // A Hive view reached from a native view resolves under the converter's own default database, as it does
    // anywhere else; outside a native view this changes nothing.
    return withoutViewDefaultDatabase(
        () -> convertLegacyView(processCoralTable(dbName, tableName, coralTable), tableName));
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
  private RelRoot expandNativeView(OpenHouseView view) {
    if (!SPARK_DIALECT.equalsIgnoreCase(view.getDialect())) {
      throw new UnsupportedOperationException("The view " + view.name() + " is authored in the '" + view.getDialect()
          + "' dialect; only the " + SPARK_DIALECT + " dialect is supported (unsupported dialect)");
    }
    return withViewDefaultDatabase(view.getDefaultDatabase(), () -> {
      SqlNode query = toSqlNode(view.getSql(), null);
      // Read before validation, which replaces the select list and the FROM item.
      DirectStar directStar = DirectStar.of(query);
      SqlNode validated = getSqlValidator().validate(query);
      RelRoot root = getSqlToRelConverter().convertQuery(validated, false, true);
      List<String> publishedNames = new ArrayList<>();
      for (StructField field : view.getSchema().getFields()) {
        publishedNames.add(field.getName());
      }
      if (root.fields.size() > publishedNames.size() && directStar != null) {
        RelNode widened = publishDirectStar(directStar, validated, root, publishedNames);
        if (widened != null) {
          return RelRoot.of(widened, root.kind);
        }
      }
      if (root.fields.size() != publishedNames.size()) {
        throw new IllegalStateException("The view " + view.name() + " outputs " + root.fields.size()
            + " columns but its stored schema has " + publishedNames.size());
      }
      RelNode rel = root.project();
      if (!rel.getRowType().getFieldNames().equals(publishedNames)) {
        rel = RelOptUtil.createRename(root.project(true), publishedNames);
      }
      return RelRoot.of(rel, root.kind);
    });
  }

  /**
   * Publishes a widened sole {@code *} or {@code t.*} over one physical Iceberg table, or returns null when the
   * original width cannot be proven (the caller then reports the ordinary arity error).
   *
   * <p>The stored row is the first {@code N - k} columns of the current row followed by the {@code k} trailing
   * partition-source columns; see
   * {@link IcebergCalciteTableAdapter#partitionSourceSuffixWidth(RelDataType, RelDataTypeFactory)}. The converted
   * plan must itself be the full row of the bound table: an identity projection over at most one plain filter over one
   * scan of the validated relation, which the stock visible-column mapping alone does not show (a predicate sub-query
   * adds a second scan). The selected columns keep their current types.
   */
  private RelNode publishDirectStar(DirectStar directStar, SqlNode validated, RelRoot root,
      List<String> publishedNames) {
    SqlNode from = validated instanceof SqlSelect ? ((SqlSelect) validated).getFrom() : null;
    SqlIdentifier leaf = DirectStar.leafTable(from);
    if (leaf == null || directStar.qualifier != null && !getSqlValidator().getCatalogReader().nameMatcher()
        .matches(directStar.qualifier, SqlValidatorUtil.getAlias(from, -1))) {
      return null;
    }
    SqlValidatorNamespace namespace = getSqlValidator().getNamespace(leaf);
    SqlValidatorTable validatorTable = namespace == null ? null : namespace.getTable();
    if (validatorTable == null) {
      return null;
    }
    int width = root.fields.size();
    RelNode scanPlan = fullWidthScan(root.rel, width);
    if (scanPlan == null || !(scanPlan instanceof TableScan)
        || !((TableScan) scanPlan).getTable().getQualifiedName().equals(validatorTable.getQualifiedName())
        || !scanPlan.getRowType().equals(namespace.getRowType())) {
      return null;
    }
    // RelRoot.fields only restates the validated width, so the validated row itself must agree with the scan.
    if (!sameFields(root.validatedRowType, scanPlan.getRowType())) {
      return null;
    }
    for (int i = 0; i < width; i++) {
      if (root.fields.get(i).left != i) {
        return null;
      }
    }
    org.apache.calcite.schema.Table scanTable =
        ((TableScan) scanPlan).getTable().unwrap(org.apache.calcite.schema.Table.class);
    if (!(scanTable instanceof IcebergCalciteTableAdapter)) {
      return null;
    }
    OptionalInt suffix = ((IcebergCalciteTableAdapter) scanTable).partitionSourceSuffixWidth(scanPlan.getRowType(),
        root.rel.getCluster().getTypeFactory());
    int stored = publishedNames.size();
    if (!suffix.isPresent() || stored < suffix.getAsInt()) {
      return null;
    }
    int k = suffix.getAsInt();
    RexBuilder rexBuilder = root.rel.getCluster().getRexBuilder();
    List<RexNode> projects = new ArrayList<>(stored);
    for (int i = 0; i < stored - k; i++) {
      projects.add(rexBuilder.makeInputRef(root.rel, i));
    }
    for (int i = 0; i < k; i++) {
      projects.add(rexBuilder.makeInputRef(root.rel, width - k + i));
    }
    return LogicalProject.create(root.rel, projects, publishedNames);
  }

  /** Whether both rows have the same field names, in order, with equal types including nullability. */
  private static boolean sameFields(RelDataType first, RelDataType second) {
    List<RelDataTypeField> a = first.getFieldList();
    List<RelDataTypeField> b = second.getFieldList();
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!a.get(i).getName().equals(b.get(i).getName()) || !a.get(i).getType().equals(b.get(i).getType())) {
        return false;
      }
    }
    return true;
  }

  /**
   * The scan when {@code rel} is at most one identity {@code Project} over at most one sub-query-free
   * {@code Filter} over a {@code TableScan}, each of the given width; otherwise null.
   */
  private static RelNode fullWidthScan(RelNode rel, int width) {
    RelNode node = rel;
    if (node instanceof Project) {
      Project project = (Project) node;
      if (!project.getVariablesSet().isEmpty()
          || !RexUtil.isIdentity(project.getProjects(), project.getInput().getRowType())) {
        return null;
      }
      node = project.getInput();
    }
    if (node instanceof Filter) {
      Filter filter = (Filter) node;
      if (!filter.getVariablesSet().isEmpty() || RexUtil.SubQueryFinder.containsSubQuery(filter)) {
        return null;
      }
      node = filter.getInput();
    }
    return node instanceof TableScan && node.getRowType().getFieldCount() == width
        && rel.getRowType().getFieldCount() == width ? node : null;
  }

  /**
   * The authored shape of a sole wildcard in a plain select over one table: {@code SELECT *} or {@code SELECT t.*},
   * with at most a filter, directly over a table name or a table name with an alias and no column list. Joins, derived
   * and CTE rows, mixed items, DISTINCT, grouping, windows, ordering, limits and struct-field stars are not candidates.
   */
  private static final class DirectStar {
    // Null for an unqualified star.
    private final String qualifier;

    private DirectStar(String qualifier) {
      this.qualifier = qualifier;
    }

    static DirectStar of(SqlNode query) {
      if (!(query instanceof SqlSelect)) {
        return null;
      }
      SqlSelect select = (SqlSelect) query;
      SqlNodeList items = select.getSelectList();
      if (select.isDistinct() || select.getGroup() != null || select.getHaving() != null
          || select.getWindowList() != null && select.getWindowList().size() > 0
          || select.getOrderList() != null && select.getOrderList().size() > 0 || select.getOffset() != null
          || select.getFetch() != null || items == null || items.size() != 1) {
        return null;
      }
      SqlNode item = items.get(0);
      if (!(item instanceof SqlIdentifier) || !((SqlIdentifier) item).isStar()
          || ((SqlIdentifier) item).names.size() > 2 || leafTable(select.getFrom()) == null) {
        return null;
      }
      List<String> names = ((SqlIdentifier) item).names;
      return new DirectStar(names.size() == 2 ? names.get(0) : null);
    }

    /** The name of a plain FROM identifier or of the one under a plain {@code AS alias}, otherwise null. */
    static SqlIdentifier leafTable(SqlNode from) {
      if (from instanceof SqlIdentifier && !((SqlIdentifier) from).isStar()) {
        return (SqlIdentifier) from;
      }
      if (from != null && from.getKind() == SqlKind.AS && ((SqlCall) from).operandCount() == 2
          && ((SqlCall) from).operand(0) instanceof SqlIdentifier
          && ((SqlCall) from).operand(1) instanceof SqlIdentifier) {
        return ((SqlCall) from).operand(0);
      }
      return null;
    }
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
