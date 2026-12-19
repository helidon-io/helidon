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
package io.helidon.data.jdbc.codegen;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.endsWith;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JdbcSqlMarkerLexerTest {

    /**
     * Verifies that named and positional marker plans preserve portable
     * punctuation, recognized comments, and separated subtraction operators.
     */
    @Test
    void appliesPortablePunctuationAndCommentRules() {
        String sql = """
                select VALUES_COLUMN[:index]
                from T
                where BALANCE - -:delta > 0 and ID = :id
                -- :ignored
                """;

        JdbcSqlMarkerLexer.Result named = JdbcSqlMarkerLexer.parse(sql);
        JdbcSqlMarkerLexer.Result positional = JdbcSqlMarkerLexer.parse("select [question?], `question?`, ?");

        assertThat(named.sql(), is(sql.replace(":index", "?")
                                            .replace(":delta", "?")
                                            .replace(":id", "?")));
        assertThat(named.markers(), is(List.of("index", "delta", "id")));
        assertThat(named.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NAMED));
        assertThat(positional.markers(), is(List.of("", "")));
    }

    /**
     * Verifies that declarative SQL rejects ambiguous double-dash input before
     * named-marker rewriting can inspect database-comment text.
     */
    @Test
    void rejectsAmbiguousDoubleDashSequences() {
        String sql = "select PRIVATE_VALUE--:id";

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                                                         () -> JdbcSqlMarkerLexer.parse(sql));

        assertThat(failure.getMessage(), containsString("The double-dash SQL sequence is ambiguous"));
        assertThat(failure.getMessage(), containsString("PORTABLE"));
        assertThat(failure.getMessage(), endsWith("offset is 20."));
        assertThat(failure.getMessage(), not(containsString("PRIVATE_VALUE")));
    }

    @Test
    void rewritesNamedMarkersInEncounterOrder() {
        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(
                "select * from T where ID = :id or PARENT_ID = :id and NAME = :name");

        assertThat(result.sql(), is("select * from T where ID = ? or PARENT_ID = ? and NAME = ?"));
        assertThat(result.markers(), is(List.of("id", "id", "name")));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NAMED));
    }

    @Test
    void acceptsOneOrSeveralPositionalMarkers() {
        JdbcSqlMarkerLexer.Result one = JdbcSqlMarkerLexer.parse("select NAME from T where ID = ?");
        JdbcSqlMarkerLexer.Result several = JdbcSqlMarkerLexer.parse("update T set NAME = ? where ID = ?");

        assertThat(one.markers(), is(List.of("")));
        assertThat(one.style(), is(JdbcSqlMarkerLexer.MarkerStyle.POSITIONAL));
        assertThat(several.markers(), is(List.of("", "")));
    }

    @Test
    void recognizesReturnsWithoutCallableExecution() {
        for (String prefix : List.of("", "/* ? :hidden */ ", "-- ? :hidden\n")) {
            String sql = prefix + "{? = call routine(?)}";
            JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);
            assertThat(sql, result.leadingReturn(), is(true));
            assertThat(sql, result.markers(), is(List.of("", "")));
            assertThat(sql, result.sql(), is(sql));
        }
    }

    @Test
    void distinguishesEscapeFormsWithoutClassifyingRoutineNames() {
        for (String routine : List.of("procedure", "function")) {
            for (String prefix : List.of("{call ", "{?=call ", "{ ? = CALL ")) {
                boolean leading = prefix.contains("?");
                for (String arguments : List.of("", "?", "?, ?", ":first", ":first, :second")) {
                    String sql = prefix + routine + "(" + arguments + ")}";
                    JdbcSqlMarkerLexer.Result result;
                    try {
                        result = JdbcSqlMarkerLexer.parse(sql, true);
                    } catch (IllegalArgumentException e) {
                        throw new AssertionError("Failed to parse the SQL case " + sql + ".", e);
                    }
                    String expectedSql = sql.replace(":first", "?").replace(":second", "?");
                    int inputs = arguments.isEmpty() ? 0 : arguments.contains(",") ? 2 : 1;
                    JdbcSqlMarkerLexer.MarkerStyle expectedStyle;
                    if (arguments.contains(":")) {
                        expectedStyle = JdbcSqlMarkerLexer.MarkerStyle.NAMED;
                    } else {
                        expectedStyle = inputs > 0 || leading
                                ? JdbcSqlMarkerLexer.MarkerStyle.POSITIONAL : JdbcSqlMarkerLexer.MarkerStyle.NONE;
                    }
                    assertAll(sql,
                              () -> assertThat("Leading return", result.leadingReturn(), is(leading)),
                              () -> assertThat("Rewritten SQL", result.sql(), is(expectedSql)),
                              () -> assertThat("Marker count", result.markers().size(), is(inputs + (leading ? 1 : 0))),
                              () -> assertThat("Marker style", result.style(), is(expectedStyle)));
                }
            }
        }
    }

    /**
     * Verifies that a doubled question mark is preserved without contributing
     * physical bind positions to a generated statement.
     */
    @Test
    void protectsDoubledQuestionMarkEscape() {
        String sql = "select ??";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.sql(), is(sql));
        assertThat(result.markers(), is(List.of()));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NONE));
    }

    /**
     * Verifies that a doubled question mark can coexist with declarative named
     * markers without being mistaken for positional syntax.
     */
    @Test
    void acceptsDoubledQuestionMarkEscapeWithNamedMarkers() {
        String sql = "select PAYLOAD @?? '$.items[*]' from T where ID = :id";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.sql(), is("select PAYLOAD @?? '$.items[*]' from T where ID = ?"));
        assertThat(result.markers(), is(List.of("id")));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NAMED));
    }

    /**
     * Verifies that named-marker rewriting ignores PostgreSQL escape strings
     * and MySQL backtick identifiers while preserving their exact source.
     */
    @Test
    void protectsExtendedPortableRegions() {
        String sql = "select E'value \\' :ignored', `identifier:ignored` from T where ID = :id";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.sql(),
                   is("select E'value \\' :ignored', `identifier:ignored` from T where ID = ?"));
        assertThat(result.markers(), is(List.of("id")));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NAMED));
    }

    @Test
    void treatsEveryUnescapedQuestionMarkAsMarker() {
        String sql = "select DOCUMENT ? 'name', TAGS ?| ARRAY['a'], TAGS ?& ARRAY['a'], "
                + "PAYLOAD @? '$.items[*]'";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.markers(), is(List.of("", "", "", "")));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.POSITIONAL));
    }

    @Test
    void distinguishesNamedMarkersFromCastsAndAssignmentOperators() {
        String sql = "select :value::jsonb from T where VERSION := VERSION and ID = :id";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.sql(), is("select ?::jsonb from T where VERSION := VERSION and ID = ?"));
        assertThat(result.markers(), is(List.of("value", "id")));
    }

    @Test
    void protectsQuotedCommentedAndVendorSyntax() {
        String sql = """
                select ':literal', "quoted:name", value::text
                from T -- :line and ?
                where ID = :id /* :block and ? */
                  and BODY = $tag$:dollar and ?$tag$ and Q = q'[oracle:name and ?]'
                """;

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.markers(), is(List.of("id")));
        assertThat(result.sql(), is(sql.replace("ID = :id", "ID = ?")));
    }

    /**
     * Verifies declarative rewriting preserves an Oracle national
     * alternative-quoted literal while rewriting only the active named
     * marker outside it.
     */
    @Test
    void protectsOracleNationalAlternativeQuotedLiterals() {
        String sql = "select nq'[Oracle's :ignored and ?]' from T where ID = :id";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.markers(), is(List.of("id")));
        assertThat(result.sql(), is(sql.replace(":id", "?")));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NAMED));
    }

    /**
     * Verifies declarative rewriting keeps named markers active when vendor
     * quote candidates follow a supplementary identifier code point.
     */
    @Test
    void rewritesMarkersAfterSupplementaryVendorLiteralCandidates() {
        String supplementaryLetter = Character.toString(0x10400);
        String sql = "select " + supplementaryLetter + "$tag$ :dollar x$tag$, "
                + supplementaryLetter + "q'[first' :ordinary 'second]', "
                + supplementaryLetter + "nq'[third' :national 'fourth]'";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.markers(), is(List.of("dollar", "ordinary", "national")));
        assertThat(result.sql(), is(sql.replace(":dollar", "?")
                                           .replace(":ordinary", "?")
                                           .replace(":national", "?")));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NAMED));
    }

    /**
     * Verifies declarative rewriting protects marker-shaped content between
     * supplementary Oracle delimiters and rewrites only the active marker.
     */
    @Test
    void protectsSupplementaryOracleAlternativeQuoteDelimiters() {
        String delimiter = Character.toString(0x1F600);
        String sql = "select q'" + delimiter + "ordinary's :ignored" + delimiter + "', "
                + "nq'" + delimiter + "national's :ignored" + delimiter + "' from T where ID = :id";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.markers(), is(List.of("id")));
        assertThat(result.sql(), is(sql.replace(":id", "?")));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NAMED));
    }

    /**
     * Verifies declarative rewriting protects marker-shaped content inside
     * PostgreSQL dollar quotes whose tags contain supplementary code points.
     */
    @Test
    void protectsSupplementaryPostgreSqlDollarQuoteTags() {
        String supplementaryLetter = Character.toString(0x10400);
        String supplementaryDigit = Character.toString(0x104A0);
        String sql = "select $" + supplementaryLetter + "$:first$" + supplementaryLetter + "$, "
                + "$tag" + supplementaryLetter + "$:second$tag" + supplementaryLetter + "$, "
                + "$a" + supplementaryDigit + "$:third$a" + supplementaryDigit + "$ from T where ID = :id";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.markers(), is(List.of("id")));
        assertThat(result.sql(), is(sql.replace(":id", "?")));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NAMED));
    }

    @Test
    void preservesSqlOutsideMarkerSyntax() {
        String sql = "select <name> from #contacts where ID = :id";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.sql(), is("select <name> from #contacts where ID = ?"));
        assertThat(result.markers(), is(List.of("id")));
        assertThat(result.style(), is(JdbcSqlMarkerLexer.MarkerStyle.NAMED));
    }

    @Test
    void appliesDollarQuoteGrammarOnlyAtTokenBoundaries() {
        String sql = "select $$:empty and ?$$, ($tag$:named and ?$tag$), identifier$tag$ "
                + "from T where ID = :id";

        JdbcSqlMarkerLexer.Result result = JdbcSqlMarkerLexer.parse(sql);

        assertThat(result.sql(), is(sql.replace(":id", "?")));
        assertThat(result.markers(), is(List.of("id")));
        assertThat(JdbcSqlMarkerLexer.parse("select $1$ ?").markers(), is(List.of("")));
        assertThat(JdbcSqlMarkerLexer.parse("select $bad-tag$ ?").markers(), is(List.of("")));
    }

    @Test
    void rejectsUnterminatedDollarQuotesOnlyForValidOpeners() {
        assertThrows(IllegalArgumentException.class, () -> JdbcSqlMarkerLexer.parse("select $$unterminated"));
        assertThrows(IllegalArgumentException.class, () -> JdbcSqlMarkerLexer.parse("select ($tag$unterminated"));

        JdbcSqlMarkerLexer.Result identifier = JdbcSqlMarkerLexer.parse("select identifier$tag$ from T where ID = :id");
        assertThat(identifier.markers(), is(List.of("id")));
    }

    /**
     * Verifies incompatible marker styles and malformed protected regions,
     * including Oracle national alternative quotes, fail before generated SQL
     * can be used.
     */
    @Test
    void rejectsMixedMarkersAndMalformedRegions() {
        IllegalArgumentException mixed = assertThrows(IllegalArgumentException.class,
                                                      () -> JdbcSqlMarkerLexer.parse("select :id, ?"));
        assertThat(mixed.getMessage(),
                   is("Declarative SQL cannot mix named and positional markers. The lexical profile is PORTABLE, "
                              + "and the SQL offset is 13."));
        IllegalArgumentException dotted = assertThrows(IllegalArgumentException.class,
                                                       () -> JdbcSqlMarkerLexer.parse("select :user.id"));
        assertThat(dotted.getMessage(),
                   is("Dotted named parameters are not supported. The lexical profile is PORTABLE, and the SQL "
                              + "offset is 7."));
        IllegalArgumentException quoted = assertThrows(IllegalArgumentException.class,
                                                       () -> JdbcSqlMarkerLexer.parse("select 'unterminated"));
        assertThat(quoted.getMessage(),
                   is("Unterminated quoted SQL region. The lexical profile is PORTABLE, and the SQL offset is 20."));
        assertThrows(IllegalArgumentException.class, () -> JdbcSqlMarkerLexer.parse("select \"unterminated"));
        assertThrows(IllegalArgumentException.class, () -> JdbcSqlMarkerLexer.parse("select /* unterminated"));
        assertThrows(IllegalArgumentException.class,
                     () -> JdbcSqlMarkerLexer.parse("select /* outer /* nested */ outer */"));
        assertThrows(IllegalArgumentException.class, () -> JdbcSqlMarkerLexer.parse("select $tag$unterminated"));
        assertThrows(IllegalArgumentException.class, () -> JdbcSqlMarkerLexer.parse("select q'[unterminated"));
        assertThrows(IllegalArgumentException.class, () -> JdbcSqlMarkerLexer.parse("select nq'[unterminated"));
    }

    @Test
    void reportsPortableProfileFailuresWithoutRenderingSql() {
        String sql = "select /* outer /* nested */ outer */";

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                                                         () -> JdbcSqlMarkerLexer.parse(sql));

        assertThat(failure.getMessage(), containsString("PORTABLE"));
        assertThat(failure.getMessage(), endsWith("offset is 16."));
        assertThat(failure.getMessage(), not(containsString(sql)));
    }
}
