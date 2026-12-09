/**
 * Copyright 2017-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.List;

import org.apache.calcite.linq4j.Ord;
import org.apache.calcite.plan.Convention;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.prepare.Prepare;
import org.apache.calcite.rel.RelCollation;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.core.Uncollect;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.logical.LogicalValues;
import org.apache.calcite.rel.metadata.JaninoRelMetadataProvider;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.schema.Table;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlExplainFormat;
import org.apache.calcite.sql.SqlExplainLevel;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.SqlUnnestOperator;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql.validate.SqlValidatorNamespace;
import org.apache.calcite.sql.validate.SqlValidatorTable;
import org.apache.calcite.sql.validate.SqlValidatorUtil;
import org.apache.calcite.sql2rel.SqlRexConvertletTable;
import org.apache.calcite.sql2rel.SqlToRelConverter;

import com.linkedin.coral.common.HiveUncollect;
import com.linkedin.coral.common.IcebergCalciteTableAdapter;
import com.linkedin.coral.common.catalog.CoralView;
import com.linkedin.coral.common.functions.CoralSqlUnnestOperator;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;


/**
 * Class to convert Hive SQL to Calcite RelNode. This class
 * specializes the functionality provided by {@link SqlToRelConverter}.
 */
class HiveSqlToRelConverter extends SqlToRelConverter {

  HiveSqlToRelConverter(RelOptTable.ViewExpander viewExpander, SqlValidator validator,
      Prepare.CatalogReader catalogReader, RelOptCluster cluster, SqlRexConvertletTable convertletTable,
      Config config) {
    super(viewExpander, validator, catalogReader, cluster, convertletTable, config);
  }

  // This differs from base class in two ways:
  // 1. This does not validate the type of converted rel rowType with that of validated node. This is because
  //    hive is lax in enforcing view schemas.
  // 2. This skips calling some methods because (1) those are private, and (2) not required for our usecase
  public RelRoot convertQuery(SqlNode query, final boolean needsValidation, final boolean top) {
    if (needsValidation) {
      query = validator.validate(query);
    }
    return convertValidated(query, top, true);
  }

  // Restores the metadata provider that was set for the thread before this conversion, including on failure and when
  // conversions nest (view expansion), so that a request leaves no provider of its own behind.
  private RelRoot convertValidated(SqlNode query, final boolean top, final boolean dumpPlan) {
    JaninoRelMetadataProvider previous = RelMetadataQuery.THREAD_PROVIDERS.get();
    RelMetadataQuery.THREAD_PROVIDERS.set(JaninoRelMetadataProvider.of(cluster.getMetadataProvider()));
    try {
      RelNode result = convertQueryRecursive(query, top, null).rel;
      RelCollation collation = RelCollations.EMPTY;

      if (dumpPlan && SQL2REL_LOGGER.isDebugEnabled()) {
        SQL2REL_LOGGER.debug(RelOptUtil.dumpPlan("Plan after converting SqlNode to RelNode", result,
            SqlExplainFormat.TEXT, SqlExplainLevel.EXPPLAN_ATTRIBUTES));
      }

      final RelDataType validatedRowType = validator.getValidatedNodeType(query);
      return RelRoot.of(result, validatedRowType, query.getKind()).withCollation(collation);
    } finally {
      RelMetadataQuery.THREAD_PROVIDERS.set(previous);
    }
  }

  /**
   * Converts the authored query of a catalog-native view against the current captured inputs and publishes the stored
   * column names and order by position.
   *
   * <p>The visible outputs of the validated query ({@code RelRoot.fields}, not the width of the converted rel, which
   * may carry hidden sort keys) are projected under the stored names, keeping their current types; stored and current
   * types are not compared. When their count
   * differs from the stored count, the view cannot publish and fails with the ordinary arity diagnostic; there is no
   * truncation or name-based rebinding. The one exception is a sole {@code *} or {@code t.*} directly over one
   * physical partitioned (or unpartitioned) table that has widened: see
   * {@link #directStarOrdinals(DirectStar, SqlNode, RelRoot, int)}; ORDER BY, LIMIT, joins, derived rows and the other
   * shapes keep the ordinary mismatch.
   */
  RelRoot convertNativeView(SqlNode query, CoralView view) {
    // Eligibility is read from the authored query: validation replaces its select list and FROM item.
    DirectStar candidate = DirectStar.of(query);
    SqlNode validated = validator.validate(query);
    RelRoot converted = convertValidated(validated, true, false);

    List<StructField> stored = ((StructType) view.getSchema()).getFields();
    List<String> storedNames = new ArrayList<>(stored.size());
    for (StructField field : stored) {
      storedNames.add(field.getName());
    }
    int visible = converted.fields.size();
    int[] sources;
    if (visible == stored.size()) {
      sources = new int[visible];
      for (int i = 0; i < visible; i++) {
        sources[i] = converted.fields.get(i).left;
      }
    } else {
      sources = candidate == null || visible < stored.size() ? null
          : directStarOrdinals(candidate, validated, converted, stored.size());
      if (sources == null) {
        throw new IllegalStateException(
            "The view " + view.name() + " outputs " + visible + " columns but its stored schema has " + stored.size());
      }
    }
    return publish(converted, sources, storedNames, validated.getKind());
  }

