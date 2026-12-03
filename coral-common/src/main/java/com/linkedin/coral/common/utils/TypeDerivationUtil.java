/**
 * Copyright 2023-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.utils;

import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;

import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql.validate.SqlValidatorException;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;


/**
 * This is a utility class which helps derive the RelDataType of a given SqlNode.
 */
public class TypeDerivationUtil {
  private final SqlValidator sqlValidator;
  // Set instead of a validator for generated native SQL: each candidate is validated, and its type read, by the owner
  // of the candidate, which hands back nothing but the type.
  private final NativeCandidateTypes candidateTypes;
  private final List<SqlSelect> topSelectNodes = new ArrayList<>();
  // Non-null only for native views, where terminal failures must not be mistaken for candidate validation misses.
  private final NativeViewResolutionException.Stage nativeStage;
  private final CoralObjectId nativeRootId;

  /**
   * Derives the type of the first projected expression of a generated SELECT. The implementation owns everything
   * needed to validate the candidate and releases it before returning, whatever the outcome: only the type, created by
   * the factory it exposes, leaves.
   */
  public interface NativeCandidateTypes {
    /**
     * @throws InterruptedException if the derivation was interrupted
     */
    RelDataType typeOf(SqlNode candidate) throws InterruptedException;

    RelDataTypeFactory getTypeFactory();
  }

  public TypeDerivationUtil(SqlValidator sqlValidator, SqlNode topSqlNode) {
    this(sqlValidator, null, topSqlNode, null, null);
  }

  private TypeDerivationUtil(SqlValidator sqlValidator, NativeCandidateTypes candidateTypes, SqlNode topSqlNode,
      NativeViewResolutionException.Stage nativeStage, CoralObjectId nativeRootId) {
    this.sqlValidator = sqlValidator;
    this.candidateTypes = candidateTypes;
    this.nativeStage = nativeStage;
    this.nativeRootId = nativeRootId;
    topSqlNode.accept(new SqlNodePreprocessorForTypeDerivation());
  }

  /**
   * Creates a derivation helper for native view resolution. Candidate SELECTs are still retried after an ordinary
   * validation miss, but a {@link NativeViewResolutionException}, an {@link Error} or an interruption stops the
   * derivation at once, including when Calcite has wrapped it in a {@link CalciteContextException}. A typed failure and
   * an {@code Error} surface unchanged; an interruption restores the interrupt flag and surfaces as an
   * {@link NativeViewResolutionException.Category#INTERRUPTED} failure at {@code stage} for {@code rootId}.
   */
  public static TypeDerivationUtil forNativeView(SqlValidator sqlValidator, SqlNode topSqlNode,
      NativeViewResolutionException.Stage stage, CoralObjectId rootId) {
    return new TypeDerivationUtil(sqlValidator, null, topSqlNode, stage, rootId);
  }

  /**
   * Like {@link #forNativeView(SqlValidator, SqlNode, NativeViewResolutionException.Stage, CoralObjectId)}, for
   * generated SQL whose candidates are validated, one at a time, by {@code candidateTypes}.
   */
  public static TypeDerivationUtil forNativeView(NativeCandidateTypes candidateTypes, SqlNode topSqlNode,
      NativeViewResolutionException.Stage stage, CoralObjectId rootId) {
    return new TypeDerivationUtil(null, candidateTypes, topSqlNode, stage, rootId);
  }

