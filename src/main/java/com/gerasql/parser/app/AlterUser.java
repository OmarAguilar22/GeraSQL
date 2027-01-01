package com.gerasql.parser.app;

// actual es null si no se indicó
public record AlterUser(String nombre, String password, String actual) implements Statement {
}
