/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.sql.SqlBasicCall;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlJoin;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.SqlWith;
import org.apache.calcite.sql.SqlWithItem;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.util.Util;

import com.linkedin.coral.common.catalog.CoralObjectId;


/**
 * Rewrites the relations a native definition reads to fully qualified identities, in place, before the definition is
 * validated. Each relation is qualified by its own form, once: an unqualified name by the definition's default catalog
 * and namespace, a name whose first part is a recognized catalog by that catalog, and any other name by the default
 * catalog. The names are then resolved to the identity of one provider object, so validation only ever sees the
 * exact spelling of that identity.
 *
 * <p>Names that Calcite binds before any catalog lookup are left alone: a name that refers to a common table
 * expression in scope. Only relations in {@code FROM} positions, at any depth, are rewritten.
 *
 * <p>Declarations are the only thing decided here. A reference written {@code name.rest} whose first name is an alias
 * of an enclosing block is rewritten when that alias was renamed. Whether a reference spells a relation by its
 * physical path, as in {@code ns.table.col} or {@code catalog.ns.table.*}, depends on what the inputs of its scope
 * expose, which only the validator knows; {@link NativeSqlValidator} decides it there. For it to be able to name each
 * occurrence unambiguously, every occurrence without an explicit alias whose name is declared again by another
 * occurrence of its block, or by any block nested in it, is given an alias of its own here.
 */
final class NativeRelationQualifier {
  private final NativeViewScope scope;
  private final List<Occurrence> occurrences = new ArrayList<>();
  private final List<Frame> frames = new ArrayList<>();
  private final List<AliasInput> aliasInputs = new ArrayList<>();
  private final Map<SqlNode, NativeViewScope.Transport> transports = new IdentityHashMap<>();
  private final Set<String> allNames = new HashSet<>();

  /**
   * @param scope resolves the names of a relation as written to its identity
   */
  NativeRelationQualifier(NativeViewScope scope) {
    this.scope = scope;
  }

  void qualify(SqlNode root) {
    visit(root, new HashMap<String, String>(), null);
    for (Frame frame : frames) {
      separateImplicitCollisions(frame);
      for (Occurrence occurrence : frame.occurrences) {
        // A name that another declaration of the block shares is a duplicate, and is never renamed to hide it from
        // validation, whether the declarations are explicit or implicit and whatever a nested block declares.
        if (frame.descendantNames.contains(lower(occurrence.alias))
            && frame.nameCounts.get(lower(occurrence.alias)) == 1) {
          occurrence.needsAlias = true;
        }
      }
    }
    for (Occurrence occurrence : occurrences) {
      if (occurrence.explicit && !occurrence.needsAlias) {
        continue;
      }
      if (occurrence.needsAlias) {
        int n = 0;
        String alias;
        do {
          alias = occurrence.alias + "$" + (++n);
        } while (!allNames.add(lower(alias)));
        occurrence.internalAlias = alias;
        occurrence.wrap(alias);
      } else {
        // The relation is read through a private handle: the name that was written stays visible.
        occurrence.wrap(occurrence.alias);
      }
    }
    for (AliasInput input : aliasInputs) {
      // The input is registered, not the shared declaration of a common table expression, and only its alias operand
      // changes, so a list of column aliases that follows stays as written. A name shared inside the block is not
      // relabeled: that duplicate stays invalid.
      if (input.frame.descendantNames.contains(lower(input.alias))
          && input.frame.nameCounts.get(lower(input.alias)) == 1) {
        int n = 0;
        String alias;
        do {
          alias = input.alias + "$" + (++n);
        } while (!allNames.add(lower(alias)));
        SqlIdentifier label = new SqlIdentifier(alias, SqlParserPos.ZERO);
        if (input.as != null) {
          input.as.setOperand(1, label);
        } else {
          // The use keeps naming the WITH item; only this occurrence is registered under the private alias.
          input.replacement.accept(SqlStdOperatorTable.AS.createCall(SqlParserPos.ZERO, input.declaration, label));
        }
        transports.put(NativeViewScope.transportKey(input.declaration),
            new NativeViewScope.Transport(input.alias, alias));
      }
    }
  }

  /** The derived and common table expression inputs whose registered alias differs from the one written. */
  Map<SqlNode, NativeViewScope.Transport> transports() {
    return transports;
  }

  /** The catalog relations the definition reads, keyed by the identity of their relation node. */
  Map<SqlNode, NativeViewScope.VisibleRelation> relations() {
    Map<SqlNode, NativeViewScope.VisibleRelation> relations = new IdentityHashMap<>();
    for (Occurrence occurrence : occurrences) {
      relations.put(occurrence.relation, new NativeViewScope.VisibleRelation(occurrence.id, occurrence.alias,
          occurrence.visibleAs(), occurrence.explicit, occurrence.authored));
    }
    return relations;
  }

