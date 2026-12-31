package com.gerasql.parser.app;

import com.gerasql.parser.dto.Privilege;

import java.util.Set;

// GRANT si conceder es true, REVOKE si es false
public record Grant(
        boolean conceder,
        Set<Privilege> privilegios,
        String tableName,
        String usuario
) implements Statement {
}
