/**
 * Copyright 2018-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel.functions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import org.apache.calcite.sql.SqlBinaryOperator;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlPrefixOperator;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlOperandTypeChecker;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;
import org.apache.hadoop.hive.metastore.api.Table;

import com.linkedin.coral.com.google.common.base.Preconditions;
import com.linkedin.coral.com.google.common.collect.ImmutableList;
import com.linkedin.coral.common.HiveCalciteTableAdapter;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.functions.Function;
import com.linkedin.coral.common.functions.FunctionRegistry;
import com.linkedin.coral.common.functions.UnknownSqlFunctionException;

import static com.google.common.base.Preconditions.*;
import static org.apache.calcite.sql.parser.SqlParserPos.*;
import static org.apache.calcite.sql.type.OperandTypes.*;


/**
 * Class to resolve hive function names in SQL to Function.
 */
public class HiveFunctionResolver {
  private static final String VERSIONED_UDF_CLASS_NAME_PREFIX = "coral_udf_version_(\\d+|x)_(\\d+|x)_(\\d+|x)";

  public final FunctionRegistry registry;
  private final ConcurrentHashMap<String, Function> dynamicFunctionRegistry;
  private final List<SqlOperator> operators;
  // Null unless this resolver owns the loaders it creates, which only a native request, that closes its resolvers,
  // does. Legacy resolvers are never closed, so tracking their loaders would only keep them reachable.
  private final List<AutoCloseable> ownedInferences;
  // The inference of each declaration, and the function of each declaration and arity, of a native request.
  private final Map<List<Object>, HiveGenericUDFReturnTypeInference> nativeInferences = new HashMap<>();
  private final Map<List<Object>, Function> nativeFunctions = new HashMap<>();
  private final Map<List<Object>, String> comparisonNames = new HashMap<>();

  public HiveFunctionResolver(FunctionRegistry registry, ConcurrentHashMap<String, Function> dynamicRegistry) {
    this(registry, dynamicRegistry, false);
  }

  /**
   * @param ownsLoaders whether the caller will {@link #close()} this resolver, which then releases the class loaders
   *                    it created to infer the return types of dynamically loaded UDFs
   */
  public HiveFunctionResolver(FunctionRegistry registry, ConcurrentHashMap<String, Function> dynamicRegistry,
      boolean ownsLoaders) {
    this.ownedInferences = ownsLoaders ? new ArrayList<>() : null;
    this.registry = registry;
    this.dynamicFunctionRegistry = dynamicRegistry;
    this.operators = new ArrayList<>(SqlStdOperatorTable.instance().getOperatorList());
    operators.add(HiveRLikeOperator.REGEXP);
    operators.add(HiveRLikeOperator.RLIKE);
  }

  /**
   * Resolves {@code name} to calcite unary operator.
   * @param name operator text (Ex: '-')
   * @return SqlOperator matching input name
   * @throws IllegalStateException if there is zero or more than one matching operator
   */
  public SqlOperator resolveUnaryOperator(String name) {
    // We convert `!` to `not` directly
    if ("!".equals(name)) {
      return SqlStdOperatorTable.NOT;
    }
    List<SqlOperator> matches = operators.stream()
        .filter(o -> o.getName().equalsIgnoreCase(name) && o instanceof SqlPrefixOperator).collect(Collectors.toList());
    checkState(matches.size() == 1, "%s operator %s", matches.isEmpty() ? "Unknown" : "Ambiguous", name);
    return matches.get(0);
  }

  /**
   * Resolves {@code name} to calcite binary operator case-insensitively.
   * @param name operator text (Ex: '+' or 'LIKE')
   * @return SqlOperator matching input name
   * @throws IllegalStateException if there are zero or more than one matching operator
   */
  public SqlOperator resolveBinaryOperator(String name) {
    final String lowerCaseOperator = name.toLowerCase();
    List<SqlOperator> matches = operators.stream().filter(o -> o.getName().toLowerCase().equals(lowerCaseOperator)
        && (o instanceof SqlBinaryOperator || o instanceof SqlSpecialOperator)).collect(Collectors.toList());
    if (matches.size() == 0) {
      Function f = tryResolve(lowerCaseOperator, null, 2);
      if (f != null) {
        matches.add(f.getSqlOperator());
      }
    }

    // CORAL-23: For `+` and `-` we have 2 matching operators for each:
    // SqlMonotonicBinaryOperator and SqlDatetimePlusOperator for `+`
    // SqlMonotonicBinaryOperator and SqlDatetimeSubtractionOperator for `-`
    // Hive does not support the SqlDatetime[Plus|Subtraction]Operator operator, so we return SqlMonotonicBinaryOperator by default.
    if (lowerCaseOperator.equals("+")) {
      return SqlStdOperatorTable.PLUS;
    } else if (lowerCaseOperator.equals("-")) {
      return SqlStdOperatorTable.MINUS;
    }

    checkState(matches.size() == 1, "%s operator %s", operators.isEmpty() ? "Unknown" : "Ambiguous", name);
    return matches.get(0);
  }

