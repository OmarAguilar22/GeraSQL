package com.gerasql.parser.app;

// dueno es null si no se indica AUTHORIZATION
public record CreateSchema(String nombre, String dueno) implements Statement {
}
