/*
 * Copyright (c) 2020, 2026 Oracle and/or its affiliates.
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

package io.helidon.microprofile.graphql.server;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Date;

import graphql.language.FloatValue;
import graphql.language.IntValue;
import graphql.scalars.ExtendedScalars;
import graphql.schema.Coercing;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for {@link SchemaScalar} class.
 */
class SchemaScalarTest {

    @Test
    public void testConstructors() {
        SchemaScalar schemaScalar = new SchemaScalar("myName", Integer.class.getName(), ExtendedScalars.DateTime, null);
        assertThat(schemaScalar.name(), is("myName"));
        assertThat(schemaScalar.actualClass(), is(Integer.class.getName()));
        assertThat(schemaScalar.graphQLScalarType().equals(ExtendedScalars.DateTime), is(true));
        assertThat(schemaScalar.defaultFormat(), is(nullValue()));
        schemaScalar.defaultFormat("ABC");
        assertThat(schemaScalar.defaultFormat(), is("ABC"));
    }

    @Test
    public void testGetScalarAsString() {
        assertThat(new SchemaScalar("Test", Date.class.getName(), ExtendedScalars.DateTime, null).getSchemaAsString(), is("scalar Test"));
        assertThat(new SchemaScalar("Date", Date.class.getName(), ExtendedScalars.DateTime, null).getSchemaAsString(), is("scalar Date"));
    }

    @Test
    public void testLegacyNumberCoercion() {
        Coercing<?, ?> decimalCoercing = CustomScalars.CUSTOM_BIGDECIMAL_SCALAR.getCoercing();
        BigDecimal decimal = new BigDecimal("28.203392");
        assertEquals(decimal, decimalCoercing.serialize(decimal));
        assertEquals("formatted", decimalCoercing.serialize("formatted"));
        assertEquals(decimal, decimalCoercing.parseValue(decimal));
        assertEquals(decimal, decimalCoercing.parseLiteral(new FloatValue(decimal)));

        Coercing<?, ?> integerCoercing = CustomScalars.CUSTOM_BIGINTEGER_SCALAR.getCoercing();
        assertEquals(BigInteger.TEN, integerCoercing.parseValue(BigInteger.TEN));
        assertEquals(BigInteger.TEN, integerCoercing.parseLiteral(new IntValue(BigInteger.TEN)));
    }
}
