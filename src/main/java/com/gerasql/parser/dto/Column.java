package com.gerasql.parser.dto;

import com.gerasql.storage.Tipos;

import java.util.Locale;

public class Column {

    private final String nombre;
    private final String tipo;

    // Expresión SQL que se calcula al insertar sin indicar la columna; null si no tiene
    private final String defecto;

    public Column(String nombre, String tipo) {
        this(nombre, tipo, null);
    }

    public Column(String nombre, String tipo, String defecto) {
        this.nombre = nombre;
        this.tipo = tipo;
        this.defecto = defecto;
    }

    // Un entero que toma su valor de una secuencia propia
    public static Column serial(String tableName, String nombre, String tipo) {
        return new Column(nombre, tipo, "NEXTVAL('" + secuencia(tableName, nombre) + "')");
    }

    public static String secuencia(String tableName, String columna) {
        return (tableName + "_" + columna + "_SEQ").toUpperCase(Locale.ROOT);
    }

    public boolean esSerial(String tableName) {
        return serial(tableName, nombre, tipo).defecto.equals(defecto);
    }

    public String getDefecto() {
        return defecto;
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
