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
import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.RandomAccess;

/**
 * Converts JDBC counts to immutable item outcomes without retaining driver arrays.
 */
final class JdbcBatchResult implements JdbcClient.BatchResult {
    private final long[] counts;
    private final List<Entry> entries;

    JdbcBatchResult(long[] counts) {
        // Callers transfer an owned buffer that will never be written again.
        this.counts = counts;
        this.entries = Collections.unmodifiableList(new Entries(this.counts));
    }

    @Override
    public List<Entry> entries() {
        return entries;
    }

    @Override
    public OptionalLong totalUpdateCount() {
        long total = 0;
        for (long count : counts) {
            if (count < 0) {
                return OptionalLong.empty();
            }
            try {
                total = Math.addExact(total, count);
            } catch (ArithmeticException _) {
                return OptionalLong.empty();
            }
        }
        return OptionalLong.of(total);
    }

    /**
     * Copies driver counts into one buffer indexed by position in the full batch.
     * Freezing hands the buffer to the immutable result and prevents further writes.
     */
    static final class Accumulator {
        private final long[] counts;
        private int recorded;
        private JdbcBatchResult result;

        Accumulator(int size) {
            counts = new long[size];
        }

        boolean record(int offset, int size, long[] counts) {
            if (result != null) {
                throw new IllegalStateException("The batch outcomes have already been frozen.");
            }
            if (offset != recorded) {
                throw new IllegalStateException("Batch outcomes must be recorded in submission order.");
            }
            boolean valid = counts != null && counts.length == size;
            for (int index = 0; index < size; index++) {
                long count = counts != null && index < counts.length ? counts[index] : -1;
                this.counts[offset + index] = count >= 0 || count == Statement.SUCCESS_NO_INFO
                        || count == Statement.EXECUTE_FAILED ? count : -1;
                valid &= count >= 0 || count == Statement.SUCCESS_NO_INFO;
            }
            recorded = offset + size;
            return valid;
        }

        JdbcBatchResult result() {
            if (result == null) {
                // Only the unrecorded suffix needs initialization when evidence is frozen.
                Arrays.fill(counts, recorded, counts.length, -1);
                result = new JdbcBatchResult(counts);
            }
            return result;
        }
    }

    /**
     * Creates an entry on demand from the captured count at its input position.
     */
    private static final class Entries extends AbstractList<Entry> implements RandomAccess {
        private final long[] counts;

        private Entries(long[] counts) {
            this.counts = counts;
        }

        @Override
        public Entry get(int index) {
            long count = counts[Objects.checkIndex(index, counts.length)];
            Status status = count >= 0 ? Status.EXACT_COUNT : switch ((int) count) {
                case Statement.SUCCESS_NO_INFO -> Status.SUCCESS_NO_INFO;
                case Statement.EXECUTE_FAILED -> Status.EXECUTE_FAILED;
                default -> Status.NOT_REPORTED;
            };
            return new Item(index, status, count >= 0 ? OptionalLong.of(count) : OptionalLong.empty());
        }

        @Override
        public int size() {
            return counts.length;
        }

        @Override
        public Iterator<Entry> iterator() {
            // The snapshot cannot change, so each iterator only tracks its own position.
            return new Iterator<>() {
                private int index;

                @Override
                public boolean hasNext() {
                    return index < counts.length;
                }

                @Override
                public Entry next() {
                    if (!hasNext()) {
                        throw new NoSuchElementException();
                    }
                    return get(index++);
                }
            };
        }
    }

    private record Item(int itemIndex, Status status, OptionalLong updateCount) implements Entry {
    }
}