  /** A catalog relation of one query block, with the alias it is visible under. */
  private final class Occurrence {
    final CoralObjectId id;
    final String alias;
    final boolean explicit;
    final SqlIdentifier relation;
    final Consumer<SqlNode> replacement;
    // The names as written, before the provider's naming rules were applied.
    final List<String> authored;
    // The AS call that declares an explicit alias, or null.
    SqlBasicCall explicitAs;
    boolean needsAlias;
    String internalAlias;

    Occurrence(CoralObjectId id, List<String> authored, String alias, boolean explicit, SqlIdentifier relation,
        Consumer<SqlNode> replacement) {
      this.id = id;
      this.authored = authored;
      this.alias = alias;
      this.explicit = explicit;
      this.relation = relation;
      this.replacement = replacement;
    }

    String visibleAs() {
      return internalAlias != null ? internalAlias : alias;
    }

    void wrap(String newAlias) {
      if (explicitAs != null) {
        // Only the registered alias changes: a list of column aliases that follows it stays as written.
        explicitAs.setOperand(1, new SqlIdentifier(newAlias, SqlParserPos.ZERO));
        return;
      }
      replacement.accept(SqlStdOperatorTable.AS.createCall(SqlParserPos.ZERO, relation,
          new SqlIdentifier(newAlias, SqlParserPos.ZERO)));
    }
  }

  /** The names visible in one query block, and the catalog relations among them. */
  private static final class Frame {
    final Frame parent;
    final List<Occurrence> occurrences = new ArrayList<>();
    // Every name declared by a block nested in this one, which could hide a name of this block there.
    final Set<String> descendantNames = new HashSet<>();
    // How many inputs of this block are visible under each lowercase name.
    final Map<String, Integer> nameCounts = new HashMap<>();

    Frame(Frame parent) {
      this.parent = parent;
    }
  }

  /**
   * @param commonTableExpressions the common table expressions in scope, keyed by lowercase name, with the spelling
   *                               they were declared with: Calcite binds a reference to one by exact spelling, while
   *                               the name matches case-insensitively
   * @param frame the innermost query block enclosing {@code node}, or null at the top
   */
  private void visit(SqlNode node, Map<String, String> commonTableExpressions, Frame frame) {
    if (node == null) {
      return;
    }
    if (node instanceof SqlWith) {
      SqlWith with = (SqlWith) node;
      Map<String, String> inScope = new HashMap<>(commonTableExpressions);
      for (SqlNode item : with.withList) {
        SqlWithItem withItem = (SqlWithItem) item;
        visit(withItem.query, inScope, frame);
        inScope.put(lower(withItem.name.getSimple()), withItem.name.getSimple());
        allNames.add(lower(withItem.name.getSimple()));
      }
      visit(with.body, inScope, frame);
    } else if (node instanceof SqlSelect) {
      SqlSelect select = (SqlSelect) node;
      // The relations of enclosing blocks stay visible to a correlated subquery; this block's own take precedence.
      Frame own = new Frame(frame);
      frames.add(own);
      List<Runnable> bodies = new ArrayList<>();
      from(select.getFrom(), select::setFrom, commonTableExpressions, own, bodies);
      for (Runnable body : bodies) {
        body.run();
      }
      for (SqlNode operand : select.getOperandList()) {
        if (operand != select.getFrom()) {
          visit(operand, commonTableExpressions, own);
        }
      }
    } else if (node instanceof SqlIdentifier) {
      // No internal alias may equal a name an expression is authored with, as any of its components.
      for (String name : ((SqlIdentifier) node).names) {
        allNames.add(lower(name));
      }
    } else if (node instanceof SqlCall) {
      for (SqlNode operand : ((SqlCall) node).getOperandList()) {
        visit(operand, commonTableExpressions, frame);
      }
    } else if (node instanceof SqlNodeList) {
      for (SqlNode element : (SqlNodeList) node) {
        visit(element, commonTableExpressions, frame);
      }
    }
  }

