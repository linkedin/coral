/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

import javax.annotation.Nullable;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.config.CalciteConnectionConfigImpl;
import org.apache.calcite.config.CalciteConnectionProperty;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.volcano.VolcanoPlanner;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.CorrelationId;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.ChainedSqlOperatorTable;
import org.apache.calcite.sql.validate.SqlValidatorException;

import com.linkedin.coral.common.CoralJavaTypeFactoryImpl;
import com.linkedin.coral.common.HiveRelBuilder;
import com.linkedin.coral.common.HiveTypeSystem;
import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralViewDefinition;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Category;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage;
import com.linkedin.coral.common.functions.UnknownSqlFunctionException;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.common.utils.NativeFailures;
import com.linkedin.coral.hive.hive2rel.functions.ConflictingUdfDeclarationException;
import com.linkedin.coral.hive.hive2rel.functions.HiveFunctionResolver;
import com.linkedin.coral.hive.hive2rel.functions.StaticHiveFunctionRegistry;
import com.linkedin.coral.hive.hive2rel.parsetree.UnexpectedASTChildCountException;
import com.linkedin.coral.hive.hive2rel.parsetree.UnhandledASTTokenException;
import com.linkedin.coral.hive.hive2rel.parsetree.UnsupportedASTException;
import com.linkedin.coral.hive.hive2rel.parsetree.parser.ParseException;


/**
 * One request to resolve a native view: the view's definition is parsed, every nested view is expanded with its own
 * name and function context, and the result is a relational plan that contains only base-table scans. Spark and
 * Trino emission and Avro schema inference all start from the same request, so the stages share one expansion and
 * one capture of the catalog metadata.
 *
 * <h2>Ownership</h2>
 * The provider is borrowed: it is never closed, and the caller keeps using it afterwards. The request catalog, its
 * captured metadata, the planner and validator state and the class loaders created for dynamically loaded UDFs are
 * owned by the request and released by {@link #close()}, whether a stage succeeded, failed or was interrupted. Use the
 * request in a try-with-resources block on the thread that opens it. Only detached results, such as SQL text, UDF
 * requirements and Avro schemas, may outlive it; the {@link RelNode} and the catalog must not.
 *
 * <h2>Failures</h2>
 * Failures are {@link NativeViewResolutionException}s carrying the category, the stage, the root-to-failing-object
 * identity path and the original cause. Errors such as {@code OutOfMemoryError} propagate unchanged.
 */
public final class NativeViewResolution implements AutoCloseable {
  private static final int MAX_CAUSE_DEPTH = 32;

  private final CoralObjectId rootId;
  private final Deque<CoralObjectId> active = new ArrayDeque<>();
  private final Set<CoralObjectId> activeSet = new HashSet<>();
  private final Set<String> implicitCatalogs = new LinkedHashSet<>();
  private final Map<CoralObjectId, ResolvedView> resolved = new HashMap<>();
  private NativeViewResolutionException terminalFailure;
  private final List<NativeViewScope> scopes = new ArrayList<>();
  private final List<HiveFunctionResolver> sourceResolvers = new ArrayList<>();
  private final NativeGeneratedCandidateRunner generatedCandidates;
  private final NativeRequestCatalog catalog;
  private final JavaTypeFactory typeFactory;
  private final RelOptCluster cluster;
  private final CalciteSchema rootSchema;
  private final CalciteSchema generatedSchema;
  private final Map<String, CoralObjectId> handles = new HashMap<>();
  private final Map<String, CoralObjectId> generatedHandles = new HashMap<>();
  private final Map<CoralObjectId, String> generatedHandleByTarget = new HashMap<>();
  private final CalciteConnectionConfig connectionConfig;
  private boolean closed;

