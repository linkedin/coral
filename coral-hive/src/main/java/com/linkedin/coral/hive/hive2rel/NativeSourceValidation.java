/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import org.apache.calcite.sql.validate.SqlValidator;

import com.linkedin.coral.hive.hive2rel.functions.HiveFunctionResolver;


/**
 * A validator over the captured base tables of a {@link NativeViewResolution}, for SQL trees whose relations are
 * fully qualified canonical identities, together with the function resolver the validator uses. It is created by
 * {@link NativeViewResolution#newSourceValidation()} and is valid only while that request is open.
 */
public final class NativeSourceValidation {
  private final SqlValidator validator;
  private final HiveFunctionResolver functionResolver;

  NativeSourceValidation(SqlValidator validator, HiveFunctionResolver functionResolver) {
    this.validator = validator;
    this.functionResolver = functionResolver;
  }

  public SqlValidator getValidator() {
    return validator;
  }

  /** Dynamically resolved functions can be registered here so that the validator can derive their types. */
  public HiveFunctionResolver getFunctionResolver() {
    return functionResolver;
  }
}
