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

package io.helidon.telemetry.otelconfig;

import io.helidon.builder.api.Prototype;

import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.internal.aggregator.ExplicitBucketHistogramUtils;
import io.opentelemetry.sdk.metrics.internal.view.ExplicitBucketHistogramAggregation;

class ExplicitBucketHistogramAggregationSupport {
    /**
     * Helidon-supplied default value for {@code recordMinMax} for backward compatibility.
     */
    static final boolean DEFAULT_RECORD_MIN_MAX = true;

    private ExplicitBucketHistogramAggregationSupport() {
    }

    static class CustomMethods {

        /**
         * Returns an {@link io.opentelemetry.sdk.metrics.Aggregation} consistent with the config settings.
         *
         * @param config aggregation config settings
         * @return {@code Aggregation}
         */
        @Prototype.PrototypeMethod
        static Aggregation aggregation(ExplicitBucketHistogramAggregationConfig config) {
            var boundaries = config.bucketBoundaries().isEmpty()
                    ? ExplicitBucketHistogramUtils.DEFAULT_HISTOGRAM_BUCKET_BOUNDARIES
                    : config.bucketBoundaries();
            return ExplicitBucketHistogramAggregation.create(boundaries, config.recordMinMax());
        }
    }
}
