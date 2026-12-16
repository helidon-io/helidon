/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.helidon.tests.integration.data.jdbc.declarative;

import java.util.Objects;

import io.helidon.data.jdbc.JdbcClient;
import io.helidon.service.registry.Service;

/**
 * Supplies an explicit mapper service for streaming repository queries.
 */
@Service.Singleton
public class StreamingValueMapper implements JdbcClient.RowMapper<StreamingRepository.Value> {
    /**
     * Marks the row that this mapper rejects during the late failure test.
     */
    public static final String INVALID_VALUE = "unmappable";

    @Override
    public StreamingRepository.Value map(JdbcClient.Row row) {
        Objects.requireNonNull(row, "The row must not be null.");
        int id = row.get("id", Integer.class);
        String value = row.get("value", String.class);
        if (INVALID_VALUE.equals(value)) {
            throw new IllegalArgumentException("The test row cannot be mapped.");
        }
        return new StreamingRepository.Value(id, value);
    }
}