  private NativeViewResolution(CoralCatalog provider, CoralObjectId requestedRootId) {
    this.catalog = new NativeRequestCatalog(provider, () -> Collections.unmodifiableList(new ArrayList<>(active)));
    this.rootId = catalog.canonical(requestedRootId);
    this.implicitCatalogs.add(rootId.getCatalog());
    this.typeFactory = new CoralJavaTypeFactoryImpl(new HiveTypeSystem());
    this.cluster = RelOptCluster.create(new VolcanoPlanner(), new HiveRexBuilder(typeFactory));
    this.generatedCandidates = new NativeGeneratedCandidateRunner(this, typeFactory);
    this.rootSchema = CalciteSchema.createRootSchema(false, false, "", new NativeCalciteSchemas.RootSchema(this));
    this.generatedSchema =
        CalciteSchema.createRootSchema(false, false, "", new NativeCalciteSchemas.GeneratedRootSchema(this));
    Properties properties = new Properties();
    properties.setProperty(CalciteConnectionProperty.CASE_SENSITIVE.camelName(), String.valueOf(false));
    this.connectionConfig = new CalciteConnectionConfigImpl(properties);
  }

  /**
   * Opens a request for the view {@code rootId}, whose metadata the caller has already captured.
   *
   * @param provider the borrowed catalog provider. It must implement qualified lookup and discovery; a provider that
   *                 only implements the legacy unqualified API exposes no native objects, and is not bridged to.
   * @param rootId the identity of the view to resolve
   * @param capturedRoot the root's metadata. It is seeded into the request and is not read from the provider again.
   * @throws NativeViewResolutionException {@code NOT_FOUND} at {@code OPEN} if {@code capturedRoot} is null, or
   *         {@code INVALID_METADATA} if it carries no native definition or stored row type
   */
  public static NativeViewResolution open(CoralCatalog provider, CoralObjectId rootId, CoralTable capturedRoot) {
    Objects.requireNonNull(provider, "provider");
    Objects.requireNonNull(rootId, "rootId");
    HiveRelBuilder.disableSimplification();
    NativeViewResolution request = new NativeViewResolution(provider, rootId);
    try {
      request.seedRoot(capturedRoot);
    } catch (Throwable t) {
      try {
        request.close();
      } catch (RuntimeException suppressed) {
        t.addSuppressed(suppressed);
      }
      throw t;
    }
    return request;
  }

  private void seedRoot(CoralTable capturedRoot) {
    if (capturedRoot == null) {
      throw catalog.failure(Category.NOT_FOUND, Stage.OPEN, rootId, "the root view was not captured", null);
    }
    CoralTable snapshot = catalog.seed(rootId, capturedRoot);
    if (!snapshot.getNativeViewDefinition().isPresent()) {
      throw catalog.failure(Category.INVALID_METADATA, Stage.OPEN, rootId,
          "the captured root carries no native view definition", null);
    }
  }

  /**
   * Expands the root view to a plan that contains only base-table scans and whose output is the view's stored
   * top-level row. The result is computed once and cached.
   */
  public RelNode expand() {
    checkOpen();
    if (terminalFailure != null) {
      // The first failed expansion is the outcome of this request: it is not retried against what it captured.
      throw NativeRequestCatalog.replay(terminalFailure);
    }
    try {
      return resolve(rootId).plan;
    } catch (NativeViewResolutionException e) {
      terminalFailure = e;
      throw NativeRequestCatalog.replay(e);
    }
  }

  /** The catalog this request resolves against: the captured source objects, never the borrowed provider. */
  public CoralCatalog getCatalog() {
    checkOpen();
    return catalog;
  }

  public CoralObjectId getRootId() {
    checkOpen();
    return rootId;
  }

  /** The canonical identity of the base table that {@code scan} reads, as captured by this request. */
  public CoralObjectId getBaseTableId(TableScan scan) {
    checkOpen();
    NativeCalciteSchemas.NativeBaseTable table = scan.getTable().unwrap(NativeCalciteSchemas.NativeBaseTable.class);
    if (table == null || table.owner() != this) {
      throw new IllegalArgumentException("The scan does not read a base table captured by this request");
    }
    return table.id();
  }

  /** The metadata of the base table that {@code scan} reads, exactly as this request captured it. */
  public CoralTable getBaseTable(TableScan scan) {
    return catalog.lookup(getBaseTableId(scan));
  }

