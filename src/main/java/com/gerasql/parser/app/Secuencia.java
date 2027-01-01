package com.gerasql.parser.app;

// CREATE SEQUENCE, o ALTER SEQUENCE ... RESTART si crear es false. valor es el próximo que dará,
// e incremento, lo que avanza cada vez
public record Secuencia(boolean crear, String nombre, long valor, int incremento) implements Statement {
}
