/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.apache.avro.Schema;
import org.apache.calcite.rel.RelNode;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;
import com.linkedin.coral.spark.containers.SparkUDFInfo;
import com.linkedin.coral.trino.rel2trino.RelToTrinoConverter;
import com.linkedin.coral.trino.rel2trino.TrinoViewTranslation;

import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * A native view, which declares no functions, calls built-in and statically registered functions as the same SQL does
 * in a Hive view over the same table: its Spark and Trino SQL, the UDF requirements the emitters generate and its Avro
 * schema match the Hive pipeline's, apart from the mapped table names and the view's own record name.
 */
public class NativeViewHiveParityTest {
  private static final CoralObjectId ROOT = id("oh", "default", "root");
  private static final CoralObjectId CHILD = id("oh", "default", "child");
  // the columns of default.complex in the test metastore that these views read
  private static final CoralObjectId COMPLEX = id("oh", "default", "complex");

  @BeforeClass
  public void initializeMetastore() throws Exception {
    TestUtils.initializeViews(TestUtils.loadResourceHiveConf());
  }

  /** The Spark expansion, Trino translation and Avro schema of one native request. */
  private static final class NativeOutputs {
    private SparkViewExpansion spark;
    private TrinoViewTranslation trino;
    private Schema avro;
  }

  /**
   * Expands {@code root}, and {@code child} if given, over default.complex, then produces each output with every
   * provider call failing, checking that nothing was read after expansion.
   */
  private static NativeOutputs nativeOutputs(NativeCoralView root, NativeCoralView child) {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(COMPLEX, table(COMPLEX, "a:int", "b:string", "c:array<double>"));
    if (child != null) {
      provider.add(CHILD, child);
    }
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      request.expand();
      int reads = provider.totalReads();
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      Function<String, Function<CoralObjectId, Optional<CoralObjectId>>> target =
          catalog -> source -> Optional.of(id(catalog, "default", source.getName()));
      NativeOutputs outputs = new NativeOutputs();
      outputs.spark = CoralSpark.expandNativeView(request, target.apply("spark_catalog"), Optional.empty());
      outputs.trino = RelToTrinoConverter.convert(request, target.apply("hive"));
      outputs.avro = ViewToAvroSchemaConverter.inferNativeView(request, false, false);
      assertEquals(provider.totalReads(), reads);
      return outputs;
    }
  }

  /** The class, name, artifacts and kind of each requirement, in order. */
  private static List<String> requirements(List<SparkUDFInfo> udfs) {
    List<String> requirements = new ArrayList<>();
    for (SparkUDFInfo udf : udfs) {
      requirements.add(
          udf.getClassName() + " " + udf.getFunctionName() + " " + udf.getArtifactoryUrls() + " " + udf.getUdfType());
    }
    return requirements;
  }

  /** The shape of {@code schema}: its types and field names, without record names, namespaces or defaults. */
  private static String shape(Schema schema) {
    switch (schema.getType()) {
      case UNION:
        List<String> branches = new ArrayList<>();
        for (Schema branch : schema.getTypes()) {
          branches.add(shape(branch));
        }
        return branches.toString();
      case RECORD:
        StringBuilder fields = new StringBuilder("record{");
        for (Schema.Field field : schema.getFields()) {
          fields.append(field.name()).append(':').append(shape(field.schema())).append(';');
        }
        return fields.append('}').toString();
      case ARRAY:
        return "array<" + shape(schema.getElementType()) + ">";
      case MAP:
        return "map<" + shape(schema.getValueType()) + ">";
      default:
        return schema.getType().getName();
    }
  }

  private static final String COALESCE_STRUCT = "com.linkedin.coalescestruct.GenericUDFCoalesceStruct coalesce_struct "
      + "[ivy://com.linkedin.coalesce-struct:coalesce-struct-impl:+] HIVE_CUSTOM_UDF";

  @DataProvider(name = "hiveEquivalents")
  public Object[][] hiveEquivalents() {
    return new Object[][] {
        // built-ins, with concat's type-dependent Trino cast of an integer operand
        { "SELECT lower(b) AS lb, abs(a) AS aa, concat(b, a) AS cat FROM complex", "lb:string;aa:int;cat:string", false, Collections
            .emptyList() },

        // a name registered twice, which both pipelines leave to Calcite to choose among
        { "SELECT initcap(b) AS ib FROM complex", "ib:string", false, Collections.emptyList() },

        // Spark's extract_union rewrite requires coalesce_struct once for both calls
        { "SELECT extract_union(named_struct('tag', 0, 'field0', a)) AS u, "
            + "extract_union(named_struct('tag', 0, 'field0', b)) AS v FROM complex", "u:struct<tag_0:int>;v:struct<tag_0:string>", false, Collections
                .singletonList(COALESCE_STRUCT) },

        // the same through a nested native view, against the Hive subquery
        { "SELECT initcap(b) AS ib, concat(b, a) AS cat, extract_union(named_struct('tag', 0, 'field0', a)) AS u "
            + "FROM child", "ib:string;cat:string;u:struct<tag_0:int>", true, Collections
                .singletonList(COALESCE_STRUCT) } };
  }

  /**
   * A native view, root or nested, produces the Hive pipeline's Spark SQL and requirements, Trino SQL and Avro schema
   * for the same SQL, while the Trino translation of functions that Trino provides requires nothing.
   */
  @Test(dataProvider = "hiveEquivalents")
  public void testNativeViewMatchesTheHivePipeline(String sql, String stored, boolean nested,
      List<String> sparkRequirements) {
    String childSql = "SELECT a, b FROM complex WHERE a > 1";
    String hiveSql = nested ? sql.replace("FROM child", "FROM (" + childSql + ") child") : sql;
    NativeOutputs outputs = nativeOutputs(localView(ROOT, sql, struct(stored.split(";"))),
        nested ? localView(CHILD, childSql, struct("a:int", "b:string")) : null);

    RelNode hive = TestUtils.toRelNode(hiveSql);
    CoralSpark hiveSpark = CoralSpark.create(hive, TestUtils.getHiveMetastoreClient());
    assertEquals(outputs.spark.getSql().replace("spark_catalog.default.", "default."), hiveSpark.getSparkSql());
    assertEquals(requirements(outputs.spark.getUdfs()), requirements(hiveSpark.getSparkUDFInfoList()));
    assertEquals(requirements(outputs.spark.getUdfs()), sparkRequirements);

    String hiveTrino = new RelToTrinoConverter(TestUtils.getHiveMetastoreClient()).convert(hive);
    assertEquals(outputs.trino.getSql().replace("\"hive\".\"default\".", "\"default\"."), hiveTrino);
    assertEquals(outputs.trino.getUdfs(), Collections.emptyList(), outputs.trino.getSql());

    Schema hiveAvro = TestUtils.getAvroSchemaForView(hiveSql, false);
    assertEquals(outputs.avro.getFields().size(), hiveAvro.getFields().size(), outputs.avro.toString());
    for (int i = 0; i < hiveAvro.getFields().size(); i++) {
      Schema.Field expected = hiveAvro.getFields().get(i);
      Schema.Field actual = outputs.avro.getFields().get(i);
      assertEquals(actual.name(), expected.name(), outputs.avro.toString());
      assertEquals(shape(actual.schema()), shape(expected.schema()), outputs.avro.toString());
      // the documented argument names differ only in the case of the table's record name
      assertTrue(String.valueOf(actual.doc()).equalsIgnoreCase(String.valueOf(expected.doc())),
          actual.doc() + " / " + expected.doc());
    }
  }
}