  /**
   * Creates a validation context over this request's captured base tables, for SQL whose relations are fully
   * qualified canonical identities. The context lives and dies with the request.
   */
  public NativeSourceValidation newSourceValidation() {
    checkOpen();
    // The resolver lives with the request. Candidates are made one at a time, from this provider-free configuration.
    HiveFunctionResolver functionResolver =
        new HiveFunctionResolver(new StaticHiveFunctionRegistry(), new ConcurrentHashMap<>(), true);
    sourceResolvers.add(functionResolver);
    SqlOperatorTable operatorTable =
        ChainedSqlOperatorTable.of(SqlStdOperatorTable.instance(), new DaliOperatorTable(functionResolver));
    CalciteCatalogReader catalogReader = new NativeViewScope.NativeCatalogReader(generatedSchema,
        ImmutableList.<List<String>> of(ImmutableList.<String> of()), typeFactory, connectionConfig);
    return new NativeSourceValidation(generatedCandidates, operatorTable, catalogReader, functionResolver);
  }

  /** The number of generated candidates that exist now: 0, or 1 while one is being validated. */
  int liveGeneratedCandidates() {
    return generatedCandidates.live();
  }

  /** The number of generated candidates this request has created. */
  long createdGeneratedCandidates() {
    return generatedCandidates.created();
  }

  /** Sets, or with null removes, the hook that runs before each generated candidate is validated. */
  void setBeforeGeneratedCandidateValidation(@Nullable BeforeGeneratedCandidateValidation hook) {
    generatedCandidates.setBefore(hook);
  }

  /** Runs just before a generated candidate is validated. */
  @FunctionalInterface
  interface BeforeGeneratedCandidateValidation {
    void run() throws InterruptedException;
  }

  /** Releases everything the request owns, in reverse order of creation. Idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    RuntimeException failure = null;
    for (int i = scopes.size() - 1; i >= 0; i--) {
      try {
        scopes.get(i).close();
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    for (int i = sourceResolvers.size() - 1; i >= 0; i--) {
      try {
        sourceResolvers.get(i).close();
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    sourceResolvers.clear();
    scopes.clear();
    resolved.clear();
    terminalFailure = null;
    handles.clear();
    generatedHandles.clear();
    generatedHandleByTarget.clear();
    active.clear();
    activeSet.clear();
    catalog.close();
    if (failure != null) {
      throw new NativeViewResolutionException(Category.RESOURCE_FAILURE, Stage.CLOSE, Collections.singletonList(rootId),
          "failed to release the resources of the request", failure);
    }
  }

  private void checkOpen() {
    if (closed) {
      throw new IllegalStateException("The native view resolution request is closed");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Package-private API of the Calcite adapters
  // ---------------------------------------------------------------------------------------------

  NativeRequestCatalog requestCatalog() {
    return catalog;
  }

  /**
   * Returns the spelling of the catalog {@code name} refers to, or null if no recognized catalog does. A name that
   * matches several catalogs case-insensitively and none exactly is ambiguous and fails the request.
   */
  String recognizedCatalog(String name) {
    Set<String> candidates = catalogCandidates(name);
    if (candidates.size() > 1) {
      throw catalog.failure(Category.INVALID_SQL, Stage.EXPAND, null,
          "the catalog name matches more than one catalog and is ambiguous", null);
    }
    return candidates.isEmpty() ? null : candidates.iterator().next();
  }

  /** Like {@link #recognizedCatalog}, but an ambiguous name is reported as unrecognized instead of failing. */
  String uniqueRecognizedCatalog(String name) {
    Set<String> candidates = catalogCandidates(name);
    return candidates.size() == 1 ? candidates.iterator().next() : null;
  }

  /** A new private handle for one declared occurrence of the relation with the exact identity {@code id}. */
  String registerHandle(CoralObjectId id) {
    checkOpen();
    String handle = "h" + handles.size();
    handles.put(handle, id);
    return handle;
  }

  /** The private handle under which generated SQL reads the captured base table {@code id}. */
  String generatedHandle(CoralObjectId id) {
    checkOpen();
    String handle = generatedHandleByTarget.get(id);
    if (handle == null) {
      handle = "g" + generatedHandles.size();
      generatedHandles.put(handle, id);
      generatedHandleByTarget.put(id, handle);
    }
    return handle;
  }

  /** The identity a generated handle stands for, or null if there is no such handle. */
  CoralObjectId generatedHandleTarget(String handle) {
    return generatedHandles.get(handle);
  }

  /** The identity a handle stands for, or null if there is no such handle. */
  CoralObjectId handleTarget(String handle) {
    return handles.get(handle);
  }

