/**
 * Copyright 2019-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.schema.avro;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import org.apache.avro.Schema;
import org.apache.commons.io.FileUtils;
import org.apache.hadoop.hive.conf.HiveConf;
import org.apache.hadoop.hive.metastore.api.FieldSchema;
import org.apache.hadoop.hive.metastore.api.MetaException;
import org.apache.hadoop.hive.metastore.api.SerDeInfo;
import org.apache.hadoop.hive.metastore.api.StorageDescriptor;
import org.apache.hadoop.hive.metastore.api.Table;
import org.apache.hadoop.hive.ql.metadata.Hive;
import org.apache.hadoop.hive.ql.metadata.HiveException;
import org.testng.Assert;
import org.testng.annotations.AfterTest;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.HiveMetastoreClient;
import com.linkedin.coral.schema.avro.exceptions.SchemaNotFoundException;


public class ViewToAvroSchemaConverterTests {
  private HiveMetastoreClient hiveMetastoreClient;
  private HiveConf conf;

  @BeforeClass
  public void beforeClass() throws HiveException, MetaException, IOException {
    conf = TestUtils.getHiveConf();
    hiveMetastoreClient = TestUtils.setup(conf);
    TestUtils.registerUdfs();
  }

  @AfterTest
  public void afterClass() throws IOException {
    FileUtils.deleteDirectory(new File(conf.get(TestUtils.CORAL_SCHEMA_TEST_DIR)));
  }

  @Test
  public void testBaseTable() {
    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "basecomplex");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("base-complex.avsc"));
  }

  @Test
  public void testSelectStar() {
    String viewSql = "CREATE VIEW v AS SELECT * FROM basecomplex";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSelectStar-expected.avsc"));
  }

  @Test
  public void testToAvroSchemaWithSql() {
    // Verify the public SQL-based overload works end-to-end (e.g. for the DCS write-path)
    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("SELECT * FROM basecomplex", false, false);

    Assert.assertNotNull(actualSchema);
    Assert.assertEquals(actualSchema.getName(), "basecomplex");
  }

  @Test
  public void testSchemaWithNullableFieldsAndDefaults() {
    String viewSql = "CREATE VIEW v AS SELECT * FROM basecomplexnullablewithdefaults";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSelectStarWithNullsAndDefaults.avsc"));
  }

  @Test
  public void testFilter() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.Id AS Id_View_Col, bc.Array_Col AS Array_View_Col "
        + "FROM basecomplex bc " + "WHERE bc.Id > 0 AND bc.Struct_Col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testFilter-expected.avsc"));
  }

  @Test
  public void testSelectWithLiterals() {
    String viewSql =
        "CREATE VIEW v AS " + "SELECT bc.Id AS Id_View_Col, 100 AS Additional_Int, 200, bc.Array_Col AS Array_View_Col "
            + "FROM basecomplex bc " + "WHERE bc.Id > 0 AND bc.Struct_Col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSelectWithLiterals-expected.avsc"));
  }

  @Test
  public void testSelectWithMultipleLiterals() {
    String viewSql =
        "CREATE VIEW v AS " + "SELECT 200, 1, bc.Id AS Id_View_Col, 100 AS Additional_Int, 200, 1, 1, 1, bc.Array_Col "
            + "FROM basecomplex bc";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testSelectWithMultipleLiterals-expected.avsc"));
  }

  @Test
  public void testAggregate() {
    String viewSql = "CREATE VIEW v AS "
        + "SELECT bc.Id AS Id_View_Col, COUNT(bc.Map_Col), 1 + 1, 100 AS Additional_Int, bc.Struct_Col AS Struct_View_Col "
        + "FROM basecomplex bc " + "WHERE bc.Id > 0 AND bc.Map_Col IS NOT NULL AND bc.Struct_Col IS NOT NULL "
        + "GROUP BY bc.Id, bc.Struct_Col";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testAggregate-expected.avsc"));
  }

  @Test
  public void testAggregateRename() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.Id AS Id_View_Col, COUNT(*) AS Count_Col "
        + "FROM basecomplex bc " + "WHERE bc.Id > 0 " + "GROUP BY bc.Id";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testAggregateRename-expected.avsc"));
  }

  @Test
  public void testMultipleAggregates() {
    String viewSql = "CREATE VIEW v AS SELECT MAX(bc.Id) AS Max_Id_Col, MIN(bc.Id) AS Min_Id_Col, "
        + "AVG(bc.Id) AS Avg_Id_Col, SUM(bc.Id) AS Sum_Id_Col FROM basecomplex bc GROUP BY bc.Array_Col";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testMultipleAggregates-expected.avsc"));
  }

  @Test
  public void testRexCallAggregate() {
    String viewSql = "CREATE VIEW v AS " + "SELECT 22*COUNT(bc.Id) AS Temp " + "FROM basecomplex bc";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testRexCallAggregate-expected.avsc"));
  }

  @Test
  public void testRexCallAggregateMultiple() {
    String viewSql = "CREATE VIEW v AS "
        + "SELECT bc.Id, 22*COUNT(bc.Array_Col) AS Array_Count, 33*COUNT(bc.Map_Col) AS Map_Count, COUNT(bc.Array_Col), COUNT(bc.Map_Col) "
        + "FROM basecomplex bc " + "WHERE bc.Id > 0 " + "GROUP BY bc.Id";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testRexCallAggregateMultiple-expected.avsc"));
  }

  @Test
  public void testSubQueryFrom() {
    String viewSql = "CREATE VIEW v AS " + "SELECT Id, Map_Col " + "FROM " + "( " + "SELECT Id, Map_Col "
        + "FROM basecomplex " + "WHERE Id > 0 AND Struct_Col IS NOT NULL " + ") t";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSubQueryFrom-expected.avsc"));
  }

  @Test
  public void testSelectEnum() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.Enum_Top_Col " + "FROM baseenum bc";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSelectEnum-expected.avsc"));
  }

  @Test
  public void testUnion() {
    String viewSql =
        "CREATE VIEW v AS " + "SELECT b1.Id AS Id_View_Col, b1.Struct_Col AS Struct_View_Col " + "FROM basecomplex b1 "
            + "UNION ALL " + "SELECT b2.Id AS Id_View_Col, b2.Struct_Col AS Struct_View_Col " + "FROM basecomplex b2 "
            + "UNION ALL " + "SELECT b3.Id AS Id_View_Col, b3.Struct_Col AS Struct_View_Col " + "FROM basecomplex b3";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testUnion-expected.avsc"));
  }

  @Test
  public void testUdfLessThanHundred() {
    String viewSql = "CREATE VIEW foo_dali_udf "
        + "tblproperties('functions' = 'LessThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF1', "
        + "              'dependencies' = 'ivy://com.linkedin:udf:1.0') " + "AS "
        + "SELECT Id AS Id_View_Col, default_foo_dali_udf_LessThanHundred(Id) AS Id_View_LessThanHundred_Col "
        + "FROM basecomplex";

    TestUtils.executeCreateViewQuery("default", "foo_dali_udf", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_dali_udf");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testUdfLessThanHundred-expected.avsc"));
  }

  @Test
  public void testPreserveNullabilitiesAfterApplyingOrdinalReturnTypeUDF() {
    String viewSql = "CREATE VIEW innerfield_with_udf "
        + "tblproperties('functions' = 'ReturnInnerStruct:com.linkedin.coral.hive.hive2rel.CoralTestUDFReturnSecondArg', "
        + "              'dependencies' = 'ivy://com.linkedin:udf:1.0') " + "AS "
        + "SELECT default_innerfield_with_udf_ReturnInnerStruct('foo', innerRecord) AS innerRecord "
        + "FROM basecomplexmixednullabilities";

    TestUtils.executeCreateViewQuery("default", "innerfield_with_udf", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "innerfield_with_udf");

    // Expect all fields to retain their nullability after applying the UDF, CoralTestUDFReturnSecondArg, that simply
    // returns the second argument as is
    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testPreserveNullabilitiesAfterApplyingOrdinalReturnTypeUDF-expected.avsc"));
  }

  @Test
  public void testPreserveNullabilitiesAfterApplyingOrdinalReturnTypeUDFForNestedCalls() {
    String viewSql = "CREATE VIEW innerfield_with_udf "
        + "tblproperties('functions' = 'ReturnInnerStruct:com.linkedin.coral.hive.hive2rel.CoralTestUDFReturnSecondArg', "
        + "              'dependencies' = 'ivy://com.linkedin:udf:1.0') " + "AS "
        + "SELECT default_innerfield_with_udf_ReturnInnerStruct('foo', default_innerfield_with_udf_ReturnInnerStruct('foo', innerRecord)) AS innerRecord "
        + "FROM basecomplexmixednullabilities";

    TestUtils.executeCreateViewQuery("default", "innerfield_with_udf", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "innerfield_with_udf");

    // Inner ReturnInnerStruct call return type == Return type of it's second argument, innerRecord
    // Outer ReturnInnerStruct call return type == Return type of it's second argument, Inner ReturnInnerStruct call return type
    // Therefore, Outer ReturnInnerStruct call return type == Return type of innerRecord
    //
    // We also expect all fields to retain their nullability after applying the UDF calls
    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testPreserveNullabilitiesAfterApplyingOrdinalReturnTypeUDF-expected.avsc"));
  }

  @Test
  public void testUdfGreaterThanHundred() {
    String viewSql = "CREATE VIEW foo_dali_udf2 "
        + "tblproperties('functions' = 'GreaterThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF2', "
        + "              'dependencies' = 'ivy://com.linkedin:udf:1.0') " + "AS "
        + "SELECT Id AS Id_Viewc_Col, default_foo_dali_udf2_GreaterThanHundred(Id) AS Id_View_GreaterThanHundred_Col "
        + "FROM basecomplex";

    TestUtils.executeCreateViewQuery("default", "foo_dali_udf2", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_dali_udf2");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testUdfGreaterThanHundred-expected.avsc"));
  }

  @Test
  public void testUdfSquare() {
    String viewSql = "CREATE VIEW foo_dali_udf3 "
        + "tblproperties('functions' = 'FuncSquare:com.linkedin.coral.hive.hive2rel.CoralTestUDF3', "
        + "              'dependencies' = 'ivy://com.linkedin:udf:1.0') " + "AS "
        + "SELECT Id AS Id_Viewc_Col, default_foo_dali_udf3_FuncSquare(Id) AS Id_View_FuncSquare_Col "
        + "FROM basecomplex";

    TestUtils.executeCreateViewQuery("default", "foo_dali_udf3", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_dali_udf3");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testUdfSquare-expected.avsc"));
  }

  @Test
  public void testMultipleUdfs() {
    String viewSql = "CREATE VIEW foo_dali_multiple_udfs "
        + "tblproperties('functions' = 'LessThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF1 GreaterThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF2 FuncSquare:com.linkedin.coral.hive.hive2rel.CoralTestUDF3', "
        + "              'dependencies' = 'ivy://com.linkedin:udf:1.0 ivy://com.linkedin:udf:1.0 ivy://com.linkedin:udf:1.0') "
        + "AS " + "SELECT Id AS Id_Viewc_Col, "
        + "default_foo_dali_multiple_udfs_LessThanHundred(Id) AS Id_View_LessThanHundred_Col,"
        + "default_foo_dali_multiple_udfs_GreaterThanHundred(Id) AS Id_View_GreaterThanHundred_Col, "
        + "default_foo_dali_multiple_udfs_FuncSquare(Id) AS Id_View_FuncSquare_Col " + "FROM basecomplex";

    TestUtils.executeCreateViewQuery("default", "foo_dali_multiple_udfs", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_dali_multiple_udfs");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testMultipleUdfs-expected.avsc"));
  }

  @Test
  public void testUdfWithOperator() {
    String viewSql = "CREATE VIEW foo_dali_udf_with_operator "
        + "tblproperties('functions' = 'LessThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF1 GreaterThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF2 FuncSquare:com.linkedin.coral.hive.hive2rel.CoralTestUDF3', "
        + "              'dependencies' = 'ivy://com.linkedin:udf:1.0 ivy://com.linkedin:udf:1.0 ivy://com.linkedin:udf:1.0') "
        + "AS " + "SELECT Id AS Id_Viewc_Col, " + "default_foo_dali_udf_with_operator_LessThanHundred(Id),"
        + "default_foo_dali_udf_with_operator_GreaterThanHundred(Id), "
        + "default_foo_dali_udf_with_operator_FuncSquare(Id), " + "1 + 1, " + "Id + 1, "
        + "default_foo_dali_udf_with_operator_FuncSquare(Id) + 1, "
        + "default_foo_dali_udf_with_operator_FuncSquare(Id + 1) + 1, "
        + "Id + default_foo_dali_udf_with_operator_FuncSquare(Id) " + "FROM basecomplex";

    TestUtils.executeCreateViewQuery("default", "foo_dali_udf_with_operator", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_dali_udf_with_operator");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testUdfWithOperator-expected.avsc"));
  }

  @Test
  public void testLateralView() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.Id AS Id_View_Col, t.Array_Lateral_View_Col "
        + "FROM basecomplex bc " + "LATERAL VIEW explode(bc.Array_Col) t as Array_Lateral_View_Col";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testLateralView-expected.avsc"));
  }

  @Test
  public void testLateralViewOuter() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.Id AS Id_View_Col, t.Array_Lateral_View_Col "
        + "FROM basecomplex bc " + "LATERAL VIEW OUTER explode(bc.Array_Col) t as Array_Lateral_View_Col";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testLateralViewOuter-expected.avsc"));
  }

  @Test
  public void testMultipleLateralView() {
    String viewSql =
        "CREATE VIEW v AS " + "SELECT bc.Id AS Id_View_Col, t1.Array_Lateral_View_Col_1, t2.Array_Lateral_View_Col_2 "
            + "FROM basecomplex bc " + "LATERAL VIEW explode(bc.Array_Col) t1 as Array_Lateral_View_Col_1 "
            + "LATERAL VIEW explode(bc.Array_Col) t2 as Array_Lateral_View_Col_2";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testMultipleLateralView-expected.avsc"));
  }

  @Test
  public void testMultipleLateralViewDifferentArrayType() {
    String viewSql = "CREATE VIEW v AS "
        + "SELECT bl.Id AS Id_View_Col, t1.Array_Lateral_View_String_Col, t2.Array_Lateral_View_Double_Col "
        + "FROM baselateralview bl " + "LATERAL VIEW explode(bl.Array_Col_String) t1 as Array_Lateral_View_String_Col "
        + "LATERAL VIEW explode(bl.Array_Col_Double) t2 as Array_Lateral_View_Double_Col";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testMultipleLateralViewDifferentArrayType-expected.avsc"));
  }

  @Test
  public void testLateralUDTF() {
    String viewSql = "CREATE VIEW foo_lateral_udtf "
        + "tblproperties('functions' = 'CountOfRow:com.linkedin.coral.hive.hive2rel.CoralTestUDTF') " + "AS "
        + "SELECT bc.Id AS Id_View_Col, t.col1 as Col1 " + "FROM basecomplex bc "
        + "LATERAL VIEW default_foo_lateral_udtf_CountOfRow(bc.Id) t";

    TestUtils.executeCreateViewQuery("default", "foo_lateral_udtf", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_lateral_udtf");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testLateralUDTF-expected.avsc"));
  }

  // The following tests for join are disabled because Avro 1.10 doesn't allow 2 schema fields share the same name.
  // We need to modify the logic of `RelToAvroSchemaConverter.visit(LogicalJoin)` before enabling these tests
  @Test(enabled = false)
  public void testInnerJoin() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.id, bc.struct_col, be.enum_top_col " + "FROM basecomplex bc "
        + "JOIN baseenum be ON bc.id = be.id " + "WHERE bc.id > 0 AND bc.struct_col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testJoin-expected.avsc"));

  }

  @Test(enabled = false)
  public void testLeftOuterJoin() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.id, bc.struct_col, be.enum_top_col " + "FROM basecomplex bc "
        + "LEFT OUTER JOIN baseenum be ON bc.id = be.id " + "WHERE bc.id > 0 AND bc.struct_col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testJoin-expected.avsc"));

  }

  @Test(enabled = false)
  public void testRightOuterJoin() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.id, bc.struct_col, be.enum_top_col " + "FROM basecomplex bc "
        + "RIGHT OUTER JOIN baseenum be ON bc.id = be.id " + "WHERE bc.id > 0 AND bc.struct_col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testJoin-expected.avsc"));

  }

  @Test(enabled = false)
  public void testFullOuterJoin() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.id, bc.struct_col, be.enum_top_col " + "FROM basecomplex bc "
        + "FULL OUTER JOIN baseenum be ON bc.id = be.id " + "WHERE bc.id > 0 AND bc.struct_col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testJoin-expected.avsc"));
  }

  @Test(enabled = false)
  public void testSelfJoin() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc1.id, bc1.struct_col, bc2.array_col " + "FROM basecomplex bc1 "
        + "JOIN basecomplex bc2 ON bc1.id = bc2.id " + "WHERE bc1.id > 0 AND bc1.struct_col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSelfJoin-expected.avsc"));
  }

  @Test(enabled = false)
  public void testFullOuterJoinWithDoc() {
    String viewSql =
        "CREATE VIEW v AS " + "SELECT bc.id, bc.struct_col, be.enum_top_col " + "FROM basecomplexwithdoc bc "
            + "FULL OUTER JOIN baseenumwithdoc be ON bc.id = be.id " + "WHERE bc.id > 0 AND bc.struct_col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("docTestResources/testJoin-expected-with-doc.avsc"));
  }

  // TODO: handle complex type (Array[Struct] in lateral view)
  @Test(enabled = false)
  public void testLateralViewArrayWithComplexType() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bl.Id AS Id_View_Col, bl.Array_Col_Struct AS Array_Struct_View_Col, "
        + "t.Array_Col_Struct_Flatten " + "FROM baselateralview bl "
        + "LATERAL VIEW explode(bl.Array_Col_Struct) t as Array_Col_Struct_Flatten";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testLateralViewArrayWithComplexType-expected.avsc"));
  }

  @Test
  public void testLateralViewMap() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bl.Id AS Id_View_Col, t.col1, t.col2 " + "FROM baselateralview bl "
        + "LATERAL VIEW explode(bl.Map_Col_String) t as col1, col2";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testLateralViewMap-expected.avsc"));
  }

  @Test
  public void testNullabilityBasic() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bn.Id, " + "bn.Array_Col, " + "bn.Map_Col, " + "bn.Int_Field_1, "
        + "bn.Int_Field_2, " + "bn.Double_Field_1, " + "bn.Double_Field_2, " + "bn.Bool_Field_1, " + "bn.Bool_Field_2, "
        + "bn.String_Field_1, " + "bn.String_Field_2, " + "bn.Struct_Col " + "FROM basenullability bn";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testNullabilityBasic-expected.avsc"));
  }

  @Test
  public void testNullabilitySqlOperator() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bn.Id + bn.Int_Field_1, " + "bn.Id + bn.Int_Field_2, "
        + "bn.Int_Field_1 + bn.Int_Field_1, " + "bn.Int_Field_1 + 1, " + "bn.Int_Field_2 + 1, "
        + "bn.Double_Field_1 + bn.Double_Field_1, " + "bn.Double_Field_2 + bn.Double_Field_2, "
        + "bn.Double_Field_1 + bn.Double_Field_2, " + "NOT bn.Bool_Field_1, " + "NOT bn.Bool_Field_2 "
        + "FROM basenullability bn";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testNullabilitySqlOperator-expected.avsc"));
  }

  @Test
  public void testNullabilityUdf() {
    String viewSql = "CREATE VIEW foo_dali_udf_nullability "
        + "tblproperties('functions' = 'LessThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF1 GreaterThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF2 FuncSquare:com.linkedin.coral.hive.hive2rel.CoralTestUDF3', "
        + "              'dependencies' = 'ivy://com.linkedin:udf:1.0 ivy://com.linkedin:udf:1.0 ivy://com.linkedin:udf:1.0') "
        + "AS " + "SELECT default_foo_dali_udf_nullability_LessThanHundred(Int_Field_1), "
        + "default_foo_dali_udf_nullability_LessThanHundred(Int_Field_2), "
        + "default_foo_dali_udf_nullability_GreaterThanHundred(Int_Field_1), "
        + "default_foo_dali_udf_nullability_GreaterThanHundred(Int_Field_2), "
        + "default_foo_dali_udf_nullability_FuncSquare(Int_Field_1), "
        + "default_foo_dali_udf_nullability_FuncSquare(Int_Field_2), "
        + "default_foo_dali_udf_nullability_LessThanHundred(Int_Field_1) AND default_foo_dali_udf_nullability_LessThanHundred(Int_Field_2), "
        + "default_foo_dali_udf_nullability_GreaterThanHundred(Int_Field_1) OR default_foo_dali_udf_nullability_GreaterThanHundred(Int_Field_2), "
        + "default_foo_dali_udf_nullability_FuncSquare(Int_Field_1) + Id, "
        + "default_foo_dali_udf_nullability_FuncSquare(Int_Field_2) + Id, " + "CONCAT(String_Field_1,String_Field_1), "
        + "CONCAT(String_Field_2,String_Field_2), " + "CONCAT(String_Field_1,String_Field_2), "
        + "default_foo_dali_udf_nullability_FuncSquare(Int_Field_1) + 1, "
        + "default_foo_dali_udf_nullability_FuncSquare(Int_Field_2 + 1) + 1, "
        + "default_foo_dali_udf_nullability_FuncSquare(default_foo_dali_udf_nullability_FuncSquare(default_foo_dali_udf_nullability_FuncSquare(Int_Field_2))) + bn.Id, "
        + "default_foo_dali_udf_nullability_FuncSquare(default_foo_dali_udf_nullability_FuncSquare(default_foo_dali_udf_nullability_FuncSquare(Int_Field_2)) + 1) + bn.Id, "
        + "default_foo_dali_udf_nullability_FuncSquare(Int_Field_2 + Id) + Id, "
        + "Id + default_foo_dali_udf_nullability_FuncSquare(Id) " + "FROM basenullability bn";

    TestUtils.executeCreateViewQuery("default", "foo_dali_udf_nullability", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_dali_udf_nullability");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testNullabilityUdf-expected.avsc"));
  }

  @Test
  public void testNullabliltyExtractUnionUDF() {
    String sql = "select extract_union(unionCol) as c1 from basenestedunion";
    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);

    Schema actual = viewToAvroSchemaConverter.toAvroSchema(sql);

    Assert.assertEquals(actual.toString(true), TestUtils.loadSchema("testNullabilityExtractUnionUDF-expected.avsc"));
  }

  @Test
  public void testSingleUnionFieldReference() {
    String sql =
        "select extract_union(struct_col).single.tag_0 as single_in_struct, extract_union(single).tag_0 as single from single_uniontypes";
    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);

    Schema actual = viewToAvroSchemaConverter.toAvroSchema(sql);

    Assert.assertEquals(actual.toString(true), TestUtils.loadSchema("testSingleUnionFieldReference-expected.avsc"));
  }

  @Test(enabled = false)
  public void testRenameToLowercase() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.Id AS id, bc.Array_Col AS array_col " + "FROM basecomplex bc "
        + "WHERE bc.Id > 0 AND bc.Struct_Col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testRenameToLowercase-expected.avsc"));
  }

  @Test
  public void testSelectStarWithPartition() {
    String viewSql = "CREATE VIEW v AS SELECT * FROM basecasepreservation";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSelectStarWithPartition.avsc"));
  }

  @Test
  public void testSelectPartitionColumn() {
    String viewSql = "CREATE VIEW v AS SELECT KEY, VALUE, datepartition FROM basecasepreservation";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSelectStarWithPartition.avsc"));
  }

  @Test
  public void testUnionSelectStarFromPartitionTable() {
    String viewSql = "CREATE VIEW v AS " + "SELECT * FROM basecasepreservation " + "UNION ALL "
        + "SELECT * FROM basecasepreservation";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSelectStarWithPartition.avsc"));
  }

  @Test
  public void testUnionPreserveNamespace() {
    String viewSql = "CREATE VIEW v AS " + "SELECT * FROM basecasepreservation " + "UNION ALL "
        + "SELECT * FROM basecasepreservation";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", true);

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testUnionPreserveNamespace.avsc"));
  }

  @Test
  public void testUnionNotPreserveNamespace() {
    String viewSql = "CREATE VIEW v AS " + "SELECT * FROM basecasepreservation " + "UNION ALL "
        + "SELECT * FROM basecasepreservation";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false);

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testSelectStarWithPartition.avsc"));
  }

  @Test
  public void testBaseTableWithFieldSchema() {
    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "basecomplexfieldschema");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testBaseTableWithFieldSchema-expected.avsc"));
  }

  @Test
  public void testSelectStarFromTableWithFieldSchema() {
    String viewSql = "CREATE VIEW v AS SELECT * FROM basecomplexfieldschema";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testSelectStarFromTableWithFieldSchema-expected.avsc"));
  }

  @Test
  public void testBaseTableWithPartition() {
    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "basecasepreservation");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testBaseTableWithPartiton-expected.avsc"));
  }

  @Test
  public void testCompatibleUnion() {
    String viewSql =
        "CREATE VIEW v AS " + "SELECT * FROM basecomplex " + "UNION ALL " + "SELECT * FROM basecomplexunioncompatible";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false);

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testCompatibleUnion-expected.avsc"));
  }

  @Test
  public void testUnionForceLowercase() {
    String viewSql =
        "CREATE VIEW v AS " + "SELECT * FROM basecomplex " + "UNION ALL " + "SELECT * FROM basecomplexlowercase";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false, true);

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testUnionForceLowercase-expected.avsc"));
  }

  @Test
  public void testSelectStarFromNestComplex() {
    String viewSql = "CREATE VIEW v AS SELECT * FROM basenestedcomplex";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testSelectStarFromNestComplex-expected.avsc"));
  }

  @Test
  public void testSelectNestedStructFieldFromNestComplex() {
    String viewSql =
        "CREATE VIEW v AS SELECT array_col[0].Int_Field Int_Field, map_col['x'].Int_Field2 Int_Field2, struct_col.inner_struct_col.Int_Field3 Int_Field3 FROM basenestedcomplex";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testSelectNestedStructFieldFromNestComplex-expected.avsc"));
  }

  @Test
  public void testFlattenedFieldFromNullableStructIsNullable() {
    String viewSql = "CREATE VIEW v AS SELECT Job.Region job_region_col, Job.Country job_country_col, "
        + "Product.Lob product_lob_col FROM basenullablestructrequiredleaf";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    // `Region` is required inside `JobRecord`, but `Job` itself is nullable. Flattening collapses both levels into
    // one column, so that column is null on every row where `Job` is absent and has to be declared nullable.
    Assert.assertTrue(AvroSerdeUtils.isNullableType(actualSchema.getField("job_region_col").schema()));
    Assert.assertTrue(AvroSerdeUtils.isNullableType(actualSchema.getField("job_country_col").schema()));

    // `Product` is not nullable, so a required leaf projected out of it must stay required - the fix must not
    // blanket-nullify every flattened field.
    Assert.assertFalse(AvroSerdeUtils.isNullableType(actualSchema.getField("product_lob_col").schema()));
    Assert.assertEquals(actualSchema.getField("product_lob_col").schema().getType(), Schema.Type.STRING);
  }

  @Test
  public void testFlattenedFieldFromNullableGrandparentIsNullable() {
    String viewSql = "CREATE VIEW v AS SELECT Wrapper.Mid.Leaf outer_mid_leaf_col FROM basenullablestructrequiredleaf";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    // `Leaf` is required and its immediate parent `Mid` is not nullable, but `Wrapper` is. Nullability has to
    // propagate from any ancestor in the chain, not just the immediate parent.
    Assert.assertTrue(AvroSerdeUtils.isNullableType(actualSchema.getField("outer_mid_leaf_col").schema()));
  }

  @Test
  public void testFlattenedFieldFromNullableMidAncestorIsNullable() {
    String viewSql = "CREATE VIEW v AS SELECT Deep.Mid.Nested.Leaf deep_leaf_col, "
        + "DeepReq.Mid.Nested.Leaf deep_req_leaf_col FROM basenullablestructrequiredleaf";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    // `Deep` is required and so is every level below the nullable `Mid`, so the traversal starts with
    // `nullableAncestor == false`, turns it true on the second hop, and then walks a third required hop before
    // reaching the leaf. Only an accumulating OR survives that: replacing `||=` with a plain assignment leaves the
    // final iteration's `false` in place and this assertion fails. `Wrapper.Mid.Leaf` cannot catch that, because
    // `Wrapper` is nullable at the top and seeds the flag before the loop runs at all.
    Assert.assertTrue(AvroSerdeUtils.isNullableType(actualSchema.getField("deep_leaf_col").schema()));

    // The same depth with no nullable ancestor anywhere must stay required, so the accumulation cannot be
    // satisfied by simply nullifying anything reached through more than one hop.
    Assert.assertFalse(AvroSerdeUtils.isNullableType(actualSchema.getField("deep_req_leaf_col").schema()));
    Assert.assertEquals(actualSchema.getField("deep_req_leaf_col").schema().getType(), Schema.Type.INT);
  }

  @Test
  public void testFlattenedFieldFromNullableStructKeepsDefaultValid() {
    String viewSql = "CREATE VIEW v AS SELECT Job.Tier job_tier_col FROM basenullablestructrequiredleaf";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    // `Tier` is required and carries a default. Avro requires a field's default to match the *first* branch of its
    // union, so naively emitting ["null", "string"] with default "unknown" would produce a schema that no longer
    // parses. The null branch has to go second instead.
    Schema tierSchema = actualSchema.getField("job_tier_col").schema();
    Assert.assertTrue(AvroSerdeUtils.isNullableType(tierSchema));
    Assert.assertEquals(tierSchema.getTypes().get(0).getType(), Schema.Type.STRING);
    Assert.assertEquals(tierSchema.getTypes().get(1).getType(), Schema.Type.NULL);

    // The emitted schema must survive a round trip through the Avro parser.
    Assert.assertEquals(new Schema.Parser().parse(actualSchema.toString()), actualSchema);
  }

  @Test
  public void testFlattenedFieldFromNullableArrayAndMapIsNullable() {
    String viewSql = "CREATE VIEW v AS SELECT Arr[0].Arr_Leaf arr_leaf_col, Mp['x'].Map_Leaf map_leaf_col "
        + "FROM basenullablestructrequiredleaf";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    // The traversal walks array element and map value types the same way it walks records, so a nullable array or
    // map anywhere in the chain has to propagate too.
    Assert.assertTrue(AvroSerdeUtils.isNullableType(actualSchema.getField("arr_leaf_col").schema()));
    Assert.assertTrue(AvroSerdeUtils.isNullableType(actualSchema.getField("map_leaf_col").schema()));
  }

  @Test
  public void testSelectingNullableStructWholesaleKeepsRequiredLeaf() {
    String viewSql = "CREATE VIEW v AS SELECT Job FROM basenullablestructrequiredleaf";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    // No flattening here: the `["null", ...]` envelope still carries the "absent" case, so `Region` stays required
    // inside the record. Only projecting a leaf out of the struct loses that envelope.
    Schema jobSchema = actualSchema.getField("Job").schema();
    Assert.assertTrue(AvroSerdeUtils.isNullableType(jobSchema));
    Assert.assertFalse(
        AvroSerdeUtils.isNullableType(SchemaUtilities.extractIfOption(jobSchema).getField("Region").schema()));
  }

  @Test
  public void testSelectDeepNestStructFieldFromDeepNestComplex() {
    String viewSql = "CREATE VIEW v AS SELECT struct_col_1.struct_col_2.struct_col_3.int_field_1 Int_Field_1, "
        + "array_col_1[0].array_col_2[0].int_field_2 Int_Field_2, map_col_1['x'].map_col_2['y'].int_field_3 Int_Field_3, "
        + "struct_col_4.map_col_3['x'].struct_col_5.int_field_4 Int_Field_4, "
        + "struct_col_4.array_col_3[0].struct_col_6.int_field_5 Int_Field_5 FROM basedeepnestedcomplex";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testSelectDeepNestedStructFieldFromDeepNestComplex-expected.avsc"));
  }

  @Test
  public void testProjectStructInnerField() {
    String viewSql = "CREATE VIEW v AS "
        + "SELECT bc.Id AS Id_View_Col, Struct_Col.Bool_Field AS Struct_Inner_Bool_Col, Struct_Col.Int_Field AS Struct_Inner_Int_Col, Struct_Col.Bigint_Field AS Struct_Inner_Bigint_Col "
        + "FROM basecomplex bc " + "WHERE bc.Id > 0 AND bc.Struct_Col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testProjectStructInnerField-expected.avsc"));
  }

  @Test
  public void testSubQueryWhere() {
    // TODO: implement this test
  }

  @Test
  public void testSelectNullUnionNullField() {
    String viewSql =
        "CREATE VIEW v AS SELECT NULL Null_Field FROM basecomplex UNION ALL SELECT Null_Field FROM basenulltypefield";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false);

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testSelectNullUnionNullField-expected.avsc"));
  }

  @Test
  public void testNullUnionNotNullableField() {
    String viewSql = "CREATE VIEW v AS SELECT NULL Field FROM basecomplex UNION ALL SELECT Id Field FROM basecomplex";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false);

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testNullUnionNotNullableField-expected.avsc"));
  }

  @Test
  public void testNotNullableFieldUnionNull() {
    String viewSql = "CREATE VIEW v AS SELECT Id Field FROM basecomplex UNION ALL SELECT NULL Field FROM basecomplex";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false);

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testNotNullableFieldUnionNull-expected.avsc"));
  }

  @Test
  public void testNullUnionNullableField() {
    String viewSql =
        "CREATE VIEW v AS SELECT NULL Field FROM basenulltypefield UNION ALL SELECT Nullable_Field Field FROM basenulltypefield";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false);

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testNullUnionNullableField-expected.avsc"));
  }

  @Test
  public void testNullableFieldUnionNull() {
    String viewSql =
        "CREATE VIEW v AS SELECT Nullable_Field Field FROM basenulltypefield UNION ALL SELECT NULL Field FROM basenulltypefield";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false);

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testNullableFieldUnionNull-expected.avsc"));
  }

  @Test
  public void testNotNullableFieldUnionNullableField() {
    String viewSql =
        "CREATE VIEW v AS SELECT Not_Nullable_Field Field FROM basenulltypefield UNION ALL SELECT Nullable_Field Field FROM basenulltypefield";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false);

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testNotNullableFieldUnionNullableField-expected.avsc"));
  }

  @Test
  public void testNullableFieldUnionNotNullableField() {
    String viewSql =
        "CREATE VIEW v AS SELECT Nullable_Field Field FROM basenulltypefield UNION ALL SELECT Not_Nullable_Field Field FROM basenulltypefield";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false);

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testNullableFieldUnionNotNullableField-expected.avsc"));
  }

  /*
   * TODO : Discuss how to deal with expressions.
   */
  @Test
  public void testSelectWithLiteralsWithDoc() {
    String viewSql =
        "CREATE VIEW v AS " + "SELECT bc.Id AS Id_View_Col, 100 AS Additional_Int, 200, bc.Array_Col AS Array_View_Col "
            + "FROM basecomplexwithdoc bc " + "WHERE bc.Id > 0 AND bc.Struct_Col IS NOT NULL";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("docTestResources/testSelectWithLiterals-expected-with-doc.avsc"));
  }

  /*
   * TODO: enhance documentation for aggregate cols.
   */
  @Test
  public void testAggregateRenameWithDoc() {
    String viewSql = "CREATE VIEW v AS " + "SELECT bc.Id AS Id_View_Col, COUNT(*) AS Count_Col "
        + "FROM basecomplexwithdoc bc " + "WHERE bc.Id > 0 " + "GROUP BY bc.Id";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("docTestResources/testAggregateRename-expected-with-doc.avsc"));
  }

  /*
   * TODO: enhance handling of rex calls and modify this test case.
   */
  @Test
  public void testRexCallAggregateWithDoc() {
    String viewSql = "CREATE VIEW v AS " + "SELECT 22*COUNT(bc.Id) AS Temp " + "FROM basecomplexwithdoc bc";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("docTestResources/testRexCallAggregate-expected-with-doc.avsc"));
  }

  /*
   * TODO: Documentation of UDFs should be handled as part of enhancements of documentation for RexCall
   */
  @Test
  public void testMultipleUdfsWithDoc() {
    String viewSql = "CREATE VIEW foo_dali_multiple_udfs "
        + "tblproperties('functions' = 'LessThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF1 GreaterThanHundred:com.linkedin.coral.hive.hive2rel.CoralTestUDF2 FuncSquare:com.linkedin.coral.hive.hive2rel.CoralTestUDF3', "
        + "              'dependencies' = 'ivy://com.linkedin:udf:1.0 ivy://com.linkedin:udf:1.0 ivy://com.linkedin:udf:1.0') "
        + "AS " + "SELECT Id AS Id_Viewc_Col, "
        + "default_foo_dali_multiple_udfs_LessThanHundred(Id) AS Id_View_LessThanHundred_Col,"
        + "default_foo_dali_multiple_udfs_GreaterThanHundred(Id) AS Id_View_GreaterThanHundred_Col, "
        + "default_foo_dali_multiple_udfs_FuncSquare(Id) AS Id_View_FuncSquare_Col " + "FROM basecomplexwithdoc";

    TestUtils.executeCreateViewQuery("default", "foo_dali_multiple_udfs", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_dali_multiple_udfs");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("docTestResources/testMultipleUdfs-expected-with-doc.avsc"));
  }

  /*
   * TODO: test case need to be enhanced for when a lateral is used to generate a column.
   */
  @Test
  public void testMultipleLateralViewDifferentArrayTypeWithDoc() {
    String viewSql = "CREATE VIEW v AS "
        + "SELECT bl.Id AS Id_View_Col, t1.Array_Lateral_View_String_Col, t2.Array_Lateral_View_Double_Col "
        + "FROM baselateralviewwithdoc bl "
        + "LATERAL VIEW explode(bl.Array_Col_String) t1 as Array_Lateral_View_String_Col "
        + "LATERAL VIEW explode(bl.Array_Col_Double) t2 as Array_Lateral_View_Double_Col";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("docTestResources/testMultipleLateralViewDifferentArrayType-expected-with-doc.avsc"));
  }

  @Test
  public void testDecimalType() {
    String viewSql = "CREATE VIEW v AS SELECT * FROM basedecimal";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testDecimalType-expected.avsc"));
  }

  @Test
  public void testEnumUnionEnum() {
    String viewSql = "CREATE VIEW v AS SELECT b1.Enum_Second_Col AS c1 FROM baseenum b1"
        + " UNION ALL SELECT b2.Enum_Third_Col AS c1 FROM baseenum b2";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testEnumUnionEnum-expected.avsc"));
  }

  // Disabled: upstream Hive 2.3.9 parser bug. SemanticAnalyzer throws AssertionError
  // in UnparseTranslator.addTranslation during CREATE VIEW parse when a UNION ALL
  // mixes an Avro enum column with a string column. Coral's mergeUnionSchema (added
  // in #282) is unaffected — it still produces a correct STRING-typed schema for
  // already-created views at translation time.
  //
  // The bug fires at CREATE VIEW parse time on Hive 2.3.9. The case stays unsupported
  // in Coral CI/i-tests (which embed Hive 2.3.9). Re-enable once the upstream Hive
  // parser issue is resolved.
  @Test(enabled = false)
  public void testEnumUnionString() {
    String viewSql = "CREATE VIEW v AS SELECT b1.Enum_Top_Col AS c1 FROM baseenum b1"
        + " UNION ALL SELECT b2.Struct_Col.String_Field AS c1 FROM basecomplex b2";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testEnumUnionString-expected.avsc"));
  }

  @Test
  public void testComplexUnionType() {
    String viewSql = "CREATE VIEW v AS SELECT * FROM basecomplexuniontype";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testComplexUnionType-expected.avsc"));
  }

  @Test
  public void testUnionFixedAndBytes() {
    String viewSql = "CREATE VIEW v AS SELECT b1.Fixed_field AS c1 FROM basefixed b1" + " UNION ALL "
        + "SELECT b2.Bytes_field AS c1 FROM basebytes b2";

    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testUnionFixedAndBytes-expected.avsc"));
  }

  @Test
  public void testProjectUdfReturnedStruct() {
    String viewSql = "CREATE VIEW foo_udf_return_struct "
        + "tblproperties('functions' = 'FuncIsEven:com.linkedin.coral.hive.hive2rel.CoralTestUDFReturnStruct') " + "AS "
        + "SELECT bc.Id AS Id_View_Col, default_foo_udf_return_struct_FuncIsEven(bc.Id) AS Id_View_FuncIsEven_Col,  "
        + "default_foo_udf_return_struct_FuncIsEven(bc.Id).isEven AS View_IsEven_Col, "
        + "default_foo_udf_return_struct_FuncIsEven(bc.Id).number AS View_Number_Col " + "FROM basecomplex bc";

    TestUtils.executeCreateViewQuery("default", "foo_udf_return_struct", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_udf_return_struct");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testProjectUdfReturnedStruct-expected.avsc"));
  }

  @Test
  public void testRowNumberOverWindow() {
    String viewSql = "CREATE VIEW foo_with_rownumber_over_window AS SELECT *, ROW_NUMBER() OVER"
        + " (PARTITION BY Id, Struct_Col.Bigint_Field" + " ORDER BY Id DESC) rank" + " FROM basecomplex bc";

    TestUtils.executeCreateViewQuery("default", "foo_with_rownumber_over_window", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "foo_with_rownumber_over_window");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testRowNumberOverWindow-expected.avsc"));
  }

  @Test
  public void testLowercaseSchema() {
    String viewSql = "CREATE VIEW v AS SELECT id as Id FROM basecomplex";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v", false, true);

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testLowercaseSchema-expected.avsc"));
  }

  @Test
  public void testCaseCallWithNullBranchAndComplexDataTypeBranch() {
    String viewSql =
        "CREATE VIEW v AS SELECT CASE WHEN TRUE THEN NULL ELSE split(struct_col.string_field, ' ') END AS col1 FROM basecomplex";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testCaseCallWithNullBranchAndComplexDataTypeBranch-expected.avsc"));
  }

  @Test
  public void testUnionIntAndLongPromoteToLong() {
    String viewSql =
        "CREATE VIEW v AS SELECT t1.int_col AS f1 FROM baseprimitive t1 UNION ALL SELECT t2.long_col AS f1 FROM baseprimitive t2";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testUnionIntAndLongPromoteToLong-expected.avsc"));
  }

  @Test
  public void testUnionIntAndDoublePromoteToDouble() {
    String viewSql =
        "CREATE VIEW v AS SELECT t1.int_col AS f1 FROM baseprimitive t1 UNION ALL SELECT t2.double_col AS f1 FROM baseprimitive t2";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testUnionIntAndDoublePromoteToDouble-expected.avsc"));
  }

  @Test
  public void testUnionFloatAndDoublePromoteToDouble() {
    String viewSql =
        "CREATE VIEW v AS SELECT t1.double_col AS f1 FROM baseprimitive t1 UNION ALL SELECT t2.float_col AS f1 FROM baseprimitive t2";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true),
        TestUtils.loadSchema("testUnionFloatAndDoublePromoteToDouble-expected.avsc"));
  }

  @Test
  public void testDivideReturnType() {
    String viewSql = "CREATE VIEW v AS SELECT 1/2 AS a FROM baseprimitive";
    TestUtils.executeCreateViewQuery("default", "v", viewSql);

    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    Schema actualSchema = viewToAvroSchemaConverter.toAvroSchema("default", "v");

    Assert.assertEquals(actualSchema.toString(true), TestUtils.loadSchema("testDivideReturnType-expected.avsc"));
  }

  @Test
  public void testLiGrootCastNullability() {
    ViewToAvroSchemaConverter viewToAvroSchemaConverter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);

    Schema schemaWithUDF = viewToAvroSchemaConverter
        .toAvroSchema("SELECT li_groot_cast_nullability(Struct_Col, Struct_Col) AS modCol FROM basecomplexnonnullable");
    Schema schemaWithField =
        viewToAvroSchemaConverter.toAvroSchema("SELECT Struct_Col AS modCol FROM basecomplexnonnullable");

    Assert.assertEquals(schemaWithUDF.toString(true), TestUtils.loadSchema("testLiGrootCastNullability-expected.avsc"));
    Assert.assertEquals(schemaWithField.toString(true),
        TestUtils.loadSchema("testLiGrootCastNullability-expected.avsc"));
  }

  private static final String SORT_DB = "sort_parity";

  /** A Hive table or view in {@link #SORT_DB} over integer columns, registered without Hive's view analysis. */
  private void createSortParityObject(String name, String type, String sql, String... columns) throws Exception {
    List<FieldSchema> fields = new ArrayList<>();
    for (String column : columns) {
      fields.add(new FieldSchema(column, "int", null));
    }
    StorageDescriptor sd = new StorageDescriptor();
    sd.setCols(fields);
    sd.setSerdeInfo(new SerDeInfo("serde", "org.apache.hadoop.hive.serde2.lazy.LazySimpleSerDe", new HashMap<>()));
    sd.setInputFormat("org.apache.hadoop.mapred.TextInputFormat");
    sd.setOutputFormat("org.apache.hadoop.hive.ql.io.HiveIgnoreKeyTextOutputFormat");
    Table table = new Table();
    table.setDbName(SORT_DB);
    table.setTableName(name);
    table.setTableType(type);
    table.setSd(sd);
    table.setPartitionKeys(new ArrayList<>());
    table.setParameters(new HashMap<>());
    table.setViewOriginalText(sql);
    table.setViewExpandedText(sql);
    Hive.get(conf).getMSC().createTable(table);
  }

  private void createSortParityFixtures() throws Exception {
    if (Hive.get(conf).getMSC().getAllDatabases().contains(SORT_DB)) {
      return;
    }
    Hive.get(conf).getMSC().createDatabase(new org.apache.hadoop.hive.metastore.api.Database(SORT_DB, null,
        new File(conf.get(TestUtils.CORAL_SCHEMA_TEST_DIR), SORT_DB).toURI().toString(), new HashMap<>()));
    createSortParityObject("base", "MANAGED_TABLE", null, "x", "sort_key");
    for (Object[] view : legacySortViews()) {
      createSortParityObject((String) view[0], "VIRTUAL_VIEW", (String) view[1], "out");
    }
  }

  private static final String SORTED_SQL = "SELECT x AS out FROM " + SORT_DB + ".base ORDER BY sort_key LIMIT 2";

  @DataProvider(name = "legacySortViews")
  public Object[][] legacySortViews() {
    return new Object[][] {
        // ordered by a column it does not select, and limited
        { "sorted_view", SORTED_SQL },

        // limited only
        { "limited_view", "SELECT x AS out FROM " + SORT_DB + ".base LIMIT 2" },

        // ordered and limited below a projection
        { "nested_sorted_view", "SELECT out FROM (SELECT x AS out, sort_key FROM " + SORT_DB
            + ".base ORDER BY sort_key LIMIT 2) t" } };
  }

  /** The field names of {@code schema}, or null for no schema. */
  private static List<String> fieldNames(Schema schema) {
    if (schema == null) {
      return null;
    }
    List<String> names = new ArrayList<>();
    for (Schema.Field field : schema.getFields()) {
      names.add(field.name());
    }
    return names;
  }

  /**
   * Legacy Avro inference of a Hive view that orders or limits keeps its historical outcome: inference of the view's SQL
   * infers no schema (or fails, when a projection reads the sorted rows), and inference of the named view fails, rather
   * than returning a record that adds the hidden sort key to the selected column.
   */
  @Test(dataProvider = "legacySortViews")
  public void testLegacySortKeepsItsHistoricalOutcome(String view, String sql) throws Exception {
    createSortParityFixtures();
    ViewToAvroSchemaConverter converter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);
    boolean projected = view.startsWith("nested");

    Schema fromSql = null;
    Throwable sqlFailure = null;
    try {
      fromSql = converter.toAvroSchema(sql);
    } catch (Throwable t) {
      sqlFailure = t;
    }
    Assert.assertNotEquals(fieldNames(fromSql), Arrays.asList("out", "sort_key"), "the hidden sort key leaked");
    if (projected) {
      Assert.assertTrue(sqlFailure instanceof NullPointerException, String.valueOf(fromSql) + " / " + sqlFailure);
    } else {
      Assert.assertNull(sqlFailure);
      Assert.assertNull(fromSql, String.valueOf(fromSql));
    }

    Schema named = null;
    Throwable namedFailure = null;
    try {
      named = converter.toAvroSchema(SORT_DB, view, false, false);
    } catch (Throwable t) {
      namedFailure = t;
    }
    Assert.assertNotEquals(fieldNames(named), Arrays.asList("out", "sort_key"), "the hidden sort key leaked");
    Assert.assertTrue(namedFailure instanceof NullPointerException, String.valueOf(named) + " / " + namedFailure);
  }

  /**
   * Legacy inference still reads the input of a sort: in strict mode the base table's missing Avro schema is reported,
   * rather than the sort ending inference before its input is reached.
   */
  @Test
  public void testLegacySortStillInfersItsInput() throws Exception {
    createSortParityFixtures();
    ViewToAvroSchemaConverter converter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);

    try {
      Schema schema = converter.toAvroSchema(SORTED_SQL, true, false);
      Assert.fail("the input of the sort was not inferred: " + schema);
    } catch (SchemaNotFoundException e) {
      Assert.assertTrue(e.getMessage().contains(SORT_DB + ".base"), e.getMessage());
    }
  }

  /** Control: the same view without ordering or limit infers exactly its selected column through both entry points. */
  @Test
  public void testLegacyUnsortedViewInfersItsSelectedColumn() throws Exception {
    createSortParityFixtures();
    if (Hive.get(conf).getMSC().getTables(SORT_DB, "plain_view").isEmpty()) {
      createSortParityObject("plain_view", "VIRTUAL_VIEW", "SELECT x AS out FROM " + SORT_DB + ".base", "out");
    }
    ViewToAvroSchemaConverter converter = ViewToAvroSchemaConverter.create(hiveMetastoreClient);

    for (Schema schema : new Schema[] { converter.toAvroSchema("SELECT x AS out FROM " + SORT_DB + ".base"), converter
        .toAvroSchema(SORT_DB, "plain_view", false, false) }) {
      Assert.assertEquals(fieldNames(schema), Collections.singletonList("out"), schema.toString());
      Schema out = schema.getField("out").schema();
      if (out.getType() == Schema.Type.UNION) {
        out = out.getTypes().get(out.getTypes().get(0).getType() == Schema.Type.NULL ? 1 : 0);
      }
      Assert.assertEquals(out.getType(), Schema.Type.INT, schema.toString());
    }
  }
}
