/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import javax.annotation.Nullable;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;

import static com.linkedin.coral.hive.hive2rel.HiveSqlConformance.HIVE_SQL;


/**
 * Validates the candidates that type derivation tries on generated SQL, one at a time, for all the renders of one
 * request. A candidate is a validator together with the copy of the SQL it validates; it exists only between its
 * acquisition and the end of the single type lookup it serves, and this class is the only place that holds it. What
 * leaves is the type, made by the request's own factory, so nothing of a candidate, its scopes, namespaces or type
 * entries, can outlive the attempt, whether it returned, missed, failed terminally or was interrupted.
 */
final class NativeGeneratedCandidateRunner {
  /** What an attempt owns while it runs. */
  private static final class Candidate {
    private NativeGeneratedValidator validator;
    private SqlNode validated;

    private Candidate(NativeGeneratedValidator validator) {
      this.validator = validator;
    }
  }

  private final NativeViewResolution request;
  private final JavaTypeFactory typeFactory;
  private Candidate active;
  private long created;
  @Nullable
  private NativeViewResolution.BeforeGeneratedCandidateValidation before;

  NativeGeneratedCandidateRunner(NativeViewResolution request, JavaTypeFactory typeFactory) {
    this.request = request;
    this.typeFactory = typeFactory;
  }

  JavaTypeFactory getTypeFactory() {
    return typeFactory;
  }

  int live() {
    return active == null ? 0 : 1;
  }

  long created() {
    return created;
  }

  void setBefore(@Nullable NativeViewResolution.BeforeGeneratedCandidateValidation hook) {
    this.before = hook;
  }

  /**
   * The type of the first projected expression of {@code candidate}, validated over a private copy of it with the given
   * shared, provider-free configuration.
   */
  RelDataType typeOf(SqlNode candidate, SqlOperatorTable operatorTable, CalciteCatalogReader catalogReader)
      throws InterruptedException {
    if (active != null) {
      throw new IllegalStateException("A generated candidate is already being validated");
    }
    Candidate attempt =
        new Candidate(new NativeGeneratedValidator(operatorTable, catalogReader, typeFactory, HIVE_SQL, request));
    active = attempt;
    created++;
    try {
      if (before != null) {
        before.run();
      }
      attempt.validated = attempt.validator.validate(candidate);
      return attempt.validator.getValidatedNodeType(attempt.validated).getFieldList().get(0).getType();
    } finally {
      attempt.validator = null;
      attempt.validated = null;
      active = null;
    }
  }
}
