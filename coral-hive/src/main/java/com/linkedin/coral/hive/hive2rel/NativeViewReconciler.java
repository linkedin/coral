/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.type.SqlTypeName;

import com.linkedin.coral.common.types.CoralTypeToRelDataTypeConverter;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;


/**
 * Binds the query output of a native view definition to the view's stored top-level row type.
 *
 * <p>Stored fields bind to the visible query columns by ordinal and take the stored names, in stored order, so a
 * {@code SELECT *} view keeps its stored columns when a trailing column is appended to a base table. Columns beyond
 * the stored ones are dropped. The stored type constrains each column but does not replace it:
 * <ul>
 *   <li>a column of a compatible leaf type passes through as computed, without a cast, and its nullability is the
 *       expression's; an explicit TIMESTAMP precision is compatible unless it is higher than the stored one, and map
 *       keys are never coerced;</li>
 *   <li>a scalar widening in the fail-closed subset below is made explicit with a cast;</li>
 *   <li>a structured column keeps the whole computed value, so fields added to a nested struct appear as they do for
 *       Hive views. Every stored field must remain, in its relative order, with the same shape;</li>
 *   <li>anything else is rejected.</li>
 * </ul>
 * The widening subset is integral to a wider integral, REAL or FLOAT to DOUBLE, DECIMAL to a decimal with at least
 * the same scale and integer digits, and integral to a decimal with enough integer digits.
 */
final class NativeViewReconciler {
  private NativeViewReconciler() {
  }

  /** A stored column that cannot be bound to the computed one; the ordinal is safe to report. */
  static final class ReconciliationException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final int ordinal;

    ReconciliationException(int ordinal, String detail) {
      super("stored column " + ordinal + ": " + detail);
      this.ordinal = ordinal;
    }

