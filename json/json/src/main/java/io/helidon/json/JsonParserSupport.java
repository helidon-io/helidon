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

package io.helidon.json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Objects;

import io.helidon.common.Api;

/**
 * Internal cross-module support for built-in JSON parser implementations.
 */
@Api.Internal
public final class JsonParserSupport {
    private JsonParserSupport() {
    }

    /**
     * Creates a JSON number associated with a built-in parser's expansion budget when needed.
     *
     * @param parser parser producing the number
     * @param value decimal value
     * @return JSON number
     */
    public static JsonNumber createJsonNumber(JsonParserBase parser, BigDecimal value) {
        return JsonNumber.create(Objects.requireNonNull(value), Objects.requireNonNull(parser));
    }

    /**
     * Creates a JSON number associated with a built-in parser's expansion budget when needed.
     *
     * @param parser parser producing the number
     * @param value double value
     * @return JSON number
     */
    public static JsonNumber createJsonNumber(JsonParserBase parser, double value) {
        return JsonNumber.create(value, Objects.requireNonNull(parser));
    }

    /**
     * Converts a decimal value with a built-in parser's expansion budget and exception context.
     *
     * @param parser parser reading the value
     * @param value decimal value
     * @return big integer value
     * @throws JsonException if the conversion exceeds either expansion budget
     */
    public static BigInteger toBigInteger(JsonParserBase parser, BigDecimal value) {
        Objects.requireNonNull(parser);
        Objects.requireNonNull(value);
        BigIntegerExpansionBudget budget = BigIntegerExpansionBudget.requiresExpansion(value)
                ? parser.bigIntegerExpansionBudget()
                : BigIntegerExpansionBudget.noAggregate();
        return budget.toBigInteger(value, parser);
    }

    /**
     * Converts a floating-point value using its canonical decimal representation and the parser's expansion budget.
     *
     * @param parser parser reading the value
     * @param value floating-point value
     * @return the integer part of the value
     * @throws JsonException if the value is non-finite or the expansion budget is exceeded
     */
    public static BigInteger toBigInteger(JsonParserBase parser, double value) {
        Objects.requireNonNull(parser);
        double magnitude = Math.abs(value);
        // Below 2^53 a round-tripping decimal cannot cross an integer boundary.
        if (magnitude < 0x1.0p53) {
            long integer = (long) value;
            if (magnitude >= 1e7 && value == integer && integer % 10 == 0) {
                chargeIntegralExpansion(parser, integer);
            }
            return BigInteger.valueOf(integer);
        }
        if (!Double.isFinite(value)) {
            throw parser.createException("Cannot convert a non-finite value to BigInteger");
        }
        return toBigInteger(parser, BigDecimal.valueOf(value));
    }

    static void checkNumberEnd(JsonParserBase parser, byte next) {
        if (next != ',' && next != ']' && next != '}' && !JsonParserArray.WHITESPACE_CHARS[next & 0xFF]) {
            throw parser.createException("Unexpected character after number", next);
        }
    }

    static BigInteger toBigInteger(JsonParserBase parser, String value) {
        int fraction = value.indexOf('.');
        int exponent = Math.max(value.indexOf('e'), value.indexOf('E'));
        if (fraction < 0 && exponent < 0) {
            return new BigInteger(value);
        }
        // BigDecimal also accepts leading zeros and decimal points without digits on both sides.
        int firstDigit = value.charAt(0) == '-' ? 1 : 0;
        int integerEnd = fraction < 0 ? exponent : fraction;
        if (value.charAt(0) == '+'
                || (integerEnd > firstDigit + 1 && value.charAt(firstDigit) == '0')
                || fraction == firstDigit
                || fraction == value.length() - 1
                || (fraction >= 0 && fraction + 1 == exponent)) {
            throw parser.createException("Invalid number");
        }
        return toBigInteger(parser, new BigDecimal(value));
    }

    private static void chargeIntegralExpansion(JsonParserBase parser, long integer) {
        // Scientific notation retains at least two digits (e.g. 1.0E7). Only the remaining
        // trailing zeros count against the budget, just as in BigDecimal.valueOf(double).
        int expansion = 0;
        while (Math.abs(integer) >= 100_000 && integer % 10_000 == 0) {
            integer /= 10_000;
            expansion += 4;
        }
        while (Math.abs(integer) >= 100 && integer % 10 == 0) {
            integer /= 10;
            expansion++;
        }
        parser.bigIntegerExpansionBudget().chargeExpansion(expansion, parser, null);
    }
}