  /** The identity that the names of a relation node stand for if they are those of a handle, else null. */
  CoralObjectId handleId(List<String> names) {
    return names.size() == 2 && NativeCalciteSchemas.HANDLE_SCHEMA.equals(names.get(0)) ? handles.get(names.get(1))
        : null;
  }

  /**
   * Resolves the names of a relation, catalog first, to the identity they denote, without reading any relation. The
   * provider's own naming rules apply first. Otherwise each name keeps its exact spelling when the provider lists it
   * and falls back to a case-insensitive match only when that match is unique: a namespace is looked up among the
   * children of the namespace already selected, and a table among the tables of the selected namespace. A name that
   * matches several candidates and none exactly is ambiguous and fails the request. A name the provider does not list
   * keeps its spelling, so that absence is reported where the relation is read.
   */
  CoralObjectId resolveRelation(List<String> complete) {
    return resolveRelation(complete, nameRelation(complete));
  }

  /** The provider's own naming of a relation, which is all that is known without discovering anything. */
  static final class NamedRelation {
    final CoralObjectId asWritten;
    final CoralObjectId canonical;

    private NamedRelation(CoralObjectId asWritten, CoralObjectId canonical) {
      this.asWritten = asWritten;
      this.canonical = canonical;
    }

    /** True if the provider names the relation something other than the spelling it was given. */
    boolean remapped() {
      return !canonical.equals(asWritten);
    }
  }

  /** Applies only the provider's naming rules to the names of a relation, catalog first. */
  NamedRelation nameRelation(List<String> complete) {
    CoralObjectId asWritten =
        CoralObjectId.of(complete.get(0), complete.subList(1, complete.size() - 1), complete.get(complete.size() - 1));
    return new NamedRelation(asWritten, catalog.canonical(asWritten));
  }

  /** Resolves the names of a relation that {@link #nameRelation} found the provider does not rename. */
  CoralObjectId resolveRelation(List<String> complete, NamedRelation named) {
    if (named.remapped()) {
      return named.canonical;
    }
    String catalogName = complete.get(0);
    List<String> authored = complete.subList(1, complete.size() - 1);
    List<String> namespace = new ArrayList<>();
    boolean reachable = true;
    for (String component : authored) {
      List<String> child = new ArrayList<>(namespace);
      child.add(component);
      if (reachable && !catalog.isAddressable(catalogName, child)) {
        Set<String> children = new LinkedHashSet<>();
        for (List<String> candidate : catalog.getNamespaces(catalogName)) {
          if (candidate.size() > namespace.size() && candidate.subList(0, namespace.size()).equals(namespace)) {
            children.add(candidate.get(namespace.size()));
          }
        }
        String folded = uniqueFolded(children, component);
        // Nothing below a namespace that cannot be reached can be listed: the name keeps its spelling.
        reachable = !folded.equals(component) || catalog.isAddressable(catalogName, child);
        component = folded;
      }
      namespace.add(component);
    }
    String table = complete.get(complete.size() - 1);
    if (reachable) {
      List<String> tables = catalog.getTableNames(catalogName, namespace);
      if (!tables.contains(table)) {
        table = uniqueFolded(tables, table);
      }
    }
    return catalog.canonical(CoralObjectId.of(catalogName, namespace, table));
  }

  private String uniqueFolded(Iterable<String> known, String name) {
    Set<String> candidates = new LinkedHashSet<>();
    for (String candidate : known) {
      if (candidate.equalsIgnoreCase(name)) {
        candidates.add(candidate);
      }
    }
    if (candidates.size() > 1) {
      throw catalog.failure(Category.INVALID_SQL, Stage.EXPAND, null,
          "a name matches more than one object and is ambiguous", null);
    }
    return candidates.isEmpty() ? name : candidates.iterator().next();
  }

  /** True if {@code name} matches several catalogs case-insensitively and none exactly. */
  boolean isAmbiguousCatalogName(String name) {
    return catalogCandidates(name).size() > 1;
  }

  /** True if {@code name} matches some recognized catalog, exactly or case-insensitively. */
  boolean isCatalogName(String name) {
    return !catalogCandidates(name).isEmpty();
  }

