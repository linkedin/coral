/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.schema.avro;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelCollation;
import org.apache.calcite.rel.RelFieldCollation;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.CorrelationId;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.rex.RexCorrelVariable;
import org.apache.calcite.rex.RexFieldAccess;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.util.ImmutableBitSet;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;


/**
 * Tracks, outside any Avro schema, which slots of a native plan carry a column of a Hive table for which no field of
 * the table's Avro schema could be chosen. Such a slot is merely carried by the rows of the plan until something
 * consumes it: a projected expression, a predicate, a join, sort or group key, an aggregate argument or a result of
 * the view. Only that consumption fails inference, and the failure names the Hive column and its base table. The
 * association follows the ordinal of a slot through the operators of the plan and is never part of a schema, so no
 * name a view author can choose can be mistaken for it.
 */
final class UnavailableScanFields {
  /** A column that no Avro field could be chosen for, with the table it belongs to. */
  private static final class Column {
    private final String name;
    private final CoralObjectId base;

    private Column(String name, CoralObjectId base) {
      this.name = name;
      this.base = base;
    }
  }

  private final CoralObjectId rootId;
  private final Map<RelNode, Map<Integer, Column>> slots = new IdentityHashMap<>();

  UnavailableScanFields(CoralObjectId rootId) {
    this.rootId = rootId;
  }

  /** Records that the column at {@code ordinal} of {@code scan} has no Avro field. */
  void scanColumn(RelNode scan, int ordinal, String column, CoralObjectId base) {
    slots.computeIfAbsent(scan, k -> new HashMap<>()).put(ordinal, new Column(column, base));
  }

  /** True if the slot at {@code ordinal} of the rows of {@code node} is unavailable. */
  boolean isUnavailable(RelNode node, int ordinal) {
    return of(node).containsKey(ordinal);
  }

  private Map<Integer, Column> of(RelNode node) {
    Map<Integer, Column> found = slots.get(node);
    return found == null ? Collections.<Integer, Column> emptyMap() : found;
  }

  private void set(RelNode node, Map<Integer, Column> value) {
    if (!value.isEmpty()) {
      slots.put(node, value);
    }
  }

  /** Fails if any of {@code ordinals} of the rows of {@code input} is an unavailable slot. */
  private void consume(RelNode input, Iterable<Integer> ordinals) {
    Map<Integer, Column> unavailable = of(input);
    if (unavailable.isEmpty()) {
      return;
    }
    for (int ordinal : ordinals) {
      Column column = unavailable.get(ordinal);
      if (column != null) {
        throw new NativeViewResolutionException(NativeViewResolutionException.Category.INFERENCE,
            NativeViewResolutionException.Stage.INFER, java.util.Arrays.asList(rootId, column.base),
            "the column '" + column.name + "' of the base table has no unique field in its Avro schema", null);
      }
    }
  }

  private void consumeExpressions(RelNode input, List<? extends RexNode> expressions) {
    if (of(input).isEmpty()) {
      return;
    }
    for (RexNode expression : expressions) {
      if (expression != null) {
        consume(input, RelOptUtil.InputFinder.bits(expression));
      }
    }
  }

  private static Iterable<Integer> ordinals(ImmutableBitSet bits) {
    return bits.asList();
  }

  /** A filter reads what its condition uses and forwards its input's slots. */
  void filter(RelNode filter, RelNode input, RexNode condition) {
    consumeExpressions(input, Collections.singletonList(condition));
    set(filter, new HashMap<>(of(input)));
  }

  /**
   * A projection forwards a slot that an expression only copies, and reads every other slot its expressions use.
   * @param reads true if even a plain copy is a read, as for the projection that produces the result of the view
   */
  void project(RelNode project, RelNode input, List<RexNode> expressions, boolean reads) {
    Map<Integer, Column> unavailable = of(input);
    if (unavailable.isEmpty()) {
      return;
    }
    Map<Integer, Column> out = new HashMap<>();
    for (int i = 0; i < expressions.size(); i++) {
      RexNode expression = expressions.get(i);
      if (!reads && expression instanceof org.apache.calcite.rex.RexInputRef) {
        Column column = unavailable.get(((org.apache.calcite.rex.RexInputRef) expression).getIndex());
        if (column != null) {
          out.put(i, column);
        }
      } else {
        consume(input, RelOptUtil.InputFinder.bits(expression));
      }
    }
    set(project, out);
  }

