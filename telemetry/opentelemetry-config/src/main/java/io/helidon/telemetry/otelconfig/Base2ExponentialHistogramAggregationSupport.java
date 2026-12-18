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
import io.opentelemetry.sdk.metrics.Base2ExponentialHistogramOptions;

class Base2ExponentialHistogramAggregationSupport {

    private Base2ExponentialHistogramAggregationSupport() {
    }

    static boolean defaultRecordMinMax() {
        return Base2ExponentialHistogramOptions.getDefault().getRecordMinMax();
    }

    static class CustomMethods {
        private CustomMethods() {
        }

        /**
         * Returns an {@link io.opentelemetry.sdk.metrics.Aggregation} instance derived from the config settings.
         *
         * @param config aggregation config
         * @return {@code Aggregation} based on the configuration
         */
        @Prototype.PrototypeMethod
        static Aggregation aggregation(Base2ExponentialHistogramAggregationConfig config) {
            var options = Base2ExponentialHistogramOptions.builder();
            config.maxBuckets().ifPresent(options::setMaxBuckets);
            config.maxScale().ifPresent(options::setMaxScale);
            if (config.recordMinMax() != defaultRecordMinMax()) {
                options.setRecordMinMax(config.recordMinMax());
            }
            return Aggregation.base2ExponentialBucketHistogram(options.build());
        }
    }
}
