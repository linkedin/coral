/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;


/**
 * A user-defined function that translated Trino SQL calls: the name emitted to Trino, the implementation class it
 * stands for, and the artifacts that provide it. Coral neither registers nor loads the function.
 */
public final class TrinoUdfRequirement {
  private final String functionName;
  private final String implementationClass;
  private final List<String> artifactCoordinates;

  public TrinoUdfRequirement(String functionName, String implementationClass, List<String> artifactCoordinates) {
    this.functionName = Objects.requireNonNull(functionName, "functionName");
    this.implementationClass = Objects.requireNonNull(implementationClass, "implementationClass");
    this.artifactCoordinates = Collections
        .unmodifiableList(new ArrayList<>(Objects.requireNonNull(artifactCoordinates, "artifactCoordinates")));
  }

  public String getFunctionName() {
    return functionName;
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
    if (!(o instanceof TrinoUdfRequirement)) {
      return false;
    }
    TrinoUdfRequirement other = (TrinoUdfRequirement) o;
    return functionName.equals(other.functionName) && implementationClass.equals(other.implementationClass)
        && artifactCoordinates.equals(other.artifactCoordinates);
  }

  @Override
  public int hashCode() {
    return Objects.hash(functionName, implementationClass, artifactCoordinates);
  }

  /** Artifact coordinates may carry credentials, so they are left out of diagnostics. */
  @Override
  public String toString() {
    return "TrinoUdfRequirement{" + functionName + " -> " + implementationClass + "}";
  }
}