  /**
   * Resolves hive function name to specific Function. This method
   * first attempts to resolve function by its name case-insensitively. If there is no match,
   * this attempts to match dali-style function names (DB_TABLE_VERSION_FUNCTION).
   * Right now, this method does not validate parameters leaving it to
   * the subsequent validator and analyzer phases to validate parameter types.
   * @param originalViewTextFunctionName original function name in view text to resolve
   * @param hiveTable handle to Hive table representing metastore information. This is used for resolving
   *                  Dali function names, which are resolved using table parameters
   * @param numOfOperands number of operands this function takes. This is needed to
   *                  create SqlOperandTypeChecker to resolve Dali function dynamically
   * @return resolved hive functions
   * @throws UnknownSqlFunctionException if the function name can not be resolved.
   */
  public Function tryResolve(@Nonnull String originalViewTextFunctionName, @Nullable Table hiveTable,
      int numOfOperands) {
    checkNotNull(originalViewTextFunctionName);
    Collection<Function> functions = registry.lookup(originalViewTextFunctionName);
    if (functions.isEmpty() && hiveTable != null) {
      functions = tryResolveAsDaliFunction(originalViewTextFunctionName, hiveTable, numOfOperands);
    }
    return pickResolved(originalViewTextFunctionName, functions);
  }

  /**
   * Resolves a function name used by a native view definition. Built-in and statically registered functions resolve
   * first; any other name must be one of the UDFs {@code udfs} declared for that definition, which supplies its
   * implementation class and artifacts. A declaration is never applied to another definition's functions.
   *
   * @throws UnknownSqlFunctionException if the name is neither registered nor declared
   */
  public Function tryResolveNative(@Nonnull String functionName, List<CoralViewUdf> udfs, int numOfOperands) {
    checkNotNull(functionName);
    Collection<Function> functions = registry.lookup(functionName);
    if (functions.isEmpty()) {
      CoralViewUdf declared = null;
      for (CoralViewUdf udf : udfs) {
        if (!udf.getAuthoredName().equalsIgnoreCase(functionName)) {
          continue;
        }
        if (declared == null) {
          declared = udf;
        } else if (!declared.getImplementationClass().equals(udf.getImplementationClass())
            || !declared.getArtifactCoordinates().equals(udf.getArtifactCoordinates())) {
          // Every declaration of the name is examined before any implementation is chosen or loaded.
          throw new ConflictingUdfDeclarationException(functionName);
        }
      }
      if (declared != null) {
        if (registry.lookup(removeVersioningPrefix(declared.getImplementationClass())).isEmpty()) {
          functions = ImmutableList.of(boundNativeFunction(functionName, declared, numOfOperands));
        } else {
          functions = resolveDeclaredFunction(functionName, declared.getImplementationClass(),
              declared.getArtifactCoordinates(), numOfOperands, true);
          if (functions.size() > 1) {
            // Calcite chooses among the registered overloads, each of which keeps the declaration of the call.
            functions = ImmutableList.of(overloadGroup(functionName, declared, functions));
          }
        }
      }
    }
    return pickResolved(functionName, functions);
  }

  /**
   * The function of a declared UDF that no registry knows, bound to its declaration and the number of operands of the
   * call. A declaration and arity always give the same operator, and it infers return types with the loader of its
   * own declaration, so neither another artifact nor another arity of the same class can reach it by class name.
   */
  private Function boundNativeFunction(String authoredName, CoralViewUdf declared, int numOfOperands) {
    List<String> artifacts = ImmutableList.copyOf(declared.getArtifactCoordinates());
    String className = declared.getImplementationClass();
    // Declared names match case-insensitively; two names are two declarations even if they declare the same thing.
    List<Object> declaration = ImmutableList.of(authoredName.toLowerCase(Locale.ROOT), className, artifacts);
    HiveGenericUDFReturnTypeInference inference = nativeInferences.get(declaration);
    if (inference == null) {
      inference = new HiveGenericUDFReturnTypeInference(className, artifacts, false);
      if (ownedInferences != null) {
        ownedInferences.add(inference);
      }
      nativeInferences.put(declaration, inference);
    }
    List<Object> binding = ImmutableList.of(authoredName.toLowerCase(Locale.ROOT), className, artifacts, numOfOperands);
    Function function = nativeFunctions.get(binding);
    if (function == null) {
      function = new Function(className,
          new NativeBoundUdf(
              new SqlUserDefinedFunction(new SqlIdentifier(className, ZERO), inference, null,
                  createSqlOperandTypeChecker(numOfOperands), null, null),
              comparisonName(binding), artifacts, authoredName, className));
      nativeFunctions.put(binding, function);
    }
    return function;
  }