  /**
   * The authored shape of a sole wildcard in a plain select over one table: {@code SELECT *} or {@code SELECT t.*},
   * with at most a filter, directly over a plain table name or a table with an alias (and no column list).
   * Joins, derived and CTE rows, mixed select items, DISTINCT, grouping, windows, ordering, limits and struct-field
   * stars are not candidates.
   */
  private static final class DirectStar {
    // Null for an unqualified star.
    private final String qualifier;
    private final String alias;

    private DirectStar(String qualifier, String alias) {
      this.qualifier = qualifier;
      this.alias = alias;
    }

    static DirectStar of(SqlNode query) {
      if (!(query instanceof SqlSelect)) {
        return null;
      }
      SqlSelect select = (SqlSelect) query;
      SqlNodeList selectList = select.getSelectList();
      if (select.isDistinct() || select.getGroup() != null || select.getHaving() != null
          || (select.getWindowList() != null && select.getWindowList().size() > 0)
          || (select.getOrderList() != null && select.getOrderList().size() > 0) || select.getOffset() != null
          || select.getFetch() != null || selectList == null || selectList.size() != 1) {
        return null;
      }
      SqlNode item = selectList.get(0);
      if (!(item instanceof SqlIdentifier) || !((SqlIdentifier) item).isStar()) {
        return null;
      }
      List<String> names = ((SqlIdentifier) item).names;
      if (names.size() > 2) {
        // t.s.* expands a struct field, not a table.
        return null;
      }
      SqlNode from = select.getFrom();
      if (leafTable(from) == null) {
        return null;
      }
      return new DirectStar(names.size() == 2 ? names.get(0) : null, SqlValidatorUtil.getAlias(from, -1));
    }
  }

