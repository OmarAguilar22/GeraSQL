package com.gerasql.parser.app;

// tipo: TABLE, INDEX, JOB, FUNCTION, PROCEDURE, PACKAGE o TRIGGER
// siExiste no falla si falta: vale para TABLE y SEQUENCE. cascada, solo para TABLE, quita las claves
// foráneas que apuntan a ella
public record DropObject(String tipo, String nombre, boolean siExiste, boolean cascada) implements Statement {

    public DropObject(String tipo, String nombre) {
        this(tipo, nombre, false, false);
    }
}
