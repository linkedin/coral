/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel.functions;

import java.util.List;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.parser.SqlParserPos;


/**
 * A call of a declared UDF whose implementation class is registered with several overloads. Calcite picks the overload
 * from the operands, as it does for any overloaded function, but from this group alone: the registered overloads, each
 * one a {@link NativeDeclaredOverload} of the declaration of the call, so whichever is picked keeps its real
 * signature and the declaration. The group names itself with a {@link GroupName} that only it can create, which an
 * operator table resolves to exactly those overloads. Its own name is private to its declaration.
 */
public final class NativeOverloadGroup extends SqlUnresolvedFunction {
  private final GroupName groupName;

  private NativeOverloadGroup(String comparisonName, GroupName groupName) {
    super(new SqlIdentifier(comparisonName, SqlParserPos.ZERO), null, null, null, null,
        SqlFunctionCategory.USER_DEFINED_FUNCTION);
    this.groupName = groupName;
  }

  /**
   * @param comparisonName the name the group and each of its overloads compare by, private to the declaration
   */
  static NativeOverloadGroup of(String comparisonName, List<SqlOperator> registered, List<String> artifacts,
      String authoredName, String className) {
    GroupName name = new GroupName(comparisonName);
    ImmutableList.Builder<SqlOperator> overloads = ImmutableList.builder();
    for (int i = 0; i < registered.size(); i++) {
      overloads
          .add(new NativeDeclaredOverload((org.apache.calcite.sql.validate.SqlUserDefinedFunction) registered.get(i),
              comparisonName, artifacts, authoredName, className, name));
    }
    name.candidates = overloads.build();
    return new NativeOverloadGroup(comparisonName, name);
  }

  @Override
  public SqlIdentifier getNameAsId() {
    return groupName;
  }

  /** The name under which an operator table finds the declared overloads of one group. */
  public static final class GroupName extends SqlIdentifier {
    private List<SqlOperator> candidates;

    private GroupName(String comparisonName) {
      super(ImmutableList.of(comparisonName), SqlParserPos.ZERO);
    }

    public List<SqlOperator> candidates() {
      return candidates;
    }
  }
}
