/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.utils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Category;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage;


/**
 * Late renaming of the base tables of an expanded native view.
 *
 * <p>While SQL is generated, every base-table scan is emitted under its canonical <em>source</em> identity as a
 * {@link ScanIdentifier}, so that type derivation validates against the captured source tables and never sees a
 * target name. Once all engine-specific rewrites are done, and immediately before the SQL is rendered, only these
 * marked relation nodes are replaced by the caller's target identities. Aliases, column names and CTE names are
 * never rewritten by spelling.
 */
public final class NativeScanTargets {
  private NativeScanTargets() {
  }

  /**
   * A relation node that stands for one occurrence of a base table. The mark survives copies of the node.
   */
  public static final class ScanIdentifier extends SqlIdentifier {
    private final CoralObjectId source;

    private ScanIdentifier(CoralObjectId source, SqlParserPos pos) {
      super(sourceNames(source), pos);
      this.source = source;
    }

    public CoralObjectId getSource() {
      return source;
    }

    @Override
    public SqlIdentifier clone(SqlParserPos pos) {
      return new ScanIdentifier(source, pos);
    }
  }

  /** The identifier under which a scan of {@code source} is emitted before targets are applied. */
  public static ScanIdentifier sourceIdentifier(CoralObjectId source) {
    return new ScanIdentifier(source, SqlParserPos.ZERO);
  }

  private static List<String> sourceNames(CoralObjectId id) {
    return qualifiedNames(id);
  }

  private static List<String> qualifiedNames(CoralObjectId id) {
    List<String> names = new ArrayList<>();
    names.add(id.getCatalog());
    names.addAll(id.getNamespace());
    names.add(id.getName());
    return names;
  }

  private static List<String> identifierKey(CoralObjectId id) {
    List<String> key = new ArrayList<>();
    for (String component : qualifiedNames(id)) {
      key.add(component.toLowerCase(Locale.ROOT));
    }
    return key;
  }

  /**
   * Replaces every marked scan relation of {@code sql} by its target.
   *
   * @param sql the SQL tree, after all engine-specific rewrites
   * @param recorded the scan identifiers created while the plan was converted to SQL. Each must still be present.
   * @param mapper maps a canonical source identity to the target identity, or to empty if there is none
   * @param rootId the root view, which starts every failure path
   * @param category the failure category of an unusable mapping or of a mapper failure
   * @param stage the failure stage
   * @param requiredNamespaceDepth the exact number of namespace components a target must have, or a negative value to
   *                               accept any depth
   * @return the SQL tree with targets applied; {@code sql} itself is not modified
   */
  public static SqlNode apply(SqlNode sql, List<ScanIdentifier> recorded,
      Function<CoralObjectId, Optional<CoralObjectId>> mapper, CoralObjectId rootId, Category category, Stage stage,
      int requiredNamespaceDepth) {
    Map<CoralObjectId, CoralObjectId> targets = new LinkedHashMap<>();
    // Target engines compare identifiers case-insensitively, so targets that differ only in case name one table.
    Map<List<String>, CoralObjectId> sourceOfTarget = new HashMap<>();
    Map<CoralObjectId, Integer> found = new HashMap<>();
    SqlNode mapped = sql.accept(new SqlShuttle() {
      @Override
      public SqlNode visit(SqlIdentifier id) {
        if (!(id instanceof ScanIdentifier)) {
          return id;
        }
        CoralObjectId source = ((ScanIdentifier) id).getSource();
        found.merge(source, 1, Integer::sum);
        CoralObjectId target = targets.get(source);
        if (target == null) {
          target = resolve(source);
          targets.put(source, target);
        }
        return new SqlIdentifier(qualifiedNames(target), id.getParserPosition());
      }

      private CoralObjectId resolve(CoralObjectId source) {
        List<CoralObjectId> path = java.util.Arrays.asList(rootId, source);
        Optional<CoralObjectId> target;
        try {
          target = mapper.apply(source);
        } catch (RuntimeException e) {
          throw NativeFailures.classify(e, category, stage, path);
        }
        if (target == null || !target.isPresent()) {
          throw new NativeViewResolutionException(category, stage, path, "no target is mapped for the base table",
              null);
        }
        CoralObjectId mappedTarget = target.get();
        if (requiredNamespaceDepth >= 0 && mappedTarget.getNamespace().size() != requiredNamespaceDepth) {
          throw new NativeViewResolutionException(category, stage, path,
              "the target must have exactly " + requiredNamespaceDepth + " namespace component(s)", null);
        }
        for (String component : qualifiedNames(mappedTarget)) {
          if (component.trim().isEmpty()) {
            throw new NativeViewResolutionException(category, stage, path,
                "the target has an empty catalog, namespace or name component", null);
          }
        }
        CoralObjectId previous = sourceOfTarget.put(identifierKey(mappedTarget), source);
        if (previous != null && !previous.equals(source)) {
          throw new NativeViewResolutionException(category, stage, path,
              "two distinct base tables are mapped to the same target", null);
        }
        return mappedTarget;
      }
    });
    Map<CoralObjectId, Integer> expected = new HashMap<>();
    for (ScanIdentifier scan : recorded) {
      expected.merge(scan.getSource(), 1, Integer::sum);
    }
    for (Map.Entry<CoralObjectId, Integer> entry : expected.entrySet()) {
      if (found.getOrDefault(entry.getKey(), 0) < entry.getValue()) {
        throw new NativeViewResolutionException(category, stage, java.util.Arrays.asList(rootId, entry.getKey()),
            "a base-table occurrence was lost while the SQL was rewritten", null);
      }
    }
    return mapped;
  }
}
