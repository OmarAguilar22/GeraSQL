package com.gerasql.parser.dto;

import com.gerasql.storage.Tipos;

public class Column {

    private final String nombre;
    private final String tipo;

    public Column(String nombre, String tipo) {
        this.nombre = nombre;
        this.tipo = tipo;
    }

    public String getNombre() {
        return nombre;
    }

    // Sin precisión: DECIMAL
    public String getTipo() {
        return Tipos.base(tipo);
    }

    // Como se escribió: DECIMAL(10,2)
    public String getDeclaracion() {
        return tipo;
    }

    @Override
    public String toString() {
        return nombre + " " + tipo;
    }
}
