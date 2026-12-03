/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel.functions;

/**
 * Raised when a native view definition declares one function name more than once with different implementations or
 * artifacts. The message names neither the implementations nor the artifacts.
 */
public class ConflictingUdfDeclarationException extends RuntimeException {
  public ConflictingUdfDeclarationException(String functionName) {
    super("The view declares the function more than once with different implementations: " + functionName);
  }
}
