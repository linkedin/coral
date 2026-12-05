/**
 * Copyright 2017-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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
import org.apache.calcite.rel.core.Uncollect;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.logical.LogicalValues;
import org.apache.calcite.rel.metadata.JaninoRelMetadataProvider;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlExplainFormat;
import org.apache.calcite.sql.SqlExplainLevel;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlOrderBy;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.SqlUnnestOperator;
import org.apache.calcite.sql.SqlWith;
import org.apache.calcite.sql.validate.SelectScope;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql.validate.SqlValidatorScope;
import org.apache.calcite.sql2rel.SqlRexConvertletTable;
import org.apache.calcite.sql2rel.SqlToRelConverter;

import com.linkedin.coral.common.HiveUncollect;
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
   * Converts the authored query of a catalog-native view and publishes its stored column names and order.
   *
   * <p>Without a top-level wildcard the stored names are assigned by position, which needs the same arity. With a
   * wildcard, each stored column the wildcard published is bound to the current source column that has its original
   * query output label, so columns later added to or removed from the base tables neither widen nor shift the
   * output. Explicit select items around the wildcard keep their position relative to it. The binding uses the
   * validated select list that Calcite expanded and fails rather than guess when a label is missing, unknown or
   * ambiguous. The plan stays an ordinary projection over the converted query.
   */
  RelRoot convertNativeView(SqlNode query, CoralView view) {
    SqlNodeList authoredItems = outputSelectList(query);
    int starCount = 0;
    int starIndex = -1;
    if (authoredItems != null) {
      for (int i = 0; i < authoredItems.size(); i++) {
        if (isStar(authoredItems.get(i))) {
          starCount++;
          starIndex = i;
        }
      }
    }
    int authoredCount = authoredItems == null ? 0 : authoredItems.size();

    SqlNode validated = validator.validate(query);
    RelRoot converted = convertValidated(validated, true, false);
    RelNode result = converted.rel;

    List<StructField> stored = ((StructType) view.getSchema()).getFields();
    List<String> storedNames = new ArrayList<>(stored.size());
    for (StructField field : stored) {
      storedNames.add(field.getName());
    }
    int outputs = result.getRowType().getFieldCount();

    int[] sources;
    if (starCount == 0) {
      if (outputs != stored.size()) {
        throw new IllegalStateException(
            "The view " + view.name() + " outputs " + outputs + " columns but its stored schema has " + stored.size());
      }
      sources = identity(outputs);
    } else if (starCount == 1) {
      sources = bindWildcard(view, validated, authoredCount, starIndex, outputs, stored.size());
    } else {
      throw new IllegalStateException("The view " + view.name() + " has " + starCount
          + " wildcards in its output, so its stored columns cannot be bound safely to query output labels");
    }
    return publish(converted, sources, storedNames, validated.getKind());
  }

  private int[] bindWildcard(CoralView view, SqlNode validated, int authoredCount, int starIndex, int outputs,
      int storedCount) {
    List<String> labels = view.getQueryColumnNames()
        .orElseThrow(() -> new IllegalStateException(
            "The view " + view.name() + " outputs a wildcard, so its query output labels (query column names) are "
                + "needed to bind its stored columns, but none were supplied"));

    // The wildcard published storedRun columns originally and expands to currentRun columns now; the other select
    // items are explicit and keep their count.
    int explicitItems = authoredCount - 1;
    int storedRun = storedCount - explicitItems;
    int currentRun = outputs - explicitItems;
    if (storedRun < 0 || currentRun < 0) {
      throw new IllegalStateException("The view " + view.name() + " has " + storedCount + " stored columns and outputs "
          + outputs + " columns now, which cannot be matched to its query output labels");
    }

    SqlNode outputSelect = outputSelect(validated);
    List<SqlNode> expanded = null;
    if (outputSelect instanceof SqlSelect) {
      SqlValidatorScope scope = validator.getSelectScope((SqlSelect) outputSelect);
      expanded = scope instanceof SelectScope ? ((SelectScope) scope).getExpandedSelectList() : null;
    }
    if (expanded == null || expanded.size() != outputs) {
      throw new IllegalStateException(
          "The view " + view.name() + " has no validated select list to bind its query output labels against");
    }

    int[] sources = new int[storedCount];
    for (int i = 0; i < storedCount; i++) {
      if (i < starIndex) {
        sources[i] = i;
      } else if (i >= starIndex + storedRun) {
        sources[i] = starIndex + currentRun + (i - starIndex - storedRun);
      } else {
        sources[i] = bindLabel(view, labels.get(i), expanded, starIndex, currentRun);
      }
    }
    return sources;
  }

  private static int bindLabel(CoralView view, String label, List<SqlNode> expanded, int runStart, int runLength) {
    int match = -1;
    for (int j = runStart; j < runStart + runLength; j++) {
      String source = sourceName(expanded.get(j));
      if (source == null) {
        throw new IllegalStateException("The view " + view.name() + " cannot match the query output label '" + label
            + "' because wildcard column " + j + " does not resolve to a source column");
      }
      if (source.toLowerCase(Locale.ROOT).equals(label.toLowerCase(Locale.ROOT))) {
        if (match >= 0) {
          throw new IllegalStateException("The view " + view.name() + " cannot bind the query output label '" + label
              + "' because more than one source column has that label");
        }
        match = j;
      }
    }
    if (match < 0) {
      throw new IllegalStateException("The view " + view.name() + " cannot bind the query output label '" + label
          + "' because no source column has that label");
    }
    return match;
  }

  /** The source column an expanded select item names, looking through an alias, or null if it is not a column. */
  private static String sourceName(SqlNode item) {
    SqlNode node = item;
    if (node.getKind() == SqlKind.AS) {
      node = ((SqlCall) node).operand(0);
    }
    if (node instanceof SqlIdentifier && !((SqlIdentifier) node).isStar()) {
      SqlIdentifier identifier = (SqlIdentifier) node;
      return identifier.names.get(identifier.names.size() - 1);
    }
    return null;
  }

  private static boolean isStar(SqlNode item) {
    return item instanceof SqlIdentifier && ((SqlIdentifier) item).isStar();
  }

  private static SqlNodeList outputSelectList(SqlNode query) {
    SqlNode select = outputSelect(query);
    return select instanceof SqlSelect ? ((SqlSelect) select).getSelectList() : null;
  }

  /** The select whose select list names the output columns: the first select of a set operation, the body of WITH. */
  private static SqlNode outputSelect(SqlNode query) {
    SqlNode node = query;
    while (node != null) {
      if (node instanceof SqlSelect) {
        return node;
      } else if (node instanceof SqlWith) {
        node = ((SqlWith) node).body;
      } else if (node instanceof SqlOrderBy) {
        node = ((SqlOrderBy) node).query;
      } else if (node.getKind() == SqlKind.UNION || node.getKind() == SqlKind.INTERSECT
          || node.getKind() == SqlKind.EXCEPT) {
        node = ((SqlCall) node).operand(0);
      } else {
        return null;
      }
    }
    return null;
  }

  private static int[] identity(int size) {
    int[] ordinals = new int[size];
    for (int i = 0; i < size; i++) {
      ordinals[i] = i;
    }
    return ordinals;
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
