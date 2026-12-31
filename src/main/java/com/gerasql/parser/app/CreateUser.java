package com.gerasql.parser.app;

public record CreateUser(String nombre, String password, boolean admin) implements Statement {
}
