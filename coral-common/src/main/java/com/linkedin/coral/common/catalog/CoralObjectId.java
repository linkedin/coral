/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;


/**
 * Structured, immutable identity of a catalog object: a catalog, an ordered (possibly empty) namespace and a name.
 *
 * <p>Components are compared exactly; a dot inside a component is never a separator, so {@code a.b} as one component
 * differs from the two components {@code a}, {@code b}. Providers apply their own naming rules through
 * {@link CoralCatalog#canonicalize(CoralObjectId)} before an identity is used as a lookup or cache key.
 */
public final class CoralObjectId {
  private final String catalog;
  private final List<String> namespace;
  private final String name;

  private CoralObjectId(String catalog, List<String> namespace, String name) {
    this.catalog = catalog;
    this.namespace = namespace;
    this.name = name;
  }

  public static CoralObjectId of(String catalog, List<String> namespace, String name) {
    if (catalog == null || catalog.isEmpty()) {
      throw new IllegalArgumentException("Object catalog must be nonempty");
    }
    if (name == null || name.isEmpty()) {
      throw new IllegalArgumentException("Object name must be nonempty");
    }
    Objects.requireNonNull(namespace, "namespace");
    for (String component : namespace) {
      if (component == null) {
        throw new IllegalArgumentException("Namespace components must be nonnull");
      }
    }
    return new CoralObjectId(catalog, Collections.unmodifiableList(new ArrayList<>(namespace)), name);
  }

  public String getCatalog() {
    return catalog;
  }

  public List<String> getNamespace() {
    return namespace;
  }

  public String getName() {
    return name;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof CoralObjectId)) {
      return false;
    }
    CoralObjectId other = (CoralObjectId) o;
    return catalog.equals(other.catalog) && namespace.equals(other.namespace) && name.equals(other.name);
  }

  @Override
  public int hashCode() {
    return Objects.hash(catalog, namespace, name);
  }

  /** Diagnostic form only; never parse it back into components. */
  @Override
  public String toString() {
    StringBuilder sb = new StringBuilder(catalog);
    for (String component : namespace) {
      sb.append('.').append(component);
    }
    return sb.append('.').append(name).toString();
  }
}
