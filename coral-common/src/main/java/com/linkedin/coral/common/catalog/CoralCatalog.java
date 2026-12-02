/**
 * Copyright 2017-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.Collections;
import java.util.List;


/**
 * Top-level catalog interface for accessing tables in Coral.
 * This interface provides a unified API for querying table metadata
 * across different table formats (Hive, Iceberg, etc.).
 *
 * CoralCatalog abstracts away the differences between various table formats
 * and provides a consistent way to access table information through
 * the {@link CoralTable} interface.
 *
 * Implementations of this interface handle the details of connecting to
 * metadata stores and converting format-specific table representations
 * into the unified CoralTable abstraction.
 */
public interface CoralCatalog {

  /**
   * Retrieves a table by namespace and table name.
   * This method returns a unified CoralTable abstraction that works
   * across different table formats (Hive, Iceberg, etc.).
   *
   * @param namespace Namespace (database) name
   * @param tableName Table name
   * @return CoralTable object representing the table, or null if not found
   */
  CoralTable getTable(String namespace, String tableName);

  /**
   * Checks if a namespace (database) exists in the catalog.
   * This provides a lightweight way to verify namespace existence
   * without retrieving full metadata.
   *
   * @param namespace Namespace (database) name
   * @return true if the namespace exists, false otherwise
   */
  boolean namespaceExists(String namespace);

  /**
   * Retrieves all table (table/view) names in a namespace.
   *
   * @param namespace Namespace (database) name
   * @return List of table names in the namespace, empty list if namespace doesn't exist
   */
  List<String> getAllTables(String namespace);

  /**
   * Retrieves all namespace (database) names accessible through this catalog.
   *
   * @return List of namespace names, empty list if no namespaces are accessible
   */
  List<String> getAllNamespaces();

  /**
   * Applies this provider's naming rules to {@code id}. The result is the key used for lookups and request-scoped
   * caches, so lookup and discovery must agree on canonical spelling.
   *
   * @return the canonical identity, never null; the default returns {@code id} unchanged
   */
  default CoralObjectId canonicalize(CoralObjectId id) {
    return id;
  }

  /**
   * Retrieves an object by its structured identity. Native providers must override this method together with the
   * qualified discovery methods below. The default exposes no native objects and deliberately does not bridge to the
   * unqualified {@link #getTable(String, String)} or select a default catalog.
   *
   * @return the object, or {@code null} if it does not exist; provider failures must be thrown, never returned as null
   * @throws InterruptedException if the lookup is interrupted
   */
  default CoralTable getTable(CoralObjectId id) throws InterruptedException {
    return null;
  }

  /** Names of the catalogs this provider exposes; the default exposes none. */
  default List<String> getCatalogNames() throws InterruptedException {
    return Collections.emptyList();
  }

  /** Addressable namespace paths within {@code catalog}; the default exposes none. */
  default List<List<String>> getNamespaces(String catalog) throws InterruptedException {
    return Collections.emptyList();
  }

  /** Whether {@code namespace} exists within {@code catalog}; the default returns false. */
  default boolean namespaceExists(String catalog, List<String> namespace) throws InterruptedException {
    return false;
  }

  /** Names of the tables and views in {@code namespace} within {@code catalog}; the default exposes none. */
  default List<String> getTableNames(String catalog, List<String> namespace) throws InterruptedException {
    return Collections.emptyList();
  }
}
