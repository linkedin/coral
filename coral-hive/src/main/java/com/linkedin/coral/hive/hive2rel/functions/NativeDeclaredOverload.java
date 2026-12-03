/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel.functions;

import java.util.List;

import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;


/**
 * One registered overload of a declared native UDF, with the declaration of the call it was selected for. Its real
 * operand checker and return type inference are those of the registered overload. Its name is private and the same for
 * every call that selects it for that declaration, so calls of another declaration, or another overload, compare
 * apart where Calcite compares by name; {@link #getImplementationName()} is still the registered class.
 */
public final class NativeDeclaredOverload extends VersionedSqlUserDefinedFunction {
  private final String implementationName;
  private final SqlIdentifier groupName;

  NativeDeclaredOverload(SqlUserDefinedFunction registered, String comparisonName, List<String> artifacts,
      String authoredName, String className, SqlIdentifier groupName) {
    super(registered, comparisonName, artifacts, authoredName, className);
    this.implementationName = registered.getName();
    this.groupName = groupName;
  }

  @Override
  public SqlIdentifier getNameAsId() {
    // Validation looks the overloads of the declaration up again by this trusted name, whatever is picked.
    return groupName;
  }

  @Override
  public String getImplementationName() {
    return implementationName;
  }

  @Override
  public boolean isNativeBound() {
    return true;
  }

  @Override
  SqlUserDefinedFunction restored(SqlUserDefinedFunction selected) {
    return selected instanceof NativeDeclaredOverload ? selected : super.restored(selected);
  }
}
