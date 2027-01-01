package com.gerasql.catalog;

import com.gerasql.storage.Json;
import com.gerasql.storage.Tipos;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

// raiz es la página donde empieza su árbol. ruta es null si la clave son las columnas tal cual
public record Index(String nombre, boolean unico, boolean primario, List<Integer> columnas, int raiz, Ruta ruta) {

    // Un campo dentro de una columna JSON: cada paso es un nombre o una posición. tipo es aquel en el que se compara
    public record Ruta(List<Object> pasos, String tipo) {

        private Object valor(Object json) {

            Json actual = (Json) json;

            for (Object paso : pasos) {
                if (actual == null) {
                    return null;
                }
                actual = actual.buscar(paso);
            }

            return actual == null ? null : Tipos.convertir(actual.comoTexto(), tipo, ZoneOffset.UTC);
        }

        // Como se escribe en SQL
        public String texto(String columna) {

            StringBuilder texto = new StringBuilder(columna);

            for (int i = 0; i < pasos.size(); i++) {
                texto.append(i == pasos.size() - 1 ? " ->> " : " -> ").append(pasos.get(i) instanceof String nombre
                        ? "'" + nombre.replace("'", "''") + "'" : pasos.get(i));
            }

            return tipo.equals("TEXT") ? texto.toString() : "CAST(" + texto + " AS " + tipo + ")";
        }
    }

    // Identifica una clave con ruta al buscar un índice que sirva
    public record Campo(int columna, Ruta ruta) {
    }

    public List<?> campos() {
        return ruta == null ? columnas : List.of(new Campo(columnas.get(0), ruta));
    }

    public List<Object> clave(List<Object> valores) {

        List<Object> clave = new ArrayList<>();

        for (int columna : columnas) {
            clave.add(ruta == null ? valores.get(columna) : ruta.valor(valores.get(columna)));
        }

        return clave;
    }
}
