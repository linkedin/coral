/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.testng.annotations.Test;

import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.CoralTypeKind;
import com.linkedin.coral.common.types.PrimitiveType;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;

import static org.testng.Assert.*;


/**
 * Contract tests for the additive native-view catalog API (BDP-107561): structured object identity,
 * fail-closed {@link CoralCatalog} defaults for legacy providers, and the detached native view carrier.
 */
public class NativeCatalogContractTest {

  @Test
  public void testObjectIdIsStructuralAndKeepsDottedComponentsDistinct() {
    CoralObjectId multipart = CoralObjectId.of("oh", Arrays.asList("a", "b"), "t");
    assertEquals(CoralObjectId.of("oh", Arrays.asList("a", "b"), "t"), multipart);
    assertEquals(CoralObjectId.of("oh", Arrays.asList("a", "b"), "t").hashCode(), multipart.hashCode());

    // A dot inside a component is not a separator.
    assertNotEquals(CoralObjectId.of("oh", Collections.singletonList("a.b"), "t"), multipart);
    assertNotEquals(CoralObjectId.of("oh", Collections.singletonList("a"), "b.t"), multipart);
    // Components are compared exactly; canonicalization is the provider's responsibility.
    assertNotEquals(CoralObjectId.of("oh", Arrays.asList("A", "b"), "t"), multipart);
  }

  @Test
  public void testObjectIdDefensivelyCopiesNamespace() {
    List<String> namespace = new ArrayList<>(Collections.singletonList("db"));
    CoralObjectId id = CoralObjectId.of("oh", namespace, "t");
    namespace.add("other");

    assertEquals(id.getNamespace(), Collections.singletonList("db"));
    assertUnsupported(() -> id.getNamespace().add("x"));
  }

  @Test
  public void testObjectIdRejectsMissingCatalogOrName() {
    assertRejected(() -> CoralObjectId.of(null, Collections.<String> emptyList(), "t"));
    assertRejected(() -> CoralObjectId.of("", Collections.<String> emptyList(), "t"));
    assertRejected(() -> CoralObjectId.of("oh", Collections.<String> emptyList(), null));
    assertRejected(() -> CoralObjectId.of("oh", Collections.<String> emptyList(), ""));
  }

  @Test
  public void testLegacyProviderDefaultsFailClosedWithoutUnqualifiedLookup() throws InterruptedException {
    LegacyOnlyCatalog legacy = new LegacyOnlyCatalog();
    CoralObjectId id = CoralObjectId.of("hive", Collections.singletonList("db"), "t");

    assertSame(legacy.canonicalize(id), id);
    // A same-named legacy object exists, but the qualified default must not bridge to it.
    assertNull(legacy.getTable(id));
    assertTrue(legacy.getCatalogNames().isEmpty());
    assertTrue(legacy.getNamespaces("hive").isEmpty());
    assertFalse(legacy.namespaceExists("hive", Collections.singletonList("db")));
    assertTrue(legacy.getTableNames("hive", Collections.singletonList("db")).isEmpty());
    assertEquals(legacy.unqualifiedCalls.get(), 0);
  }

  @Test
  public void testExistingTablesHaveNoNativeViewDefinition() {
    assertFalse(new LegacyOnlyCatalog().table.getNativeViewDefinition().isPresent());
  }

  @Test
  public void testNativeViewPreservesCapturedMetadataImmutably() {
    CoralObjectId id = CoralObjectId.of("oh", Collections.singletonList("db"), "v");
    StructType stored =
        StructType.of(Arrays.asList(StructField.of("UserId", PrimitiveType.of(CoralTypeKind.INT, false)),
            StructField.of("name", PrimitiveType.of(CoralTypeKind.STRING, true))), true);
    String sql = "SELECT  x AS UserId,\n  y AS name FROM t -- raw";
    List<String> namespace = new ArrayList<>(Arrays.asList("db", "sub"));
    List<String> artifacts = new ArrayList<>(Collections.singletonList("ivy://com.example:udf:1.0"));
    List<CoralViewUdf> udfs =
        new ArrayList<>(Collections.singletonList(CoralViewUdf.of("my_fn", "com.example.MyUdf", artifacts)));
    Map<String, String> properties = new HashMap<>();
    properties.put("k", "v");

    NativeCoralView view =
        NativeCoralView.of(id, stored, properties, CoralViewDefinition.of(sql, "spark", null, namespace, udfs));
    namespace.add("mutated");
    artifacts.add("ivy://mutated:mutated:1");
    udfs.add(CoralViewUdf.of("other", "com.example.Other", Collections.<String> emptyList()));
    properties.put("k", "mutated");

    assertEquals(view.tableType(), TableType.VIEW);
    assertEquals(view.getSchema(), stored);
    assertEquals(view.properties(), Collections.singletonMap("k", "v"));
    assertUnsupported(() -> view.properties().put("x", "y"));

    CoralViewDefinition definition = view.getNativeViewDefinition().get();
    assertEquals(definition.getSql(), sql);
    assertEquals(definition.getSourceDialect(), "spark");
    assertNull(definition.getDefaultCatalog());
    assertEquals(definition.getDefaultNamespace(), Arrays.asList("db", "sub"));
    assertEquals(definition.getUdfs().size(), 1);
    CoralViewUdf udf = definition.getUdfs().get(0);
    assertEquals(udf.getAuthoredName(), "my_fn");
    assertEquals(udf.getImplementationClass(), "com.example.MyUdf");
    assertEquals(udf.getArtifactCoordinates(), Collections.singletonList("ivy://com.example:udf:1.0"));
    assertUnsupported(() -> definition.getDefaultNamespace().add("x"));
    assertUnsupported(() -> definition.getUdfs().clear());
    assertUnsupported(() -> udf.getArtifactCoordinates().clear());
  }

  private static void assertRejected(Runnable action) {
    try {
      action.run();
    } catch (RuntimeException expected) {
      return;
    }
    fail("Expected the invalid identifier to be rejected");
  }

  private static void assertUnsupported(Runnable action) {
    try {
      action.run();
    } catch (UnsupportedOperationException expected) {
      return;
    }
    fail("Expected an immutable value");
  }

  /** A provider that implements only the pre-existing abstract API. */
  private static final class LegacyOnlyCatalog implements CoralCatalog {
    private final AtomicInteger unqualifiedCalls = new AtomicInteger();
    private final CoralTable table = new CoralTable() {
      @Override
      public String name() {
        return "db.t";
      }

      @Override
      public Map<String, String> properties() {
        return Collections.emptyMap();
      }

      @Override
      public TableType tableType() {
        return TableType.TABLE;
      }

      @Override
      public CoralDataType getSchema() {
        return StructType.of(Collections.singletonList(StructField.of("x", PrimitiveType.of(CoralTypeKind.INT, true))),
            true);
      }
    };

    @Override
    public CoralTable getTable(String namespace, String tableName) {
      unqualifiedCalls.incrementAndGet();
      return table;
    }

    @Override
    public boolean namespaceExists(String namespace) {
      unqualifiedCalls.incrementAndGet();
      return true;
    }

    @Override
    public List<String> getAllTables(String namespace) {
      unqualifiedCalls.incrementAndGet();
      return Collections.singletonList("t");
    }

    @Override
    public List<String> getAllNamespaces() {
      unqualifiedCalls.incrementAndGet();
      return Collections.singletonList("db");
    }
  }
}
