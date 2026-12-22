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
package io.helidon.data.jdbc;

import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

import io.helidon.common.Api;
import io.helidon.data.DataException;

/**
 * Reports a batch failure with sanitized diagnostics and an outcome for every captured item.
 * Outcomes describe execution without establishing commit or rollback. Providers construct this exception after cleanup.
 */
@Api.Incubating
public final class JdbcBatchException extends DataException {
    /**
     * The outcomes remain available after JDBC resources are released.
     */
    private final JdbcClient.BatchResult result;

    JdbcBatchException(JdbcClient.BatchResult result, Throwable cause) {
        super("The JDBC batch failed.", cause);
        this.result = result;
    }

    /**
     * Creates a batch failure with copied outcomes and sanitized diagnostics.
     * Providers must finish cleanup and select the primary failure before calling this factory.
     * The supplied outcomes must remain stable during this call. Later changes cannot affect the returned exception.
     * The total is derived from the copied entries, including absence for unknown counts or overflow.
     * SQL exceptions retain supported SQLSTATE and vendor codes. Other exceptions retain only their type.
     * Caller-supplied suppressed exceptions are omitted to bound diagnostic copying.
     * Fatal errors must propagate according to the provider policy instead of being supplied to this factory.
     *
     * @param result The result supplies one valid entry per captured item in encounter order.
     * @param cause The exception describes a JDBC failure, including any related cleanup failures.
     * @return The exception retains immutable outcomes and bounded, sanitized diagnostics.
     * @throws NullPointerException Either argument is null.
     * @throws IllegalArgumentException The supplied entries have invalid indices, statuses, or counts.
     */
    public static JdbcBatchException create(JdbcClient.BatchResult result, Exception cause) {
        Objects.requireNonNull(result, "The batch result must not be null.");
        Objects.requireNonNull(cause, "The batch failure must not be null.");
        List<JdbcClient.BatchResult.Entry> entries = result.entries();
        if (entries == null) {
            throw new IllegalArgumentException("The batch entries must not be null.");
        }
        long[] counts = new long[entries.size()];
        // Copy entry values because an external provider can retain mutable entry implementations.
        int index = 0;
        for (JdbcClient.BatchResult.Entry entry : entries) {
            if (index >= counts.length || entry == null || entry.itemIndex() != index) {
                throw new IllegalArgumentException("Batch entries must have consecutive indices starting at zero.");
            }
            JdbcClient.BatchResult.Status status = entry.status();
            OptionalLong count = entry.updateCount();
            if (status == null || count == null
                    || (status == JdbcClient.BatchResult.Status.EXACT_COUNT
                        ? count.isEmpty() || count.getAsLong() < 0 : count.isPresent())) {
                throw new IllegalArgumentException("Batch counts must be nonnegative and present only for exact outcomes.");
            }
            counts[index++] = switch (status) {
                case EXACT_COUNT -> count.getAsLong();
                case SUCCESS_NO_INFO -> Statement.SUCCESS_NO_INFO;
                case EXECUTE_FAILED -> Statement.EXECUTE_FAILED;
                case NOT_REPORTED -> -1;
            };
        }
        if (index != counts.length) {
            throw new IllegalArgumentException("The batch entry count must match its declared size.");
        }
        // Own the evidence and rebuild driver diagnostics before publishing the exception.
        return new JdbcBatchException(new JdbcBatchResult(counts),
                                      JdbcExceptionTranslator.sanitizeExternal(cause));
    }

    /**
     * Returns the available execution outcomes, including successful counts when cleanup fails after execution.
     *
     * @return The immutable result contains one entry per captured item.
     */
    public JdbcClient.BatchResult result() {
        return result;
    }
}
