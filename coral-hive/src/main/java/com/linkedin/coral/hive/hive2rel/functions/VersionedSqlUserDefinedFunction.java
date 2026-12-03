/**
 * Copyright 2019-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel.functions;

import java.util.List;
import java.util.Map;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.schema.Function;
import org.apache.calcite.sql.SqlBasicCall;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlOperandTypeChecker;
import org.apache.calcite.sql.type.SqlOperandTypeInference;
import org.apache.calcite.sql.type.SqlReturnTypeInference;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql.validate.SqlValidatorScope;

import com.linkedin.coral.com.google.common.base.CaseFormat;
import com.linkedin.coral.com.google.common.base.Converter;


/**
 * Class that represents Dali versioned UDFs
 */
public class VersionedSqlUserDefinedFunction extends SqlUserDefinedFunction {

  // Predefined map that associates class names with their corresponding short function names.
  private static final Map<String, String> SHORT_FUNC_NAME_MAP = ImmutableMap.<String, String> builder()
      .put("com.linkedin.dali.udf.watbotcrawlerlookup.hive.WATBotCrawlerLookup", "wat_bot_crawler_lookup")
      .put("com.linkedin.stdudfs.parsing.hive.Ip2Str", "ip2str")
      .put("com.linkedin.stdudfs.parsing.hive.UserAgentParser", "useragentparser")
      .put("com.linkedin.stdudfs.lookup.hive.BrowserLookup", "browserlookup")
      .put("com.linkedin.jobs.udf.hive.ConvertIndustryCode", "converttoindustryv1")
      .put("com.linkedin.stdudfs.urnextractor.hive.UrnExtractorFunctionWrapper", "urn_extractor")
      .put("com.linkedin.stdudfs.hive.daliudfs.UrnExtractorFunctionWrapper", "urn_extractor")
      .put("com.linkedin.groot.runtime.udf.spark.HasMemberConsentUDF", "has_member_consent")
      .put("com.linkedin.groot.runtime.udf.spark.RedactFieldIfUDF", "redact_field_if")
      .put("com.linkedin.groot.runtime.udf.spark.RedactSecondarySchemaFieldIfUDF", "redact_secondary_schema_field_if")
      .put("com.linkedin.groot.runtime.udf.spark.GetMappedValueUDF", "get_mapped_value")
      .put("com.linkedin.groot.runtime.udf.spark.ExtractCollectionUDF", "extract_collection")
      .put("com.linkedin.memberidutils.hive.GetIdFromMemberUrnUdf", "get_id_from_member_urn")
      .put("com.linkedin.memberidutils.hive.GetSaltedIdUdf", "get_salted_id")
      .put("com.linkedin.memberidutils.hive.IsMemberUdf", "is_member")
      .put("com.linkedin.memberidutils.hive.IsMemberFromUrnUdf", "is_member_from_urn")
      .put("com.linkedin.memberidutils.hive.IsSaltedIdUdf", "is_salted_id")
      .put("com.linkedin.coral.hive.hive2rel.CoralTestUDF", "coral_test").build();

  // The list of dependencies specified found in the view's "dependencies" property.
  // Example: "ivy://com.linkedin.udf-group:udf-artifact:0.1.8"
  private final List<String> ivyDependencies;

  // The view-dependent function name in the format of "dbName_viewName_functionName",
  // where functionName is defined in the "functions" property of the view.
  private final String originalViewTextFunctionName;

  // The UDF class name value defined in the "functions" property of the view.
  // i.e. "functions = <originalViewTextFunctionName> : <functionClassName>"
  private final String functionClassName;

  private VersionedSqlUserDefinedFunction(SqlIdentifier opName, SqlReturnTypeInference returnTypeInference,
      SqlOperandTypeInference operandTypeInference, SqlOperandTypeChecker operandTypeChecker,
      List<RelDataType> paramTypes, Function function, List<String> ivyDependencies,
      String originalViewTextFunctionName, String functionClassName) {
    super(opName, returnTypeInference, operandTypeInference, operandTypeChecker, paramTypes, function,
        SqlFunctionCategory.USER_DEFINED_FUNCTION);
    this.ivyDependencies = ivyDependencies;
    this.originalViewTextFunctionName = originalViewTextFunctionName;
    this.functionClassName = functionClassName;
  }