  private Set<String> catalogCandidates(String name) {
    // An exact spelling always wins, so catalogs that differ only in case stay distinct.
    List<String> names = catalog.getCatalogNames();
    for (String known : names) {
      if (known.equals(name)) {
        return Collections.singleton(known);
      }
    }
    for (String known : implicitCatalogs) {
      if (known.equals(name)) {
        return Collections.singleton(known);
      }
    }
    // No exact spelling: a case-insensitive match is accepted only if it is unique, never picked arbitrarily.
    Set<String> candidates = new LinkedHashSet<>();
    for (String known : implicitCatalogs) {
      if (known.equalsIgnoreCase(name)) {
        candidates.add(known);
      }
    }
    for (String known : names) {
      if (known.equalsIgnoreCase(name)) {
        candidates.add(known);
      }
    }
    return candidates;
  }

  RelDataType viewRowType(CoralObjectId id) {
    checkOpen();
    return resolve(id).plan.getRowType();
  }

  /**
   * The plan for one occurrence of a nested view. A view without correlation shares its one completed plan; one with
   * correlation variables is converted again, so every occurrence gets correlation IDs of its own.
   */
  RelNode viewOccurrence(CoralObjectId id, RelOptCluster occurrenceCluster, RelDataType validatedRowType) {
    checkOpen();
    if (occurrenceCluster != cluster) {
      throw new IllegalStateException("The view is being converted outside the planner of its request");
    }
    ResolvedView view = resolve(id);
    RelNode plan = view.correlated ? expandView(id, false).plan : view.plan;
    if (!plan.getRowType().equals(validatedRowType)) {
      throw catalog.failure(Category.TRANSLATION, Stage.EXPAND, id,
          "the converted row type differs from the validated row type", null);
    }
    return plan;
  }

  // ---------------------------------------------------------------------------------------------
  // Expansion
  // ---------------------------------------------------------------------------------------------

  private static final class ResolvedView {
    private final RelNode plan;
    private final boolean correlated;

    private ResolvedView(RelNode plan, boolean correlated) {
      this.plan = plan;
      this.correlated = correlated;
    }
  }

  private ResolvedView resolve(CoralObjectId id) {
    ResolvedView view = resolved.get(id);
    return view != null ? view : expandView(id, true);
  }

  /**
   * Parses, converts and reconciles the definition of {@code id} with that definition's own context. A cycle is
   * detected from before parsing through recursive conversion; the active chain is popped whatever the outcome, and
   * only a successful expansion is published.
   */
  private ResolvedView expandView(CoralObjectId id, boolean publish) {
    if (activeSet.contains(id)) {
      throw catalog.failure(Category.CYCLE, Stage.EXPAND, id, "view definitions refer to each other", null);
    }
    active.addLast(id);
    activeSet.add(id);
    try {
      CoralTable table = catalog.lookup(id);
      CoralViewDefinition definition = table == null ? null : table.getNativeViewDefinition().orElse(null);
      if (definition == null) {
        throw catalog.failure(Category.INVALID_METADATA, Stage.LOOKUP, null,
            "the object carries no native view definition", null);
      }
      if (!isSupportedDialect(definition.getSourceDialect())) {
        throw catalog.failure(Category.UNSUPPORTED, Stage.EXPAND, null,
            "the view was authored in an unsupported dialect: " + definition.getSourceDialect(), null);
      }
      implicitCatalogs.add(id.getCatalog());
      if (definition.getDefaultCatalog() != null) {
        implicitCatalogs.add(definition.getDefaultCatalog());
      }
      NativeViewScope scope = newScope(id, definition, rootSchema);
      SqlNode sqlNode = scope.parse(definition);
      RelRoot root = scope.convert(sqlNode);
      RelNode plan;
      try {
        plan = NativeViewReconciler.reconcile(root, (StructType) table.getSchema(), cluster);
      } catch (NativeViewReconciler.ReconciliationException e) {
        throw catalog.failure(Category.UNSUPPORTED, Stage.RECONCILE, null, e.getMessage(), e);
      }
      Set<CorrelationId> defined = definedVariables(plan);
      Set<CorrelationId> used = RelOptUtil.getVariablesUsed(plan);
      if (!defined.containsAll(used)) {
        throw catalog.failure(Category.UNSUPPORTED, Stage.EXPAND, null,
            "the view refers to a correlation variable that its own definition does not bind", null);
      }
      ResolvedView view = new ResolvedView(plan, !defined.isEmpty() || !used.isEmpty());
      if (publish) {
        resolved.put(id, view);
      }
      return view;
    } catch (Throwable t) {
      throw mapFailure(t);
    } finally {
      active.removeLast();
      activeSet.remove(id);
    }
  }

