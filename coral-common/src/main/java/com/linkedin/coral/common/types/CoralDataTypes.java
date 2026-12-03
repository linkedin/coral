/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.types;

import java.util.ArrayList;
import java.util.List;


/**
 * Helpers for {@link CoralDataType} values. A {@link StructType} wraps the field list it is given, so a type built
 * over a list that its creator can still change is not a stable snapshot.
 */
public final class CoralDataTypes {
  private CoralDataTypes() {
  }

  /**
   * Returns a copy of {@code type} that shares no mutable state with it, at every depth: the field lists of structs,
   * including those nested in arrays, map keys and map values, are copied. The other types are immutable and reused.
   */
  public static CoralDataType detach(CoralDataType type) {
    if (type instanceof StructType) {
      return detach((StructType) type);
    }
    if (type instanceof ArrayType) {
      ArrayType array = (ArrayType) type;
      return ArrayType.of(detach(array.getElementType()), array.isNullable());
    }
    if (type instanceof MapType) {
      MapType map = (MapType) type;
      return MapType.of(detach(map.getKeyType()), detach(map.getValueType()), map.isNullable());
    }
    return type;
  }

  public static StructType detach(StructType struct) {
    List<StructField> fields = new ArrayList<>();
    for (StructField field : struct.getFields()) {
      fields.add(StructField.of(field.getName(), detach(field.getType())));
    }
    return StructType.of(fields, struct.isNullable());
  }
}
