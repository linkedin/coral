/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.runtime.Resources;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.validate.SqlConformance;
import org.apache.calcite.sql.validate.SqlValidatorException;

import com.linkedin.coral.common.catalog.NativeViewResolutionException;


/**
 * The validator of one native view definition. It differs from {@link HiveSqlValidator} in one respect: when Calcite
 * reports an error on a relation of the definition whose absence the request has confirmed, the failure is the typed
 * absence of that qualified identity instead of a generic validation error. The decision rests on the structured
 * relation node and on what the request captured, never on the kind or text of Calcite's error.
 */
final class NativeSqlValidator extends HiveSqlValidator {
  private final NativeViewScope scope;

  NativeSqlValidator(SqlOperatorTable operatorTable, CalciteCatalogReader catalogReader, JavaTypeFactory typeFactory,
      SqlConformance conformance, NativeViewScope scope) {
    super(operatorTable, catalogReader, typeFactory, conformance);
    this.scope = scope;
  }

  @Override
  public CalciteContextException newValidationError(SqlNode node, Resources.ExInst<SqlValidatorException> e) {
    if (node instanceof SqlIdentifier) {
      NativeViewResolutionException missing = scope.confirmedMissing((SqlIdentifier) node);
      if (missing != null) {
        throw missing;
      }
    }
    return super.newValidationError(node, e);
  }
}
