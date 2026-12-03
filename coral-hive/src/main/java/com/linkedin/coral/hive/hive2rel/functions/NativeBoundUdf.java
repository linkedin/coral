/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel.functions;

import java.util.List;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;


/**
 * A dynamically loaded UDF of a native view, bound to the declaration (implementation class and ordered artifacts) and
 * the number of operands of one call. Validation looks a function up again by its name, which for any other UDF is
 * the implementation class alone, so calls that differ in artifacts or operand counts would find one another's
 * operator. This operator names itself with a {@link BoundName} that only it can create, which an operator table
 * resolves to exactly this operator, and so Calcite still checks the operands and infers the type with the
 * declaration the call was authored with. Two bound operators are never equal unless they are the same object.
 */
public final class NativeBoundUdf extends VersionedSqlUserDefinedFunction {
  private final BoundName boundName;

  NativeBoundUdf(SqlUserDefinedFunction sqlUdf, List<String> artifacts, String authoredName, String className) {
    super(sqlUdf, artifacts, authoredName, className);
    this.boundName = new BoundName(this);
  }

  @Override
  public SqlIdentifier getNameAsId() {
    return boundName;
  }

  @Override
  public boolean isNativeBound() {
    return true;
  }

  @Override
  SqlUserDefinedFunction restored(SqlUserDefinedFunction selected) {
    // Validation selects this operator through its bound name: it is kept as it is, not rebuilt from its class.
    return selected instanceof NativeBoundUdf ? selected : super.restored(selected);
  }

  @Override
  public boolean equals(Object o) {
    return this == o;
  }

  @Override
  public int hashCode() {
    return System.identityHashCode(this);
  }

  /** The name under which an operator table finds the one bound operator it was made for. */
  public static final class BoundName extends SqlIdentifier {
    private final NativeBoundUdf operator;

    private BoundName(NativeBoundUdf operator) {
      super(ImmutableList.of(operator.getName()), SqlParserPos.ZERO);
      this.operator = operator;
    }

    public SqlUserDefinedFunction operator() {
      return operator;
    }
  }
}
