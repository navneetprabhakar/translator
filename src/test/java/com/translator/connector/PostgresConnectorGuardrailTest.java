package com.translator.connector;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author navneet.prabhakar
 */
class PostgresConnectorGuardrailTest {

    private final PostgresWarehouseDialect dialect = new PostgresWarehouseDialect();

    @Test
    void quotesValidIdentifiersAndRejectsInjection() {
        assertThat(dialect.qualifyTable("public", "orders")).isEqualTo("\"public\".\"orders\"");
        assertThat(dialect.parameterPlaceholder("sys_tenant_id", 1)).isEqualTo(":sys_tenant_id");

        assertThatThrownBy(() -> dialect.quoteIdentifier("orders; DROP TABLE users"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dialect.parameterPlaceholder("tenant; --", 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void allowsSingleSelectAndWithQueriesForExplain() {
        assertThat(PostgresReadOnlyConnector.validateSelectOnly("  SELECT count(*) FROM orders; "))
                .isEqualTo("SELECT count(*) FROM orders");
        assertThat(PostgresReadOnlyConnector.validateSelectOnly("WITH cte AS (SELECT 1) SELECT * FROM cte"))
                .startsWith("WITH cte");
    }

    @Test
    void rejectsDmlDdlAndMultiStatementSqlInExplain() {
        assertThatThrownBy(() -> PostgresReadOnlyConnector.validateSelectOnly("DELETE FROM orders"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PostgresReadOnlyConnector.validateSelectOnly("SELECT 1; DROP TABLE orders"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PostgresReadOnlyConnector.validateSelectOnly("SELECT * FROM orders; INSERT INTO audit VALUES (1)"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PostgresReadOnlyConnector.validateSelectOnly("WITH x AS (DELETE FROM orders RETURNING *) SELECT * FROM x"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