    int getOrdinal() {
      return ordinal;
    }
  }

  static RelNode reconcile(RelRoot root, StructType stored, RelOptCluster cluster) {
    RelDataTypeFactory typeFactory = cluster.getTypeFactory();
    RexBuilder rexBuilder = cluster.getRexBuilder();
    RelNode input = root.rel;
    List<RelDataTypeField> inputFields = input.getRowType().getFieldList();
    List<StructField> storedFields = stored.getFields();
    if (root.fields.size() < storedFields.size()) {
      throw new ReconciliationException(root.fields.size(),
          "the query returns " + root.fields.size() + " columns but the view stores " + storedFields.size());
    }

    List<RexNode> projects = new ArrayList<>();
    List<String> names = new ArrayList<>();
    for (int i = 0; i < storedFields.size(); i++) {
      StructField storedField = storedFields.get(i);
      RelDataTypeField actualField = inputFields.get(root.fields.get(i).left);
      RexNode ref = rexBuilder.makeInputRef(input, actualField.getIndex());
      RelDataType actual = actualField.getType();
      RelDataType target = CoralTypeToRelDataTypeConverter.convert(storedField.getType(), typeFactory);
      if (!isSupported(target)) {
        throw new ReconciliationException(i, "the stored type is not supported");
      }
      if (needsCast(i, target, actual)) {
        RelDataType castType = typeFactory.createTypeWithNullability(target, actual.isNullable() || isNull(actual));
        ref = rexBuilder.makeCast(castType, ref);
      }
      projects.add(ref);
      names.add(storedField.getName());
    }
    // A project is always created, even when it is the identity of the current snapshot: it keeps the stored
    // column list explicit, and later base-table evolution cannot widen a star. The query's own top projection,
    // when it has no correlation variables of its own, is folded in rather than stacked under a second one.
    if (input instanceof LogicalProject && input.getVariablesSet().isEmpty()) {
      LogicalProject queryProjection = (LogicalProject) input;
      return LogicalProject.create(queryProjection.getInput(), RelOptUtil.pushPastProject(projects, queryProjection),
          names);
    }
    return LogicalProject.create(input, projects, names);
  }

  /** Returns whether {@code actual} needs a cast to the stored type, or throws if it cannot be bound to it. */
  private static boolean needsCast(int ordinal, RelDataType stored, RelDataType actual) {
    if (isNull(actual)) {
      return true;
    }
    if (isStructured(actual) && !isSupported(actual)) {
      throw new ReconciliationException(ordinal, "the computed type is not supported");
    }
    if (isStructured(stored) || isStructured(actual)) {
      if (!sameShape(stored, actual)) {
        throw new ReconciliationException(ordinal, "the computed type is not compatible with the stored type");
      }
      return false;
    }
    if (sameLeaf(stored, actual)) {
      return false;
    }
    if (isWidening(stored, actual)) {
      return true;
    }
    throw new ReconciliationException(ordinal, "the computed type cannot be widened to the stored type");
  }

  /**
   * Whether a type is made only of types Coral supports (none converts to ANY) and no struct in it has two fields
   * whose names differ only in case, at any depth.
   */
  private static boolean isSupported(RelDataType type) {
    if (type.getSqlTypeName() == SqlTypeName.ANY) {
      return false;
    }
    if (type.isStruct()) {
      java.util.Set<String> names = new java.util.HashSet<>();
      for (RelDataTypeField field : type.getFieldList()) {
        if (!names.add(field.getName().toLowerCase(Locale.ROOT)) || !isSupported(field.getType())) {
          return false;
        }
      }
      return true;
    }
    if (type.getComponentType() != null) {
      return isSupported(type.getComponentType());
    }
    if (type.getKeyType() != null) {
      return isSupported(type.getKeyType()) && isSupported(type.getValueType());
    }
    return true;
  }

  private static boolean isNull(RelDataType type) {
    return type.getSqlTypeName() == SqlTypeName.NULL;
  }

  private static boolean isStructured(RelDataType type) {
    return type.isStruct() || type.getComponentType() != null || type.getKeyType() != null;
  }

  /**
   * Structured types match when every stored element exists in the computed one with the same shape. Added fields of
   * a struct may appear anywhere; map keys and all scalar leaves must be unchanged.
   */
  private static boolean sameShape(RelDataType stored, RelDataType actual) {
    if (stored.isStruct() && actual.isStruct()) {
      return structFieldsContained(stored.getFieldList(), actual.getFieldList());
    }
    if (stored.getComponentType() != null && actual.getComponentType() != null) {
      return sameShape(stored.getComponentType(), actual.getComponentType());
    }
    if (stored.getKeyType() != null && actual.getKeyType() != null) {
      return sameKey(stored.getKeyType(), actual.getKeyType())
          && sameShape(stored.getValueType(), actual.getValueType());
    }
    return sameLeaf(stored, actual);
  }

  /** Map key types may not change at all, so a structured key must be identical. */
  private static boolean sameKey(RelDataType stored, RelDataType actual) {
    return isStructured(stored) || isStructured(actual) ? stored.equals(actual) : sameLeaf(stored, actual);
  }

  private static boolean structFieldsContained(List<RelDataTypeField> stored, List<RelDataTypeField> actual) {
    // Names are matched case-insensitively, so two fields that differ only in case, added or not, are ambiguous.
    java.util.Set<String> seen = new java.util.HashSet<>();
    for (RelDataTypeField field : actual) {
      if (!seen.add(field.getName().toLowerCase(Locale.ROOT))) {
        return false;
      }
    }
    int next = 0;
    for (RelDataTypeField storedField : stored) {
      int match = -1;
      for (int i = 0; i < actual.size(); i++) {
        if (actual.get(i).getName().toLowerCase(Locale.ROOT).equals(storedField.getName().toLowerCase(Locale.ROOT))) {
          if (match >= 0) {
            return false; // ambiguous
          }
          match = i;
        }
      }
      if (match < next) {
        return false; // dropped, renamed, or reordered
      }
      if (!sameShape(storedField.getType(), actual.get(match).getType())) {
        return false;
      }
      next = match + 1;
    }
    return true;
  }

  private static boolean sameLeaf(RelDataType stored, RelDataType actual) {
    SqlTypeName storedName = stored.getSqlTypeName();
    SqlTypeName actualName = actual.getSqlTypeName();
    if (isCharacter(storedName) && isCharacter(actualName)) {
      // A stored bound is part of the contract and is matched exactly. STRING is stored as the unbounded width, which
      // accepts any character representation.
      int storedWidth = stored.getPrecision();
      boolean bounded = storedWidth != Integer.MAX_VALUE && storedWidth != RelDataType.PRECISION_NOT_SPECIFIED;
      return !bounded || storedWidth == actual.getPrecision();
    }
    if (isSingleFloat(storedName) && isSingleFloat(actualName)) {
      return true;
    }
    if (storedName != actualName) {
      return false;
    }
    if (storedName == SqlTypeName.DECIMAL) {
      return stored.getPrecision() == actual.getPrecision() && stored.getScale() == actual.getScale();
    }
    if (storedName == SqlTypeName.BINARY) {
      // A fixed width is part of the type, and is not equal to an unbounded one.
      return stored.getPrecision() == actual.getPrecision();
    }
    if (storedName == SqlTypeName.TIMESTAMP) {
      // Only an explicit narrowing is rejected: an explicit computed precision above an explicit stored one would need
      // a coercion that is not supported. An equal or lower precision, or an unspecified one on either side, passes
      // through as computed, without a cast.
      int storedPrecision = stored.getPrecision();
      int actualPrecision = actual.getPrecision();
      return storedPrecision == RelDataType.PRECISION_NOT_SPECIFIED
          || actualPrecision == RelDataType.PRECISION_NOT_SPECIFIED || actualPrecision <= storedPrecision;
    }
    return true;
  }

  private static boolean isCharacter(SqlTypeName name) {
    return name == SqlTypeName.CHAR || name == SqlTypeName.VARCHAR;
  }

  private static boolean isSingleFloat(SqlTypeName name) {
    return name == SqlTypeName.REAL || name == SqlTypeName.FLOAT;
  }

  private static boolean isWidening(RelDataType stored, RelDataType actual) {
    SqlTypeName storedName = stored.getSqlTypeName();
    SqlTypeName actualName = actual.getSqlTypeName();
    if (integralRank(actualName) > 0) {
      if (integralRank(storedName) > 0) {
        return integralRank(storedName) > integralRank(actualName);
      }
      return storedName == SqlTypeName.DECIMAL
          && stored.getPrecision() - stored.getScale() >= integralDigits(actualName);
    }
    if (isSingleFloat(actualName)) {
      return storedName == SqlTypeName.DOUBLE;
    }
    if (actualName == SqlTypeName.DECIMAL && storedName == SqlTypeName.DECIMAL) {
      return stored.getScale() >= actual.getScale()
          && stored.getPrecision() - stored.getScale() >= actual.getPrecision() - actual.getScale();
    }
    return false;
  }

  private static int integralRank(SqlTypeName name) {
    switch (name) {
      case TINYINT:
        return 1;
      case SMALLINT:
        return 2;
      case INTEGER:
        return 3;
      case BIGINT:
        return 4;
      default:
        return 0;
    }
  }

  private static int integralDigits(SqlTypeName name) {
    switch (name) {
      case TINYINT:
        return 3;
      case SMALLINT:
        return 5;
      case INTEGER:
        return 10;
      default:
        return 19;
    }
  }
}
