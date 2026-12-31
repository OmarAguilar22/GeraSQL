package com.gerasql.catalog;

import java.util.List;

// raiz es la página donde empieza su árbol
public record Index(String nombre, boolean unico, boolean primario, List<Integer> columnas, int raiz) {
}
