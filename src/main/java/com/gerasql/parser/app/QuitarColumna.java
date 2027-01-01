package com.gerasql.parser.app;

// ALTER TABLE ... DROP COLUMN. siExiste no falla si no está
public record QuitarColumna(String tableName, boolean siExiste, String columna) implements Statement {
}
