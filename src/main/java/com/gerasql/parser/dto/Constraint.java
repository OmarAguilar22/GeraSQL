package com.gerasql.parser.dto;

import java.util.List;

public sealed interface Constraint {

    // nombre es null si hay que generarlo
    record Index(String nombre, boolean unico, boolean primario, List<String> columnas) implements Constraint {
    }

    record ForeignKey(List<String> columnas, String tabla, List<String> referencias, boolean cascada)
            implements Constraint {
    }

    // SET NOT NULL, o DROP NOT NULL si activar es false
    record NoNula(String columna, boolean activar) implements Constraint {
    }
}
