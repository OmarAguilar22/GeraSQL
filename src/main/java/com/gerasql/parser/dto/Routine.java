package com.gerasql.parser.dto;

import com.gerasql.parser.app.Statement;

import java.util.List;
import java.util.Set;

// deSalida son los nombres de los parámetros OUT.
// tipoRetorno es null en los procedimientos; paquete es null si no pertenece a ninguno
public record Routine(
        String paquete,
        String nombre,
        List<Column> parametros,
        Set<String> deSalida,
        String tipoRetorno,
        List<Statement> cuerpo
) {
    public boolean esFuncion() {
        return tipoRetorno != null;
    }
}