  /** The table name of a plain FROM identifier or of one under a plain {@code AS alias}, otherwise null. */
  private static SqlIdentifier leafTable(SqlNode from) {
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

  /**
   * Maps the stored output of a widened direct star to the original physical fields, or returns null when the
   * mapping cannot be proven (the caller then reports the ordinary arity diagnostic).
   *
   * <p>It relies on a stable partition-source suffix: the stored output is the first {@code N - k} nonpartition
   * fields of the current row followed by the {@code k} partition-source fields, which must be the last {@code k}
   * fields of the current schema in schema order. The facts must be known (never inferred from absence), the converted
   * plan must be the full row of the bound physical table (see {@link #isFullWidthScanPath}), and {@code N >= k}. The partition
   * sources are located by their captured schema ordinals, never by name.
   */
  private int[] directStarOrdinals(DirectStar candidate, SqlNode validated, RelRoot converted, int stored) {
    if (!(validated instanceof SqlSelect)) {
      return null;
    }
    SqlNode from = ((SqlSelect) validated).getFrom();
    SqlIdentifier leaf = leafTable(from);
    if (leaf == null) {
      return null;
    }
    if (candidate.qualifier != null && !validator.getCatalogReader().nameMatcher().matches(candidate.qualifier,
        SqlValidatorUtil.getAlias(from, -1))) {
      return null;
    }
    SqlValidatorNamespace namespace = validator.getNamespace(leaf);
    SqlValidatorTable validatorTable = namespace == null ? null : namespace.getTable();
    Table table = validatorTable == null ? null : validatorTable.unwrap(Table.class);
    if (!(table instanceof IcebergCalciteTableAdapter)) {
      return null;
    }
    List<Integer> partitionSources = ((IcebergCalciteTableAdapter) table).getPartitionSourceOrdinals().orElse(null);
    int width = namespace.getRowType().getFieldCount();
    int k = partitionSources == null ? 0 : partitionSources.size();
    if (partitionSources == null || converted.fields.size() != width || stored < k) {
      return null;
    }
    // The converted plan itself must be the full bound row: an identity projection over at most one plain filter
    // over one scan of the same resolved relation. RelRoot.fields only restates the validated width.
    if (!isFullWidthScanPath(converted.rel, validatorTable.getQualifiedName(), width)) {
      return null;
    }
    // The partition sources are exactly the last k columns of the current schema, in schema order.
    for (int i = 0; i < k; i++) {
      if (partitionSources.get(i) != width - k + i) {
        return null;
      }
    }
    int[] sources = new int[stored];
    int nonPartition = stored - k;
    for (int i = 0; i < nonPartition; i++) {
      sources[i] = converted.fields.get(i).left;
    }
    for (int i = 0; i < k; i++) {
      sources[nonPartition + i] = converted.fields.get(partitionSources.get(i)).left;
    }
    return sources;
  }

  /**
   * Whether {@code rel} is at most one {@code Project} that is the identity over its input, over at most one
   * row-preserving {@code Filter} without a sub-query, over a {@code TableScan} of the relation with the given
   * qualified path and width. The scan and the validated namespace may hold different adapter instances of the same
   * captured relation, so the path, not object identity, is compared.
   */
  private static boolean isFullWidthScanPath(RelNode rel, List<String> qualifiedName, int width) {
    RelNode node = rel;
    if (node instanceof Project) {
      Project project = (Project) node;
      if (!project.getVariablesSet().isEmpty()
          || !RexUtil.isIdentity(project.getProjects(), project.getInput().getRowType())) {
        return false;
      }
      node = project.getInput();
    }
    if (node instanceof Filter) {
      Filter filter = (Filter) node;
      if (!filter.getVariablesSet().isEmpty() || RexUtil.SubQueryFinder.containsSubQuery(filter)) {
        return false;
      }
      node = filter.getInput();
    }
    return node instanceof TableScan && node.getRowType().getFieldCount() == width
        && rel.getRowType().getFieldCount() == width
        && ((TableScan) node).getTable().getQualifiedName().equals(qualifiedName);
  }

  /** Projects {@code sources} of the converted query under the stored names; no projection if it is already that. */
  private RelRoot publish(RelRoot converted, int[] sources, List<String> storedNames, SqlKind kind) {
    RelNode result = converted.rel;
    List<String> currentNames = result.getRowType().getFieldNames();
    boolean unchanged = sources.length == currentNames.size() && currentNames.equals(storedNames);
    for (int i = 0; unchanged && i < sources.length; i++) {
      unchanged = sources[i] == i;
    }
    if (unchanged) {
      return converted;
    }

    RelNode input = result;
    List<RexNode> expressions = new ArrayList<>(sources.length);
    if (result instanceof LogicalProject && result.getVariablesSet().isEmpty()) {
      // Pick from the select list that is already the top-level projection.
      input = ((LogicalProject) result).getInput();
      List<RexNode> projected = ((LogicalProject) result).getProjects();
      for (int source : sources) {
        expressions.add(projected.get(source));
      }
    } else {
      RexBuilder rexBuilder = cluster.getRexBuilder();
      for (int source : sources) {
        expressions.add(rexBuilder.makeInputRef(result, source));
      }
    }
    RelNode published = LogicalProject.create(input, expressions, storedNames);
    return RelRoot.of(published, published.getRowType(), kind).withCollation(RelCollations.EMPTY);
  }

  @Override
  protected void convertFrom(Blackboard bb, SqlNode from) {
    if (from == null) {
      super.convertFrom(bb, from);
      return;
    }
    switch (from.getKind()) {
      case UNNEST:
        convertUnnestFrom(bb, from);
        break;
      default:
        super.convertFrom(bb, from);
        break;
    }
  }

  private void convertUnnestFrom(Blackboard bb, SqlNode from) {
    final SqlCall call;
    call = (SqlCall) from;
    final List<SqlNode> nodes = call.getOperandList();
    final SqlUnnestOperator operator = (SqlUnnestOperator) call.getOperator();
    // FIXME: base class calls 'replaceSubqueries for operands here but that's a private
    // method. This is not an issue for our usecases with hive but we may need handling in future
    final List<RexNode> exprs = new ArrayList<>();
    final List<String> fieldNames = new ArrayList<>();
    for (Ord<SqlNode> node : Ord.zip(nodes)) {
      exprs.add(bb.convertExpression(node.e));
      // In Hive, "LATERAL VIEW EXPLODE(arr) t" is equivalent to "LATERAL VIEW EXPLODE(arr) t AS col".
      // Use the default column name "col" if not specified.
      fieldNames.add(node.e.getKind() == SqlKind.AS ? validator.deriveAlias(node.e, node.i)
          : CoralSqlUnnestOperator.ARRAY_ELEMENT_COLUMN_NAME);
    }
    final RelNode input = RelOptUtil.createProject((null != bb.root) ? bb.root : LogicalValues.createOneRow(cluster),
        exprs, fieldNames, true);
    Uncollect uncollect =
        new HiveUncollect(cluster, cluster.traitSetOf(Convention.NONE), input, operator.withOrdinality);
    bb.setRoot(uncollect, true);
  }
}