  private Function overloadGroup(String authoredName, CoralViewUdf declared, Collection<Function> wrapped) {
    String className = declared.getImplementationClass();
    List<String> artifacts = ImmutableList.copyOf(declared.getArtifactCoordinates());
    List<SqlOperator> registered = new ArrayList<>();
    for (Function function : wrapped) {
      registered.add(function.getSqlOperator());
    }
    // The group and every overload it can select share one name: Calcite compares the group, which a GROUP BY keeps,
    // with the overload a select item was given by name, and calls of one declaration that select different overloads
    // differ in their operands. Only another declaration compares apart.
    String comparisonName =
        comparisonName(ImmutableList.of(authoredName.toLowerCase(Locale.ROOT), className, artifacts));
    return new Function(className,
        NativeOverloadGroup.of(comparisonName, registered, artifacts, authoredName, className));
  }

  /**
   * The opaque name that Calcite compares calls of one binding by in this resolver's definition. It carries nothing of
   * the binding, and is the same whenever the binding is, however often it is resolved.
   */
  private String comparisonName(List<Object> binding) {
    return comparisonNames.computeIfAbsent(binding, k -> "$native_udf_binding_" + comparisonNames.size());
  }

  private Function pickResolved(String originalViewTextFunctionName, Collection<Function> functions) {
    if (functions.isEmpty()) {
      throw new UnknownSqlFunctionException(originalViewTextFunctionName);
    }
    if (functions.size() == 1) {
      return functions.iterator().next();
    }
    // we've overloaded function names. Calcite will resolve overload later during semantic analysis.
    // For now, create a placeholder SqlNode for the function. We want to use Dali class name as function
    // name if this is overloaded function name.
    return unresolvedFunction(functions.iterator().next().getSqlOperator().getName());
  }

  /**
   * Resolves function to concrete operator case-insensitively.
   * @param functionName function name to resolve
   * @return list of matching Functions or empty list if there is no match
   */
  public Collection<Function> resolve(String functionName) {
    Collection<Function> staticLookup = registry.lookup(functionName);
    if (!staticLookup.isEmpty()) {
      return staticLookup;
    } else {
      Collection<Function> dynamicLookup = ImmutableList.of();
      Function Function = dynamicFunctionRegistry.get(functionName);
      if (Function != null) {
        dynamicLookup = ImmutableList.of(Function);
      }

      return dynamicLookup;
    }
  }

  /**
   * Tries to resolve function name as Dali function name using the provided Hive table catalog information.
   * This uses table parameters 'function' property to resolve the function name to the implementing class.
   * @param originalViewTextFunctionName original function name in view text to resolve
   * @param table Hive metastore table handle
   * @param numOfOperands number of operands this function takes. This is needed to
   *                      create SqlOperandTypeChecker to resolve Dali function dynamically
   * @return list of matching Functions or empty list if the function name is not in the dali function name format
   * of `databaseName_tableName_udfName` or `udfName` (without `databaseName_tableName_` prefix)
   * @throws UnknownSqlFunctionException if the function name is in Dali function name format but there is no mapping
   */
  public Collection<Function> tryResolveAsDaliFunction(String originalViewTextFunctionName, @Nonnull Table table,
      int numOfOperands) {
    Preconditions.checkNotNull(table);
    String functionPrefix = String.format("%s_%s_", table.getDbName(), table.getTableName());
    if (!originalViewTextFunctionName.toLowerCase().startsWith(functionPrefix.toLowerCase())) {
      // if originalViewTextFunctionName is not in `databaseName_tableName_udfName` format, we don't require the `databaseName_tableName_` prefix
      functionPrefix = "";
    }
    String funcBaseName = originalViewTextFunctionName.substring(functionPrefix.length());
    HiveCalciteTableAdapter hiveTable = new HiveCalciteTableAdapter(table);
    Map<String, String> functionParams = hiveTable.getDaliFunctionParams();
    String functionClassName = functionParams.get(funcBaseName);
    if (functionClassName == null) {
      return ImmutableList.of();
    }
    return resolveDeclaredFunction(originalViewTextFunctionName, functionClassName, hiveTable.getDaliUdfDependencies(),
        numOfOperands, false);
  }

