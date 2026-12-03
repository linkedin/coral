/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.linkedin.coral.common.types.CoralDataTypes;
import com.linkedin.coral.common.types.StructType;


/**
 * Detached snapshot of a view whose definition the caller has already read from its own metadata store.
 *
 * <p>{@link #getSchema()} is the stored creation-time row type. {@link #name()} is for diagnostics only; lookup keys,
 * scan identities and schema names come from the structured {@link CoralObjectId}.
 */
public final class NativeCoralView implements CoralTable {
  private final CoralObjectId id;
  private final StructType storedSchema;
  private final Map<String, String> properties;
  private final CoralViewDefinition definition;

  private NativeCoralView(CoralObjectId id, StructType storedSchema, Map<String, String> properties,
      CoralViewDefinition definition) {
    this.id = id;
    this.storedSchema = storedSchema;
    this.properties = properties;
    this.definition = definition;
  }

  public static NativeCoralView of(CoralObjectId id, StructType storedSchema, Map<String, String> properties,
      CoralViewDefinition definition) {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(storedSchema, "storedSchema");
    Objects.requireNonNull(properties, "properties");
    Objects.requireNonNull(definition, "definition");
    return new NativeCoralView(id, CoralDataTypes.detach(storedSchema),
        Collections.unmodifiableMap(new HashMap<>(properties)), definition);
  }

  public CoralObjectId getId() {
    return id;
  }

  @Override
  public String name() {
    return id.toString();
  }

  @Override
  public Map<String, String> properties() {
    return properties;
  }

  @Override
  public TableType tableType() {
    return TableType.VIEW;
  }

  @Override
  public StructType getSchema() {
    return storedSchema;
  }

  @Override
  public Optional<CoralViewDefinition> getNativeViewDefinition() {
    return Optional.of(definition);
  }
}
