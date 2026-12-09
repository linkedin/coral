/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.ArrayList;
import java.util.List;

import com.linkedin.coral.common.types.ArrayType;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.MapType;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;


/**
 * Copies Coral types so that a captured schema shares no mutable list with its source.
 * {@link StructType} wraps, rather than copies, the field list it is given.
 */
final class DetachedTypes {

  private DetachedTypes() {
  }

  static CoralDataType copy(CoralDataType type) {
    if (type instanceof StructType) {
      return copy((StructType) type);
    } else if (type instanceof ArrayType) {
      ArrayType array = (ArrayType) type;
      return ArrayType.of(copy(array.getElementType()), array.isNullable());
    } else if (type instanceof MapType) {
      MapType map = (MapType) type;
      return MapType.of(copy(map.getKeyType()), copy(map.getValueType()), map.isNullable());
    }
    // The remaining Coral types are immutable values.
    return type;
  }

  static StructType copy(StructType type) {
    List<StructField> fields = new ArrayList<>(type.getFields().size());
    for (StructField field : type.getFields()) {
      fields.add(StructField.of(field.getName(), copy(field.getType())));
    }
    return StructType.of(fields, type.isNullable());
  }
}