  /**
   * Rewrites the relations of one FROM clause and records the names it makes visible in {@code frame}. Everything
   * that contains expressions is deferred to {@code bodies}, so that it is visited once the clause's names are known.
   */
  private void from(SqlNode from, Consumer<SqlNode> replacement, Map<String, String> commonTableExpressions,
      Frame frame, List<Runnable> bodies) {
    if (from == null) {
      return;
    }
    if (from instanceof SqlIdentifier) {
      SqlIdentifier relation = (SqlIdentifier) from;
      String declared = declared(relation, commonTableExpressions);
      if (declared != null) {
        relation.setNames(ImmutableList.of(declared), null);
        show(frame, declared);
        aliasInputs.add(new AliasInput(frame, relation, null, declared, replacement));
      } else {
        List<String> authored = ImmutableList.copyOf(relation.names);
        CoralObjectId id = qualifyRelation(relation);
        Occurrence occurrence = new Occurrence(id, authored, Util.last(authored), false, relation, replacement);
        occurrences.add(occurrence);
        frame.occurrences.add(occurrence);
        show(frame, occurrence.alias);
      }
    } else if (from instanceof SqlJoin) {
      SqlJoin join = (SqlJoin) from;
      from(join.getLeft(), join::setLeft, commonTableExpressions, frame, bodies);
      from(join.getRight(), join::setRight, commonTableExpressions, frame, bodies);
      bodies.add(() -> visit(join.getCondition(), commonTableExpressions, frame));
    } else if (from instanceof SqlBasicCall && from.getKind() == SqlKind.AS) {
      SqlBasicCall as = (SqlBasicCall) from;
      SqlNode operand = as.operand(0);
      String alias = as.operand(1) instanceof SqlIdentifier ? ((SqlIdentifier) as.operand(1)).getSimple() : null;
      if (alias != null) {
        show(frame, alias);
      }
      if (operand instanceof SqlIdentifier) {
        SqlIdentifier relation = (SqlIdentifier) operand;
        // Once aliased, the table name is hidden: it no longer names this occurrence.
        String declared = declared(relation, commonTableExpressions);
        if (declared != null) {
          relation.setNames(ImmutableList.of(declared), null);
          registerAliasInput(frame, operand, as, alias);
        } else {
          List<String> authored = ImmutableList.copyOf(relation.names);
          CoralObjectId id = qualifyRelation(relation);
          if (alias != null) {
            Occurrence occurrence = new Occurrence(id, authored, alias, true, relation, null);
            occurrence.explicitAs = as;
            occurrences.add(occurrence);
            frame.occurrences.add(occurrence);
          }
        }
      } else {
        registerAliasInput(frame, operand, as, alias);
        bodies.add(() -> visit(operand, commonTableExpressions, frame));
      }
    } else {
      bodies.add(() -> visit(from, commonTableExpressions, frame));
    }
  }

  /** A derived table or common table expression input that an explicit alias names, not a catalog relation. */
  private void registerAliasInput(Frame frame, SqlNode declaration, SqlBasicCall as, String alias) {
    if (alias != null) {
      aliasInputs.add(new AliasInput(frame, declaration, as, alias, null));
    }
  }

  private static final class AliasInput {
    final Frame frame;
    final SqlNode declaration;
    final SqlBasicCall as;
    final String alias;
    // For a use written without an alias: what replaces the use by one that has an alias.
    final Consumer<SqlNode> replacement;

    AliasInput(Frame frame, SqlNode declaration, SqlBasicCall as, String alias, Consumer<SqlNode> replacement) {
      this.frame = frame;
      this.declaration = declaration;
      this.as = as;
      this.alias = alias;
      this.replacement = replacement;
    }
  }

  private static String declared(SqlIdentifier relation, Map<String, String> commonTableExpressions) {
    return relation.names.size() == 1 ? commonTableExpressions.get(lower(relation.names.get(0))) : null;
  }

  private CoralObjectId qualifyRelation(SqlIdentifier relation) {
    CoralObjectId id = scope.qualifyRelation(relation.names);
    relation.setNames(scope.handleNames(id), null);
    return id;
  }

  private void show(Frame frame, String name) {
    allNames.add(lower(name));
    frame.nameCounts.merge(lower(name), 1, Integer::sum);
    for (Frame ancestor = frame.parent; ancestor != null; ancestor = ancestor.parent) {
      ancestor.descendantNames.add(lower(name));
    }
  }

  /** Distinct relations of one block that share an implicit name each get an alias of their own. */
  private static void separateImplicitCollisions(Frame frame) {
    Map<String, List<Occurrence>> byName = new HashMap<>();
    for (Occurrence occurrence : frame.occurrences) {
      if (!occurrence.explicit) {
        byName.computeIfAbsent(lower(occurrence.alias), k -> new ArrayList<>()).add(occurrence);
      }
    }
    for (List<Occurrence> group : byName.values()) {
      Set<CoralObjectId> ids = new HashSet<>();
      for (Occurrence occurrence : group) {
        ids.add(occurrence.id);
      }
      // A declaration of the same name that is not one of these implicit relations makes the group a duplicate.
      if (ids.size() > 1 && frame.nameCounts.get(lower(group.get(0).alias)) == group.size()) {
        for (Occurrence occurrence : group) {
          occurrence.needsAlias = true;
        }
      }
    }
  }

  private static String lower(String name) {
    return name.toLowerCase(Locale.ROOT);
  }
}
