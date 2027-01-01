package com.gerasql.catalog;

// Condición que debe cumplir cada fila. expresion es SQL; su nombre no se repite dentro de la tabla
public record Check(String nombre, String expresion) {
}
