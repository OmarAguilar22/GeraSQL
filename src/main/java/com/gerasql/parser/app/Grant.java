package com.gerasql.parser.app;

import com.gerasql.parser.dto.Privilege;

import java.util.Set;

// GRANT si conceder es true, REVOKE si es false. Con EXECUTE, tableName es el nombre de un programa
public record Grant(
        boolean conceder,
        Set<Privilege> privilegios,
        String tableName,
        String usuario
) implements Statement {
}
