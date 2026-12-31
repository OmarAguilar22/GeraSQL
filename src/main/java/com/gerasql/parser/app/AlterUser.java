package com.gerasql.parser.app;

public record AlterUser(String nombre, String password) implements Statement {
}
