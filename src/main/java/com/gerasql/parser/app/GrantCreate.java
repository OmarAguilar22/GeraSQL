package com.gerasql.parser.app;

import com.gerasql.parser.dto.SystemPrivilege;

import java.util.Set;

// GRANT CREATE ... TO si conceder es true, REVOKE CREATE ... FROM si es false
public record GrantCreate(boolean conceder, Set<SystemPrivilege> privilegios, String usuario) implements Statement {
}