  public VersionedSqlUserDefinedFunction(SqlUserDefinedFunction sqlUdf, List<String> ivyDependencies,
      String originalViewTextFunctionName, String functionClassName) {
    this(sqlUdf, sqlUdf.getName(), ivyDependencies, originalViewTextFunctionName, functionClassName);
  }

  /**
   * @param comparisonName the name Calcite compares calls by; {@link #getImplementationName()} is what the function
   *                       is called, which this name replaces only for a native binding that must compare apart
   */
  VersionedSqlUserDefinedFunction(SqlUserDefinedFunction sqlUdf, String comparisonName, List<String> ivyDependencies,
      String originalViewTextFunctionName, String functionClassName) {
    this(new SqlIdentifier(ImmutableList.of(comparisonName), SqlParserPos.ZERO), sqlUdf.getReturnTypeInference(), null,
        sqlUdf.getOperandTypeChecker(), sqlUdf.getParamTypes(), sqlUdf.getFunction(), ivyDependencies,
        originalViewTextFunctionName, functionClassName);
  }

  /**
   * The name of the function itself: the implementation class it was registered or loaded under, without the version
   * prefix of a declaration. It is {@link #getName()} except for a native binding, whose name is private and only
   * keeps calls of different declarations apart where Calcite compares them. Everything that decides what the function
   * is, for lowering, requirements and documentation, uses this name.
   */
  public String getImplementationName() {
    return getName();
  }

  /** True for a native call bound to its declaration, which validation finds by its own operator, not its name. */
  public boolean isNativeBound() {
    return false;
  }

  public List<String> getIvyDependencies() {
    return ivyDependencies;
  }

  public String getOriginalViewTextFunctionName() {
    return originalViewTextFunctionName;
  }

  /**
   * Retrieves the short function name based on the class name. If the class name is found
   * in the predefined {@link VersionedSqlUserDefinedFunction#SHORT_FUNC_NAME_MAP},
   * the corresponding short name is returned. Otherwise, the method converts the last
   * segment of the class name from UPPER_CAMEL to LOWER_UNDERSCORE format to generate
   * the short function name.
   */
  public String getShortFunctionName() {
    // getName() returns the unversioned function class, which we use to identify the type inference.
    // It's just a convention and other naming approaches are valid as long as they identify the type inference.
    String unversionedClassName = getImplementationName();
    if (SHORT_FUNC_NAME_MAP.containsKey(unversionedClassName)) {
      return SHORT_FUNC_NAME_MAP.get(unversionedClassName);
    }
    Converter<String, String> caseConverter = CaseFormat.UPPER_CAMEL.converterTo(CaseFormat.LOWER_UNDERSCORE);
    String[] nameSplit = unversionedClassName.split("\\.");
    return caseConverter.convert(nameSplit[nameSplit.length - 1]);
  }

  public String getFunctionClassName() {
    return functionClassName;
  }

  // This method is called during SQL validation. The super-class implementation resets the call's sqlOperator to one
  // that is looked up from the StaticHiveFunctionRegistry or inferred dynamically if it's a Dali UDF. Since UDFs in the StaticHiveFunctionRegistry are not
  // versioned, this method overrides the super-class implementation to properly restore the call's operator as
  // a VersionedSqlUserDefinedFunction based on the already existing call's sqlOperator obtained from the
  // StaticHiveFunctionRegistry, and hence preserve ivyDependencies and originalViewTextFunctionName.
  @Override
  public RelDataType deriveType(SqlValidator validator, SqlValidatorScope scope, SqlCall call) {
    RelDataType relDataType = super.deriveType(validator, scope, call);
    ((SqlBasicCall) call).setOperator(restored((SqlUserDefinedFunction) call.getOperator()));
    return relDataType;
  }

  /** The operator to leave on a call after validation selected {@code selected} for it. */
  SqlUserDefinedFunction restored(SqlUserDefinedFunction selected) {
    return new VersionedSqlUserDefinedFunction(selected, ivyDependencies, originalViewTextFunctionName,
        functionClassName);
  }
}
