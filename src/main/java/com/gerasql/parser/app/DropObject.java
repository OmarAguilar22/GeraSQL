package com.gerasql.parser.app;

// tipo: TABLE, INDEX, JOB, FUNCTION, PROCEDURE, PACKAGE o TRIGGER
public record DropObject(String tipo, String nombre) implements Statement {
}
