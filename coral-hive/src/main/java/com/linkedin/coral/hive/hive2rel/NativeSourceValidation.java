/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;

import com.linkedin.coral.common.utils.TypeDerivationUtil;
import com.linkedin.coral.hive.hive2rel.functions.HiveFunctionResolver;


/**
 * The type derivation context of the SQL generated from a native plan, whose relations are fully qualified canonical
 * identities of base tables that a {@link NativeViewResolution} has captured, together with the function resolver the
 * derivation uses. It is created by {@link NativeViewResolution#newSourceValidation()} and is valid only while that
 * request is open. It derives the type of a candidate expression and hands back nothing but that type: no validator,
 * validated tree or scope of a candidate is ever exposed.
 */
public final class NativeSourceValidation implements TypeDerivationUtil.NativeCandidateTypes {
  private final NativeGeneratedCandidateRunner runner;
  private final SqlOperatorTable operatorTable;
  private final CalciteCatalogReader catalogReader;
  private final HiveFunctionResolver functionResolver;

  NativeSourceValidation(NativeGeneratedCandidateRunner runner, SqlOperatorTable operatorTable,
      CalciteCatalogReader catalogReader, HiveFunctionResolver functionResolver) {
    this.runner = runner;
    this.operatorTable = operatorTable;
    this.catalogReader = catalogReader;
    this.functionResolver = functionResolver;
  }

  @Override
  public RelDataType typeOf(SqlNode candidate) throws InterruptedException {
    return runner.typeOf(candidate, operatorTable, catalogReader);
  }

  @Override
  public RelDataTypeFactory getTypeFactory() {
    return runner.getTypeFactory();
  }

  /** Dynamically resolved functions can be registered here so that derivation can derive their types. */
  public HiveFunctionResolver getFunctionResolver() {
    return functionResolver;
  }
}
