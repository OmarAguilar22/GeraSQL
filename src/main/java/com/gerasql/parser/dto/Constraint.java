package com.gerasql.parser.dto;

import java.util.List;

public sealed interface Constraint {

    // nombre es null si hay que generarlo
    // ruta es la expresión de un índice sobre un campo JSON, y entonces columnas está vacía; si no, null
    record Index(String nombre, boolean unico, boolean primario, List<String> columnas, Expression ruta)
            implements Constraint {

        public Index(String nombre, boolean unico, boolean primario, List<String> columnas) {
            this(nombre, unico, primario, columnas, null);
        }
    }

    record ForeignKey(List<String> columnas, String tabla, List<String> referencias, boolean cascada)
            implements Constraint {
    }

    // nombre es null si hay que generarlo
    record Check(String nombre, String expresion) implements Constraint {
    }

    record QuitarCheck(String nombre) implements Constraint {
    }

    record Tipo(String columna, String tipo) implements Constraint {
    }

    record Nombre(String columna, String nuevo) implements Constraint {
    }

    // defecto es null para quitarlo
    record Defecto(String columna, String defecto) implements Constraint {
    }

    // SET NOT NULL, o DROP NOT NULL si activar es false
    record NoNula(String columna, boolean activar) implements Constraint {
    }
}
