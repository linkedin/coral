/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.runtime.Resources;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.validate.SqlConformance;
import org.apache.calcite.sql.validate.SqlValidatorException;


/**
 * The validator of one native view definition. It differs from {@link HiveSqlValidator} in one respect: when Calcite
 * has exhausted its search for a relation and reports that it was not found, the failure is reported as a typed
 * absence of the qualified identity that was looked up, instead of a generic validation error. The decision is made
 * on the structured relation node and the kind of validation error, never on a localized message.
 */
final class NativeSqlValidator extends HiveSqlValidator {
  private static final Field RESOURCE_METHOD = resourceMethodField();

  private final NativeViewScope scope;

  NativeSqlValidator(SqlOperatorTable operatorTable, CalciteCatalogReader catalogReader, JavaTypeFactory typeFactory,
      SqlConformance conformance, NativeViewScope scope) {
    super(operatorTable, catalogReader, typeFactory, conformance);
    this.scope = scope;
  }

  @Override
  public CalciteContextException newValidationError(SqlNode node, Resources.ExInst<SqlValidatorException> e) {
    if (node instanceof SqlIdentifier && isRelationNotFound(e)) {
      throw scope.missingRelation((SqlIdentifier) node);
    }
    return super.newValidationError(node, e);
  }

  private static boolean isRelationNotFound(Resources.ExInst<SqlValidatorException> error) {
    if (RESOURCE_METHOD == null) {
      return false;
    }
    try {
      Method method = (Method) RESOURCE_METHOD.get(error);
      return method.getName().startsWith("objectNotFound");
    } catch (IllegalAccessException e) {
      return false;
    }
  }

  /** Calcite exposes the resource a validation error was created from only through a protected field. */
  private static Field resourceMethodField() {
    try {
      Field field = Resources.Element.class.getDeclaredField("method");
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }
}