  /** A join reads what its condition uses and forwards the slots of both sides, the right ones after the left. */
  void join(RelNode join, RelNode left, RelNode right, RexNode condition) {
    Map<Integer, Column> out = new HashMap<>(of(left));
    int offset = left.getRowType().getFieldCount();
    for (Map.Entry<Integer, Column> entry : of(right).entrySet()) {
      out.put(offset + entry.getKey(), entry.getValue());
    }
    if (out.isEmpty()) {
      return;
    }
    for (int ordinal : RelOptUtil.InputFinder.bits(condition)) {
      Column column = out.get(ordinal);
      if (column != null) {
        consume(left.getRowType().getFieldCount() > ordinal ? left : right,
            Collections.singletonList(ordinal < offset ? ordinal : ordinal - offset));
      }
    }
    set(join, out);
  }

  /** A correlate forwards the slots of both sides and reads the left slots that its right side refers to. */
  void correlate(RelNode correlate, RelNode left, RelNode right, CorrelationId id) {
    Map<Integer, Column> out = new HashMap<>(of(left));
    int offset = left.getRowType().getFieldCount();
    for (Map.Entry<Integer, Column> entry : of(right).entrySet()) {
      out.put(offset + entry.getKey(), entry.getValue());
    }
    if (out.isEmpty()) {
      return;
    }
    if (!of(left).isEmpty()) {
      new RelVisitor() {
        @Override
        public void visit(RelNode node, int ordinal, RelNode parent) {
          node.accept(new RexShuttle() {
            @Override
            public RexNode visitFieldAccess(RexFieldAccess fieldAccess) {
              if (fieldAccess.getReferenceExpr() instanceof RexCorrelVariable
                  && ((RexCorrelVariable) fieldAccess.getReferenceExpr()).id.equals(id)) {
                consume(left, Collections.singletonList(fieldAccess.getField().getIndex()));
              }
              return super.visitFieldAccess(fieldAccess);
            }
          });
          super.visit(node, ordinal, parent);
        }
      }.go(right);
    }
    set(correlate, out);
  }

  /**
   * A union forwards a slot that any of its arms lacks a field for. A union that removes duplicates compares whole
   * rows, so it reads every slot.
   */
  void union(RelNode union, List<RelNode> inputs, boolean all) {
    Map<Integer, Column> out = new HashMap<>();
    for (RelNode input : inputs) {
      if (!all) {
        consume(input, of(input).keySet());
      }
      for (Map.Entry<Integer, Column> entry : of(input).entrySet()) {
        out.putIfAbsent(entry.getKey(), entry.getValue());
      }
    }
    set(union, out);
  }

  /** A sort reads its keys and forwards its input's slots. */
  void sort(RelNode sort, RelNode input, RelCollation collation) {
    List<Integer> keys = new java.util.ArrayList<>();
    for (RelFieldCollation field : collation.getFieldCollations()) {
      keys.add(field.getFieldIndex());
    }
    consume(input, keys);
    set(sort, new HashMap<>(of(input)));
  }

  /** An aggregate reads its group keys and the arguments, filters and orderings of its calls, and forwards nothing. */
  void aggregate(LogicalAggregate aggregate, RelNode input) {
    if (of(input).isEmpty()) {
      return;
    }
    consume(input, ordinals(aggregate.getGroupSet()));
    for (AggregateCall call : aggregate.getAggCallList()) {
      consume(input, call.getArgList());
      if (call.filterArg >= 0) {
        consume(input, Collections.singletonList(call.filterArg));
      }
      for (RelFieldCollation field : call.getCollation().getFieldCollations()) {
        consume(input, Collections.singletonList(field.getFieldIndex()));
      }
    }
  }

  /** An operator this tracking does not model reads every unavailable slot of its inputs. */
  void other(RelNode node) {
    for (RelNode input : node.getInputs()) {
      consume(input, of(input).keySet());
    }
  }
}
