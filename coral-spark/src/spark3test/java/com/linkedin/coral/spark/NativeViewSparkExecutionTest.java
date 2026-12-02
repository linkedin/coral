/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.apache.avro.Schema;
import org.apache.commons.io.FileUtils;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;

import static com.linkedin.coral.spark.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Executes Spark SQL emitted for a native view on local Spark. The view was stored as SELECT * over
 * (id, payload); the base table has since gained a trailing column, and the JSON payload carries a key added
 * after the view was saved. The query must still return exactly two columns with the payload unchanged.
 */
public class NativeViewSparkExecutionTest {
  private static final CoralObjectId ROOT = id("oh", "db", "root");
  private static final CoralObjectId EVENTS = id("oh", "db", "events");
  private static final String PAYLOAD = "{\"a\":1,\"new_key\":\"added later\"}";

  private File warehouse;
  private SparkSession spark;

  @BeforeClass
  public void startSpark() throws Exception {
    warehouse = Files.createTempDirectory("native-view-spark").toFile();
    spark = SparkSession.builder().master("local[1]").appName(getClass().getSimpleName())
        .config("spark.ui.enabled", "false").config("spark.sql.warehouse.dir", warehouse.getAbsolutePath())
        .getOrCreate();
    spark.sql("CREATE DATABASE db");
    spark.sql("CREATE TABLE db.events (id INT, payload STRING) USING parquet");
    spark.sql("INSERT INTO db.events VALUES (1, '" + PAYLOAD + "')");
    spark.sql("ALTER TABLE db.events ADD COLUMNS (added STRING)");
  }

  @AfterClass(alwaysRun = true)
  public void stopSpark() throws Exception {
    if (spark != null) {
      spark.stop();
    }
    // Other tests in this JVM assert that no Spark session is active.
    SparkSession.clearActiveSession();
    SparkSession.clearDefaultSession();
    FileUtils.deleteDirectory(warehouse);
  }

  @Test
  public void testEmittedSqlKeepsStoredColumnsAndOpaquePayload() {
    // OpenHouse supplies the evolved base schema; the stored view schema is the original two columns.
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(EVENTS, table(EVENTS, "id:int", "payload:string", "added:string"));
    NativeCoralView root = localView(ROOT, "SELECT * FROM events", struct("id:int", "payload:string"));

    String sql;
    Schema avro;
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      sql = CoralSpark.expandNativeView(request, source -> Optional.of(id("spark_catalog", "db", source.getName())),
          Optional.empty()).getSql();
      avro = ViewToAvroSchemaConverter.inferNativeView(request, false, false);
    }

    Dataset<Row> result = spark.sql(sql);
    assertEquals(Arrays.asList(result.columns()), Arrays.asList("id", "payload"), sql);
    List<Row> rows = result.collectAsList();
    assertEquals(rows.size(), 1);
    assertEquals(rows.get(0).getInt(0), 1);
    assertEquals(rows.get(0).getString(1), PAYLOAD);

    assertEquals(avro.getFields().size(), 2, avro.toString());
    Schema payload = avro.getField("payload").schema();
    if (payload.getType() == Schema.Type.UNION) {
      payload = payload.getTypes().get(payload.getTypes().get(0).getType() == Schema.Type.NULL ? 1 : 0);
    }
    assertEquals(payload.getType(), Schema.Type.STRING, avro.toString());
  }
}