  /**
   * This method derives the RelDataType for a given SqlNode.
   * It constructs a dummy SqlSelect object with the passed SqlNode as a field and iterates over each of the top-level SELECT statements.
   * If the SqlNode passes validation with the SqlValidator instance, then the method returns the validated node's RelDataType.
   * If the method is unable to derive the RelDataType for the given SqlNode, it throws a RuntimeException.
   *
   * The method uses a list named 'topSelectNodes', to store all the top-level SqlSelects from the original "topSqlNode".
   * It does this to handle data type derivation in SQL statements that use a UNION ALL operator.
   * Since a UNION ALL operator cannot be represented as a unified SQL Select statement, it is necessary to use a list
   * to store both SELECT statements separately. Example SQL:
   *
   * SELECT *
   * FROM `test`.`tablea`
   * UNION ALL
   * SELECT *
   * FROM `test`.`tableb`
   * WHERE `concat`(CURRENT_DATE, `tableb`.`a`) = 'some string'
   *
   * @param sqlNode The SqlNode for which the RelDataType needs to be derived.
   * @return The RelDataType derived for the given SqlNode.
   * @throws RuntimeException if the RelDataType cannot be derived for the given SqlNode.
   */
  public RelDataType getRelDataType(SqlNode sqlNode) {
    if (sqlValidator == null && candidateTypes == null) {
      throw new RuntimeException("SqlValidator does not exist to derive the RelDataType for SqlNode: " + sqlNode);
    }

    if (candidateTypes == null) {
      RelDataType cachedDataType = sqlValidator.getValidatedNodeTypeIfKnown(sqlNode);
      if (cachedDataType != null) {
        return cachedDataType;
      }
    }

    // Retained so the terminal RuntimeException can report why derivation failed. Candidate SELECTs are
    // tried in turn and individual failures are expected, so they are not logged.
    Throwable lastFailure = null;

    for (SqlSelect topSqlSelectNode : topSelectNodes) {
      final SqlSelect dummySqlSelect = new SqlSelect(topSqlSelectNode.getParserPosition(), null,
          SqlNodeList.of(sqlNode), topSqlSelectNode.getFrom(), topSqlSelectNode.getWhere(), topSqlSelectNode.getGroup(),
          topSqlSelectNode.getHaving(), topSqlSelectNode.getWindowList(), topSqlSelectNode.getOrderList(),
          topSqlSelectNode.getOffset(), topSqlSelectNode.getFetch());

      try {
        if (candidateTypes != null) {
          return candidateTypes.typeOf(dummySqlSelect);
        }
        SqlNode validated = sqlValidator.validate(dummySqlSelect);
        // A native validator validates a copy of the candidate, so the type is read from the node it returns.
        return sqlValidator.getValidatedNodeType(nativeStage != null ? validated : dummySqlSelect).getFieldList().get(0)
            .getType();
      } catch (Throwable t) {
        lastFailure = candidateFailure(t);
      }
    }

    // Additional attempt to derive RelDataType of the input sqlNode by validating the topSelectNode.
    // This is particularly useful when the input is defined as an alias in topSelectNode's selectList.
    // For example, when the topSelectNode is: `SELECT a AS tmp FROM foo WHERE tmp > 5`.
    // Previous attempts would try validating dummySqlNode: `SELECT tmp FROM foo WHERE tmp > 5`, which would fail RelDataType derivation.
    try {
      final SqlSelect dummySqlSelect = new SqlSelect(topSelectNodes.get(0).getParserPosition(), null,
          SqlNodeList.of(sqlNode), topSelectNodes.get(0), null, null, null, null, null, null, null);
      if (candidateTypes != null) {
        return candidateTypes.typeOf(dummySqlSelect);
      }
      SqlNode validated = sqlValidator.validate(dummySqlSelect);
      if (nativeStage != null) {
        return sqlValidator.getValidatedNodeType(validated).getFieldList().get(0).getType();
      }
      return sqlValidator.getValidatedNodeType(sqlNode);
    } catch (Throwable t) {
      lastFailure = candidateFailure(t);
    }

    // Chain the cause: without it this message masks the real failure (e.g. an authorization denial
    // while loading a base table's schema).
    if (nativeStage != null) {
      // A native view's SQL is never rendered into a diagnostic: the cause is the last validation failure itself.
      throw new RuntimeException("Failed to derive the RelDataType for a native view expression", lastFailure);
    }
    throw new RuntimeException(String.format("Failed to derive the RelDataType for SqlNode: %s with topSqlNode: %s",
        sqlNode, topSelectNodes.get(0)), lastFailure);
  }

  /**
   * Returns {@code t} when it is an ordinary candidate miss. For native views, throws instead when {@code t}, or the
   * failure Calcite wrapped in a {@link CalciteContextException}, is terminal.
   */
  private Throwable candidateFailure(Throwable t) {
    if (nativeStage == null) {
      return t;
    }
    Throwable hidden = NativeFailures.hiddenTerminal(t);
    if (hidden instanceof Error) {
      throw (Error) hidden;
    }
    for (Throwable current = t; current != null; current = current.getCause()) {
      if (current instanceof NativeViewResolutionException) {
        throw (NativeViewResolutionException) current;
      }
      if (current instanceof Error) {
        throw (Error) current;
      }
      if (isInterruption(current)) {
        throw interrupted(current);
      }
      if (!(current instanceof CalciteContextException)) {
        break;
      }
    }
    if (hidden != null) {
      throw interrupted(hidden);
    }
    if (!isCandidateMiss(t)) {
      // Not a validation rejection of this candidate: another candidate would not make it any less unexpected.
      if (t instanceof RuntimeException) {
        throw (RuntimeException) t;
      }
      throw new IllegalStateException("unexpected failure while deriving a data type", t);
    }
    return t;
  }

  private NativeViewResolutionException interrupted(Throwable cause) {
    Thread.currentThread().interrupt();
    return new NativeViewResolutionException(NativeViewResolutionException.Category.INTERRUPTED, nativeStage,
        Collections.singletonList(nativeRootId), "interrupted while deriving a data type", cause);
  }

  /** A candidate miss is a validator rejection, which Calcite reports directly or in a {@link CalciteContextException}. */
  private static boolean isCandidateMiss(Throwable t) {
    Throwable current = t;
    while (current instanceof CalciteContextException && current.getCause() != null) {
      current = current.getCause();
    }
    return current instanceof SqlValidatorException;
  }

  private static boolean isInterruption(Throwable t) {
    return t instanceof InterruptedException || t instanceof InterruptedIOException
        || t instanceof ClosedByInterruptException || t instanceof CancellationException;
  }

  public RelDataType leastRestrictive(List<RelDataType> types) {
    return (candidateTypes != null ? candidateTypes.getTypeFactory() : sqlValidator.getTypeFactory())
        .leastRestrictive(types);
  }

  private class SqlNodePreprocessorForTypeDerivation extends SqlShuttle {
    @Override
    public SqlNode visit(SqlCall sqlCall) {
      if (sqlCall instanceof SqlSelect) {
        // Updates selectList of a SqlSelect node
        // to correctly handle t.* type nodes for accurate data type derivation
        if (((SqlSelect) sqlCall).getSelectList() == null) {
          List<String> names = new ArrayList<>();
          names.add("*");
          List<SqlParserPos> sqlParserPos = Collections.nCopies(names.size(), SqlParserPos.ZERO);
          SqlNode star = SqlIdentifier.star(names, SqlParserPos.ZERO, sqlParserPos);
          ((SqlSelect) sqlCall).setSelectList(SqlNodeList.of(star));
        }
        topSelectNodes.add((SqlSelect) sqlCall);
      }
      return super.visit(sqlCall);
    }
  }
}
