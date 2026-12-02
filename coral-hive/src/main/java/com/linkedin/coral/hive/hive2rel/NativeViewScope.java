/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.ChainedSqlOperatorTable;
import org.apache.calcite.sql.validate.SqlNameMatchers;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql2rel.SqlToRelConverter;

import com.linkedin.coral.common.HiveRelBuilder;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralViewDefinition;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Category;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage;
import com.linkedin.coral.common.utils.TypeDerivationUtil;
import com.linkedin.coral.hive.hive2rel.functions.HiveFunctionResolver;
import com.linkedin.coral.hive.hive2rel.functions.StaticHiveFunctionRegistry;
import com.linkedin.coral.hive.hive2rel.parsetree.ParseTreeBuilder;

import static com.linkedin.coral.hive.hive2rel.HiveSqlConformance.HIVE_SQL;


/**
 * The name, function and validation context of one native definition, built over the request's shared schema,
 * type factory and planner cluster. Unqualified relations resolve against the definition's own default catalog and
 * namespace, so two definitions in one request can resolve the same spelling to different objects.
 *
 * <p>A scope owns its function resolver and so the class loaders created to type dynamically loaded UDFs; they are
 * released by {@link #close()}. A scope created without a definition validates SQL whose relations are already
 * fully qualified canonical identities.
 */
final class NativeViewScope implements AutoCloseable {
  private static final RelOptTable.ViewExpander NO_VIEW_EXPANDER = (rowType, queryString, schemaPath, viewPath) -> {
    throw new UnsupportedOperationException("Native views are expanded by their request, not by Calcite");
  };

  private final NativeViewResolution request;
  private final CoralObjectId viewId;
  private final String defaultCatalog;
  private final List<String> defaultNamespace;
  private final HiveFunctionResolver functionResolver;
  private final NativeSqlValidator validator;
  private final HiveSqlToRelConverter converter;
  private final ParseTreeBuilder parseTreeBuilder;

  /**
   * @param viewId the view whose definition this scope serves, or null for qualified-only validation
   * @param definition the definition of {@code viewId}, or null
   */
  NativeViewScope(NativeViewResolution request, CoralObjectId viewId, CoralViewDefinition definition,
      CalciteSchema rootSchema, JavaTypeFactory typeFactory, RelOptCluster cluster,
      CalciteConnectionConfig connectionConfig) {
    this.request = request;
    this.viewId = viewId;
    List<List<String>> schemaPaths = new ArrayList<>();
    if (definition == null) {
      this.defaultCatalog = null;
      this.defaultNamespace = ImmutableList.of();
    } else {
      this.defaultCatalog =
          definition.getDefaultCatalog() != null ? definition.getDefaultCatalog() : viewId.getCatalog();
      this.defaultNamespace = ImmutableList.copyOf(definition.getDefaultNamespace());
      List<String> inDefaultNamespace = new ArrayList<>();
      inDefaultNamespace.add(defaultCatalog);
      inDefaultNamespace.addAll(defaultNamespace);
      schemaPaths.add(inDefaultNamespace);
      schemaPaths.add(ImmutableList.of(defaultCatalog));
    }
    schemaPaths.add(ImmutableList.<String> of());

    this.functionResolver = new HiveFunctionResolver(new StaticHiveFunctionRegistry(), new ConcurrentHashMap<>());
    SqlOperatorTable operatorTable =
        ChainedSqlOperatorTable.of(SqlStdOperatorTable.instance(), new DaliOperatorTable(functionResolver));
    CalciteCatalogReader catalogReader =
        new NativeCatalogReader(rootSchema, schemaPaths, typeFactory, connectionConfig);
    this.validator = new NativeSqlValidator(operatorTable, catalogReader, typeFactory, HIVE_SQL, this);
    this.converter =
        new HiveSqlToRelConverter(NO_VIEW_EXPANDER, validator, catalogReader, cluster, new CoralConvertletTable(),
            SqlToRelConverter.configBuilder().withRelBuilderFactory(HiveRelBuilder.LOGICAL_BUILDER).build());
    this.parseTreeBuilder = new ParseTreeBuilder(functionResolver);
  }

  SqlValidator getValidator() {
    return validator;
  }

  HiveFunctionResolver getFunctionResolver() {
    return functionResolver;
  }

  /** Parses {@code definition} and applies the Hive-to-Coral SQL tree conversions that need type derivation. */
  SqlNode parse(CoralViewDefinition definition) {
    SqlNode sqlNode = parseTreeBuilder.processNative(trimParenthesis(definition.getSql()), definition);
    TypeDerivationUtil typeDerivation = TypeDerivationUtil.forNativeView(validator, sqlNode, Stage.EXPAND, viewId);
    return sqlNode.accept(new HiveSqlNodeToCoralSqlNodeConverter(typeDerivation));
  }

  /** Validates and converts a parsed definition. The result is not yet reconciled with the stored row type. */
  RelRoot convert(SqlNode sqlNode) {
    return converter.convertQuery(sqlNode, true, true);
  }

  /**
   * The failure for a relation Calcite could not find after trying every candidate. It names the qualified identity
   * that the definition's own defaults select for the relation.
   */
  NativeViewResolutionException missingRelation(SqlIdentifier relation) {
    CoralObjectId attempted = request.requestCatalog().canonical(attemptedId(relation.names));
    return request.requestCatalog().failure(Category.NOT_FOUND, Stage.LOOKUP, attempted,
        "the referenced table or view was not found", null);
  }

  private CoralObjectId attemptedId(List<String> names) {
    String name = names.get(names.size() - 1);
    List<String> qualifier = names.subList(0, names.size() - 1);
    String catalog = defaultCatalog;
    List<String> namespace = defaultNamespace;
    if (!qualifier.isEmpty()) {
      String explicitCatalog = request.recognizedCatalog(qualifier.get(0));
      if (explicitCatalog != null) {
        catalog = explicitCatalog;
        namespace = qualifier.subList(1, qualifier.size());
      } else {
        namespace = qualifier;
      }
    }
    return CoralObjectId.of(catalog, namespace, name);
  }

  @Override
  public void close() {
    functionResolver.close();
  }

  private static String trimParenthesis(String value) {
    String str = value.trim();
    if (str.startsWith("(") && str.endsWith(")")) {
      return trimParenthesis(str.substring(1, str.length() - 1));
    }
    return str;
  }

  /** Resolves relations through an ordered list of schema paths, as for legacy Hive converters. */
  private static final class NativeCatalogReader extends CalciteCatalogReader {
    NativeCatalogReader(CalciteSchema rootSchema, List<List<String>> schemaPaths, RelDataTypeFactory typeFactory,
        CalciteConnectionConfig config) {
      super(rootSchema, SqlNameMatchers.withCaseSensitive(config != null && config.caseSensitive()), schemaPaths,
          typeFactory, config);
    }
  }
}
