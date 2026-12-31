package com.gerasql.parser.app;

// CREATE SEQUENCE, o ALTER SEQUENCE ... RESTART si crear es false. valor es el próximo que dará
public record Secuencia(boolean crear, String nombre, int valor) implements Statement {
}
