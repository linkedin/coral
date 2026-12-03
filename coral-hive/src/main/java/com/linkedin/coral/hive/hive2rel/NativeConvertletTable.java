/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.math.BigDecimal;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql2rel.SqlRexConvertlet;


/**
 * The convertlets of a native view definition. They differ from {@link CoralConvertletTable} in how an array index
 * is normalized: Coral's intermediate form indexes arrays from one, and the index of an {@code ITEM} is shifted once
 * the collection it indexes has been bound, from that collection's own type in the scope where the call is written.
 * The type of the collection is never derived ahead of validation, so a map key, or an array in another branch of
 * the definition, can never decide how this call is converted.
 */
final class NativeConvertletTable extends CoralConvertletTable {
  @Override
  public SqlRexConvertlet get(SqlCall call) {
    SqlRexConvertlet convertlet = super.get(call);
    if (convertlet == null || !"ITEM".equalsIgnoreCase(call.getOperator().getName())) {
      return convertlet;
    }
    return (cx, itemCall) -> {
      RexNode converted = convertlet.convertCall(cx, itemCall);
      if (!(converted instanceof RexCall) || ((RexCall) converted).getOperands().size() != 2
          || ((RexCall) converted).getOperands().get(0).getType().getSqlTypeName() != SqlTypeName.ARRAY) {
        return converted;
      }
      RexCall item = (RexCall) converted;
      RexBuilder builder = cx.getRexBuilder();
      RexNode index = item.getOperands().get(1);
      RexNode shifted;
      if (index instanceof RexLiteral && index.getType().getSqlTypeName() == SqlTypeName.INTEGER) {
        BigDecimal value = (BigDecimal) ((RexLiteral) index).getValue();
        shifted = builder.makeExactLiteral(value.add(BigDecimal.ONE), index.getType());
      } else {
        shifted = builder.makeCall(SqlStdOperatorTable.PLUS, index, builder.makeExactLiteral(BigDecimal.ONE));
      }
      return builder.makeCall(item.getType(), item.getOperator(), ImmutableList.of(item.getOperands().get(0), shifted));
    };
  }
}
