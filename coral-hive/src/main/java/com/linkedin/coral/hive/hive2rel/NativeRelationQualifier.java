/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
 * <p>References that spell a relation by its physical path, as in {@code ns.table.col} or {@code catalog.ns.table.*},
 * are bound lexically to a relation occurrence of the query block that contains them or of an enclosing one: a name
 * that is visible in a block (an alias, a common table expression, a table's own name) or a column of one of its
 * relations is always local and never the start of a physical path. Only the remaining references are resolved to a
 * relation identity, which must be that of an occurrence without an explicit alias. They are rewritten to the name
 * the occurrence is visible under. Occurrences of different relations that would be visible under the same implicit
 * name, in one block or through a nested block that hides an enclosing one, are given aliases of their own, so that
 * they stay distinguishable.
 */
final class NativeRelationQualifier {
  private final NativeViewScope scope;
  private final Set<List<String>> qualified;
  private final List<Occurrence> occurrences = new ArrayList<>();
  private final List<Reference> references = new ArrayList<>();
  private final Set<String> allNames = new HashSet<>();

  /**
   * @param scope qualifies the names of a relation as written to its identity
   * @param qualified receives the qualified names of every relation rewritten
   */
  NativeRelationQualifier(NativeViewScope scope, Set<List<String>> qualified) {
    this.scope = scope;
    this.qualified = qualified;
  }

  void qualify(SqlNode root) {
    visit(root, new HashMap<String, String>(), null);
    for (Occurrence occurrence : occurrences) {
      if (occurrence.needsAlias && !occurrence.explicit) {
        int n = 0;
        String alias;
        do {
          alias = occurrence.alias + "$" + (++n);
        } while (!allNames.add(lower(alias)));
        occurrence.internalAlias = alias;
        occurrence.wrap(alias);
      }
    }
    for (Reference reference : references) {
      reference.rewrite();
    }
  }

  /** A catalog relation of one query block, with the alias it is visible under. */
  private final class Occurrence {
    final CoralObjectId id;
    final String alias;
    final boolean explicit;
    final SqlIdentifier relation;
    final Consumer<SqlNode> replacement;
    boolean needsAlias;
    String internalAlias;
    private Set<String> columns;
    private boolean columnsKnown;

    Occurrence(CoralObjectId id, String alias, boolean explicit, SqlIdentifier relation,
        Consumer<SqlNode> replacement) {
      this.id = id;
      this.alias = alias;
      this.explicit = explicit;
      this.relation = relation;
      this.replacement = replacement;
    }

    String visibleAs() {
      return internalAlias != null ? internalAlias : alias;
    }

    boolean hasColumn(String lowerName) {
      if (!columnsKnown) {
        columns = scope.columnsOf(id);
        columnsKnown = true;
      }
      return columns != null && columns.contains(lowerName);
    }

    void wrap(String newAlias) {
      replacement.accept(SqlStdOperatorTable.AS.createCall(SqlParserPos.ZERO, relation,
          new SqlIdentifier(newAlias, SqlParserPos.ZERO)));
    }
  }

  /** The names visible in one query block, and the catalog relations among them. */
  private static final class Frame {
    final Frame parent;
    final Map<String, Integer> names = new HashMap<>();
    final List<Occurrence> occurrences = new ArrayList<>();
    // The block reads something whose columns are not known here: a subquery, a common table expression, a lateral.
    boolean opaque;

    Frame(Frame parent) {
      this.parent = parent;
    }

    Occurrence occurrenceNamed(String lowerName) {
      for (Occurrence occurrence : occurrences) {
        if (lower(occurrence.alias).equals(lowerName)) {
          return occurrence;
        }
      }
      return null;
    }
  }

  /** An identifier bound to an occurrence, rewritten once every occurrence knows the name it is visible under. */
  private static final class Reference {
    final SqlIdentifier identifier;
    final Occurrence occurrence;
    final int prefixLength;
    final boolean physical;

    Reference(SqlIdentifier identifier, Occurrence occurrence, int prefixLength, boolean physical) {
      this.identifier = identifier;
      this.occurrence = occurrence;
      this.prefixLength = prefixLength;
      this.physical = physical;
    }

    void rewrite() {
      if (!physical && occurrence.internalAlias == null) {
        return;
      }
      List<String> names = new ArrayList<>();
      names.add(occurrence.visibleAs());
      names.addAll(identifier.names.subList(prefixLength, identifier.names.size()));
      identifier.setNames(ImmutableList.copyOf(names), null);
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
      }
      visit(with.body, inScope, frame);
    } else if (node instanceof SqlSelect) {
      SqlSelect select = (SqlSelect) node;
      // The relations of enclosing blocks stay visible to a correlated subquery; this block's own take precedence.
      Frame own = new Frame(frame);
      List<Runnable> bodies = new ArrayList<>();
      from(select.getFrom(), select::setFrom, commonTableExpressions, own, bodies);
      separateImplicitCollisions(own);
      for (Runnable body : bodies) {
        body.run();
      }
      for (SqlNode operand : select.getOperandList()) {
        if (operand != select.getFrom()) {
          visit(operand, commonTableExpressions, own);
        }
      }
    } else if (node instanceof SqlIdentifier) {
      bind((SqlIdentifier) node, frame);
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
        frame.opaque = true;
        show(frame, declared);
      } else {
        CoralObjectId id = qualifyRelation(relation);
        Occurrence occurrence = new Occurrence(id, id.getName(), false, relation, replacement);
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
          frame.opaque = true;
        } else {
          CoralObjectId id = qualifyRelation(relation);
          if (alias != null) {
            Occurrence occurrence = new Occurrence(id, alias, true, relation, null);
            occurrences.add(occurrence);
            frame.occurrences.add(occurrence);
          } else {
            frame.opaque = true;
          }
        }
      } else {
        frame.opaque = true;
        bodies.add(() -> visit(operand, commonTableExpressions, frame));
      }
    } else {
      frame.opaque = true;
      bodies.add(() -> visit(from, commonTableExpressions, frame));
    }
  }

  private static String declared(SqlIdentifier relation, Map<String, String> commonTableExpressions) {
    return relation.names.size() == 1 ? commonTableExpressions.get(lower(relation.names.get(0))) : null;
  }

  private CoralObjectId qualifyRelation(SqlIdentifier relation) {
    CoralObjectId id = scope.qualifyRelation(relation.names);
    List<String> names = new ArrayList<>();
    names.add(id.getCatalog());
    names.addAll(id.getNamespace());
    names.add(id.getName());
    relation.setNames(ImmutableList.copyOf(names), null);
    qualified.add(relation.names);
    return id;
  }

  private void show(Frame frame, String name) {
    frame.names.merge(lower(name), 1, Integer::sum);
    allNames.add(lower(name));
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
      if (ids.size() > 1) {
        for (Occurrence occurrence : group) {
          occurrence.needsAlias = true;
        }
      }
    }
  }

  /**
   * Binds a reference written as {@code name.rest} or {@code name.*} where {@code name} may be a relation. A name
   * that is visible in a block, or a column of one of its relations, is local: it is never the start of a physical
   * path. Otherwise the longest prefix that spells the identity of a relation of the innermost block that has one is
   * its physical path, and the rest of the reference is kept as is.
   */
  private void bind(SqlIdentifier identifier, Frame frame) {
    if (frame == null) {
      return;
    }
    boolean star = identifier.isStar();
    List<String> names = identifier.names;
    int parts = star ? names.size() - 1 : names.size();
    if (parts < (star ? 1 : 2)) {
      return;
    }
    String first = lower(names.get(0));
    int longest = star ? parts : parts - 1;
    boolean opaque = false;
    for (Frame f = frame; f != null; f = f.parent) {
      Integer count = f.names.get(first);
      if (count != null) {
        if (count > 1) {
          throw scope.invalidReference("the qualifier names more than one relation in scope");
        }
        Occurrence occurrence = f.occurrenceNamed(first);
        if (occurrence != null) {
          references.add(new Reference(identifier, occurrence, 1, false));
          hiddenBetween(frame, f, occurrence);
        }
        return;
      }
      if (longest < 2) {
        continue;
      }
      for (Occurrence occurrence : f.occurrences) {
        if (occurrence.hasColumn(first)) {
          return;
        }
      }
      opaque |= f.opaque;
    }
    CoralObjectId[] identities = new CoralObjectId[longest + 1];
    for (Frame f = frame; f != null; f = f.parent) {
      for (int length = longest; length >= 2; length--) {
        if (identities[length] == null) {
          identities[length] = scope.qualifyReference(names.subList(0, length));
        }
        Occurrence match = null;
        for (Occurrence occurrence : f.occurrences) {
          if (!occurrence.explicit && occurrence.id.equals(identities[length])) {
            if (match != null) {
              throw scope.invalidReference("the qualifier names more than one relation in scope");
            }
            match = occurrence;
          }
        }
        if (match != null) {
          references.add(new Reference(identifier, match, length, true));
          hiddenBetween(frame, f, match);
          return;
        }
      }
    }
    // A qualifier that names no relation in scope must not be left for validation to look up: that could read a
    // relation the query does not use. Where a block's columns are not known, it may be a column instead.
    if (!opaque && (longest >= 3 && scope.isCatalogName(names.get(0)) || star && parts >= 2)) {
      throw scope.invalidReference("the qualifier names no relation in scope");
    }
  }

  /** An occurrence reached from a nested block whose own names would hide it must be visible under another name. */
  private static void hiddenBetween(Frame from, Frame owner, Occurrence occurrence) {
    for (Frame f = from; f != owner; f = f.parent) {
      if (f.names.containsKey(lower(occurrence.alias))) {
        occurrence.needsAlias = true;
        return;
      }
    }
  }

  private static String lower(String name) {
    return name.toLowerCase(Locale.ROOT);
  }
}