  private NativeViewScope newScope(CoralObjectId viewId, CoralViewDefinition definition, CalciteSchema schema) {
    NativeViewScope scope =
        new NativeViewScope(this, viewId, definition, schema, typeFactory, cluster, connectionConfig);
    scopes.add(scope);
    return scope;
  }

  private static boolean isSupportedDialect(String dialect) {
    return "spark".equalsIgnoreCase(dialect) || "hive".equalsIgnoreCase(dialect);
  }

  private static Set<CorrelationId> definedVariables(RelNode plan) {
    Set<CorrelationId> ids = new HashSet<>();
    new RelVisitor() {
      @Override
      public void visit(RelNode node, int ordinal, RelNode parent) {
        ids.addAll(node.getVariablesSet());
        super.visit(node, ordinal, parent);
      }
    }.go(plan);
    return ids;
  }

  // ---------------------------------------------------------------------------------------------
  // Failure classification
  // ---------------------------------------------------------------------------------------------

  /**
   * Maps a failure raised while expanding the active view to its typed form. A typed failure of a nested view keeps
   * its own category, stage and path, and an {@link Error} is never converted. Called while the view is still on the
   * active chain, so the path ends at the view being expanded.
   */
  private RuntimeException mapFailure(Throwable t) {
    NativeViewResolutionException typed = find(t, NativeViewResolutionException.class);
    if (typed != null) {
      return typed;
    }
    Throwable cause = unwrapCalcite(t);
    Throwable hidden = NativeFailures.hiddenTerminal(t);
    if (hidden != null) {
      cause = hidden;
    }
    if (cause instanceof Error) {
      throw (Error) cause;
    }
    if (isInterruption(cause)) {
      Thread.currentThread().interrupt();
      return catalog.failure(Category.INTERRUPTED, Stage.EXPAND, null, "the expansion was interrupted", cause);
    }
    ParseException parseFailure = find(t, ParseException.class);
    if (parseFailure != null) {
      return catalog.failure(Category.INVALID_SQL, Stage.PARSE, null, "the view definition could not be parsed",
          parseFailure);
    }
    if (find(t, ConflictingUdfDeclarationException.class) != null) {
      return catalog.failure(Category.INVALID_METADATA, Stage.EXPAND, null,
          "the view declares a function more than once with different implementations", t);
    }
    if (find(t, UnknownSqlFunctionException.class) != null) {
      return catalog.failure(Category.UNSUPPORTED, Stage.EXPAND, null,
          "the view uses a function that is neither built in nor declared", t);
    }
    if (t instanceof UnhandledASTTokenException || t instanceof UnsupportedASTException
        || t instanceof UnexpectedASTChildCountException) {
      return catalog.failure(Category.UNSUPPORTED, Stage.PARSE, null, "the view uses unsupported syntax", t);
    }
    if (cause instanceof SqlValidatorException
        || (t instanceof CalciteContextException && find(t, SqlValidatorException.class) != null)) {
      return catalog.failure(Category.INVALID_SQL, Stage.EXPAND, null, "the view definition is not valid", t);
    }
    return catalog.failure(Category.TRANSLATION, Stage.EXPAND, null, "the view could not be translated", t);
  }

  private static Throwable unwrapCalcite(Throwable t) {
    Throwable current = t;
    for (int depth = 0; depth < MAX_CAUSE_DEPTH && current instanceof CalciteContextException
        && current.getCause() != null; depth++) {
      current = current.getCause();
    }
    return current;
  }

  private static <T extends Throwable> T find(Throwable t, Class<T> type) {
    Throwable current = t;
    for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
      if (type.isInstance(current)) {
        return type.cast(current);
      }
    }
    return null;
  }

  private static boolean isInterruption(Throwable t) {
    return t instanceof InterruptedException || t instanceof InterruptedIOException
        || t instanceof ClosedByInterruptException || t instanceof CancellationException;
  }
}
