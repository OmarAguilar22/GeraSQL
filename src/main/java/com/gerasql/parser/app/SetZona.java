package com.gerasql.parser.app;

// SET TIME ZONE '...': solo para la sesión
public record SetZona(String zona) implements Statement {
}
