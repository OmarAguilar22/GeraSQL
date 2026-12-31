package com.gerasql.parser.app;

import com.gerasql.parser.dto.Constraint;

// ALTER TABLE ... ADD y CREATE INDEX
public record AlterTable(String tableName, Constraint restriccion) implements Statement {
}
