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
 * Immutable descriptor of a user-defined function declaration, as supplied by the caller. Native view resolution does
 * not support external declarations: a definition that carries one is rejected as unsupported, and none is ever
 * resolved or loaded.
 */
public final class CoralViewUdf {
  private final String authoredName;
  private final String implementationClass;
  private final List<String> artifactCoordinates;

  private CoralViewUdf(String authoredName, String implementationClass, List<String> artifactCoordinates) {
    this.authoredName = authoredName;
    this.implementationClass = implementationClass;
    this.artifactCoordinates = artifactCoordinates;
  }

  public static CoralViewUdf of(String authoredName, String implementationClass, List<String> artifactCoordinates) {
    Objects.requireNonNull(authoredName, "authoredName");
    Objects.requireNonNull(implementationClass, "implementationClass");
    Objects.requireNonNull(artifactCoordinates, "artifactCoordinates");
    return new CoralViewUdf(authoredName, implementationClass,
        Collections.unmodifiableList(new ArrayList<>(artifactCoordinates)));
  }

  public String getAuthoredName() {
    return authoredName;
  }

  public String getImplementationClass() {
    return implementationClass;
  }

  public List<String> getArtifactCoordinates() {
    return artifactCoordinates;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof CoralViewUdf)) {
      return false;
    }
    CoralViewUdf other = (CoralViewUdf) o;
    return authoredName.equals(other.authoredName) && implementationClass.equals(other.implementationClass)
        && artifactCoordinates.equals(other.artifactCoordinates);
  }

  @Override
  public int hashCode() {
    return Objects.hash(authoredName, implementationClass, artifactCoordinates);
  }

  /** Artifact coordinates may carry credentials, so they are left out of diagnostics. */
  @Override
  public String toString() {
    return "CoralViewUdf{" + authoredName + " -> " + implementationClass + "}";
  }
}