  private Collection<Function> resolveDeclaredFunction(String originalViewTextFunctionName, String functionClassName,
      List<String> dependencies, int numOfOperands, boolean isolateInferenceDependencies) {
    // If the UDF class name is versioned, remove the versioning prefix, which allows user to
    // register the unversioned UDF once and use different versioning prefix in the view
    final Collection<Function> functions = registry.lookup(removeVersioningPrefix(functionClassName));
    if (functions.isEmpty()) {
      Collection<Function> dynamicResolvedFunctions = resolveDaliFunctionDynamically(originalViewTextFunctionName,
          functionClassName, dependencies, numOfOperands, isolateInferenceDependencies);

      if (dynamicResolvedFunctions.isEmpty()) {
        // we want to see class name in the exception message for coverage testing
        // so throw exception here
        throw new UnknownSqlFunctionException(functionClassName);
      }

      return dynamicResolvedFunctions;
    }

    return functions.stream()
        .map(f -> new Function(f.getFunctionName(),
            new VersionedSqlUserDefinedFunction((SqlUserDefinedFunction) f.getSqlOperator(), dependencies,
                originalViewTextFunctionName, functionClassName)))
        .collect(Collectors.toList());
  }

  /**
   * Closes the class loaders this resolver created to infer the return types of dynamically loaded UDFs. Parent and
   * shared class loaders are not affected. Only resolvers created as owners track their loaders.
   */
  public void close() {
    if (ownedInferences != null) {
      closeAll(ownedInferences);
    }
  }

  /**
   * Closes every resource in {@code owned}, newest first, and empties the list, so a repeated call retries nothing.
   * A failing close does not stop the others: the first failure is thrown, with the later ones suppressed on it.
   */
  static void closeAll(List<? extends AutoCloseable> owned) {
    RuntimeException failure = null;
    for (int i = owned.size() - 1; i >= 0; i--) {
      try {
        owned.get(i).close();
      } catch (Exception e) {
        RuntimeException wrapped = e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        if (failure == null) {
          failure = wrapped;
        } else {
          failure.addSuppressed(wrapped);
        }
      }
    }
    owned.clear();
    if (failure != null) {
      throw failure;
    }
  }

  public void addDynamicFunctionToTheRegistry(String functionClassName, Function function) {
    if (!dynamicFunctionRegistry.contains(functionClassName)) {
      dynamicFunctionRegistry.put(functionClassName, function);
    }
  }

  private @Nonnull Collection<Function> resolveDaliFunctionDynamically(String originalViewTextFunctionName,
      String functionClassName, List<String> dependencies, int numOfOperands, boolean isolateInferenceDependencies) {
    if (dynamicFunctionRegistry.contains(functionClassName)) {
      return ImmutableList.of(dynamicFunctionRegistry.get(originalViewTextFunctionName));
    }
    HiveGenericUDFReturnTypeInference inference =
        new HiveGenericUDFReturnTypeInference(functionClassName, dependencies, !isolateInferenceDependencies);
    if (ownedInferences != null) {
      ownedInferences.add(inference);
    }
    Function function = new Function(functionClassName,
        new VersionedSqlUserDefinedFunction(
            new SqlUserDefinedFunction(new SqlIdentifier(functionClassName, ZERO), inference, null,
                createSqlOperandTypeChecker(numOfOperands), null, null),
            dependencies, originalViewTextFunctionName, functionClassName));
    dynamicFunctionRegistry.put(functionClassName, function);
    return ImmutableList.of(function);
  }

  private @Nonnull Function unresolvedFunction(String functionName) {
    SqlIdentifier funcIdentifier = new SqlIdentifier(ImmutableList.of(functionName), ZERO);
    return new Function(functionName,
        new SqlUnresolvedFunction(funcIdentifier, null, null, null, null, SqlFunctionCategory.USER_DEFINED_FUNCTION));
  }

  private @Nonnull SqlOperandTypeChecker createSqlOperandTypeChecker(int numOfOperands) {
    List<SqlTypeFamily> families = new ArrayList<>();
    for (int i = 0; i < numOfOperands; i++) {
      families.add(SqlTypeFamily.ANY);
    }
    SqlOperandTypeChecker sqlOperandTypeChecker = family(families);

    return sqlOperandTypeChecker;
  }

  /**
   * Removes the versioning prefix from a given UDF class name if it is present.
   * A class name is considered versioned if the prefix before the first dot
   * follows {@link HiveFunctionResolver#VERSIONED_UDF_CLASS_NAME_PREFIX} format
   */
  private String removeVersioningPrefix(String className) {
    if (className != null && !className.isEmpty()) {
      int firstDotIndex = className.indexOf('.');
      if (firstDotIndex != -1) {
        String prefix = className.substring(0, firstDotIndex);
        if (prefix.matches(VERSIONED_UDF_CLASS_NAME_PREFIX)) {
          return className.substring(firstDotIndex + 1);
        }
      }
    }
    return className;
  }
}
